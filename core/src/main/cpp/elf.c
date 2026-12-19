/*
 * elf.c - 执行链翻译
 *
 * 需要自己处理的情况：
 *  1) 动态链接的 glibc 程序：ELF 头里的 PT_INTERP 是绝对路径，
 *     内核会在"真实根"里打开它 -> 必然 ENOENT。
 *     办法：绕过内核的 ELF 加载，直接 exec 解释器
 *           ld-linux-aarch64.so.1 --library-path ... /real/path/xxx args...
 *  2) #! 脚本：shebang 里的解释器同样是绝对路径，内核解不了，
 *     我们自己按内核语义拼 argv 再 exec。
 *  3) 解释器自身也是动态 ELF（`#!/usr/bin/env bash`、`#!/usr/bin/python3`
 *     全都是），所以第 2 步拼出来的解释器还要再过一遍第 1 步的逻辑。
 *
 * ★ 两个曾经把整个终端害死的细节（2026-12-12 修）★
 *
 *  a) 传给 ld.so 的"要运行的程序"必须是 **rootfs 里的真实路径**。
 *     以前传的是虚拟路径 "/bin/sh"。ld.so 按真实根打开它 —— Android 的
 *     /bin/sh 是真实存在的（mksh，静态链接 bionic），于是 ld.so 高高兴兴
 *     把 mksh 跑了起来。mksh 在 glibc 的加载器下没有 bionic 的 TLS，
 *     不打印提示符、不执行从 stdin 读到的行，只会在 read(0) 上永远等着。
 *     终端表现就是"有回显、回车只换行、什么命令都不执行"，而且
 *     /proc/<tid>/comm 一直显示 ld-linux-aarch64.so.1 —— 和真机截图一致。
 *
 *  b) 动态程序必须带 --library-path，且这个路径要逐项翻译成真实路径。
 *     rootfs 里的 /etc/ld.so.cache 记的是 /lib/aarch64-linux-gnu 这种
 *     虚拟绝对路径，真实根没有这个目录；不给 --library-path，ld.so
 *     一个库都找不到（报 "cannot open shared object file" 后退出）。
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <elf.h>
#include <sys/stat.h>
#include "wsl1.h"
#include "log.h"

/* 与 Ubuntu/Debian 的默认搜索顺序一致；运行时逐项翻译到 rootfs 下 */
#define LIBPATH_V "/usr/local/lib:/lib/aarch64-linux-gnu:/usr/lib/aarch64-linux-gnu:/lib:/usr/lib"

/*
 * 宿主分区（path.c 里只读穿透）。这些路径上的程序由内核直接加载：
 * 它们的 PT_INTERP（/system/bin/linker64）在真实根里是存在的，
 * 而且它们用的是 bionic —— 绝不能套 glibc 的 ld.so，也绝不能给它
 * glibc 的 --library-path（那会让 linker64 去找 libc.so.6，直接死）。
 */
static int is_host_path(const char *p)
{
    return !strncmp(p, "/system/", 8) || !strncmp(p, "/vendor/", 8)
        || !strncmp(p, "/apex/", 6) || !strncmp(p, "/odm/", 5)
        || !strncmp(p, "/product/", 9);
}

static int read_head(const char *path, void *buf, size_t len, off_t off)
{
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    ssize_t n;
    if (fd < 0) return -1;
    if (off) lseek(fd, off, SEEK_SET);
    n = read(fd, buf, len);
    close(fd);
    return n == (ssize_t)len ? 0 : -1;
}

/* 返回 1=有解释器(写入 interp)，0=静态 ELF，-1=不是 ELF */
static int elf_interp(const char *path, char *interp, size_t cap)
{
    unsigned char ident[EI_NIDENT];
    Elf64_Ehdr eh;
    Elf64_Phdr *ph;
    int ret = -1;

    if (read_head(path, ident, sizeof(ident), 0)) return -1;
    if (memcmp(ident, ELFMAG, SELFMAG) != 0) return -1;
    if (ident[EI_CLASS] != ELFCLASS64) return -1;
    if (read_head(path, &eh, sizeof(eh), 0)) return -1;
    if (eh.e_phnum == 0 || eh.e_phoff == 0) return 0;

    ph = calloc(eh.e_phnum, sizeof(Elf64_Phdr));
    if (!ph) return -1;
    if (read_head(path, ph, eh.e_phnum * sizeof(Elf64_Phdr), (off_t)eh.e_phoff)) {
        free(ph);
        return -1;
    }
    ret = 0;
    for (int i = 0; i < eh.e_phnum; i++) {
        if (ph[i].p_type == PT_INTERP && ph[i].p_filesz > 0 && ph[i].p_filesz < cap) {
            if (read_head(path, interp, ph[i].p_filesz, (off_t)ph[i].p_offset) == 0) {
                interp[ph[i].p_filesz] = 0;
                ret = 1;
                break;
            }
        }
    }
    free(ph);
    return ret;
}

static int is_script(const char *path, char *interp, size_t icap, char *arg, size_t acap)
{
    char buf[512];
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    ssize_t n;
    if (fd < 0) return 0;
    n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n < 3) return 0;
    buf[n] = 0;
    if (buf[0] != '#' || buf[1] != '!') return 0;

    char *p = buf + 2;
    while (*p == ' ' || *p == '\t') p++;
    char *e = p;
    while (*e && *e != '\n' && *e != ' ' && *e != '\t') e++;
    size_t len = (size_t)(e - p);
    if (len == 0 || len >= icap) return 0;
    memcpy(interp, p, len);
    interp[len] = 0;

    arg[0] = 0;
    while (*e == ' ' || *e == '\t') e++;
    char *ae = e;
    while (*ae && *ae != '\n') ae++;
    len = (size_t)(ae - e);
    if (len >= acap) len = acap - 1;
    memcpy(arg, e, len);
    arg[len] = 0;
    return 1;
}

/* 把冒号分隔的虚拟库路径逐项翻译成真实路径 */
static void translate_libpath(pid_t tid, char *out, size_t cap)
{
    size_t o = 0;
    const char *p = LIBPATH_V;

    if (!cap) return;
    out[0] = 0;
    while (p && *p) {
        const char *e = strchr(p, ':');
        size_t len = e ? (size_t)(e - p) : strlen(p);
        char one[512], tr[WSL1_MAXPATH * 2];
        int n;

        if (len >= sizeof(one)) len = sizeof(one) - 1;
        memcpy(one, p, len);
        one[len] = 0;
        if (one[0] == '/') wpath_translate(tid, one, tr, sizeof(tr));
        else snprintf(tr, sizeof(tr), "%s", one);

        n = snprintf(out + o, cap > o ? cap - o : 0, "%s%s", o ? ":" : "", tr);
        if (n < 0) break;
        o += (size_t)n;
        if (o >= cap) { out[cap - 1] = 0; return; }
        if (!e) break;
        p = e + 1;
    }
}

/*
 * argv 里的字符串：真实路径换回虚拟路径，其余原样。
 *
 * ld.so 必须以**真实路径**打开程序（见顶部注释 a），但程序的 argv 不该带
 * 真实路径。npm 就是死在这一条上：
 *
 *   execve("/usr/local/bin/npm")             # #!/usr/bin/env node
 *     -> argv = [node, <rootfs>/usr/local/lib/node_modules/npm/bin/npm-cli.js]
 *     -> Node 拿它当 process.argv[1]
 *     -> resolveMainPath() 对它做 realpathSync()
 *     -> 逐段 lstat 到 "/data"（rootfs 里没有这一级）
 *     -> ENOENT: no such file or directory, lstat '/data'
 *
 * 换成虚拟路径后，Node 的 realpath 每一段都由翻译层落到 rootfs 里，正常。
 * 只处理"以 rootfs 前缀开头"的字符串，别的参数一个字不动。
 */
/*
 * 把可能带 rootfs 前缀的字符串还原成虚拟路径；不会截断（放不下就原样保留）。
 * 返回 1 表示确实改写了 out。
 */
static int virtualize(const char *s, char *out, size_t cap)
{
    size_t rl = strlen(g_cfg.rootfs);

    if (!s) { if (cap) out[0] = 0; return 0; }
    if (!rl || strlen(s) >= cap || strncmp(s, g_cfg.rootfs, rl) != 0) {
        snprintf(out, cap, "%s", s);
        return 0;
    }
    snprintf(out, cap, "%s", s);
    wpath_detranslate(out);
    return 1;
}

static uintptr_t argv_str(pid_t tid, const char *s)
{
    char v[WSL1_MAXPATH];

    if (virtualize(s, v, sizeof(v))) {
        static int n;
        if (n < 5) {          /* 只打前 5 次：这条日志是给排查用的，不是流水账 */
            n++;
            WLOG("argv 里的真实路径还原为虚拟: %s -> %s", s, v);
        }
    }
    return wmem_str(tid, v);
}

/*
 * 目标 rootfs 的 ld.so 是否支持 --argv0（glibc 2.33+ 才有）。
 *
 * 支持的话，动态程序自己的 argv[0] 就能保持虚拟路径；不支持时退回老做法
 * （ld.so 会把"要打开的真实路径"直接当 argv[0] 交给程序）。按 ld.so 文件
 * 是否含选项名字符串判断，只读一次并缓存。
 */
static int ld_supports_argv0(const char *ld_real)
{
    static char cached_path[WSL1_MAXPATH];
    static int cached = -1;

    if (cached >= 0 && !strcmp(cached_path, ld_real)) return cached;
    cached = 0;

    int fd = open(ld_real, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        char buf[65536 + 8];
        size_t keep = 0;
        static const char needle[] = "--argv0";
        const size_t nlen = sizeof(needle) - 1;

        for (;;) {
            ssize_t n = read(fd, buf + keep, 65536);
            if (n <= 0) break;
            size_t total = keep + (size_t)n;
            for (size_t i = 0; i + nlen <= total; i++) {
                if (!memcmp(buf + i, needle, nlen)) { cached = 1; break; }
            }
            if (cached) break;
            keep = total >= nlen - 1 ? nlen - 1 : total;
            memmove(buf, buf + total - keep, keep);
        }
        close(fd);
    }
    snprintf(cached_path, sizeof(cached_path), "%s", ld_real);
    return cached;
}

/* 收尾：把 argv 指针数组写进 tracee 栈，填好 plan */
static int finish_plan(pid_t tid, const char *path, uintptr_t *av, int ac,
                       struct exec_plan *plan)
{
    uintptr_t arr;

    for (int i = 0; i < ac; i++) {
        if (!av[i]) {
            plan->valid = 0;
            WERR("exec 计划失败：argv[%d] 无法写入 tracee 栈", i);
            return -1;
        }
    }
    arr = wmem_ptrs(tid, av, (size_t)ac);
    if (!arr) {
        plan->valid = 0;
        WERR("exec 计划失败：argv 数组无法写入 tracee 栈（%d 项）", ac);
        return -1;
    }
    plan->argv_addr = arr;
    plan->argc = ac;
    plan->valid = 1;
    snprintf(plan->path, sizeof(plan->path), "%s", path);
    return 0;
}

/*
 * 动态 ELF 程序：exec 它的解释器，把程序真实路径作为第一个参数。
 *   ld.so [--library-path <真实库路径>] <程序真实路径> <argv[1..]>
 *
 * 这样 /proc/<pid>/comm 仍然是 ld-linux-…，但 cmdline 里能看到真正的程序名，
 * 诊断时 probe_task() 会从 cmdline 里取出来。
 */
static int plan_dynamic(pid_t tid, const char *ld_v, const char *prog_real,
                        const char *orig_v, char *const *argv, struct exec_plan *plan)
{
    char ld_real[WSL1_MAXPATH], libs[WSL1_MAXPATH * 2], v0[WSL1_MAXPATH];
    uintptr_t av[256];
    int ac = 0;

    wpath_translate(tid, ld_v, ld_real, sizeof(ld_real));
    translate_libpath(tid, libs, sizeof(libs));

    /*
     * 程序自己的 argv[0] 必须是虚拟路径（用户怎么敲的就是什么）：
     * 直接 exec 时就是 argv[0]，缺省退回被执行的虚拟路径。真实路径一旦
     * 泄漏进去，rm 会打出
     *   /data/user/0/.../rootfs/usr/bin/rm: ...
     * 而 npm/node 看到的是 /usr/local/...，同一条翻译层出现两套路径。
     */
    virtualize(argv && argv[0] && argv[0][0] ? argv[0] : orig_v, v0, sizeof(v0));

    av[ac++] = wmem_str(tid, ld_v);            /* ld.so 自己的 argv[0]，仅用于显示 */
    av[ac++] = wmem_str(tid, "--library-path");
    av[ac++] = wmem_str(tid, libs);
    if (ld_supports_argv0(ld_real)) {
        av[ac++] = wmem_str(tid, "--argv0");
        av[ac++] = wmem_str(tid, v0);
    }
    av[ac++] = wmem_str(tid, prog_real);       /* ★ 真实路径（ld.so 要打开它） */
    for (int i = 1; argv && argv[i] && ac < 250; i++)
        av[ac++] = argv_str(tid, argv[i]);     /* 参数里的真实路径换回虚拟 */
    return finish_plan(tid, ld_real, av, ac, plan);
}

/*
 * 脚本：按内核语义拼 [interp, (sarg), script, argv[1..]]。
 * 解释器自己是动态 ELF 时，外层再套一层 ld.so（`#!/usr/bin/env python3`
 * 能跑起来就靠这一层）。
 */
static int plan_script(pid_t tid, const char *interp_v, const char *sarg,
                       const char *script_v, char *const *argv,
                       struct exec_plan *plan)
{
    char itrans[WSL1_MAXPATH], iinterp[WSL1_MAXPATH], libs[WSL1_MAXPATH * 2];
    uintptr_t av[256];
    int ac = 0;

    wpath_translate(tid, interp_v, itrans, sizeof(itrans));

    if (elf_interp(itrans, iinterp, sizeof(iinterp)) == 1) {
        char ld_real[WSL1_MAXPATH];
        wpath_translate(tid, iinterp, ld_real, sizeof(ld_real));
        translate_libpath(tid, libs, sizeof(libs));

        av[ac++] = wmem_str(tid, iinterp);     /* ld.so 的 argv[0]，仅用于显示 */
        av[ac++] = wmem_str(tid, "--library-path");
        av[ac++] = wmem_str(tid, libs);
        if (ld_supports_argv0(ld_real)) {
            /* 内核按 shebang 给解释器的 argv[0] 就是 shebang 里的虚拟路径 */
            av[ac++] = wmem_str(tid, "--argv0");
            av[ac++] = wmem_str(tid, iinterp);
        }
        av[ac++] = wmem_str(tid, itrans);      /* ★ 解释器真实路径 */
        if (sarg && sarg[0]) av[ac++] = wmem_str(tid, sarg);
        /*
         * 脚本给解释器时必须是**虚拟路径**：解释器会把它当 argv[1]，
         * 再传进 process.argv[1] / __filename。真实路径会让 Node 的
         * realpathSync 逐段 lstat 到 /data 而 ENOENT（npm 的崩溃点）。
         */
        av[ac++] = argv_str(tid, script_v);
        for (int i = 1; argv && argv[i] && ac < 248; i++)
            av[ac++] = argv_str(tid, argv[i]);
        return finish_plan(tid, ld_real, av, ac, plan);
    }

    /* 静态解释器（busybox sh 之类）：直接执行，argv[0] 保留虚拟名 */
    av[ac++] = wmem_str(tid, interp_v);
    if (sarg && sarg[0]) av[ac++] = wmem_str(tid, sarg);
    av[ac++] = argv_str(tid, script_v);
    for (int i = 1; argv && argv[i] && ac < 250; i++)
        av[ac++] = argv_str(tid, argv[i]);
    return finish_plan(tid, itrans, av, ac, plan);
}

void exec_free_plan(struct exec_plan *plan)
{
    plan->valid = 0;
}

int exec_build_plan(pid_t tid, const char *orig, const char *translated,
                    char *const *argv, struct exec_plan *plan)
{
    char interp[WSL1_MAXPATH], sarg[WSL1_MAXPATH];
    struct stat st, sti;

    memset(plan, 0, sizeof(*plan));
    if (!translated || !*translated) return -1;
    if (stat(translated, &st) || !S_ISREG(st.st_mode)) return -1;

    /* 默认：只翻译路径，argv 原样（静态 ELF / 非 ELF 都走这条） */
    snprintf(plan->path, sizeof(plan->path), "%s", translated);

    /*
     * 宿主程序（/system/bin/sh 这类）：内核自己就能正确加载，argv 一个字都别动。
     * 这是默认会话命令能起来的前提 —— 反过来，一旦把它们当 guest 程序套上
     * glibc 的 ld.so，bionic 的 linker64 会被塞进 glibc 的 --library-path，
     * 连 libc 都找不到，终端直接白屏。
     */
    if (is_host_path(translated)) return 0;

    if (is_script(translated, interp, sizeof(interp), sarg, sizeof(sarg)))
        return plan_script(tid, interp, sarg, orig, argv, plan);

    if (elf_interp(translated, interp, sizeof(interp)) == 1) {
        char itrans[WSL1_MAXPATH];

        wpath_translate(tid, interp, itrans, sizeof(itrans));
        if (stat(itrans, &sti) != 0) {
            /*
             * rootfs 里没有这个解释器（比如解压不全）：交给内核去报
             * ENOENT，比我们自己造一个 plan 更像原生行为。
             */
            WERR("解释器缺失: %s -> %s", interp, itrans);
            return 0;
        }
        return plan_dynamic(tid, interp, translated, orig, argv, plan);
    }

    return 0;   /* 静态链接：argv 用原来的，由内核直接加载 */
}
