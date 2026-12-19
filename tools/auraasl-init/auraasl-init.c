/*
 * auraasl-init —— 会话的第一进程（静态链接，bionic，aarch64）
 *
 * 为什么需要它：
 *
 *   把 Ubuntu 的 /bin/bash 直接当会话命令，等于把"能不能用"押在三件我们
 *   控制不了的事情上：glibc 的启动、bash 的交互式探测、readline 对终端
 *   的要求。任何一处不合口味，表现都是"有回显、回车只换行、没有提示符"，
 *   而且我们连一句话都拿不到（因为连报错都写不出来）。
 *
 *   这个探针是静态链接的，只依赖内核：不进 ld-linux、不读 /etc、不需要
 *   libc 之外任何东西。所以它一定能起来，一定能在屏幕上留下字。
 *
 * 启动顺序：
 *   1. 先安静地试跑 bash（bash -c 'printf WSL1BASHOK'）
 *        成功 -> 立刻 exec bash -i，**一句话都不输出**
 *                （对用户来说，和"直接把 bash 当会话命令"没有区别）
 *        失败 -> 2
 *   2. selfcheck()  —— pid/tty、fd0 的 dev:ino、termios、winsize、write(1)
 *                      每一条都是可核对的事实，只在上面的试跑失败时才打
 *   3. 留在内置最小 shell（每行交给 /bin/sh -c 执行）
 *
 *   先试后说很关键：1.7 之前把"要不要用 bash"交给用户判断，一旦 bash
 *   静默失败就是白屏。现在由探针自己试，试通了无缝接管，试不通就把失败
 *   现场留在屏幕上 —— 用户既不会白屏，也不用看一串"成功"的废话。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <netinet/in.h>
#include <sched.h>
#include <time.h>
#include <termios.h>
#include <unistd.h>

static int g_echo_by_kernel = 1;

static void wr(const char *s)
{
    size_t n = strlen(s);
    while (n) {
        ssize_t w = write(1, s, n);
        if (w <= 0) {
            if (w < 0 && errno == EINTR) continue;
            return;
        }
        s += w;
        n -= (size_t)w;
    }
}

static void wrf(const char *fmt, ...)
{
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    wr(buf);
}

/*
 * 把终端拉回 canonical + 回显。
 *
 * 上一条命令（apt 的进度条、less、dpkg 的 debconf）可能把终端留在 raw，
 * 那时的表现就是"敲字不回显"，和真正的故障长得一模一样。每执行完一条
 * 命令都恢复一次，省得用户以为又卡了。
 */
static void sane_tty(void)
{
    struct termios t;
    if (tcgetattr(0, &t) != 0) return;
    if ((t.c_lflag & (ICANON | ECHO)) == (ICANON | ECHO) && (t.c_iflag & ICRNL)) {
        g_echo_by_kernel = 1;
        return;
    }
    t.c_lflag |= ICANON | ECHO | ISIG | IEXTEN;
    t.c_iflag |= ICRNL;
    t.c_oflag |= OPOST;
    t.c_cc[VMIN] = 1;
    t.c_cc[VTIME] = 0;
    if (tcsetattr(0, TCSANOW, &t) == 0)
        g_echo_by_kernel = (t.c_lflag & ECHO) ? 1 : 0;
}

/*
 * exec 之前把信号处置恢复成默认。
 *
 * 被忽略的信号会跨 exec 继承：探针自己忽略 SIGINT/SIGTSTP（它不参与作业
 * 控制），如果原样交给 bash，bash 虽然是交互式的、会重设自己关心的那几个，
 * 但 SIGTSTP 在被继承成"忽略"时作业控制会失灵（按 Ctrl-Z 没反应）。
 * 只在对 execv 之前调，失败回来再重新忽略。
 */
static void signals_default(void)
{
    signal(SIGTTOU, SIG_DFL);
    signal(SIGTTIN, SIG_DFL);
    signal(SIGTSTP, SIG_DFL);
    signal(SIGINT, SIG_DFL);
    signal(SIGQUIT, SIG_DFL);
}

static void signals_ignore(void)
{
    signal(SIGINT, SIG_IGN);
    signal(SIGQUIT, SIG_IGN);
}

/*
 * 作业控制到底能不能用？
 *
 * bash 的 -m 会：给每条命令 setpgid 到新组，再 tcsetpgrp 把终端前台组
 * 交给它。只要 tcsetpgrp 没生效，命令就在后台组里 —— 它一碰终端就吃
 * SIGTTOU/SIGTTIN 被挂起，bash 于是打出
 *
 *     [3]+ Stopped    npm --version
 *
 * 这行通知不是错误，但它说明"前台组没切过去"，和真实 Linux 不一样。
 *
 * 判据：fork 一个只 pause() 的子进程（绝不碰 tty，不会吃掉按键），
 * 把它设成前台组，再读回来。读回来的不是它，就是没生效。
 */
static int jobctl_probe(void)
{
    pid_t me = getpgrp();
    pid_t pid;
    int ok = 0, st;

    pid = fork();
    if (pid < 0) return 0;
    if (pid == 0) {
        setpgid(0, 0);
        for (;;) pause();
        _exit(0);
    }

    setpgid(pid, pid);
    /* 父进程此刻可能不在前台组，改终端前台会给自己发 SIGTTOU */
    signal(SIGTTOU, SIG_IGN);
    if (tcsetpgrp(0, pid) == 0 && tcgetpgrp(0) == pid) ok = 1;
    tcsetpgrp(0, me);
    signal(SIGTTOU, SIG_DFL);

    kill(pid, SIGKILL);
    while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}

    return ok;
}

/* 输出通路自证：这几行是探针自己写的，不经过 guest 的任何库 */
static void selfcheck(void)
{
    struct stat st;
    struct termios t;
    struct winsize ws;
    char link[160];
    ssize_t n;

    wrf("[AuraASL] init: pid=%d sid=%d tty=%d\n",
        (int)getpid(), (int)getsid(0), isatty(0));

    link[0] = 0;
    n = readlink("/proc/self/fd/0", link, sizeof(link) - 1);
    if (n > 0) link[n] = 0; else snprintf(link, sizeof(link), "?");
    if (fstat(0, &st) == 0)
        wrf("[AuraASL] init: fd0=%s dev=%u:%u ino=%llu\n", link,
            (unsigned)((st.st_rdev >> 8) & 0xfff), (unsigned)(st.st_rdev & 0xff),
            (unsigned long long)st.st_ino);
    else
        wrf("[AuraASL] init: fd0=%s fstat 失败 errno=%d\n", link, errno);

    if (tcgetattr(0, &t) == 0)
        wrf("[AuraASL] init: term ICANON=%d ECHO=%d ISIG=%d ICRNL=%d OPOST=%d\n",
            (t.c_lflag & ICANON) ? 1 : 0, (t.c_lflag & ECHO) ? 1 : 0,
            (t.c_lflag & ISIG) ? 1 : 0, (t.c_iflag & ICRNL) ? 1 : 0,
            (t.c_oflag & OPOST) ? 1 : 0);
    else
        wrf("[AuraASL] init: tcgetattr(0) 失败 errno=%d（fd0 不是终端？）\n", errno);

    if (ioctl(1, TIOCGWINSZ, &ws) == 0)
        wrf("[AuraASL] init: winsize rows=%d cols=%d\n", (int)ws.ws_row, (int)ws.ws_col);

    sane_tty();
}

/* ---------------- bash 探测 ---------------- */

/*
 * 试跑 bash -c 'printf WSL1BASHOK'，4 秒内看到标记就算可用。
 *
 * stdout **和 stderr** 都接到管道上。这一点很重要：1.9 之前 stderr 被丢进
 * /dev/null，bash 挂掉时屏幕上只有一句"bash 没起来"，真正的原因（ld.so 的
 * "cannot open shared object file"）被自己吞掉了 —— 用户只能看到结果，
 * 看不到为什么。现在失败时会把子进程说的最后一行原样打出来。
 *
 * 超时一定杀掉：如果 exec 链有问题，子进程很可能卡在 ptrace 停点上，
 * 不杀就是一个永远回收不掉的僵尸。
 */
static int bash_works(char *why, size_t whycap)
{
    int p[2];
    pid_t pid;
    int ok = 0;
    char out[512];
    size_t on = 0;

    if (why && whycap) why[0] = 0;
    if (pipe(p) != 0) return 0;
    pid = fork();
    if (pid < 0) { close(p[0]); close(p[1]); return 0; }

    if (pid == 0) {
        dup2(p[1], 1);
        dup2(p[1], 2);
        close(p[0]);
        close(p[1]);

        char *av[4];
        av[0] = (char *)"/bin/bash";
        av[1] = (char *)"-c";
        av[2] = (char *)"printf WSL1BASHOK";
        av[3] = NULL;
        signals_default();
        execv("/bin/bash", av);
        /* execv 自己失败：把 errno 说出来，别让父进程猜 */
        dprintf(2, "execv /bin/bash: errno=%d\n", errno);
        _exit(127);
    }

    close(p[1]);
    {
        struct pollfd pf;
        int left = 4000;
        pf.fd = p[0];
        pf.events = POLLIN;
        pf.revents = 0;
        while (left > 0 && !ok) {
            int r = poll(&pf, 1, left);
            char buf[256];
            int n;
            if (r <= 0) break;
            n = (int)read(p[0], buf, sizeof(buf) - 1);
            if (n <= 0) break;
            buf[n] = 0;
            if (on + (size_t)n < sizeof(out)) {
                memcpy(out + on, buf, (size_t)n);
                on += (size_t)n;
                out[on] = 0;
            }
            if (strstr(buf, "WSL1BASHOK")) ok = 1;
        }
    }
    close(p[0]);

    {
        int st = 0, i;
        for (i = 0; i < 25; i++) {
            if (waitpid(pid, &st, WNOHANG) == pid) break;
            usleep(20000);
        }
        if (i == 25) {
            kill(pid, SIGKILL);
            waitpid(pid, &st, 0);
        }
    }

    if (!ok && why && whycap) {
        /* 取最后一行非空内容，压成一行，够定位就行 */
        char *s = out, *last = out;
        for (char *q = out; *q; q++) {
            if (*q == '\n') { if (q > s) last = s; s = q + 1; }
        }
        if (*s) last = s;
        size_t n = strlen(last);
        while (n && (last[n - 1] == '\n' || last[n - 1] == '\r')) last[--n] = 0;
        snprintf(why, whycap, "%s", n ? last : "（4 秒内没有任何输出，进程也没退出）");
    }
    return ok;
}

/* ---------------- 内置命令 ---------------- */

/* 这些不需要 fork，即使 guest 完全跑不起来也能用 */
static int builtin(char *line)
{
    char *s = line;
    while (*s == ' ' || *s == '\t') s++;

    if (!strcmp(s, "exit") || !strcmp(s, "logout") || !strcmp(s, "quit"))
        return 1;

    if (!strcmp(s, "help")) {
        wr("[AuraASL] 内置命令：cd <目录> / pwd / echo <文字> / exit\n"
           "[AuraASL] 其它一切交给 /bin/sh -c 执行。\n"
           "[AuraASL] 如果命令一律没反应，说明 guest 的 /bin/sh 起不来，"
           "把上面 init: 那几行截图发我。\n");
        return 0;
    }
    if (!strcmp(s, "pwd")) {
        char cwd[512];
        wr(getcwd(cwd, sizeof(cwd)) ? cwd : "?");
        wr("\n");
        return 0;
    }
    if (!strncmp(s, "cd ", 3) || !strcmp(s, "cd")) {
        char *d = s + 2;
        while (*d == ' ' || *d == '\t') d++;
        if (!*d) d = (char *)"/root";
        if (chdir(d) != 0) wrf("[AuraASL] cd: %s\n", strerror(errno));
        return 0;
    }
    if (!strncmp(s, "echo ", 5)) {
        wr(s + 5);
        wr("\n");
        return 0;
    }
    return -1;
}

/* ---------------- 执行一行 ---------------- */

static void run_line(char *cmd)
{
    pid_t me = getpgrp();
    pid_t p;
    int st = 0;

    p = fork();
    if (p == 0) {
        setpgid(0, 0);
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        signal(SIGTSTP, SIG_DFL);
        tcsetpgrp(0, getpid());
        char *av[4];
        av[0] = (char *)"/bin/sh";
        av[1] = (char *)"-c";
        av[2] = cmd;
        av[3] = NULL;
        execv("/bin/sh", av);
        wrf("[AuraASL] 执行失败：/bin/sh 起不来（errno=%d %s）\n", errno, strerror(errno));
        wr("[AuraASL] 这是 guest 的 glibc 链接问题，不是内核。"
           "把这一行和上面 init: 那几行一起截图发我。\n");
        _exit(127);
    }
    if (p < 0) {
        wrf("[AuraASL] fork 失败 errno=%d\n", errno);
        return;
    }

    setpgid(p, p);
    /* 让子进程拿到终端前台权限：apt/dpkg 交互提问时不能吃 SIGTTIN */
    tcsetpgrp(0, p);

    while (waitpid(p, &st, 0) < 0 && errno == EINTR) {}

    /* 拿回前台。挂起的 SIGTTOU 已经被忽略，这里不会把自己停住 */
    tcsetpgrp(0, me);

    if (WIFSIGNALED(st))
        wrf("[AuraASL] 退出：信号 %d\n", WTERMSIG(st));
    else if (WIFEXITED(st) && WEXITSTATUS(st))
        wrf("[AuraASL] 退出码 %d\n", WEXITSTATUS(st));
}


/* ============================================================================
 * 兼容自检（--check）
 *
 * 为什么要有它：Android 的 app 沙箱有两层我们改不了的东西 ——
 *   SELinux（neverallow 写死在策略里）和 capability（app 一个都不给）。
 * 这些限制在不同 ROM 上并不完全一样（厂商会加自己的 neverallow），所以
 * "文档上说不允许"不等于"这台机器上不允许"。与其猜，不如在真机上把每个
 * 动作做一遍，把 errno 打出来。
 *
 * 每条都只做最小、可撤销的动作：写一个临时文件、开一个 socket 再关掉、
 * 设一次和当前时间相同的时间。不会留下任何东西。
 * ========================================================================== */

#define CK_DIR "/tmp/.auraasl-check"

static const char *sym(int e)
{
    switch (e) {
    case EPERM:         return "EPERM";
    case EACCES:        return "EACCES";
    case ENOENT:        return "ENOENT";
    case ENOSYS:        return "ENOSYS";
    case ENOMEM:        return "ENOMEM";
    case EINVAL:        return "EINVAL";
    case EOPNOTSUPP:    return "EOPNOTSUPP";
    case EAFNOSUPPORT:  return "EAFNOSUPPORT";
    case EPROTONOSUPPORT: return "EPROTONOSUPPORT";
    case EADDRINUSE:    return "EADDRINUSE";
    case EFAULT:        return "EFAULT";
    case EEXIST:        return "EEXIST";
    case ENXIO:         return "ENXIO";
    case EIO:           return "EIO";
    default:            return "?";
    }
}

/*
 * UTF-8 的显示宽度：一个汉字占两列，但占三个字节。
 * %-24s 按字节补空格，中文行必然错位 —— 自己算列宽再补。
 */
static int dwidth(const char *s)
{
    int w = 0;

    while (s && *s) {
        unsigned char c = (unsigned char)*s;
        int n = (c < 0x80) ? 1 : ((c & 0xE0) == 0xC0) ? 2 : ((c & 0xF0) == 0xE0) ? 3 : 4;
        unsigned cp = c & (0xFFu >> (n + 1));
        for (int i = 1; i < n && s[i]; i++)
            cp = (cp << 6) | ((unsigned char)s[i] & 0x3F);
        int wide = (cp >= 0x1100 && (cp <= 0x115F ||
                    (cp >= 0x2E80 && cp <= 0xA4CF) ||
                    (cp >= 0xAC00 && cp <= 0xD7A3) ||
                    (cp >= 0xF900 && cp <= 0xFAFF) ||
                    (cp >= 0xFE30 && cp <= 0xFE6F) ||
                    (cp >= 0xFF00 && cp <= 0xFF60) ||
                    (cp >= 0xFFE0 && cp <= 0xFFE6)));
        w += wide ? 2 : 1;
        s += n;
    }
    return w;
}

static const char *pad(char *buf, size_t cap, const char *s, int cols)
{
    int w = dwidth(s), n = 0;

    while (s[n] && (size_t)n + 1 < cap) { buf[n] = s[n]; n++; }
    buf[n] = 0;
    for (int i = w; i < cols && (size_t)n + 1 < cap; i++) buf[n++] = ' ';
    buf[n] = 0;
    return buf;
}

static void rep(const char *cat, const char *name, int rc, int e, const char *note)
{
    char c1[64], c2[128];

    if (rc == 0) {
        wrf("  %s %s 可用%s%s\n", pad(c1, sizeof(c1), cat, 8),
            pad(c2, sizeof(c2), name, 24),
            note && *note ? "  " : "", note ? note : "");
    } else {
        wrf("  %s %s 拒绝  %s (%d)%s%s\n", pad(c1, sizeof(c1), cat, 8),
            pad(c2, sizeof(c2), name, 24), sym(e), e,
            note && *note ? "  " : "", note ? note : "");
    }
}

static int open_rd(const char *p, int *err)
{
    int fd = open(p, O_RDONLY | O_CLOEXEC);
    *err = errno;
    return fd;
}

/*
 * 脚本的 $0 是不是被换成了 Android 真实路径？
 *
 * 这一项是 npm 那个 ENOENT 的直接判据。内核按 shebang 启动脚本时，
 * argv[2]（脚本名）会原样交给解释器。如果翻译层把"要给 ld.so 打开"的
 * 真实路径也塞进了 argv，解释器拿到的就是 /data/... 开头的东西：
 * Node 拿它当 process.argv[1]，realpathSync 逐段 lstat 到 /data ——
 * rootfs 里没有这一级，直接
 *   Error: ENOENT: no such file or directory, lstat '/data'
 *
 * 返回 0 = $0 是虚拟路径（正常），1 = 泄漏了真实路径。
 */
static int script_argv_real(char *out, size_t cap)
{
    const char *p = CK_DIR "/argv.sh";
    static const char body[] = "#!/bin/sh\nprintf '%s' \"$0\"\n";
    int fd, pfd[2], st = 0;
    pid_t pid;
    ssize_t n;

    out[0] = 0;
    fd = open(p, O_CREAT | O_TRUNC | O_WRONLY, 0755);
    if (fd < 0) return -1;
    if (write(fd, body, sizeof(body) - 1) != (ssize_t)(sizeof(body) - 1)) {
        close(fd);
        return -1;
    }
    close(fd);

    if (pipe(pfd) != 0) return -1;
    pid = fork();
    if (pid < 0) { close(pfd[0]); close(pfd[1]); return -1; }

    if (pid == 0) {
        char *av[2];
        dup2(pfd[1], 1);
        close(pfd[0]);
        close(pfd[1]);
        av[0] = (char *)p;
        av[1] = NULL;
        signals_default();
        execv(p, av);          /* 交给内核走 shebang，才是被测的那条路径 */
        _exit(127);
    }

    close(pfd[1]);
    n = read(pfd[0], out, cap - 1);
    if (n < 0) n = 0;
    out[n] = 0;
    close(pfd[0]);
    waitpid(pid, &st, 0);

    return strstr(out, "/data/") ? 1 : 0;
}

/*
 * 动态程序自己的 argv[0] 是不是虚拟路径？
 *
 * 旧逻辑直接让 ld.so 打开真实路径，于是程序拿到的 argv[0] 是
 *   /data/user/0/com.auraasl.core/files/rootfs/bin/sh
 * rm 的报错前缀因此是真实路径，而 npm/node 看到的 argv[1] 又是虚拟路径，
 * 同一条翻译层出现两套路径。1.23 起用 ld.so --argv0 明确指定。
 *
 * 判据：/bin/sh -c 'printf %s "$0"' 的 $0 不能含 /data/。
 */
static int dyn_argv0_real(char *out, size_t cap)
{
    int pfd[2], st = 0;
    pid_t pid;
    ssize_t n;

    out[0] = 0;
    if (pipe(pfd) != 0) return -1;
    pid = fork();
    if (pid < 0) { close(pfd[0]); close(pfd[1]); return -1; }
    if (pid == 0) {
        char *av[4];
        dup2(pfd[1], 1);
        close(pfd[0]);
        close(pfd[1]);
        av[0] = (char *)"/bin/sh";
        av[1] = (char *)"-c";
        av[2] = (char *)"printf '%s' \"$0\"";
        av[3] = NULL;
        signals_default();
        execv("/bin/sh", av);
        _exit(127);
    }
    close(pfd[1]);
    n = read(pfd[0], out, cap - 1);
    if (n < 0) n = 0;
    out[n] = 0;
    close(pfd[0]);
    waitpid(pid, &st, 0);
    return strstr(out, "/data/") ? 1 : 0;
}

/*
 * 带 dirfd 的相对路径（openat(fd, "..", ...)）解析得对不对？
 *
 * fts（rm -rf）在 FTS_CWDFD 模式下会拿着目录 fd 做 openat(fd, "..")。
 * 旧翻译层拿 /proc/<tid>/cwd 去解析所有含 ".." 的相对路径，dirfd 与 cwd
 * 不一致时结果就错了；fts 的 dev/ino 校验会因此失败并报
 *   rm: fts_read failed: No such file or directory
 * 而文件其实好好的。
 */
static int dirfd_dotdot_check(void)
{
    int ocwd, dfd, fd, rc = -1;

    ocwd = open(".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (ocwd < 0) return -1;
    /* cwd 固定到根，确保和 dirfd（/tmp/.auraasl-check）不是同一层 */
    if (chdir("/") != 0) { close(ocwd); return -1; }

    dfd = open(CK_DIR, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dfd >= 0) {
        /* 文件 g 在 compat_check 前面由 rename(a,b) 创建 */
        fd = openat(dfd, "../.auraasl-check/g", O_RDONLY | O_CLOEXEC);
        if (fd >= 0) { close(fd); rc = 0; } else rc = -1;
        close(dfd);
    }

    if (fchdir(ocwd) != 0) { /* 回不去也不影响判据 */ }
    close(ocwd);
    return rc;
}

static int bash_rc_check(void);

static void compat_check(void)
{
    char a[256], b[256], c[256];
    int fd, rc, e;

    wr("\n[AuraASL] 兼容自检 —— 以下每条都是刚在这台设备、这个会话里实测的\n");
    wr("       “拒绝”不代表坏了：多数是 Android 不允许 app 做的事，\n");
    wr("       括号里是内核给的原因，可以和安装说明里的表对一下。\n\n");
    wr("  类别     项目                     结果\n");
    wr("  -------- ------------------------- -----------------------------\n");

    mkdir("/tmp", 0777);
    mkdir(CK_DIR, 0700);
    snprintf(a, sizeof(a), "%s/f", CK_DIR);
    snprintf(b, sizeof(b), "%s/g", CK_DIR);
    snprintf(c, sizeof(c), "%s/h", CK_DIR);

    /* ---- 文件 ---- */
    fd = open(a, O_CREAT | O_RDWR | O_TRUNC | O_CLOEXEC, 0644);
    e = errno;
    rc = -1;
    if (fd >= 0) {
        rc = (write(fd, "hello", 5) == 5 && fsync(fd) == 0) ? 0 : -1;
        e = errno;
        close(fd);
    }
    rep("文件", "创建/写入/fsync", rc, e, "");

    rc = rename(a, b); e = errno;
    rep("文件", "rename", rc, e, "");

    rc = link(b, c); e = errno;
    if (rc == 0) {
        struct stat sb, sc;
        int okb = (stat(b, &sb) == 0);
        int okc = (stat(c, &sc) == 0);
        int diff = okb && okc && sb.st_ino != sc.st_ino;
        /*
         * 判据必须是 nlink，不是 inode。
         *
         * Android 的 app 沙箱不给 file:link，所以 link() 由翻译层用"复制"
         * 补上。复制的内容等价，但 nlink 恒为 1 —— 而 shadow 的
         * lib/commonio.c 正是拿它判断锁有没有拿到：
         *     link("/etc/group.<pid>", "/etc/group.lock");
         *     stat("/etc/group.<pid>").st_nlink == 2  ?  拿到锁  :  锁被占用
         * 于是 groupadd 报 "lock file already used (nlink: 1)"、退出码 10，
         * dpkg 的 postinst 全停在 exit status 82。
         *
         * 翻译层现在会在复制成功后把该路径的 nlink 补成 2，这一项就是
         * 在真机上验证那件事到底有没有生效。
         */
        if (okb && sb.st_nlink == 2)
            rep("文件", "硬链接 nlink=2", 0, 0,
                diff ? "（复制代替，inode 不同，语义无差）" : "");
        else
            rep("文件", "硬链接 nlink=2", -1, 0,
                okb ? "（nlink 不是 2，groupadd 会报 lock file already used）"
                    : "（stat 失败）");
    } else {
        rep("文件", "硬链接 nlink=2", -1, e, "");
    }

    {
        char ov[256];
        int leak = script_argv_real(ov, sizeof(ov));

        if (leak < 0)
            rep("文件", "脚本 $0 虚拟路径", -1, errno, "（起不来子进程？）");
        else if (leak)
            rep("文件", "脚本 $0 虚拟路径", -1, ENOENT,
                "（$0 是真实路径，npm / node 会 lstat /data 失败）");
        else
            rep("文件", "脚本 $0 虚拟路径", 0, 0, "（npm / node 靠这一条）");
    }

    {
        int leak = dyn_argv0_real(b, sizeof(b));

        if (leak < 0)
            rep("文件", "动态程序 argv[0]", -1, errno, "（起不来子进程？）");
        else if (leak)
            rep("文件", "动态程序 argv[0]", -1, ENOENT,
                "（argv[0] 是真实路径，rm / ls 报错前缀会露 /data）");
        else
            rep("文件", "动态程序 argv[0]", 0, 0, "（和 npm 看到的是同一套路径）");
    }

    rc = dirfd_dotdot_check(); e = errno;
    rep("文件", "openat(dirfd, \"..\")", rc, e,
        rc ? "（按 cwd 错算，rm -rf 报 fts_read failed）"
           : "（rm -rf 递归删除 / fts 依赖这一条）");

    unlink(c);
    rc = symlink("f", a); e = errno;
    rep("文件", "符号链接", rc, e, "");
    unlink(a);

    rc = mkfifo(c, 0644); e = errno;
    rep("文件", "mkfifo", rc, e, rc ? "（SELinux 没给 app file:mknod）" : "");
    if (rc == 0) unlink(c);

    rc = mknod(c, S_IFCHR | 0600, makedev(1, 3)); e = errno;
    if (rc == 0) {
        struct stat sb;
        rep("文件", "mknod 字符设备", 0, 0,
            stat(c, &sb) == 0 ? "" : "（假成功：返回 0，节点并不存在）");
    } else {
        rep("文件", "mknod 字符设备", -1, e, "");
    }

    /* ---- 设备 ---- */
    fd = open("/dev/null", O_RDWR | O_CLOEXEC); e = errno;
    if (fd >= 0) close(fd);
    rep("设备", "/dev/null", fd >= 0 ? 0 : -1, e, "");

    fd = open("/dev/tty", O_RDWR | O_CLOEXEC); e = errno;
    if (fd >= 0) close(fd);
    rep("设备", "/dev/tty", fd >= 0 ? 0 : -1, e, "（翻译到本会话的 pts）");

    fd = open_rd("/dev/stdin", &e);
    if (fd >= 0) close(fd);
    rep("设备", "/dev/stdin", fd >= 0 ? 0 : -1, e, "");

    fd = open("/dev/fd/0", O_RDONLY | O_CLOEXEC); e = errno;
    if (fd >= 0) close(fd);
    rep("设备", "/dev/fd/0", fd >= 0 ? 0 : -1, e, "");

    fd = open("/dev/ptmx", O_RDWR | O_NOCTTY | O_CLOEXEC); e = errno;
    if (fd >= 0) close(fd);
    rep("设备", "/dev/ptmx", fd >= 0 ? 0 : -1, e, "（screen/script 要用）");

    /* ---- 共享内存 ---- */
    snprintf(a, sizeof(a), "%s/shm", CK_DIR);
    fd = open(a, O_CREAT | O_RDWR | O_TRUNC | O_CLOEXEC, 0644); e = errno;
    rc = -1;
    if (fd >= 0) {
        if (ftruncate(fd, 4096) == 0) {
            void *m = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            rc = (m != MAP_FAILED) ? 0 : -1;
            e = errno;
            if (m != MAP_FAILED) { munmap(m, 4096); } 
        } else e = errno;
        close(fd);
        unlink(a);
    }
    rep("共享", "/dev/shm + mmap", rc, e, "");

    {
        long id = syscall(194 /* shmget */, IPC_PRIVATE, 4096, 0600);
        e = errno;
        if (id >= 0) {
            syscall(195 /* shmctl */, id, IPC_RMID, 0);
            rep("共享", "SysV shmget", 0, 0, "（PostgreSQL 之类要用）");
        } else {
            rep("共享", "SysV shmget", -1, e, "");
        }
    }

    /* ---- 进程/内存 ---- */
    rc = jobctl_probe() ? 0 : -1; e = errno;
    rep("进程", "作业控制 tcsetpgrp", rc, e,
        rc ? "（不生效 -> 已自动关 -m，否则满屏 Stopped）" : "");

    rc = bash_rc_check(); e = errno;
    rep("进程", "bash 已关作业控制", rc, e,
        rc ? "（命令仍进新进程组：作业控制还开着）"
           : "（命令与 shell 同组，bash 等命令结束才出提示符）");

    rc = setpriority(PRIO_PROCESS, 0, -5); e = errno;
    rep("进程", "setpriority(-5)", rc, e, rc ? "（要 CAP_SYS_NICE）" : "");

    {
        struct sched_param sp;
        memset(&sp, 0, sizeof(sp));
        sp.sched_priority = 10;
        rc = sched_setscheduler(0, SCHED_FIFO, &sp); e = errno;
        rep("进程", "SCHED_FIFO", rc, e, rc ? "（要 CAP_SYS_NICE）" : "");
        sched_setscheduler(0, SCHED_OTHER, &sp);
    }

    rc = mlockall(MCL_CURRENT); e = errno;
    rep("内存", "mlockall", rc, e, rc ? "（RLIMIT_MEMLOCK 只有 64KB）" : "");

    {
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        rc = clock_settime(CLOCK_REALTIME, &ts); e = errno;
        rep("时间", "clock_settime", rc, e, rc ? "（要 CAP_SYS_TIME；设为当前值，无副作用）" : "");
    }

    snprintf(a, sizeof(a), "%s/x", CK_DIR);
    fd = open(a, O_CREAT | O_RDWR | O_CLOEXEC, 0644);
    if (fd >= 0) {
        rc = setxattr(a, "security.capability", "x", 1, 0); e = errno;
        close(fd);
        unlink(a);
        rep("属性", "security.capability", rc, e, rc ? "（setcap 用；要 CAP_SETFCAP）" : "");
    }

    /* ---- 网络 ---- */
    {
        struct sockaddr_in sa;
        int s = socket(AF_INET, SOCK_STREAM, 0);
        e = errno;
        rc = -1;
        if (s >= 0) {
            memset(&sa, 0, sizeof(sa));
            sa.sin_family = AF_INET;
            sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            sa.sin_port = 0;
            rc = bind(s, (struct sockaddr *)&sa, sizeof(sa));
            e = errno;
            close(s);
        }
        rep("网络", "TCP bind :随机端口", rc, e, "");
    }

    {
        struct sockaddr_in sa;
        int s = socket(AF_INET, SOCK_STREAM, 0);
        rc = -1;
        if (s >= 0) {
            int one = 1;
            setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
            memset(&sa, 0, sizeof(sa));
            sa.sin_family = AF_INET;
            sa.sin_addr.s_addr = htonl(INADDR_ANY);
            sa.sin_port = htons(80);
            rc = bind(s, (struct sockaddr *)&sa, sizeof(sa));
            e = errno;
            close(s);
        } else e = errno;
        rep("网络", "bind :80", rc, e, rc ? "（<1024 要 CAP_NET_BIND_SERVICE）" : "");
    }

    {
        int s = socket(AF_INET, SOCK_RAW, IPPROTO_ICMP);
        e = errno;
        if (s >= 0) close(s);
        rep("网络", "SOCK_RAW", s >= 0 ? 0 : -1, e, s < 0 ? "（要 CAP_NET_RAW）" : "");
    }

    {
        int s = socket(17 /* AF_PACKET */, SOCK_RAW, 0);
        e = errno;
        if (s >= 0) close(s);
        rep("网络", "AF_PACKET", s >= 0 ? 0 : -1, e, s < 0 ? "（抓包要它）" : "");
    }

    {
        int s = socket(16 /* AF_NETLINK */, SOCK_RAW, 9 /* NETLINK_AUDIT */);
        e = errno;
        if (s >= 0) close(s);
        rep("网络", "NETLINK_AUDIT", s >= 0 ? 0 : -1, e,
            s < 0 && e == EAFNOSUPPORT ? "（翻译层的处理，shadow 靠它继续跑）" : "");
    }

    {
        struct sockaddr_nl {
            unsigned short nl_family;
            unsigned short nl_pad;
            unsigned int nl_pid;
            unsigned int nl_groups;
        } sa;
        int s = socket(16 /* AF_NETLINK */, SOCK_RAW, 0 /* NETLINK_ROUTE */);
        rc = -1;
        if (s >= 0) {
            memset(&sa, 0, sizeof(sa));
            sa.nl_family = 16;
            sa.nl_pid = (unsigned)getpid();
            rc = bind(s, (struct sockaddr *)&sa, sizeof(sa));
            e = errno;
            close(s);
        } else e = errno;
        rep("网络", "NETLINK_ROUTE bind", rc, e, rc ? "（ip/getifaddrs 要用）" : "");
    }

    /* ---- 内核 ---- */
    rc = unshare(CLONE_NEWNS); e = errno;
    rep("内核", "unshare(NEWNS)", rc, e, rc ? "（要 CAP_SYS_ADMIN）" : "");

    {
        char params[120];
        memset(params, 0, sizeof(params));
        long r = syscall(425 /* io_uring_setup */, 8, params);
        e = errno;
        rep("内核", "io_uring_setup", r >= 0 ? 0 : -1, e,
            r < 0 && e == ENOSYS ? "（Android 的 seccomp 拦掉了，程序需自带回退）" : "");
        if (r >= 0) close((int)r);
    }

    /* ---- 合成文件 ---- */
    fd = open_rd("/proc/version", &e);
    rc = -1;
    if (fd >= 0) {
        char buf[128];
        rc = (read(fd, buf, sizeof(buf) - 1) > 0) ? 0 : -1;
        e = errno;
        close(fd);
    }
    rep("合成", "/proc/version", rc, e, "（翻译层提供的合成文件）");

    unlink(c);
    rmdir(CK_DIR);

    wr("\n  说明：这份矩阵只反映当前会话。内核版本、ROM 策略变了会变，\n");
    wr("        以后遇到“某个命令报 Operation not permitted”，先跑一遍它。\n\n");
}

/*
 * 为什么"关作业控制"不能写在 rc 文件里（1.18~1.20 三次都栽在这儿）：
 *
 *   bash 的 run_startup_files()（shell.c）在读任何启动文件之前先
 *       old_job_control = set_job_control (0);
 *   读完 /etc/bash.bashrc、~/.bashrc 或 --rcfile 之后再
 *       set_job_control (old_job_control);
 *   把作业控制按原值恢复。所以在 .bashrc / --rcfile 里写 set +m 一律被
 *   覆盖 —— 真实 Linux 上同样如此。1.20 的 --check 看 `$-` 里没有 m 就
 *   报"已关"，也是假象：set_job_control() 只改内部变量，不更新 $-
 *   （本机实测：--rcfile 里 set +m 之后 $- 没有 m，但子进程仍被塞进新的
 *   进程组，即作业控制其实还开着）。
 *
 * 正确时机是"出提示符之前"：PROMPT_COMMAND 由 bash 在每次显示提示符前
 * 执行，此时启动文件的恢复已经结束。在那里 set +m，job_control 归零，
 * bash 此后不再给命令建新进程组 —— 命令和 shell 同组（天然在前台），
 * bash 会一直 wait 它结束才打印下一个提示符。命令执行完把自己 unset，
 * 用户以后想恢复作业控制手动 set -m 不会被覆盖。
 */
#define WSL1_PROMPT_CMD "set +m; unset PROMPT_COMMAND"

/*
 * --check：在一条真的 pty 里起一个交互式 bash（环境与会话启动完全一致，
 * 包括 PROMPT_COMMAND），喂一条命令，比较 shell 自己和新 fork 出来的子
 * 进程的进程组号。
 *
 *   相同 -> job_control=0：命令和 shell 同组，bash 等命令结束才出提示符；
 *   不同 -> 作业控制还开着。本机翻译层下 tcsetpgrp 切不动前台组，这样的
 *           命令一碰终端就会吃 SIGTTIN/SIGTTOU 被挂起，bash 立刻把提示符
 *           交还给用户。
 *
 * 判据不用 $-，只用真实进程组号（理由见上）。
 */
static const char *num_after(const char *s, const char *key)
{
    size_t kl = strlen(key);
    const char *p = s;

    while ((p = strstr(p, key)) != NULL) {
        if (p[kl] >= '0' && p[kl] <= '9') return p + kl;
        p += kl;
    }
    return NULL;
}

static int bash_rc_check(void)
{
    int master = -1, st = 0, ok = 0;
    char sname[128] = "";
    pid_t pid;
    const char *cmd =
        "echo S=$$; /bin/sh -c 'read a b c d p x < /proc/self/stat; echo PGRP=$p'\nexit\n";

    master = posix_openpt(O_RDWR | O_NOCTTY);
    if (master < 0) return -1;
    if (grantpt(master) || unlockpt(master) || ptsname_r(master, sname, sizeof(sname))) {
        close(master);
        return -1;
    }

    pid = fork();
    if (pid < 0) { close(master); return -1; }
    if (pid == 0) {
        char *av[3];
        int slave;

        setsid();
        slave = open(sname, O_RDWR | O_NOCTTY);
        if (slave < 0) _exit(127);
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, 0); dup2(slave, 1); dup2(slave, 2);
        if (slave > 2) close(slave);
        close(master);
        if (!getenv("PROMPT_COMMAND") || !getenv("PROMPT_COMMAND")[0])
            setenv("PROMPT_COMMAND", WSL1_PROMPT_CMD, 1);
        av[0] = (char *)"/bin/bash";
        av[1] = (char *)"-i";
        av[2] = NULL;
        signals_default();
        execv("/bin/bash", av);
        _exit(127);
    }

    {
        ssize_t wn = write(master, cmd, strlen(cmd));
        char out[2048];
        size_t on = 0;
        int left = 6000;

        (void)wn;
        out[0] = 0;
        while (left > 0 && on + 1 < sizeof(out)) {
            struct pollfd pf;
            int r, n;

            pf.fd = master;
            pf.events = POLLIN;
            pf.revents = 0;
            r = poll(&pf, 1, left);
            if (r <= 0) break;
            n = (int)read(master, out + on, sizeof(out) - 1 - on);
            if (n <= 0) break;
            on += (size_t)n;
            out[on] = 0;
            if (num_after(out, "PGRP=")) {
                /* 再给 50ms 收一下行尾，然后收工 */
                left = 50;
            }
        }
        out[on] = 0;
        {
            const char *a = num_after(out, "S="), *b = num_after(out, "PGRP=");
            long sp = a ? strtol(a, NULL, 10) : -1;
            long cp = b ? strtol(b, NULL, 10) : -1;
            if (sp > 0 && cp > 0 && sp == cp) ok = 1;
        }
        kill(pid, SIGKILL);
        while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
    }
    close(master);
    return ok ? 0 : -1;
}

int main(int argc, char **argv)
{
    static char line[8192];
    int quiet = (argc > 1 && !strcmp(argv[1], "-q"));

    setvbuf(stdout, NULL, _IONBF, 0);

    if (argc > 1 && !strcmp(argv[1], "--check")) {
        compat_check();
        return 0;
    }

    /* 父进程不参与作业控制：Ctrl-C / Ctrl-Z 只该给前台的那条命令 */
    signals_ignore();

    if (quiet) {
        /* -q：只当执行器，不打印任何横幅 */
        for (;;) {
            int len = 0;
            for (;;) {
                char c;
                ssize_t r = read(0, &c, 1);
                if (r <= 0) return 0;
                if (c == '\n' || c == '\r') break;
                if (len < (int)sizeof(line) - 1) line[len++] = c;
            }
            line[len] = 0;
            if (!len) continue;
            {
                int b = builtin(line);
                if (b == 1) return 0;
                if (b == 0) continue;
            }
            run_line(line);
        }
    }

    /*
     * 先试 bash，成功就把终端整个交出去（exec，不 fork）——
     * 这样 Ctrl-C、作业控制、窗口大小变化都由 bash 自己处理，
     * 和直接启动 bash 完全一样。
     *
     * 成功路径**不输出任何东西**：屏幕上第一眼就是 bash 的提示符。
     * 探针的存在感只体现在"bash 起不来的时候"。
     */
    char why[512];
    if (bash_works(why, sizeof(why))) {
        char *av[6];
        int an = 0;

        /*
         * 前台组兜底：login / tmux / screen 都会做这一步。
         * setsid() 已经让我们是会话首进程，但"我自己的组就是终端前台组"
         * 这件事再确认一次只花两次系统调用，能挡掉一整类
         * "命令一碰终端就被挂起"的问题。
         */
        signal(SIGTTOU, SIG_IGN);
        setpgid(0, 0);
        tcsetpgrp(0, getpid());
        signal(SIGTTOU, SIG_DFL);

        /*
         * 关掉作业控制（原因与时机见 WSL1_PROMPT_CMD 上面的说明）：
         * 命令行 `+m` 会被交互初始化覆盖，rc 文件里的 set +m 会被
         * run_startup_files() 的恢复覆盖，只有 PROMPT_COMMAND 处在
         * "启动文件读完之后、第一个提示符之前"。
         *
         * 启动参数因此回到和普通终端模拟器完全一样：bash -i
         * （不带 --norc/--profile/--rcfile，让 bash 自己读标准启动文件）。
         */
        if (!getenv("PROMPT_COMMAND") || !getenv("PROMPT_COMMAND")[0])
            setenv("PROMPT_COMMAND", WSL1_PROMPT_CMD, 1);

        if (!getenv("HOME") || !getenv("HOME")[0]) setenv("HOME", "/root", 1);
        av[an++] = (char *)"/bin/bash";
        av[an++] = (char *)"-i";
        av[an] = NULL;
        signals_default();
        execv("/bin/bash", av);
        /* 走到这里说明 exec 本身失败了（极罕见）：恢复忽略，继续走诊断 */
        signals_ignore();
    }

    /*
     * bash 没起来。现在才把现场打到屏幕上：这一段是用户唯一能拿到的
     * 证据，每一行都对应一个可以独立验证的事实。
     */
    selfcheck();
    wr("[AuraASL] init: bash 没起来，改用内置 shell。\n");
    wr("[AuraASL] init: 原因：");
    wr(why);
    wr("\n");
    wr("[AuraASL] 内置 shell 每行交给 /bin/sh -c 执行，apt/dpkg 都能用；\n"
       "[AuraASL] 没有 tab 补全和历史。输入 help 看内置命令。\n");
    wr("\n");

    for (;;) {
        int len = 0;
        int eof = 0;

        wr("\033[0mroot@auraasl:/# ");

        for (;;) {
            char c;
            ssize_t r = read(0, &c, 1);
            if (r < 0) {
                if (errno == EINTR) { len = 0; break; }   /* Ctrl-C：丢掉半行 */
                wrf("\n[AuraASL] init: read(0) 失败 errno=%d\n", errno);
                eof = 1;
                break;
            }
            if (r == 0) { eof = 1; break; }
            if (c == '\n' || c == '\r') {
                if (!g_echo_by_kernel) wr("\n");
                break;
            }
            if (c == 0x7f || c == 0x08) {
                if (len > 0) {
                    len--;
                    if (!g_echo_by_kernel) wr("\b \b");
                }
                continue;
            }
            if (c == 0x03) {            /* raw 模式下才可能收到 ^C */
                len = 0;
                wr("^C\n");
                break;
            }
            if (c == 0x04) {            /* ^D */
                if (len == 0) { eof = 1; break; }
                continue;
            }
            if (len < (int)sizeof(line) - 1) {
                line[len++] = c;
                if (!g_echo_by_kernel) { char b[1]; b[0] = c; write(1, b, 1); }
            }
        }
        line[len] = 0;

        if (!len && eof) {
            wr("exit\n");
            return 0;
        }
        if (!len) continue;

        {
            int b = builtin(line);
            if (b == 1) return 0;
            if (b == 0) continue;
        }

        run_line(line);
        sane_tty();
    }
}
