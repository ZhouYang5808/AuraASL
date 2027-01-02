/*
 * session.c - PTY 会话：请求投递 + 在监管线程里 fork
 *
 * 关键点：fork 必须由 supervisor 线程执行。
 * Linux 的 ptrace 归属是"线程"而不是"进程"：PTRACE_TRACEME 之后只有
 * 真正 fork 的那个线程能 wait 到这个子进程，别的线程 waitpid 直接 ECHILD。
 * 早期版本在 binder 线程 fork、在另一个线程跑 waitpid 循环，
 * 结果子进程跑完第一个 syscall 就永远停住 —— 表现就是终端"没反应"。
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <dirent.h>
#include <termios.h>
#include <signal.h>
#include <sys/stat.h>
#include <sys/ioctl.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include "wsl1.h"
#include "log.h"

static struct wsl1_session *g_sessions;
static int g_next_id = 1;

/*
 * 杀掉一个会话里的所有进程。
 *
 * 只 kill(-root_pid) 是不够的：bash 一旦开了作业控制，每执行一条命令就会
 * 给它一个新进程组，apt 的 pgid 根本不是 root_pid。于是关闭终端后 apt 还活着，
 * 一直占着 /var/lib/apt/lists/lock，下次进终端就是
 * "E: Could not get lock ... It is held by process 9640"。
 *
 * Linux 没有"按会话杀"的系统调用，只能扫 /proc/<pid>/stat 取第 6 个字段（session）。
 */
static void kill_session_tree(pid_t sid)
{
    DIR *d = opendir("/proc");
    if (!d) return;

    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;

        char path[64], buf[512];
        snprintf(path, sizeof(path), "/proc/%s/stat", e->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        close(fd);
        if (n <= 0) continue;
        buf[n] = 0;

        /* comm 里可能带空格和括号，从最后一个 ')' 之后开始解析才可靠 */
        char *rp = strrchr(buf, ')');
        if (!rp) continue;
        int ppid = 0, pgrp = 0, sess = 0;
        if (sscanf(rp + 1, " %*c %d %d %d", &ppid, &pgrp, &sess) != 3) continue;

        if (sess == sid) kill(atoi(e->d_name), SIGKILL);
    }
    closedir(d);
}

void wsl1_set_session(pid_t tid, int sess);
void wsl1_mark_traced(pid_t tid);

static struct wsl1_session *find_session(int id)
{
    struct wsl1_session *s;
    for (s = g_sessions; s; s = s->next)
        if (s->id == id) return s;
    return NULL;
}

/*
 * 会话的终端设备名。master 是 core 自己开的 /dev/ptmx，ptsname 给的是
 * 内核分配的那台从设备（/dev/pts/3 之类），也就是 guest 里 0/1/2 指向的东西。
 */
int session_tty_path(int id, char *out, size_t cap)
{
    struct wsl1_session *s = find_session(id);
    char name[128];

    if (!s || s->master_fd < 0) return 0;
    name[0] = 0;
    if (ptsname_r(s->master_fd, name, sizeof(name))) return 0;
    if (!name[0]) return 0;
    snprintf(out, cap, "%s", name);
    return 1;
}

/*
 * 把 PTY 的当前模式写进日志。
 *
 * 这是判断"bash 到底有没有进入交互模式"最直接的依据：
 *   readline 会把终端切成 raw（ICANON=0、ECHO=0，自己负责回显和行编辑）；
 *   而 canonical + ECHO=1 说明还没走到 readline —— 也就是 bash 自认非交互，
 *   这种状态下的表现正好就是"没有提示符、只有内核回显、回车什么都不执行"。
 * 顺便打 tcgetpgrp：前台进程组不等于 shell 自己时，读终端会吃 SIGTTIN。
 */
void session_dump_tty(void)
{
    struct wsl1_session *s;

    for (s = g_sessions; s; s = s->next) {
        struct termios t;
        char sn[64] = "-";
        if (s->master_fd < 0) continue;
        /*
         * master 到底是哪个 pts。和客人的 /proc/<tid>/fd/0 放一起看，
         * 一眼就能确认"我们写的"和"bash 读的"是不是同一个终端。
         */
        ptsname_r(s->master_fd, sn, sizeof(sn));
        if (tcgetattr(s->master_fd, &t) != 0) {
            WLOG("tty sess=%d: %s tcgetattr 失败 errno=%d(%s)",
                 s->id, sn, errno, strerror(errno));
            continue;
        }
        WLOG("tty sess=%d: master->%s ICANON=%d ECHO=%d ISIG=%d IEXTEN=%d ICRNL=%d OPOST=%d "
             "VMIN=%d VTIME=%d fg=%d shell=%d",
             s->id, sn,
             (t.c_lflag & ICANON) ? 1 : 0,
             (t.c_lflag & ECHO) ? 1 : 0,
             (t.c_lflag & ISIG) ? 1 : 0,
#ifdef IEXTEN
             (t.c_lflag & IEXTEN) ? 1 : 0,
#else
             0,
#endif
             (t.c_iflag & ICRNL) ? 1 : 0,
             (t.c_oflag & OPOST) ? 1 : 0,
             (int)t.c_cc[VMIN], (int)t.c_cc[VTIME],
             (int)tcgetpgrp(s->master_fd), (int)s->root_pid);
    }
}

/*
 * 终端「自检」：两个问题一次答完。
 *
 *  1) 这个 PTY 现在是 raw 还是 canonical？—— 判断 bash 有没有进 readline。
 *  2) 绕过 Java 的写入路径，直接从 master 写一行命令进去，看 write 的返回值
 *     和 errno。—— 把"app 写不出去"和"guest 收不到/不执行"彻底分开。
 *
 * 写进去的是一行注释（# auraasl selftest）：会走行规程回显和换行，
 * 但绝不会被执行，不会在用户的终端里凭空多出一行命令输出。
 */
int session_selftest(int id, char *out, size_t cap)
{
    /*
     * 只写一行注释，不写会执行的命令。
     * 以前写的是 "echo WSL1-POKE-OK"：在能用的 shell 里，用户一点「诊断」
     * 屏幕上就会凭空多出一个 WSL1-POKE-OK，看起来像出了新 bug。
     * 注释同样要经过行规程（回显、CR->NL），验证"写通路"的效果一样。
     */
    static const char cmd[] = "# auraasl selftest\r";
    struct wsl1_session *s;
    struct termios t;
    int off = 0;
    int n, e;

    if (!out || cap < 64) return -1;
    out[0] = 0;

    s = find_session(id);
    if (!s) {
        snprintf(out, cap, "会话 %d 不存在（可能已经关闭）", id);
        return -1;
    }
    if (s->master_fd < 0) {
        snprintf(out, cap, "会话 %d 的 master fd 已失效", id);
        return -1;
    }

    if (tcgetattr(s->master_fd, &t) == 0) {
        int raw = !(t.c_lflag & ICANON) && !(t.c_lflag & ECHO);
        char sn[64] = "-";
        struct stat stt;
        unsigned dmaj = 0, dmin = 0;
        unsigned long long ino = 0;
        ptsname_r(s->master_fd, sn, sizeof(sn));
        if (stat(sn, &stt) == 0) {
            dmaj = (unsigned)((stt.st_rdev >> 8) & 0xfff);
            dmin = (unsigned)(stt.st_rdev & 0xff);
            ino = (unsigned long long)stt.st_ino;
        }
        off += snprintf(out + off, cap - (size_t)off,
                "master -> %s dev=%u:%u ino=%llu：%s（ICANON=%d ECHO=%d ISIG=%d ICRNL=%d）\r\n",
                sn, dmaj, dmin, ino,
                raw ? "raw（readline 已接管，交互式）"
                    : "canonical+回显（bash 还没进 readline）",
                (t.c_lflag & ICANON) ? 1 : 0,
                (t.c_lflag & ECHO) ? 1 : 0,
                (t.c_lflag & ISIG) ? 1 : 0,
                (t.c_iflag & ICRNL) ? 1 : 0);
        off += snprintf(out + off, cap - (size_t)off,
                "前台进程组 fg=%d，shell pid=%d %s\r\n",
                (int)tcgetpgrp(s->master_fd), (int)s->root_pid,
                tcgetpgrp(s->master_fd) == s->root_pid ? "" : "（不一致：读终端会被 SIGTTIN 停住）");
    } else {
        off += snprintf(out + off, cap - (size_t)off, "tcgetattr 失败 errno=%d\r\n", errno);
    }

    errno = 0;
    n = (int)write(s->master_fd, cmd, sizeof(cmd) - 1);
    e = errno;
    off += snprintf(out + off, cap - (size_t)off,
            "直接写 master：%d/%d 字节，errno=%d(%s)\r\n",
            n, (int)(sizeof(cmd) - 1), e, strerror(e));

    WLOG("自检 sess=%d: master 写入 %d 字节 errno=%d", id, n, e);
    session_dump_tty();
    return 0;
}


/*
 * 子进程 execve 失败时把原因写到 stderr（PTY），再退出。
 *
 * 以前直接 _exit(127)：终端收到 0 字节，只能看到“进程退出 code=127”，
 * 完全不知道是 ENOENT（文件不在/解释器缺失）、EACCES（没执行权限）还是
 * ENOEXEC。这里只用 write() 手工拼字符串（fork 之后不能依赖 stdio）。
 */
static void child_exec_failed(int err, const char *path)
{
    char buf[512];
    size_t n = 0;
    int e = err < 0 ? -err : err;
    char d[12];
    int t = 0;

    const char *p = "\r\n[AuraASL] execve 失败: errno=";
    while (*p && n < sizeof(buf) - 160) buf[n++] = *p++;
    if (e == 0) d[t++] = '0';
    while (e > 0) { d[t++] = (char)('0' + e % 10); e /= 10; }
    while (t > 0 && n < sizeof(buf) - 100) buf[n++] = d[--t];
    p = " path=";
    while (*p && n < sizeof(buf) - 2) buf[n++] = *p++;
    for (const char *q = path; q && *q && n < sizeof(buf) - 2; q++) buf[n++] = *q;
    buf[n++] = '\n';
    {
        ssize_t w = write(2, buf, n);
        (void)w;
    }
}

/* ---------------- 对外入口（binder 线程调用） ---------------- */

int session_spawn(const char *rootfs, const char *fakedir,
                  const char *shared, const char *extstorage,
                  char *const argv[], char *const envp[],
                  int cols, int rows, int fake_root, int verbose,
                  int *out_master_fd)
{
    struct wsl1_spawn req;

    memset(&req, 0, sizeof(req));
    snprintf(req.rootfs, sizeof(req.rootfs), "%s", rootfs ? rootfs : "");
    snprintf(req.fakedir, sizeof(req.fakedir), "%s", fakedir ? fakedir : "");
    snprintf(req.shared, sizeof(req.shared), "%s", shared ? shared : "");
    snprintf(req.extstorage, sizeof(req.extstorage), "%s", extstorage ? extstorage : "");
    req.cols = cols;
    req.rows = rows;
    req.fake_root = fake_root;
    req.verbose = verbose;
    req.id = -1;
    req.master_fd = -1;
    pthread_mutex_init(&req.mtx, NULL);
    pthread_cond_init(&req.cv, NULL);

    for (int i = 0; argv && argv[i] && i < 63; i++) req.argv[req.argc++] = argv[i];
    for (int i = 0; envp && envp[i] && i < 63; i++) req.envp[req.envc++] = envp[i];

    snprintf(g_cfg.rootfs, sizeof(g_cfg.rootfs), "%s", req.rootfs);
    snprintf(g_cfg.fakedir, sizeof(g_cfg.fakedir), "%s", req.fakedir);
    snprintf(g_cfg.shared, sizeof(g_cfg.shared), "%s", req.shared);
    snprintf(g_cfg.extstorage, sizeof(g_cfg.extstorage), "%s", req.extstorage);
    g_cfg.fake_root = fake_root;
    g_cfg.fake_uname = 1;
    g_cfg.verbose = verbose;

    if (supervisor_start() != 0) {
        WERR("监管器未启动");
        return -1;
    }
    if (supervisor_submit(&req) < 0 || req.id < 0) {
        WERR("spawn 失败");
        return -1;
    }

    if (out_master_fd) *out_master_fd = req.master_fd;
    pthread_mutex_destroy(&req.mtx);
    pthread_cond_destroy(&req.cv);
    return req.id;
}

/* ---------------- 实际 fork（supervisor 线程调用） ---------------- */

static int do_spawn_once(struct wsl1_spawn *req, int *seccomp_fail)
{
    int master = -1, slave = -1;
    char slave_name[128];
    pid_t pid;
    int status;
    struct winsize ws;

    if (!req || req->argc <= 0) return -1;

    WLOG("spawn 首进程: %s（seccomp=%d）", req->argv[0], g_cfg.seccomp);

    master = posix_openpt(O_RDWR | O_NOCTTY);
    if (master < 0) { WERR("posix_openpt: %s", strerror(errno)); return -1; }
    if (grantpt(master) || unlockpt(master)) {
        WERR("grantpt/unlockpt: %s", strerror(errno));
        close(master);
        return -1;
    }
    if (ptsname_r(master, slave_name, sizeof(slave_name))) {
        WERR("ptsname: %s", strerror(errno));
        close(master);
        return -1;
    }

    ws.ws_row = (unsigned short)(req->rows > 0 ? req->rows : 24);
    ws.ws_col = (unsigned short)(req->cols > 0 ? req->cols : 80);
    ws.ws_xpixel = ws.ws_ypixel = 0;
    ioctl(master, TIOCSWINSZ, &ws);

    slave = open(slave_name, O_RDWR | O_NOCTTY);
    if (slave < 0) {
        WERR("open slave %s: %s", slave_name, strerror(errno));
        close(master);
        return -1;
    }

    pid = fork();
    if (pid < 0) {
        WERR("fork: %s", strerror(errno));
        close(master); close(slave);
        return -1;
    }

    if (pid == 0) {
        /* 子进程：只调用 async-signal-safe 的东西 */
        sigset_t none;
        sigemptyset(&none);
        sigprocmask(SIG_SETMASK, &none, NULL);   /* 子进程不要继承监管线程的信号掩码 */

        setsid();
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, 0);
        dup2(slave, 1);
        dup2(slave, 2);
        if (slave > 2) close(slave);
        close(master);
        if (g_cfg.rootfs[0]) chdir(g_cfg.rootfs);

        ptrace(PTRACE_TRACEME, 0, 0, 0);
        if (g_cfg.seccomp && wsl1_install_seccomp() != 0) _exit(126);
        raise(SIGSTOP);

        execve(req->argv[0], req->argv, req->envp);
        child_exec_failed(errno, req->argv[0]);
        _exit(127);
    }

    close(slave);
    WLOG("fork 成功 pid=%d，等待初始 stop", (int)pid);

    /* 初始 SIGSTOP 的 SIGCHLD 会打断 waitpid，必须重试而不是当成失败 */
    status = 0;
    pid_t w;
    do {
        w = waitpid(pid, &status, __WALL);
    } while (w < 0 && errno == EINTR);

    if (w < 0 || !WIFSTOPPED(status)) {
        if (seccomp_fail && w > 0 && WIFEXITED(status) && WEXITSTATUS(status) == 126)
            *seccomp_fail = 1;                 /* 子进程在装 seccomp 时退的 */
        WERR("初始 stop 失败: waitpid=%d errno=%s status=0x%x",
             (int)w, strerror(errno), status);
        kill(pid, SIGKILL);
        close(master);
        return -1;
    }

    long opts = PTRACE_O_TRACESYSGOOD | PTRACE_O_TRACECLONE | PTRACE_O_TRACEFORK
              | PTRACE_O_TRACEVFORK | PTRACE_O_TRACEEXEC | PTRACE_O_EXITKILL;
    if (g_cfg.seccomp) opts |= PTRACE_O_TRACESECCOMP;
    if (ptrace(PTRACE_SETOPTIONS, pid, 0, (void *)opts)) {
        WERR("SETOPTIONS: %s", strerror(errno));
        kill(pid, SIGKILL);
        close(master);
        return -1;
    }
    /* 1.39：根进程的选项已装上，告诉 super.c 不用再重复装 */
    wsl1_mark_traced(pid);

    struct wsl1_session *s = calloc(1, sizeof(*s));
    if (!s) { kill(pid, SIGKILL); close(master); return -1; }
    s->id = g_next_id++;
    s->root_pid = pid;
    s->master_fd = master;
    s->owned = 1;
    s->next = g_sessions;
    g_sessions = s;

    wsl1_set_session(pid, s->id);

    /*
     * 子进程停在 raise(SIGSTOP) 里，恢复后紧接着就是 execve 的入口
     * （seccomp 模式是 PTRACE_EVENT_SECCOMP），所以 stage 从 0 开始。
     */
    if (g_cfg.seccomp)
        ptrace(PTRACE_CONT, pid, 0, 0);
    else
        ptrace(PTRACE_SYSCALL, pid, 0, 0);

    req->id = s->id;
    req->master_fd = master;
    WLOG("session %d started (pid=%d, master=%d, seccomp=%d)",
         s->id, (int)pid, master, g_cfg.seccomp);
    return s->id;
}

int session_do_spawn(struct wsl1_spawn *req)
{
    int seccomp_failed = 0;
    int id = do_spawn_once(req, &seccomp_failed);

    if (id < 0 && seccomp_failed && g_cfg.seccomp) {
        /*
         * filter 装不上的 ROM（或内核把 seccomp 关了）：
         * 降级成全量 ptrace 重来一次，宁可慢也不能起不来。
         */
        WERR("seccomp 安装失败，降级为全量 ptrace 模式重试");
        g_cfg.seccomp = 0;
        wsl1_seccomp_disable();
        id = do_spawn_once(req, NULL);
    }
    return id;
}

void session_close(int id)
{
    struct wsl1_session *prev = NULL, *s = g_sessions;
    for (; s; prev = s, s = s->next) {
        if (s->id != id) continue;
        if (prev) prev->next = s->next; else g_sessions = s->next;
        /* master fd 由 Java 侧 ParcelFileDescriptor 持有，关闭动作在那边做 */
        s->master_fd = -1;
        kill(-s->root_pid, SIGHUP);
        kill(s->root_pid, SIGHUP);
        /*
         * 50ms 给 shell 收尾（写 history、删临时文件），然后按会话号强杀整棵树。
         * 不这么做的话，卡住的 apt 会跨会话残留并一直握着 dpkg/apt 的锁。
         */
        usleep(50 * 1000);
        kill_session_tree(s->root_pid);
        WLOG("session %d closed", id);
        free(s);
        return;
    }
}
