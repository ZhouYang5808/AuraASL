#ifndef _GNU_SOURCE
#define _GNU_SOURCE 1
#endif
/*
 * super.c - ptrace 监管器：逐 syscall 拦截 / 改写 / 仿真
 *
 * 这里有两个必须讲清楚的架构决定，它们直接决定"回车有没有反应"：
 *
 * 1) fork 必须在监管线程里做
 *    Linux 的 ptrace 是"线程级"的：PTRACE_TRACEME 之后，只有真正调用
 *    fork 的那个线程是 tracer，别的线程 waitpid 会直接 ECHILD。
 *    早期版本在 binder 线程 fork、另起一个线程 waitpid，结果 tracee
 *    跑完第一个 syscall 就永远停住 —— 终端看起来就是"死"的。
 *    现在 spawn 请求走队列，由这一个线程统一 fork + wait。
 *
 * 2) 停点靠"信号处理函数写管道"，不是 signalfd
 *    监管线程同时要处理新 spawn 请求，而 spawn 可能在任意时刻到来，
 *    所以不能死等 waitpid。signalfd 看起来最优雅，但它要求 SIGCHLD
 *    在进程的每个线程里都被阻塞 —— 我们活在 ART 进程里，几十个 Java
 *    线程都没阻塞它，内核会把 SIGCHLD 投给它们（默认忽略），signalfd
 *    永远等不到。旧版就是死在这里：子进程停在第一个 syscall 上，
 *    没人恢复，终端一片空白。
 *    现在改成 SIGCHLD 处理器往 self-pipe 写一个字节，谁收到都一样，
 *    监管线程 poll 管道 + 非阻塞 waitpid，唤醒不会丢。
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <signal.h>
#include <stddef.h>
#include <time.h>
#include <pthread.h>
#include <poll.h>
#include <fcntl.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <sys/system_properties.h>
#include <sys/syscall.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <linux/audit.h>
#include <asm/ptrace.h>
#include <asm/unistd.h>
#include "wsl1.h"
#include "log.h"
#include "seccomp_filter.h"

#ifndef __NR_faccessat2
#define __NR_faccessat2 439
#endif
#ifndef SECCOMP_RET_KILL_PROCESS
#define SECCOMP_RET_KILL_PROCESS 0x80000000U
#endif
/* siginfo.si_code：内核用 SECCOMP_RET_TRAP 拦下 syscall 时置这个值 */
#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif

/*
 * ============================================================================
 * 1.9 的事故复盘：这一行手写的 56 打穿了整层翻译
 * ============================================================================
 *
 * 这里原来写着：
 *      #ifndef __NR_lchown
 *      #define __NR_lchown 56          // 注释还说"aarch64 沿用它"
 *      #endif
 *
 * aarch64 的 asm-generic 里**根本没有 lchown**（glibc/bionic 的 lchown()
 * 都走 fchownat），而 56 是 **openat**。于是 g_spec 里同时出现了
 * openat(56, K_PATH) 和 lchown(56, K_FAKE0)，按顺序后者把前者顶掉了：
 * 每一次 open/openat 都被当成"假装成功"—— syscall 号改成 -1，出口再把
 * 返回值改成 0。用户态拿到的每个 open() 都是 fd 0。
 *
 * 这个错误的表象和它本身毫无关系，看起来像三个不同的 bug：
 *   - ld.so 打开 /linkerconfig/ld.config.txt 拿到 0，read 读到的是终端，
 *     报 "Bad file descriptor"；随后 close(0) 把终端的 fd 关了；
 *   - 再打开 libc.so 又是 0，mmap(0) 映射终端 -> "cannot map ... segment 1:
 *     Bad file descriptor"，/system/bin/sh 一个字节都没输出就死；
 *   - 静态探针启动时 bionic 会 open+close /proc/self/auxv，close(0) 关掉了
 *     stdin，于是 fstat(0)/tcgetattr(0)/read(0) 全部 EBADF，屏幕上就是
 *     "fd0=? fstat 失败 errno=9"，之后敲回车永远没有反应。
 *
 * 两条规矩，从这一版起强制：
 *   1) 表里的号只能用头文件里的 __NR_ 宏，不许手写常数；唯一允许兜底的是
 *      faccessat2（个别老 NDK 头里没有），它的值由下面的静态断言钉死；
 *   2) 真有 ABI 差异的调用（lchown 这种）用 #ifdef 包起来，宁可不拦，
 *      也不能拦错号。spec_init() 里另有一道查重闸门。
 */
#if defined(__aarch64__)
/* 翻译表的地基：这三条号错了，整层就是空的。让编译器替我们盯着 ABI。 */
_Static_assert(__NR_openat == 56, "aarch64: openat 必须是 56");
_Static_assert(__NR_newfstatat == 79, "aarch64: newfstatat 必须是 79");
_Static_assert(__NR_execve == 221, "aarch64: execve 必须是 221");
_Static_assert(__NR_faccessat2 == 439, "aarch64: faccessat2 必须是 439");
#endif

enum {
    K_NONE = 0,
    K_PATH,      /* a1 = 路径参数下标 */
    K_SYMLINK,   /* a1 = target 下标, a2 = 链接路径下标 */
    K_PATH2,     /* 两个参数都是路径（renameat/linkat），各自翻译 */
    K_EXEC,      /* a1 = 路径参数下标 */
    K_MKNOD,     /* 设备节点假成功，FIFO/socket 照常 */
    K_FAKE0,     /* 假装成功（mount/umount/chroot/setuid ...） */
    K_GETUID,    /* 假 root 时返回 0 */
    K_UNAME,     /* 出口改写 utsname */
    K_GETCWD,    /* 出口反翻译 */
    K_READLINK,  /* 出口反翻译 (a2=buf, a3=len) */
    K_LINK,      /* linkat：出口 EACCES/EPERM 时用复制补上（沙箱不给 file:link） */
    K_STATNLINK, /* 出口把复制来的"链接"的 nlink 补成 2（shadow 的锁靠它判断） */
    K_SOCK,      /* socket()：审计 netlink 假"不支持"，raw/packet 只记日志 */
    K_SOFT0,     /* 能力不足（EPERM/EACCES）时按成功返回：时间/优先级/锁定内存 */
    K_DENY,      /* 路径改写失败：拒绝这次调用，绝不回落到真实根 */
};

struct spec {
    long nr;
    int  a1, a2;
    int  kind;
};

static const struct spec g_spec[] = {
#define P(nr, idx)      { (long)(nr), (idx), -1, K_PATH }
#define S2(nr, i1, i2)  { (long)(nr), (i1), (i2), K_SYMLINK }
#define P2(nr, i1, i2)  { (long)(nr), (i1), (i2), K_PATH2 }
#define E(nr, idx)      { (long)(nr), (idx), -1, K_EXEC }
#define F(nr)           { (long)(nr), -1, -1, K_FAKE0 }

    P(__NR_openat, 1),
    P(__NR_openat2, 1),
    P(__NR_newfstatat, 1),
    P(__NR_statx, 1),
    P(__NR_faccessat, 1),
    P(__NR_faccessat2, 1),
    P(__NR_unlinkat, 1),
    P(__NR_mkdirat, 1),
    P(__NR_fchmodat, 1),
    P(__NR_utimensat, 1),
    P(__NR_chdir, 0),
    P(__NR_truncate, 0),
    P(__NR_statfs, 0),
    P(__NR_inotify_add_watch, 1),
    P(__NR_setxattr, 0),
    P(__NR_getxattr, 0),
    P(__NR_listxattr, 0),
    P(__NR_removexattr, 0),
    /*
     * renameat/renameat2/linkat 的两个参数都是"路径"，不是"链接目标"。
     * 以前这三条复用了 K_SYMLINK，于是 oldpath 会被 relative-to-newpath 处理，
     * 变成 "../pkgcache.bin.HloXl3" 这种相对路径，内核按真实 cwd 一解析就
     * ENOENT —— apt 写 pkgcache 永远失败，报 "The package cache file is corrupted"。
     */
    P2(__NR_renameat, 1, 3),
    P2(__NR_renameat2, 1, 3),
    P2(__NR_linkat, 1, 3),
    S2(__NR_symlinkat, 0, 2),
    { (long)__NR_mknodat, 1, -1, K_MKNOD },
    E(__NR_execve, 0),
    E(__NR_execveat, 1),
    /*
     * readlinkat 必须"入口翻译 + 出口反翻译"：
     * guest 里 readlink("/usr/bin/awk") 得到的是 rootfs 里的真实路径，
     * 不外反翻译的话，readlink -f、which、脚本里的 $(dirname $(readlink -f $0))
     * 全都会拿到 /data/user/0/.../rootfs/... 这种宿主路径。
     */
    /*
     * 审计 socket。shadow 的每个工具（groupadd/useradd/passwd/chage）启动时
     * 都先 audit_help_open()，libaudit 会开一个 NETLINK_AUDIT 的 netlink
     * socket。Android 的 app 沙箱对 socket(AF_NETLINK, SOCK_RAW,
     * NETLINK_AUDIT) 是 deny，内核给 EACCES/EPERM，而 shadow 只容忍这三种
     * "内核没编审计"的 errno（EINVAL/EPROTONOSUPPORT/EAFNOSUPPORT），其余
     * 一律
     *   Cannot open audit interface - aborting.
     * 然后 exit 1 —— 这就是 postinst 里 groupadd 失败、exit 82 的来源。
     *
     * 所以这里不执行调用，直接回 EAFNOSUPPORT：语义上就是"这个内核没有
     * 审计子系统"，shadow 正好按那条分支静默继续。a1 = domain 下标，
     * a2 = protocol 下标。
     */
    { (long)__NR_socket, 0, 2, K_SOCK },
    { (long)__NR_readlinkat, 1, -1, K_READLINK },
    { (long)__NR_getcwd, 0, -1, K_GETCWD },
    { (long)__NR_uname, -1, -1, K_UNAME },
    { (long)__NR_getuid, -1, -1, K_GETUID },
    { (long)__NR_geteuid, -1, -1, K_GETUID },
    { (long)__NR_getgid, -1, -1, K_GETUID },
    { (long)__NR_getegid, -1, -1, K_GETUID },
    F(__NR_mount),
    F(__NR_umount2),
    F(__NR_chroot),
    F(__NR_pivot_root),
    F(__NR_reboot),
    F(__NR_sethostname),
    F(__NR_setdomainname),
    F(__NR_setuid),
    F(__NR_setgid),
    F(__NR_setreuid),
    F(__NR_setregid),
    F(__NR_setresuid),
    F(__NR_setresgid),
    F(__NR_setfsuid),
    F(__NR_setfsgid),
    F(__NR_setgroups),

    /*
     * chown 全家族假成功。
     *
     * guest 里的 "root" 其实是宿主的 app uid（u0_a345 之类），把它 chown 到
     * 0:0 需要 CAP_CHOWN，内核直接 EPERM。apt 下载完每个索引都要
     * "chown to root:root"，于是 12 个文件刷 12 条
     *   W: chown to root:root of file ... failed - 201::URIDone (1: Operation not permitted)
     * dpkg 解包时更是要给每个文件设属主（root:root / man:man / _apt...），
     * 不假成功根本装不完。
     *
     * 属主在这套模型里没有意义：整个 rootfs 都属于同一个宿主 uid，
     * 权限位（chmod）才是真的生效的东西。所以直接丢弃这次调用、返回 0。
     */
    /*
     * 能力不足时才"假装成功"的一组。
     *
     * 这几条都是"需要 capability、但在 guest 里没有任何实际意义"的调用：
     *   - setpriority / sched_setscheduler / ioprio_set：调优先级要 CAP_SYS_NICE。
     *     真机上 `nice -n -5`、`chrt -f 50`、`ionice -c 1` 都会 EPERM，而
     *     这些脚本（构建系统、守护进程启动脚本）通常把失败当致命错误；
     *   - mlock/mlock2/mlockall：超过 RLIMIT_MEMLOCK（64KB）就 ENOMEM，
     *     但 Android 根本没有 swap，内存锁不锁没有区别；
     *   - 出口只在真的拿到 EPERM/EACCES（mlock 另加 ENOMEM）时才改 0，
     *     参数错误之类的真错误照常返回，不会被伪装成成功。
     */
#define S0(nr, enomem)  { (long)(nr), (enomem), -1, K_SOFT0 }
    S0(__NR_setpriority, 0),
    S0(__NR_sched_setscheduler, 0),
    S0(__NR_sched_setparam, 0),
    S0(__NR_sched_setattr, 0),
    S0(__NR_ioprio_set, 0),
    S0(__NR_mlock, 1),
    S0(__NR_mlock2, 1),
    S0(__NR_mlockall, 1),
#undef S0

    F(__NR_fchownat),
    F(__NR_fchown),
    /*
     * arm64 的 asm-generic 没有 lchown（lchown() 走 fchownat），所以这条只在
     * 真有该调用的 ABI 上才编译进来。曾经在这里硬写 56 = openat，把整个
     * 翻译层打穿，见文件开头的复盘。
     */
#ifdef __NR_lchown
    F(__NR_lchown),
#endif
    { 0, 0, 0, K_NONE }
};

/* 直接按 syscall 号索引：0..511 之外没有我们需要拦的调用 */
#define SPEC_MAX 512
static const struct spec *g_by_nr[SPEC_MAX];

static void spec_init(void)
{
    int n = 0, dup = 0;

    for (int i = 0; g_spec[i].kind != K_NONE; i++) {
        long nr = g_spec[i].nr;
        if (nr <= 0 || nr >= SPEC_MAX) continue;
        if (g_by_nr[nr]) {
            /*
             * 同一个号登记两次 = 某条规格抄错了号（1.9 就是这么让 openat(56)
             * 变成"假成功"的）。以前的行为是后一条静默顶掉前一条，两条语义
             * 毫无关系，后果是整台设备上没有任何程序能打开文件，而屏幕上
             * 只会看到 "Bad file descriptor"，根本查不到这里。
             * 现在：吼出来，并且保留先登记的那一条（先登记的是本意）。
             */
            WERR("翻译表冲突：syscall %ld 已登记为 kind=%d，又出现 kind=%d（后者已忽略）",
                 nr, g_by_nr[nr]->kind, g_spec[i].kind);
            dup++;
            continue;
        }
        g_by_nr[nr] = &g_spec[i];
        n++;
    }
    WLOG("syscall 翻译表就绪：%d 条%s", n, dup ? "（有冲突，见上一行）" : "");
}

/*
 * 热路径：每个停点一次。
 * 直接查表（一次数组下标）而不是线性扫描 40 多条规格。
 */
static const struct spec *spec_lookup(long nr)
{
    if (nr > 0 && nr < SPEC_MAX) return g_by_nr[nr];
    return NULL;
}

/* ---------------- 每线程状态 ---------------- */

#define MAX_TIDS 4096
struct tstate {
    pid_t tid;
    int   sess;
    int   stage;      /* 传统模式：0=等入口 1=等出口 */
    int   expect;     /* seccomp 模式：下一个 syscall 出口停需要修正 */
    int   newborn;    /* 刚被 CLONE/FORK 自动 attach，第一个 SIGSTOP 是 attach 停 */
    int   traced;     /* 1.39：本 tid 已经成功装过 tracee 选项（见 apply_trace_options） */
    int   fix_kind;
    int   fix_xpid;   /* K_READLINK：0=不替换，-1=本进程，>0=该 pid 的逻辑 exe */
    int64_t fix_ret;
    uintptr_t fix_buf;
    uintptr_t fix_len;
    char *exe;          /* 1.37：逻辑可执行文件路径（/proc/self/exe，guest 视角） */
    char *exe_pending;  /* 本次 exec 成功后要换上的路径（入口记下，EXEC 事件生效） */
};

static struct tstate g_tids[MAX_TIDS];
static int g_ts_hi;                    /* 已经用到过的槽位数（水位） */
static int g_ts_free[MAX_TIDS];        /* 回收的槽位，避免长期会话把表用光 */
static int g_ts_nfree;

/*
 * 直接映射缓存：绝大多数查找打的是同一个 tid，命中时零遍历。
 * 未命中才回退到线性扫描（新建线程、退出清理这些低频路径）。
 * 缓存项用 tid 字段校验，槽位被回收复用时不会误命中。
 */
#define TS_CACHE 1024
static struct tstate *g_ts_cache[TS_CACHE];

static struct tstate *ts_get(pid_t tid, int create)
{
    unsigned h = (unsigned)tid & (TS_CACHE - 1);
    struct tstate *c = g_ts_cache[h];
    int i;

    if (c && c->tid == tid) return c;

    for (i = 0; i < g_ts_hi; i++) {
        if (g_tids[i].tid == tid) {
            g_ts_cache[h] = &g_tids[i];
            return &g_tids[i];
        }
    }
    if (!create) { g_ts_cache[h] = NULL; return NULL; }

    if (g_ts_nfree > 0) i = g_ts_free[--g_ts_nfree];
    else if (g_ts_hi < MAX_TIDS) i = g_ts_hi++;
    else return NULL;

    memset(&g_tids[i], 0, sizeof(struct tstate));
    g_tids[i].tid = tid;
    g_tids[i].sess = -1;
    g_ts_cache[h] = &g_tids[i];
    return &g_tids[i];
}

static void ts_drop(pid_t tid)
{
    unsigned h = (unsigned)tid & (TS_CACHE - 1);

    for (int i = 0; i < g_ts_hi; i++) {
        if (g_tids[i].tid != tid) continue;
        g_tids[i].tid = 0;
        free(g_tids[i].exe);
        g_tids[i].exe = NULL;
        free(g_tids[i].exe_pending);
        g_tids[i].exe_pending = NULL;
        if (g_ts_cache[h] == &g_tids[i]) g_ts_cache[h] = NULL;
        if (g_ts_nfree < MAX_TIDS) g_ts_free[g_ts_nfree++] = i;
        return;
    }
}

int wsl1_session_of(pid_t tid)
{
    struct tstate *ts = ts_get(tid, 0);
    return ts ? ts->sess : -1;
}

void wsl1_set_session(pid_t tid, int sess)
{
    struct tstate *ts = ts_get(tid, 1);
    if (ts) ts->sess = sess;
}

/*
 * 这个 tid 属于哪个会话、那台终端叫什么。
 * path.c 在遇到 /dev/tty 时问这一句：Android 的 /dev/tty 是 tty_device，
 * app 打不开，但同一台终端的 /dev/pts/N 是 devpts，可以正常读写。
 */
int wsl1_tty_path(pid_t tid, char *out, size_t cap)
{
    struct tstate *ts;

    if (tid <= 0) return 0;
    ts = ts_get(tid, 0);
    if (!ts || ts->sess < 0) return 0;
    return session_tty_path(ts->sess, out, cap);
}

/* ---------------- 日志限流 ---------------- */

/*
 * apt 装一个包会 exec 上千次、退出上千个进程。每条日志都要 vsnprintf +
 * __android_log_write（一次十几微秒，还要抢锁），乘上一千次就是几十上百
 * 毫秒，全都压在监管线程上 —— 而监管线程一停，所有 tracee 都停。
 * 策略：前 head 条全打，之后每 stride 条打一条。
 */
static int log_should(int *n, int head, int stride)
{
    int v = (*n)++;
    return v < head || (v % stride) == 0;
}

/* ---------------- 入口处理 ---------------- */

/* 性能计数：每秒打一行，用户截个图就能看出到底卡在哪一层 */
static unsigned long g_stat_stops;
static unsigned long g_stat_rewrites;
static unsigned long g_stat_ns;          /* 采样到的停点总耗时 */
static unsigned long g_stat_sampled;
static unsigned long g_poll_wake;        /* ppoll 被管道叫醒的次数 */
static unsigned long g_poll_eintr;       /* ppoll 被 SIGCHLD 打断的次数 */
static unsigned long g_poll_timeout;     /* ppoll 等满 100ms 超时的次数 */
static unsigned long g_stat_spin;        /* 自旋窗口里直接收走的停点（未经过 ppoll） */
static struct timespec g_stat_last;
static int g_stat_on;

/* 最近一次 exec 的真实 argv（诊断用：确认 -i 之类的启动参数到底传进去没有） */
static char g_last_exec[320];

static void remember_exec(const char *orig, const char *repl,
                          char *const *argv, int ac)
{
    int o = 0;
    o += snprintf(g_last_exec, sizeof(g_last_exec), "%s argv=[", orig);
    for (int i = 0; i < ac && i < 6 && o < (int)sizeof(g_last_exec) - 24; i++)
        o += snprintf(g_last_exec + o, sizeof(g_last_exec) - (size_t)o, "%s%s",
                      i ? " " : "", argv[i] ? argv[i] : "(null)");
    if (o < 0) o = 0;
    if (o < (int)sizeof(g_last_exec) - 2)
        snprintf(g_last_exec + o, sizeof(g_last_exec) - (size_t)o, "]");
    (void)repl;
}

static uint64_t now_ns(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void stat_tick(void)
{
    struct timespec now;
    if (!g_stat_on) return;
    if (clock_gettime(CLOCK_MONOTONIC_COARSE, &now)) return;

    double dt = (double)(now.tv_sec - g_stat_last.tv_sec)
              + (double)(now.tv_nsec - g_stat_last.tv_nsec) / 1e9;
    if (dt < 5.0) return;

    double avg = g_stat_sampled ? (double)g_stat_ns / g_stat_sampled / 1000.0 : 0.0;
    /*
     * 后面的 "唤醒/超时" 是判断 SIGCHLD 通路是否还活着的关键指标：
     * 停点全靠管道唤醒，若超时占绝大多数，说明每次都要等 poll 的 1 秒
     * 超时才去捞停点 —— 表现就是"每秒一个停点、几乎不前进"。
     */
    WLOG("性能：%.0f 停点/秒，%.0f 次路径改写/秒，%.1f us/停点，模式=%s，"
         "唤醒 管道%lu/信号%lu/超时%lu/自旋%lu",
         (double)g_stat_stops / dt, (double)g_stat_rewrites / dt, avg,
         g_cfg.seccomp ? "seccomp-bpf" : "全量 ptrace",
         g_poll_wake, g_poll_eintr, g_poll_timeout, g_stat_spin);
    g_stat_stops = 0;
    g_stat_rewrites = 0;
    g_stat_ns = 0;
    g_stat_sampled = 0;
    g_poll_wake = 0;
    g_poll_eintr = 0;
    g_poll_timeout = 0;
    g_stat_spin = 0;
    g_stat_last = now;
}

/*
 * 这个路径参数对应的 dirfd 是哪个寄存器。
 *
 * 翻译表里所有"路径下标 > 0"的条目都是 *at 族：aarch64 上它们统一是
 * (dirfd, path[, ...])，所以 dirfd 就在 idx-1。路径下标为 0 的
 * （chdir / truncate / statfs / xattr / execve）没有 dirfd，按 AT_FDCWD 处理。
 * 1.33：以前这里对 19 个 syscall 号做一次 switch，而结果完全由下标决定，
 * 直接写成一条规则，少一次分支。
 */
static int path_arg_dfd(const struct wsl1_regs *r, int idx)
{
    return (idx > 0) ? (int)(long)r->regs[idx - 1] : AT_FDCWD;
}

/* 返回 0 = 改写失败（调用方必须拒绝这次 syscall） */
static int rewrite_path_arg(pid_t tid, struct wsl1_regs *r, int idx)
{
    char in[WSL1_MAXPATH], out[WSL1_MAXPATH * 2];
    uintptr_t addr = r->regs[idx];
    int dfd = path_arg_dfd(r, idx);
    if (!addr) return 1;
    if (wmem_readstr(tid, addr, in, sizeof(in))) return 1;   /* 读不到就交给内核 */
    if (!in[0]) return 1;
    wpath_translate_at(tid, dfd, in, out, sizeof(out));
    if (!strcmp(in, out)) return 1;
    uintptr_t na = wmem_str(tid, out);
    if (!na) {
        static int nfail;
        if (nfail < 8 || (nfail % 500) == 0)
            WERR("路径改写失败（tracee 栈空间不足）: %s", in);
        nfail++;
        return 0;
    }
    g_stat_rewrites++;
    r->regs[idx] = na;
    return 1;
}

static void handle_exec(pid_t tid, struct wsl1_regs *r, int idx)
{
    char in[WSL1_MAXPATH], out[WSL1_MAXPATH * 2];
    uintptr_t addr = r->regs[idx];
    char *argv[256];
    int ac = 0;
    long nr = (long)r->regs[8];
    int dfd = (nr == __NR_execveat) ? (int)(long)r->regs[0] : AT_FDCWD;
    struct exec_plan plan;

    if (!addr) return;
    if (wmem_readstr(tid, addr, in, sizeof(in))) {
        static int nrd;
        if (log_should(&nrd, 8, 100))
            WERR("exec: 读 tracee 路径失败 tid=%d errno=%d", (int)tid, errno);
        return;
    }
    if (!in[0]) return;

    /*
     * 1.37：每次 exec 入口先清掉上一次失败 exec 留下的 pending（否则某次
     * 失败后旧 pending 可能被下一次无关的 exec 事件误当成新程序）。
     */
    {
        struct tstate *ets = ts_get(tid, 0);
        if (ets && ets->exe_pending) {
            free(ets->exe_pending);
            ets->exe_pending = NULL;
        }
    }

    wpath_translate_at(tid, dfd, in, out, sizeof(out));

    /* 读 tracee 的 argv（用于拼新的 argv）：指针数组 + 字符串都批量读回 */
    uintptr_t avp = r->regs[idx + 1];
    if (avp) {
        uintptr_t ptrs[256];
        int np = wmem_read_ptrs(tid, avp, ptrs, 255);
        enum { AV_BATCH = 16, AV_SLOT = 2048 };
        char slots[AV_BATCH * AV_SLOT];
        char one[WSL1_MAXPATH];
        int stop = 0;

        for (int i = 0; i < np && !stop; ) {
            int take = np - i;
            if (take > AV_BATCH) take = AV_BATCH;

            int batch_ok = wmem_readstrs(tid, ptrs + i, take, slots, AV_SLOT);
            for (int j = 0; j < take; j++) {
                const char *s;
                if (batch_ok) {
                    s = slots + (size_t)j * AV_SLOT;
                } else {
                    /* 有串超过槽或跨页：这一批退回逐个读，慢但一定正确 */
                    if (wmem_readstr(tid, ptrs[i + j], one, sizeof(one))) { stop = 1; break; }
                    s = one;
                }
                if (ac >= 255) { stop = 1; break; }
                argv[ac] = strdup(s);
                if (!argv[ac]) { stop = 1; break; }
                ac++;
            }
            i += take;
        }
    }
    argv[ac] = NULL;

    memset(&plan, 0, sizeof(plan));
    if (exec_build_plan(tid, in, out, argv, &plan) == 0) {
        static int nlog;
        if (log_should(&nlog, 20, 200))
            WLOG("exec 拦截: %s -> %s%s（argv: %s %s %s）", in, plan.path,
                 plan.valid ? " (已替换 argv)" : "",
                 ac > 0 ? argv[0] : "-", ac > 1 ? argv[1] : "", ac > 2 ? argv[2] : "");
        remember_exec(in, plan.path, argv, ac);
        /*
         * 1.37：记下 guest 视角的逻辑 exe（动态程序是它自己而不是 ld.so），
         * 出口 EXEC 事件时生效，供 readlink(/proc/self/exe) 使用。
         */
        if (plan.exe[0]) {
            struct tstate *ets = ts_get(tid, 0);
            if (ets) {
                free(ets->exe_pending);
                ets->exe_pending = strdup(plan.exe);
            }
        }
        if (plan.valid) {
            uintptr_t np = plan.path_addr ? plan.path_addr : wmem_str(tid, plan.path);
            if (np) {
                r->regs[idx] = np;
                r->regs[idx + 1] = plan.argv_addr;
            }
        } else if (strcmp(plan.path, in) != 0) {
            /*
             * 路径没变就不要重写：/system/bin/sh 这类穿透路径本来就是原样，
             * 再写一遍只是多一次 process_vm_writev，多一个失败的可能。
             */
            uintptr_t np = wmem_str(tid, plan.path);
            if (np) r->regs[idx] = np;
        }
    } else {
        /* 不是 ELF/脚本：路径还是要翻译，让内核按真实错误返回 */
        static int nbad;
        if (log_should(&nbad, 8, 100))
            WERR("exec: 目标无法使用 %s -> %s（errno=%d %s）",
                 in, out, errno, strerror(errno));
        uintptr_t np = wmem_str(tid, out);
        if (np) r->regs[idx] = np;
    }

    for (int i = 0; i < ac; i++) free(argv[i]);
}

static void handle_symlink(pid_t tid, struct wsl1_regs *r, int tgt_idx, int link_idx)
{
    char target[WSL1_MAXPATH], link[WSL1_MAXPATH], rel[WSL1_MAXPATH], tl[WSL1_MAXPATH * 2];

    if (!r->regs[tgt_idx] || !r->regs[link_idx]) return;
    if (wmem_readstr(tid, r->regs[tgt_idx], target, sizeof(target))) return;
    if (wmem_readstr(tid, r->regs[link_idx], link, sizeof(link))) return;

    {
        int dfd = (link_idx > 0) ? (int)(long)r->regs[link_idx - 1] : AT_FDCWD;
        wpath_translate_at(tid, dfd, link, tl, sizeof(tl));
    }
    if (wpath_relativize(tl, target, rel, sizeof(rel))) {
        uintptr_t na = wmem_str(tid, rel);
        if (na) r->regs[tgt_idx] = na;
    }
    /* 链接路径本身也要翻译 */
    if (strcmp(link, tl)) {
        uintptr_t na = wmem_str(tid, tl);
        if (na) r->regs[link_idx] = na;
    }
}

/*
 * renameat(olddirfd, old, newdirfd, new) / linkat(...)：两个参数都是路径，
 * 各自独立翻译，绝不能套用 symlinkat 的"目标相对化"语义。
 *
 * 相对路径交给 wpath_translate_at：不带 ".." 的原样返回（dirfd 本身已是
 * rootfs 里的真实目录）；带 ".." 的必须按 dirfd 解析并钳在 rootfs 根内，
 * 不能直接交给内核，否则会爬出 rootfs。
 */
static int handle_two_paths(pid_t tid, struct wsl1_regs *r, int i1, int i2)
{
    int args[2];
    char in[2][WSL1_MAXPATH];
    char out[2][WSL1_MAXPATH * 2];
    uintptr_t ptrs[2] = { 0, 0 };
    int changed[2] = { 0, 0 };

    args[0] = i1;
    args[1] = i2;

    /*
     * 1.33：两个路径的读取合并成一次 process_vm_readv（wmem_readstrs），
     * 两条都需要改写时再合并成一次 process_vm_writev（wmem_place_blob）。
     * renameat 在 apt/dpkg 解包时每个文件一次，热路径上省一半系统调用。
     * 批量读失败（串跨页/超长）时退回逐个读，行为与旧版一致。
     */
    for (int k = 0; k < 2; k++) {
        int idx = args[k];
        if (idx >= 0 && r->regs[idx]) ptrs[k] = r->regs[idx];
    }

    if (ptrs[0] && ptrs[1]) {
        if (!wmem_readstrs(tid, ptrs, 2, &in[0][0], WSL1_MAXPATH)) {
            for (int k = 0; k < 2; k++)
                if (wmem_readstr(tid, ptrs[k], in[k], sizeof(in[k])))
                    in[k][0] = 0;
        }
    } else {
        for (int k = 0; k < 2; k++)
            if (ptrs[k] && wmem_readstr(tid, ptrs[k], in[k], sizeof(in[k])))
                in[k][0] = 0;
    }

    for (int k = 0; k < 2; k++) {
        int idx = args[k];
        int dfd;

        if (idx < 0 || !ptrs[k] || !in[k][0]) continue;
        dfd = (idx > 0) ? (int)(long)r->regs[idx - 1] : AT_FDCWD;
        wpath_translate_at(tid, dfd, in[k], out[k], sizeof(out[k]));
        if (strcmp(in[k], out[k])) changed[k] = 1;
    }

    if (changed[0] && changed[1]) {
        size_t l0 = strlen(out[0]) + 1;
        size_t l1 = strlen(out[1]) + 1;
        size_t offs[2] = { 0, l0 };
        uintptr_t addrs[2];
        char blob[WSL1_MAXPATH * 4];

        if (l0 + l1 > sizeof(blob)) return 0;
        memcpy(blob, out[0], l0);
        memcpy(blob + l0, out[1], l1);
        if (wmem_place_blob(tid, blob, l0 + l1, offs, 2, addrs)) {
            WERR("双路径改写失败（tracee 栈空间不足）: %s / %s", in[0], in[1]);
            return 0;
        }
        r->regs[args[0]] = addrs[0];
        r->regs[args[1]] = addrs[1];
        return 1;
    }

    for (int k = 0; k < 2; k++) {
        uintptr_t na;

        if (!changed[k]) continue;
        na = wmem_str(tid, out[k]);
        if (!na) {
            /* 和 rewrite_path_arg 一样：翻译失败就拒绝，绝不把虚拟路径交给真实根 */
            WERR("双路径改写失败（tracee 栈空间不足）: %s", in[k]);
            return 0;
        }
        r->regs[args[k]] = na;
    }
    return 1;
}

/* mknodat(dirfd, path, mode, dev)：普通文件/FIFO/socket 照常， * 设备节点在 Android 上没有权限，直接假成功 */
static int handle_mknod(pid_t tid, struct wsl1_regs *r, int idx, int *fake)
{
    uint32_t mode = (uint32_t)r->regs[idx + 1];
    uint32_t fmt = mode & S_IFMT;

    *fake = (fmt == S_IFCHR || fmt == S_IFBLK);

    /*
     * FIFO 建不了：SELinux 给 app_data_file 的允许集合里没有 file:mknod，
     * 而 mkfifo 恰好要这个权限（设备节点我们还能"假成功"，FIFO 假不得 ——
     * 它得有真正的管道语义）。
     */
    if (fmt == S_IFIFO) {
        static int nfifo;
        if (log_should(&nfifo, 2, 300))
            WLOG("mkfifo 被 app 沙箱拒绝（SELinux 没给 file:mknod），这个 FIFO 建不出来");
    }
    return rewrite_path_arg(tid, r, idx);
}

/* 见下方"复制版硬链接的 nlink 补偿"（定义在 link_copy 附近，入口要用） */
static int fake_nlink_any(void);
static int fake_nlink_take(const char *p);

/*
 * 1.37：/proc/self/exe 返回"真实执行的程序"。
 *
 * 这层为了避开内核按真实根打开 PT_INTERP，动态程序实际 exec 的是 ld.so
 * （见 elf.c 顶部）。于是内核的 readlink("/proc/self/exe") 给出的是
 * /usr/lib/.../ld-linux-aarch64.so.1，而真实 Linux 给的是程序本身。
 * Electron/Chromium 用 dirname(/proc/self/exe) 当资源目录找 icudtl.dat，
 * 拿到 ld.so 目录必然失败：
 *   ERROR:base/i18n/icu_util.cc:232 Invalid file descriptor to ICU data received.
 *   Trace/breakpoint trap
 * 入口识别查询对象，出口直接写回 handle_event(EXEC) 记下的逻辑路径。
 *
 * 返回 1 命中；*out = 0 表示"本进程"，>0 表示指定 pid 的进程。
 */
static int proc_exe_target(const char *p, pid_t *out)
{
    if (!p) return 0;
    if (!strcmp(p, "/proc/self/exe") || !strcmp(p, "/proc/thread-self/exe")) {
        *out = 0;
        return 1;
    }
    if (!strncmp(p, "/proc/self/task/", 16)) {
        const char *q = p + 16;
        if (*q >= '0' && *q <= '9') {
            char *end = NULL;
            long v = strtol(q, &end, 10);
            if (v > 0 && end && !strcmp(end, "/exe")) { *out = 0; return 1; }
        }
        return 0;
    }
    if (!strncmp(p, "/proc/", 6)) {
        const char *q = p + 6;
        if (*q >= '0' && *q <= '9') {
            char *end = NULL;
            long v = strtol(q, &end, 10);
            if (v > 0 && end && !strcmp(end, "/exe")) {
                *out = (pid_t)v;
                return 1;
            }
        }
    }
    return 0;
}

/*
 * 返回 1 表示该 syscall 需要一次出口停点做返回值/缓冲区修正。
 *
 * 两个热路径上的小气之处：
 *  - 临时区直接用这次停点已经读到的 sp，不再额外 getregs；
 *  - 只有真的改动了寄存器才 SETREGSET（/proc、/dev 穿透出来的路径、
 *    不含 ".." 的相对路径都不需要回写），每省一次就是省两次上下文切换。
 */
static int entry_stop(pid_t tid, struct tstate *ts)
{
    struct wsl1_regs r, orig;
    long nr;
    const struct spec *sp;
    int need = 0;

    ts->fix_kind = K_NONE;            /* 先清，避免 getregs 失败时残留上一次的状态 */
    ts->fix_xpid = 0;
    if (getregs(tid, &r)) return 0;
    nr = (long)r.regs[8];
    sp = spec_lookup(nr);
    if (!sp) return 0;

    wmem_scratch_reset_at(tid, (uintptr_t)r.sp);
    orig = r;

    switch (sp->kind) {
    case K_PATH:
        if (!rewrite_path_arg(tid, &r, sp->a1)) {
            r.regs[8] = (uint64_t)-1;
            ts->fix_kind = K_DENY;
            need = 1;
        } else if ((nr == __NR_newfstatat || nr == __NR_statx) && fake_nlink_any()) {
            /*
             * 这个路径如果是"复制版硬链接"的源，出口要把 nlink 改成 2。
             * 判据在入口做（路径翻译之后才和表里存的一致），出口只留一个
             * statbuf 指针，省一次读字符串。
             *
             * fake_nlink_any() 放在 && 前面是刻意的：表为空时（99.9% 的时间）
             * 连 wmem_readstr 都不做，stat 这条热路径一行开销都不加。
             */
            char p[WSL1_MAXPATH];

            if (r.regs[sp->a1] &&
                !wmem_readstr(tid, r.regs[sp->a1], p, sizeof(p)) &&
                fake_nlink_take(p)) {
                /*
                 * newfstatat(dfd, path, statbuf, flags)   -> x2
                 * statx      (dfd, path, flags, mask, buf) -> x4
                 */
                ts->fix_kind = K_STATNLINK;
                ts->fix_buf = (nr == __NR_statx) ? r.regs[4] : r.regs[2];
                ts->fix_len = (nr == __NR_statx) ? 1u : 0u;
                need = 1;
            }
        }
        break;
    case K_SYMLINK:
        handle_symlink(tid, &r, sp->a1, sp->a2);
        break;
    case K_PATH2:
        if (!handle_two_paths(tid, &r, sp->a1, sp->a2)) {
            r.regs[8] = (uint64_t)-1;
            ts->fix_kind = K_DENY;
            need = 1;
        } else if (nr == __NR_linkat) {
            /*
             * Android 的 app 沙箱对 app_data_file 没有 file:link 权限：
             *   create_file_perms = { create rename setattr unlink rw_file_perms }
             * 里面没有 link。于是 link() 恒定返回 EACCES，dpkg 每次写数据库
             * 之前要
             *   link("/var/lib/dpkg/status", ".../status-old")
             * 做回滚副本，这一步失败整个 dpkg 就停在
             *   error creating new backup file '.../status-old': Permission denied
             * 上（1.22 的 atomic_file_backup 只放过 ENOENT，EACCES/EPERM 都报错）。
             *
             * 照常先让内核执行；出口只有拿到 EACCES/EPERM 时才用复制补一份。
             * 正常的硬链接（理论上某天策略允许了）语义一点不变。
             */
            ts->fix_kind = K_LINK;
            ts->fix_buf = r.regs[sp->a1];   /* 翻译后的 old 路径 */
            ts->fix_len = r.regs[sp->a2];   /* 翻译后的 new 路径 */
            need = 1;
        }
        break;
    case K_EXEC:
        handle_exec(tid, &r, sp->a1);
        break;
    case K_MKNOD: {
        int fake = 0;
        if (!handle_mknod(tid, &r, sp->a1, &fake)) {
            r.regs[8] = (uint64_t)-1;
            ts->fix_kind = K_DENY;
            need = 1;
            break;
        }
        if (!fake) break;
        r.regs[8] = (uint64_t)-1;      /* -> ENOSYS，出口再改回 0 */
        ts->fix_kind = K_FAKE0;
        ts->fix_ret = 0;
        need = 1;
        break;
    }
    case K_FAKE0:
        r.regs[8] = (uint64_t)-1;         /* -> ENOSYS，出口再改回 0 */
        ts->fix_kind = K_FAKE0;
        ts->fix_ret = 0;
        need = 1;
        WDBG("fake-success syscall %ld tid=%d", nr, (int)tid);
        break;
    case K_GETUID:
        if (!g_cfg.fake_root) break;
        ts->fix_kind = K_GETUID;
        ts->fix_ret = 0;
        need = 1;
        break;
    case K_UNAME:
        if (!g_cfg.fake_uname) break;
        ts->fix_kind = K_UNAME;
        ts->fix_buf = r.regs[0];
        need = 1;
        break;
    case K_GETCWD:
        ts->fix_kind = K_GETCWD;
        ts->fix_buf = r.regs[0];
        ts->fix_len = r.regs[1];
        need = 1;
        break;
    case K_SOCK: {
        int domain = (int)r.regs[sp->a1];
        int type   = (int)r.regs[sp->a1 + 1];
        int proto  = (int)r.regs[sp->a2];

        /* 审计 netlink：装成"这个内核没编审计"，shadow 会静默继续 */
        if (wsl1_is_audit_socket(domain, proto)) {
            r.regs[8] = (uint64_t)-1;  /* -> ENOSYS，出口再改成 -EAFNOSUPPORT */
            ts->fix_kind = K_SOCK;
            ts->fix_ret = -EAFNOSUPPORT;
            need = 1;
            {
                static int na;
                if (log_should(&na, 3, 200))
                    WLOG("审计 socket 按\"内核无审计\"处理（tid=%d，返回 EAFNOSUPPORT）", (int)tid);
            }
            break;
        }

        /*
         * 剩下这两种 app 沙箱一律拒绝（CAP_NET_RAW 不可得），改不了，
         * 但至少让日志说清楚——不然用户只会看到 ping/tcpdump "Operation
         * not permitted"，再去猜是不是翻译层坏了。
         */
        if (domain == 17 /* AF_PACKET */) {
            static int n1;
            if (log_should(&n1, 2, 500))
                WLOG("AF_PACKET socket 被 app 沙箱禁止：抓包类工具（tcpdump）用不了");
        } else if ((type & 0xf) == 3 /* SOCK_RAW */) {
            static int n2;
            if (log_should(&n2, 2, 500))
                WLOG("SOCK_RAW socket 被 app 沙箱禁止：raw socket（ping -I 之类）用不了");
        }
        break;
    }
    case K_SOFT0:
        /* 先让内核照常执行，出口再看它是不是被 capability 挡住的 */
        ts->fix_kind = K_SOFT0;
        ts->fix_buf = (sp->a1 == 1);      /* 是否连 ENOMEM 一起吞（mlock 家族） */
        ts->fix_len = (uintptr_t)nr;
        need = 1;
        break;
    case K_READLINK: {
        char lkp[WSL1_MAXPATH];
        pid_t xpid = 0;
        int is_exe = 0;

        if (r.regs[sp->a1] &&
            !wmem_readstr(tid, r.regs[sp->a1], lkp, sizeof(lkp)) &&
            proc_exe_target(lkp, &xpid))
            is_exe = 1;
        rewrite_path_arg(tid, &r, sp->a1);
        ts->fix_kind = K_READLINK;
        ts->fix_buf = r.regs[2];
        ts->fix_len = r.regs[3];
        if (is_exe) ts->fix_xpid = (xpid == 0) ? -1 : (int)xpid;
        need = 1;
        break;
    }
    default:
        break;
    }

    if (memcmp(orig.regs, r.regs, 9 * sizeof(uint64_t)) != 0) setregs(tid, &r);
    return need;
}

/*
 * link() 的复制替代。
 *
 * Android 的 app 沙箱不给 app_data_file 的 file:link 权限，link() 必然
 * EACCES。dpkg 用它给数据库做回滚副本（status -> status-old），所以必须
 * 有等价能力。这里把源文件内容复制到目标，权限位保持一致。
 *
 * 只处理"两个都是绝对路径、源是普通文件"的情况；其余原样返回错误，
 * 让调用方看到内核本来会给的 errno。
 */

/* ------------------------------------------------------------------
 * 复制版"硬链接"的 nlink 补偿
 *
 * 复制和硬链接在**内容**上等价，只有一处不同：nlink。
 * 平时没人看这个字段，但 shadow 的锁文件偏偏拿它当"我到底拿到锁没有"的
 * 判据（lib/commonio.c）：
 *
 *     open("/etc/group.28613", O_CREAT|O_TRUNC|O_WRONLY);  写进本进程 pid
 *     if (link("/etc/group.28613", "/etc/group.lock") == 0) {
 *         check_link_count("/etc/group.28613");   // stat 后要求 st_nlink == 2
 *         ...
 *     }
 *
 * 复制版返回 0，但 stat 出来 nlink 还是 1，于是 check_link_count 判定
 * "lock file already used (nlink: 1)"，groupadd 报 cannot lock /etc/group、
 * 退出码 10，dpkg 的 postinst 就停在 exit status 82。
 *
 * 所以这里把"由复制产生的链接"记下来，之后对这个源路径的 stat/statx
 * 在出口把 nlink 改成 2 —— 只改这一个字段，其它全是真的。表很小且只在
 * 发生过 link 回退后才非空，热路径上等于零开销。
 * ------------------------------------------------------------------ */
#define FAKE_NLINK_MAX 16
static char g_fakeN[FAKE_NLINK_MAX][WSL1_MAXPATH];
static int  g_fakeN_count;

/*
 * 只有"给锁文件做链接"才需要补 nlink。
 *
 * dpkg 也用 link（status -> status-old），但它只看 errno，不碰 nlink；
 * 把它一起塞进表里纯属噪音，而且会把表挤满。shadow 家族的锁目标一律叫
 * /etc/{passwd,group,shadow,gshadow,subuid,subgid}.lock，用后缀过滤足够准。
 */
static int link_is_lock_target(const char *newp)
{
    size_t n = strlen(newp);

    return n > 5 && !strcmp(newp + n - 5, ".lock");
}

static void fake_nlink_add(const char *p)
{
    int i;

    if (!p || !p[0]) return;
    for (i = 0; i < g_fakeN_count; i++)
        if (!strcmp(g_fakeN[i], p)) return;

    if (g_fakeN_count == FAKE_NLINK_MAX) {
        memmove(g_fakeN[0], g_fakeN[1],
                sizeof(g_fakeN[0]) * (FAKE_NLINK_MAX - 1));
        g_fakeN_count--;
    }
    snprintf(g_fakeN[g_fakeN_count], WSL1_MAXPATH, "%s", p);
    g_fakeN_count++;
}

static int fake_nlink_any(void)
{
    return g_fakeN_count > 0;
}

/*
 * 命中即消耗。
 *
 * shadow 拿了锁之后立刻 stat 一次（check_link_count），确认完就 unlink
 * 临时名 —— 也就是说每个表项**最多只该生效一次**。消耗掉之后表自然清空，
 * stat 这条最热的路径回到"一次整数比较"的开销。
 */
static int fake_nlink_take(const char *p)
{
    int i;

    if (g_fakeN_count == 0 || !p || !p[0]) return 0;
    for (i = 0; i < g_fakeN_count; i++) {
        if (strcmp(g_fakeN[i], p)) continue;
        memmove(g_fakeN[i], g_fakeN[i + 1],
                sizeof(g_fakeN[0]) * (size_t)(g_fakeN_count - i - 1));
        g_fakeN_count--;
        return 1;
    }
    return 0;
}

static int link_copy(const char *oldp, const char *newp)
{
    struct stat st;
    int in, out, rc = 0;
    char buf[65536];

    size_t rl = strlen(g_cfg.rootfs);

    /* 只处理 rootfs 里的绝对路径；宿主分区（/system 等）让原错误原样返回 */
    if (!oldp[0] || !newp[0]) return EOPNOTSUPP;
    if (oldp[0] != '/' || newp[0] != '/') return EOPNOTSUPP;
    if (rl == 0 || strncmp(oldp, g_cfg.rootfs, rl) || strncmp(newp, g_cfg.rootfs, rl))
        return EOPNOTSUPP;
    if (lstat(oldp, &st)) return errno;
    if (!S_ISREG(st.st_mode)) return EOPNOTSUPP;   /* 符号链接/目录/设备不复制 */

    in = open(oldp, O_RDONLY | O_CLOEXEC);
    if (in < 0) return errno;
    out = open(newp, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, st.st_mode & 07777);
    if (out < 0) {
        rc = errno;
        close(in);
        return rc;
    }

    for (;;) {
        ssize_t n = read(in, buf, sizeof(buf));
        ssize_t off = 0;

        if (n < 0) {
            if (errno == EINTR) continue;
            rc = errno;
            break;
        }
        if (n == 0) break;
        while (off < n) {
            ssize_t w = write(out, buf + off, (size_t)(n - off));
            if (w < 0) {
                if (errno == EINTR) continue;
                rc = errno;
                break;
            }
            off += w;
        }
        if (rc) break;
    }
    if (!rc && fchmod(out, st.st_mode & 07777)) rc = errno;
    close(in);
    if (close(out) && !rc) rc = errno;
    if (rc) unlink(newp);
    return rc;
}

static void exit_stop(pid_t tid, struct tstate *ts)
{
    struct wsl1_regs r;

    if (ts->fix_kind == K_NONE) return;
    if (getregs(tid, &r)) { ts->fix_kind = K_NONE; return; }

    switch (ts->fix_kind) {
    case K_DENY:
        r.regs[0] = (uint64_t)(-EACCES);
        setregs(tid, &r);
        break;
    case K_FAKE0:
    case K_GETUID:
    case K_SOCK:
        r.regs[0] = (uint64_t)ts->fix_ret;
        setregs(tid, &r);
        break;
    case K_LINK: {
        /*
         * 入口已经让内核做过一次。只有"沙箱不给 link"的那两种 errno 才
         * 用复制补；成功（0）或其它错误（ENOENT/EEXIST/EXDEV…）原样返回，
         * 免得把真正的失败伪装成成功。
         */
        long ret = (long)r.regs[0];
        char oldp[WSL1_MAXPATH], newp[WSL1_MAXPATH];
        int e;

        if (ret != -EACCES && ret != -EPERM) break;
        if (!ts->fix_buf || !ts->fix_len) break;
        if (wmem_readstr(tid, ts->fix_buf, oldp, sizeof(oldp))) break;
        if (wmem_readstr(tid, ts->fix_len, newp, sizeof(newp))) break;

        e = link_copy(oldp, newp);
        if (e == EOPNOTSUPP) break;    /* 复制不了：保持内核原来的 errno */
        {
            static int nlink;
            if (log_should(&nlink, 8, 200))
                WLOG("link 被沙箱拒绝（errno=%ld），改用复制: %s -> %s（%s）",
                     ret, oldp, newp, e ? strerror(e) : "成功");
        }
        if (e) {
            r.regs[0] = (uint64_t)(-e);
            setregs(tid, &r);
        } else {
            /*
             * 记下源路径：复制版没有把 nlink 变成 2，shadow 的锁文件
             * (link(prepare) 后 stat 要求 nlink==2) 会因为这点判"锁被占用"。
             * 之后对这个路径的 stat 在出口补上 nlink。
             */
            if (link_is_lock_target(newp)) fake_nlink_add(oldp);
            r.regs[0] = 0;
            setregs(tid, &r);
        }
        break;
    }
    case K_STATNLINK: {
        /*
         * 只改 nlink 这一个字段，其余全是内核给的真相。
         *   struct stat  (aarch64, asm-generic): st_nlink 在偏移 20
         *   struct statx                        : stx_nlink 在偏移 16
         * 调用失败时（ret != 0）什么都不做。
         */
        uint32_t two = 2;
        uintptr_t off;

        if ((long)r.regs[0] != 0 || !ts->fix_buf) break;
        off = ts->fix_len ? 16u : 20u;
        if (wmem_write(tid, ts->fix_buf + off, &two, sizeof(two))) {
            static int nw;
            if (log_should(&nw, 4, 500))
                WLOG("补 nlink 时写不进 tracee 的 statbuf（tid=%d）", (int)tid);
        }
        break;
    }
    case K_SOFT0: {
        /*
         * 只有"能力不足"才吞：真参数错误（EINVAL 等）照原样给，免得把
         * 程序自己的 bug 伪装成成功。mlock 家族再多吞一个 ENOMEM ——
         * 那是 RLIMIT_MEMLOCK 太小，而 Android 根本没有 swap。
         */
        long ret = (long)r.regs[0];
        int swallow = (ret == -EPERM || ret == -EACCES ||
                       (ret == -ENOMEM && ts->fix_buf));
        if (swallow) {
            static int ns;
            if (log_should(&ns, 4, 500))
                WLOG("能力不足的调用按成功处理：syscall %lu errno=%ld",
                     (unsigned long)ts->fix_len, -ret);
            r.regs[0] = 0;
            setregs(tid, &r);
        }
        break;
    }
    case K_UNAME: {
        if ((long)r.regs[0] != 0 || !ts->fix_buf) break;
        struct utsname u;
        memset(&u, 0, sizeof(u));
        snprintf(u.sysname, sizeof(u.sysname), "Linux");
        snprintf(u.nodename, sizeof(u.nodename), "auraasl");
        snprintf(u.release, sizeof(u.release), "6.8.0-auraasl-android");
        snprintf(u.version, sizeof(u.version), "#1 SMP Ubuntu 24.04 LTS (AuraASL)");
        snprintf(u.machine, sizeof(u.machine), "aarch64");
        snprintf(u.domainname, sizeof(u.domainname), "(none)");
        wmem_write(tid, ts->fix_buf, &u, sizeof(u));
        break;
    }
    case K_GETCWD: {
        long n = (long)r.regs[0];
        if (n <= 0 || !ts->fix_buf) break;
        char buf[WSL1_MAXPATH];
        if (n >= (long)sizeof(buf)) n = (long)sizeof(buf) - 1;
        if (wmem_read(tid, ts->fix_buf, buf, (size_t)n)) break;
        buf[n] = 0;
        size_t before = strlen(buf);
        wpath_detranslate(buf);
        size_t after = strlen(buf);
        if (after != before) {
            wmem_write(tid, ts->fix_buf, buf, after + 1);
            r.regs[0] = after + 1;
            setregs(tid, &r);
        }
        break;
    }
    case K_READLINK: {
        long n = (long)r.regs[0];

        if (ts->fix_xpid != 0 && ts->fix_buf && ts->fix_len > 0) {
            const char *ex = NULL;
            if (ts->fix_xpid < 0) ex = ts->exe;
            else {
                struct tstate *os = ts_get((pid_t)ts->fix_xpid, 0);
                if (os) ex = os->exe;
            }
            if (ex && ex[0]) {
                size_t cap = (size_t)ts->fix_len;
                size_t len = strlen(ex);
                if (len > cap) len = cap;
                if (!wmem_write(tid, ts->fix_buf, ex, len)) {
                    r.regs[0] = (uint64_t)len;
                    setregs(tid, &r);
                    break;
                }
            }
        }
        if (n <= 0 || !ts->fix_buf) break;
        char buf[WSL1_MAXPATH];
        if (n >= (long)sizeof(buf)) n = (long)sizeof(buf) - 1;
        if (wmem_read(tid, ts->fix_buf, buf, (size_t)n)) break;
        buf[n] = 0;
        size_t before = strlen(buf);
        wpath_detranslate(buf);
        size_t after = strlen(buf);
        if (after != before) {
            wmem_write(tid, ts->fix_buf, buf, after + 1);
            r.regs[0] = after;
            setregs(tid, &r);
        }
        break;
    }
    default:
        break;
    }
    ts->fix_kind = K_NONE;
    ts->fix_xpid = 0;
}

/* ---------------- 事件处理 ---------------- */

static void handle_event(pid_t tid, int event, struct tstate *ts)
{
    unsigned long msg = 0;

    switch (event) {
    case PTRACE_EVENT_CLONE:
    case PTRACE_EVENT_FORK:
    case PTRACE_EVENT_VFORK: {
        if (ptrace(PTRACE_GETEVENTMSG, tid, 0, &msg) == 0 && msg) {
            struct tstate *cs = ts_get((pid_t)msg, 1);
            if (cs) {
                cs->sess = ts ? ts->sess : -1;
                cs->stage = 0;
                cs->expect = 0;
                /* 1.39：若子任务已经自己先停过（SIGSTOP 比本条 CLONE 事件先到，
                 * 选项已在 handle_stop 开头装好），它就没有 attach 停在等我们了 */
                cs->newborn = cs->traced ? 0 : 1;
                /* 1.37：子进程 / 线程继承父进程的逻辑 exe（fork 后未 exec 前不变） */
                free(cs->exe);
                cs->exe = (ts && ts->exe) ? strdup(ts->exe) : NULL;
                free(cs->exe_pending);
                cs->exe_pending = NULL;
            }
        }
        break;
    }
    case PTRACE_EVENT_EXEC: {
        static int nexec;
        if (log_should(&nexec, 12, 60))
            WLOG("exec 完成 tid=%d（newborn=%d，等它的 attach SIGSTOP）",
                 (int)tid, ts ? ts->newborn : -1);
        /*
         * 1.37：exec 真正成功才把入口记下的逻辑 exe 换成新程序。exec 失败
         * 不会走到这个事件，旧 exe 保持不变（exe_pending 在下次 exec 入口清掉）。
         */
        if (ts) {
            if (!ts->exe_pending && ptrace(PTRACE_GETEVENTMSG, tid, 0, &msg) == 0
                && msg && (pid_t)msg != tid) {
                struct tstate *os = ts_get((pid_t)msg, 0);
                if (os && os != ts && os->exe_pending) {
                    ts->exe_pending = os->exe_pending;
                    os->exe_pending = NULL;
                }
            }
            if (ts->exe_pending) {
                free(ts->exe);
                ts->exe = ts->exe_pending;
                ts->exe_pending = NULL;
            }
        }
        /*
         * execve 的 syscall-exit 停并没有被 EXEC 事件停取代：事件解除后
         * 内核还会补一个 sig==SIGTRAP|0x80 的出口停（entry_stop 已经
         * 把 stage 置 1）。这里保持 stage=1 表示"还在等 execve 的出口停"；
         * 之后那次出口停按出口处理，状态自然回到 0。
         *
         * 以前这里把 stage 清 0 并以为下一个停点是入口，结果从 execve
         * 出口停开始全部入口/出口错位（全量 ptrace 模式下把下一个 syscall
         * 的 x0 踩坏）。现在全量分支优先用 PTRACE_GET_SYSCALL_INFO 判
         * 入口/出口，stage 只是老内核的退路，清 0 反而会让退路错位。
         */
        if (ts) {
            ts->stage = 1;
            ts->expect = 0;
            ts->fix_kind = K_NONE;
            /*
             * 注意：这里不要清 newborn。
             *
             * fork 出来 -> exec -> 内核在 exec 停点后还会补一个 attach 用的
             * SIGSTOP。原实现在这里把 newborn 清掉了，于是那个 SIGSTOP 落到
             * 下面"组停"分支、GETSIGINFO 又失败（attach 停没有 siginfo），
             * 结果就是"什么都不做，等 SIGCONT"——进程从此永久停在
             * ptrace-stop 上（state=t），而父进程一直在 wait4/select 上等它，
             * apt 就永远 0% [Working]。
             */
        }
        break;
    }
    default:
        break;
    }
}

/* ---------------- 停点分发 ---------------- */

/* 继续执行："不派发信号"的普通恢复 */
static void resume_cont(pid_t pid)
{
    ptrace(g_cfg.seccomp ? PTRACE_CONT : PTRACE_SYSCALL, pid, 0, 0);
}

/*
 * 全量 ptrace 模式下判定一个 (SIGTRAP|0x80) 停点是入口还是出口。
 *
 * 返回 1 = 识别成功（*is_exit 给出 0 入口 / 1 出口，
 * 成功时同时把 ts->stage 校准到对应状态）；
 * 返回 0 = 内核不支持（Linux < 5.3）或停点不是普通 syscall 停，
 * 调用方退回 ts->stage 交替计数。
 *
 * 为什么不能再用"入口/出口严格交替"假设：
 *   PTRACE_EVENT_EXEC 之后内核还会补一个 execve 自己的 syscall-exit 停
 *   （1.33 之前默认走 seccomp 模式，这条路径不产生 syscall 停，所以没暴露）。
 *   1.33 自检失败退回全量 ptrace 时，handle_event(EXEC) 把 stage 置 0，
 *   紧接着那个出口停被当成入口（紧接着又轮到入口当出口），从此该 tid
 *   的每次入口停都不翻译、每次出口停反而跑 entry_stop —— 延迟的
 *   exit_stop（如 K_GETUID）把下一个 syscall 的 x0 直接改成 0 或返回长度，
 *   参数（fd/dirfd/指针）被踩坏，bash 就在这时起不来。
 *   PTRACE_GET_SYSCALL_INFO 由内核直接报 op，任何信号/事件/重启都不会错位。
 */
static int syscall_stop_is_exit(pid_t pid, struct tstate *ts, int *is_exit)
{
    struct ptrace_syscall_info si;

    memset(&si, 0, sizeof(si));
    if (ptrace(PTRACE_GET_SYSCALL_INFO, pid, (void *)sizeof(si), &si) < 0)
        return 0;
    if (si.op == PTRACE_SYSCALL_INFO_ENTRY) {
        *is_exit = 0;
        ts->stage = 1;
        return 1;
    }
    if (si.op == PTRACE_SYSCALL_INFO_EXIT) {
        *is_exit = 1;
        ts->stage = 0;
        return 1;
    }
    return 0;
}

/*
 * ---------------- 应用层 seccomp 的 SIGSYS 兜底 ----------------
 *
 * 这是"内核已连接、终端却一个字节都没有"的真正死因。
 *
 * Android 的每一个 app 进程在 zygote 里就被装了一层 seccomp 白名单：
 * 名单内的 syscall 放行，名单外的直接 SECCOMP_RET_TRAP —— 也就是给进程
 * 发一个 SIGSYS，默认动作是"终止 + core dump"。
 * 过滤器是叠加的，而且"最严格的那条生效"，所以我们自己的 RET_TRACE
 * 根本没机会看到这些 syscall，它们只会以 SIGSYS 信号停点出现在 tracer 面前。
 *
 * Ubuntu 24.04 的 glibc（2.39）一启动就要调 rseq 和 set_robust_list，
 * 这两个恰好都在 Android 的黑名单里；紧接着 locale/正则还会碰 faccessat2
 * 和 openat2。于是就出现了日志里的那一幕：
 *   exec 完成 tid=849
 *   （5 毫秒后）会话 1 的进程 849 被信号 31 终止
 * 31 就是 SIGSYS，进程连一行提示都来不及输出。
 *
 * 处理方式和 proot 一样：接管这个停点，把返回值改成 -ENOSYS 让 glibc
 * 走它自己的降级分支，然后吞掉信号继续跑。
 * 对 mount/chroot/setuid 这类我们本来就打算"假装成功"的调用，
 * 直接按假 root 返回 0。
 */
static long g_sigsys_hits;

static int handle_sigsys(pid_t pid, struct tstate *ts)
{
    siginfo_t si;
    struct wsl1_regs r;
    const struct spec *sp;
    long nr;

    memset(&si, 0, sizeof(si));
    if (ptrace(PTRACE_GETSIGINFO, pid, 0, &si)) return 0;
    if (si.si_code != SYS_SECCOMP) return 0;      /* kill()/raise() 来的 SIGSYS 不归我们管 */
    if (getregs(pid, &r)) return 0;

    nr = (long)r.regs[8];                          /* 被拦下的 syscall 号还在 x8 */
    sp = spec_lookup(nr);

    r.regs[0] = (uint64_t)(long)(-ENOSYS);
    if (sp && sp->kind == K_FAKE0 && g_cfg.fake_root)
        r.regs[0] = 0;                             /* mount/chroot/setuid：假装成功 */
    setregs(pid, &r);

    if (ts) {
        ts->stage = 0;
        ts->expect = 0;
        ts->fix_kind = K_NONE;
        ts->fix_xpid = 0;
    }
    /* 只打前若干条：glibc 每个线程都会碰一次，刷屏没有意义 */
    if (g_sigsys_hits < 8)
        WLOG("syscall %ld 被应用层 seccomp 拦下 -> 按 %s 放行",
             nr, (sp && sp->kind == K_FAKE0 && g_cfg.fake_root) ? "成功" : "ENOSYS");
    g_sigsys_hits++;

    ptrace(PTRACE_CONT, pid, 0, 0);
    return 1;
}

/*
 * 1.39：新 tracee 的选项必须"第一次见到它就装上"。
 *
 * 背景（真机 + 模拟器都复现）：PTRACE_O_TRACECLONE/FORK 自动带出来的
 * 子任务，在 tracer 这边会收到"父任务的 CLONE 事件"和"子任务自己的
 * attach SIGSTOP 停点"两样东西。以前只在 CLONE 事件里把子任务标成
 * newborn，等它的 SIGSTOP 来了再在该分支里 SETOPTIONS。可是这两样
 * 到达顺序并不保证：
 *
 *   - Electron / Node 启动时一次 clone 四五个 libuv 线程，子任务的
 *     SIGSTOP 经常先被 wait 到，CLONE 事件还没处理。这时 tstate 里
 *     newborn=0，落入"fresh"兜底分支，被直接 resume_cont 放走——
 *     PTRACE_O_TRACESECCOMP 从未装上！
 *   - 没有 TRACESECCOMP 的 tracee，seccomp 过滤器里的
 *     SECCOMP_RET_TRACE 不会变成停点（内核按"没人要"处理），于是它的
 *     openat/readlink/stat 全部按真实根执行：/usr/share/code/... 这种
 *     guest 路径找不到 → ENOENT。Node 读 nls.messages.json 失败
 *     → _VSCODE_NLS_MESSAGES 没设 → !!! NLS MISSING: 4977 !!!。
 *     更糟的是这种线程之后照样跑，只是所有路径翻译都失效。
 *
 * 修法：tstate 记 traced 标志；任何 tid 在分发第一个停点之前，只要
 * traced==0，就先把选项装上（PTRACE_SETOPTIONS 幂等）。attach 用的
 * SIGSTOP 顺手吞掉放行；其它停点（应用层 SIGSYS 等）装完选项后按
 * 原逻辑继续处理，不改变语义。
 */
static void apply_trace_options(pid_t pid, struct tstate *ts)
{
    long opts = PTRACE_O_TRACESYSGOOD | PTRACE_O_TRACECLONE | PTRACE_O_TRACEFORK
              | PTRACE_O_TRACEVFORK | PTRACE_O_TRACEEXEC | PTRACE_O_EXITKILL;

    if (g_cfg.seccomp) opts |= PTRACE_O_TRACESECCOMP;
    if (ptrace(PTRACE_SETOPTIONS, pid, 0, (void *)opts)) {
        static int nerr;
        if (log_should(&nerr, 5, 100))
            WERR("new tracee SETOPTIONS 失败 tid=%d: %s", (int)pid, strerror(errno));
        return;
    }
    if (ts) ts->traced = 1;
}

/* 供 session.c 在 spawn 的根进程 SETOPTIONS 成功后调用 */
void wsl1_mark_traced(pid_t tid)
{
    struct tstate *ts = ts_get(tid, 1);
    if (ts) ts->traced = 1;
}

static void handle_stop(pid_t pid, int status)
{
    struct tstate *ts;

    g_stat_stops++;

    if (WIFEXITED(status) || WIFSIGNALED(status)) {
        struct tstate *dead = ts_get(pid, 0);
        if (dead && dead->sess >= 0) {
            static int nexit;
            if (WIFEXITED(status)) {
                if (log_should(&nexit, 20, 100))
                    WLOG("会话 %d 的进程 %d 退出，code=%d", dead->sess, (int)pid, WEXITSTATUS(status));
            } else {
                int s = WTERMSIG(status);
                /* 带上信号名，用户在终端里截一张图就能看出是哪一类问题 */
                if (log_should(&nexit, 20, 100))
                    WERR("会话 %d 的进程 %d 被信号 %d (%s) 终止%s",
                         dead->sess, (int)pid, s, strsignal(s),
                         s == SIGSYS ? "：SIGSYS = 有系统调用被 seccomp 拦下" : "");
            }
        }
        ts_drop(pid);
        return;
    }
    if (!WIFSTOPPED(status)) return;

    ts = ts_get(pid, 1);
    if (!ts) {
        /*
         * 线程表满了（4096 个 tid）。这种情况下宁可"这一次不做翻译"，
         * 也绝不能把进程留在 ptrace 停点上 —— 停住一个 tracee，它的父进程
         * 就会永远等在 wait4 上，终端表现就是"什么都没发生"。
         */
        static int nfull;
        if (log_should(&nfull, 3, 500))
            WERR("线程表已满，tid=%d 的这次停点不做翻译，直接放行", (int)pid);
        resume_cont(pid);
        return;
    }

    /*
     * 头一回见到的 tid：sess 还是 -1（还没被 handle_event 继承）、也不是
     * 已登记的 newborn。这种多半是 GETEVENTMSG 没拿到、我们漏登记的
     * 自动 attach 任务，它的第一个 SIGSTOP 同样不能当组停处理。
     * 根进程的 sess 在 spawn 时就设好了，不会误判。
     */
    int fresh = (ts->sess < 0 && !ts->newborn);

    int sig = WSTOPSIG(status);
    int event = (unsigned)status >> 16;

    /*
     * 1.39：第一次见到的 tracee，先补装选项再谈别的。
     * 放在所有停点分支之前：CLONE 事件与子任务 SIGSTOP 的到达顺序
     * 不保证，等 CLONE 事件才装选项会漏（见 apply_trace_options 注释）。
     * 这里只认 SIGSTOP=attach 停并吞掉放行；其它停点补完选项继续往下。
     */
    if (!ts->traced) {
        apply_trace_options(pid, ts);
        if (sig == SIGSTOP) {
            ts->newborn = 0;
            ts->stage = 0;
            ts->expect = 0;
            ts->fix_kind = K_NONE;
            resume_cont(pid);
            return;
        }
    }

    /* --- ptrace 事件停 --- */
    if (sig == SIGTRAP && event) {
        handle_event(pid, event, ts);
        if (event == PTRACE_EVENT_SECCOMP) {
            int need = entry_stop(pid, ts);
            ts->expect = need;
            ptrace(need ? PTRACE_SYSCALL : PTRACE_CONT, pid, 0, 0);
        } else {
            resume_cont(pid);
        }
        return;
    }

    /* --- syscall 停 --- */
    if (sig == (SIGTRAP | 0x80)) {
        if (g_cfg.seccomp) {
            /*
             * seccomp 模式下入口停是 PTRACE_EVENT_SECCOMP，这里只可能是
             * 我们主动要的出口停（need == 1）。其它零星的 SYSCALL 停
             * （比如组停恢复后内核补报的一次）直接放行。
             */
            if (ts->expect) {
                ts->expect = 0;
                exit_stop(pid, ts);
            }
            ptrace(PTRACE_CONT, pid, 0, 0);
        } else {
            int is_exit = 0;

            if (!syscall_stop_is_exit(pid, ts, &is_exit)) {
                /* 老内核没有 GET_SYSCALL_INFO：退回交替计数 */
                if (ts->stage == 0) { ts->stage = 1; is_exit = 0; }
                else { ts->stage = 0; is_exit = 1; }
            }
            if (!is_exit) entry_stop(pid, ts);
            else exit_stop(pid, ts);
            ptrace(PTRACE_SYSCALL, pid, 0, 0);
        }
        return;
    }

    /* --- 自动 attach 停：新 fork 出来的任务，永远不要把 SIGSTOP 投给它 --- */
    if (ts->newborn) {
        /*
         * ptrace 选项不会被自动 attach 的任务继承：不在这里重设的话，
         * 子进程既没有 TRACESYSGOOD（syscall 停认不出来），也没有
         * TRACESECCOMP（filter 里的 RET_TRACE 会直接变成 ENOSYS）。
         * 结果就是 ls/cat 这类命令全部失败。
         */
        if (!ts->traced) apply_trace_options(pid, ts);
        /*
         * 正常情况下第一个停点就是 attach 用的 SIGSTOP（吞掉，不投递）。
         * 但线程一出生就可能先撞上应用层 seccomp 的 SIGSYS（glibc 的
         * set_robust_list/rseq），也可能先来 exec 事件停。
         *
         * 关键：newborn 只能在这个 SIGSTOP 上清掉。之前"先清再判断"的写法
         * 一旦遇到"先 SIGSYS/exec、后 SIGSTOP"的次序，SIGSTOP 就会被当成
         * 真正的组停而永久挂住进程（state=t，父进程在 wait4 上等死）。
         */
        ts->stage = 0;
        ts->expect = 0;
        if (sig == SIGSTOP) {
            static int nnb;
            ts->newborn = 0;
            ts->fix_kind = K_NONE;
            resume_cont(pid);
            if (log_should(&nnb, 12, 60))
                WLOG("新任务 tid=%d 接管完成，attach SIGSTOP 已吞掉放行", (int)pid);
            return;
        }
        /* 不是 SIGSTOP：保留 newborn 继续等那个 attach 停，当前停点照常处理 */
    }

    /* --- 应用层 seccomp 的 SIGSYS：改成 -ENOSYS 并吞掉信号 --- */
    if (sig == SIGSYS && handle_sigsys(pid, ts)) return;


    /* --- 组停（Ctrl-Z / SIGTTIN / SIGTTOU）：保持停止，等 SIGCONT --- */
    if (sig == SIGSTOP || sig == SIGTSTP || sig == SIGTTIN || sig == SIGTTOU) {
        siginfo_t si;
        if (ptrace(PTRACE_GETSIGINFO, pid, 0, &si) < 0) {
            /*
             * attach 用的 SIGSTOP 同样没有 siginfo。它和真正的组停长得一样，
             * 区别只在"这个 tid 是不是刚被我们接管"：newborn（CLONE/FORK
             * 事件登记过）或 fresh（事件消息没拿到、头一回见）。这两种情况
             * 必须放行，否则新进程一出生就永久停在 ptrace-stop 上。
             */
            if (sig == SIGSTOP && (ts->newborn || fresh)) {
                if (!ts->traced) apply_trace_options(pid, ts);
                ts->newborn = 0;
                ts->stage = 0;
                ts->expect = 0;
                ts->fix_kind = K_NONE;
                resume_cont(pid);
                return;
            }
            /*
             * 没有 siginfo = 内核发起的 group-stop。
             * 这里千万不能再调 PTRACE_*：任何继续请求都会取消这次停止，
             * Ctrl-Z 就白按了。什么都不做，等 SIGCONT 让内核自己恢复
             * （legacy ptrace 下 SIGCONT 恢复 group-stop 不会通知 tracer，
             *  但下一次 syscall 停点会正常回来）。
             */
            ts->stage = 0;
            ts->expect = 0;
            ts->fix_kind = K_NONE;
            WDBG("group-stop tid=%d sig=%d，保持停止", (int)pid, sig);
            return;
        }
    }

    /* --- 普通信号投递 --- */
    if (g_cfg.seccomp)
        ptrace(PTRACE_CONT, pid, 0, (void *)(long)sig);
    else
        ptrace(PTRACE_SYSCALL, pid, 0, (void *)(long)sig);
}

/* ---------------- seccomp 过滤 ---------------- */

static int g_seccomp_probe = -1;

void wsl1_seccomp_disable(void)
{
    g_seccomp_probe = 0;
}

int wsl1_seccomp_ok(void)
{
    char prop[PROP_VALUE_MAX] = { 0 };

    if (g_seccomp_probe >= 0) return g_seccomp_probe;

    /* 逃生舱：adb shell setprop debug.auraasl.seccomp 0 可强制退回全量 ptrace */
    if (__system_property_get("debug.auraasl.seccomp", prop) > 0 && prop[0] == '0') {
        WERR("debug.auraasl.seccomp=0，使用全量 ptrace 模式");
        g_seccomp_probe = 0;
        return 0;
    }

    pid_t p = fork();
    if (p == 0) {
        struct sock_filter f[1];
        struct sock_fprog prog;
        f[0] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
        prog.len = 1;
        prog.filter = f;
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) _exit(1);
        if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog)) _exit(1);
        _exit(0);
    }
    if (p < 0) { g_seccomp_probe = 0; return 0; }

    int st = 0;
    while (waitpid(p, &st, 0) < 0 && errno == EINTR) {}
    g_seccomp_probe = (WIFEXITED(st) && WEXITSTATUS(st) == 0) ? 1 : 0;
    if (!g_seccomp_probe) WERR("seccomp 不可用，退回全量 ptrace 模式");
    else WLOG("seccomp 可用，只拦截翻译表里的 syscall");
    return g_seccomp_probe;
}

/*
 * 把翻译表翻译成 seccomp 规则（1.32 / 1.33）：
 *   - K_FAKE0：mount/chroot/setuid/chown 家族 —— 语义就是"丢弃这次调用、
 *     返回 0"，直接用 SECCOMP_RET_ERRNO|0 让内核返回 0，零停点。
 *   - K_GETUID：fake_root 打开时 getuid/geteuid/getgid/getegid 返回 0，
 *     同样内核直接返回；fake_root 关闭时直接 ALLOW（本来也不用停）。
 *   - K_UNAME：fake_uname 关闭时同样 ALLOW。
 *   - K_SOCK：只有 socket(AF_NETLINK, *, NETLINK_AUDIT) 需要按"内核无审计"
 *     返回 EAFNOSUPPORT（97），由过滤器直接回；其余 socket 一律 ALLOW，
 *     不再为普通的 socket() 付出一个 ptrace 停点。
 *   - K_MKNOD：字符/块设备节点一直是"假成功返回 0"，直接由过滤器回 0；
 *     其余 mknodat（普通文件/FIFO/符号链接…）仍 TRACE 走路径翻译。
 *   - 其余一律 SECCOMP_RET_TRACE，交给监管线程翻译。
 *
 * g_by_nr 是 spec_init() 建的表（已经在监管线程里初始化过），按它取
 * 条目自然就去掉了重复号（保留先登记的那条，与热路径查表一致）。
 */
static int build_seccomp_entries(struct wsf_entry *ents, int max)
{
    int n = 0;

    for (int i = 0; g_spec[i].kind != K_NONE && n < max; i++) {
        long nr = g_spec[i].nr;
        struct wsf_entry *e;

        if (nr <= 0 || nr >= SPEC_MAX) continue;
        if (g_by_nr[nr] != &g_spec[i]) continue;

        e = &ents[n];
        memset(e, 0, sizeof(*e));
        e->nr = nr;

        switch (g_spec[i].kind) {
        case K_FAKE0:
            e->action = WSF_ERRNO0;
            break;
        case K_GETUID:
            e->action = g_cfg.fake_root ? WSF_ERRNO0 : WSF_ALLOW;
            break;
        case K_UNAME:
            e->action = g_cfg.fake_uname ? WSF_TRACE : WSF_ALLOW;
            break;
        case K_SOCK:
            e->action = WSF_ERRNO;
            e->data = EAFNOSUPPORT;
            e->gate = WSF_GATE_ARG2;
            e->gate_arg = g_spec[i].a1;          /* domain：socket 的下标 0 */
            e->gate_mask = 0xffffffffu;
            e->gate_val = (uint32_t)WSL1_AF_NETLINK;
            e->gate2_arg = g_spec[i].a2;         /* protocol：下标 2 */
            e->gate2_mask = 0xffffffffu;
            e->gate2_val = (uint32_t)WSL1_NETLINK_AUDIT;
            e->else_action = WSF_ELSE_ALLOW;
            break;
        case K_MKNOD:
            /*
             * mode 紧跟在 path 后面（mknodat 的 a1=1 是路径 → mode 下标 2）。
             * 设备节点 = (mode & S_IFMT) ∈ {S_IFCHR(0x2000), S_IFBLK(0x6000)}，
             * 用两条与比较表达：(mode & 0x9000)==0 且 (mode & 0x2000)==0x2000。
             * 验证：CHR 0x2000 ✓、BLK 0x6000 ✓；DIR 0x4000 第二条不过；
             *       LNK 0xA000 第一条不过；REG 0x8000 第一条不过；FIFO 0x1000 第一条不过。
             */
            e->action = WSF_ERRNO0;
            e->gate = WSF_GATE_ARG2;
            e->gate_arg = g_spec[i].a1 + 1;
            e->gate_mask = 0x9000u;
            e->gate_val = 0;
            e->gate2_arg = e->gate_arg;
            e->gate2_mask = 0x2000u;
            e->gate2_val = 0x2000u;
            e->else_action = WSF_ELSE_TRACE;
            break;
        default:
            e->action = WSF_TRACE;
            break;
        }
        n++;
    }
    return n;
}

static uint32_t wsf_ret_of(int action, int data)
{
    switch (action) {
    case WSF_TRACE:  return SECCOMP_RET_TRACE;
    case WSF_ALLOW:  return SECCOMP_RET_ALLOW;
    case WSF_ERRNO0: return SECCOMP_RET_ERRNO | 0u;
    case WSF_ERRNO:  return SECCOMP_RET_ERRNO | ((uint32_t)data & 0xffffu);
    default:         return SECCOMP_RET_KILL_PROCESS;
    }
}

/*
 * 监管线程启动时自检生成的过滤器（1.33）。
 *
 * 判定树/门控是生成的，偏移算错不会报错，只会静默把某条 syscall 变成
 * ALLOW 或 TRACE。这里在装进会话之前先用内置解释器把每条规则（含门控的
 * 命中/未命中两侧）和 0..511 的未登记号都过一遍；失败就退回全量 ptrace。
 * 只在开会话时跑一次，耗时微秒级。顺便把规则数与指令数写进日志，方便
 * 对照版本。
 */
static void seccomp_audit(void)
{
    struct sock_filter f[WSL1_SECCOMP_MAX_INSNS];
    struct wsf_entry ents[WSL1_SECCOMP_MAX_ENTRIES];
    unsigned char listed[SPEC_MAX];
    int n, k, bad = -1;

    if (!g_cfg.seccomp) return;

    n = build_seccomp_entries(ents, WSL1_SECCOMP_MAX_ENTRIES);
    k = wsl1_seccomp_build(ents, n, (uint32_t)AUDIT_ARCH_AARCH64, f,
                           (int)(sizeof(f) / sizeof(f[0])));
    if (k < 0) {
        WERR("seccomp 过滤器生成失败（规则 %d 条），退回全量 ptrace", n);
        g_cfg.seccomp = 0;
        wsl1_seccomp_disable();
        return;
    }

    memset(listed, 0, sizeof(listed));
    for (int i = 0; i < n; i++) {
        uint32_t args[6] = { 0, 0, 0, 0, 0, 0 };
        uint32_t want = wsf_ret_of(ents[i].action, ents[i].data);

        if (ents[i].nr > 0 && ents[i].nr < SPEC_MAX) listed[ents[i].nr] = 1;
        if (ents[i].gate != WSF_GATE_NONE) {
            int a = ents[i].gate_arg;
            args[a] = ents[i].gate_val & ents[i].gate_mask;
            if (ents[i].gate == WSF_GATE_ARG2) {
                int b = ents[i].gate2_arg;
                args[b] |= ents[i].gate2_val & ents[i].gate2_mask;
            }
        }
        if (wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, (int)ents[i].nr, args) != want) {
            bad = i;
            break;
        }
        if (ents[i].gate != WSF_GATE_NONE) {
            /* 全 0 参数：门控不命中时应给出 else 动作（若恰好命中则按命中算） */
            int zero_match = (ents[i].gate_val == 0);
            if (ents[i].gate == WSF_GATE_ARG2) zero_match = zero_match && (ents[i].gate2_val == 0);
            uint32_t zargs[6] = { 0, 0, 0, 0, 0, 0 };
            uint32_t zwant = zero_match ? want :
                (ents[i].else_action == WSF_ELSE_TRACE ? SECCOMP_RET_TRACE : SECCOMP_RET_ALLOW);
            if (wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, (int)ents[i].nr, zargs) != zwant) {
                bad = i;
                break;
            }
        }
    }
    if (bad < 0) {
        for (int nr = 0; nr < SPEC_MAX; nr++) {
            if (listed[nr]) continue;
            if (wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, nr, NULL) != SECCOMP_RET_ALLOW) {
                bad = nr;
                break;
            }
        }
    }
    if (bad >= 0) {
        WERR("seccomp 过滤器自检失败（条目 %d），退回全量 ptrace", bad);
        g_cfg.seccomp = 0;
        wsl1_seccomp_disable();
        return;
    }
    if (wsl1_seccomp_eval(f, k, AUDIT_ARCH_X86_64, 56, NULL) != SECCOMP_RET_KILL_PROCESS) {
        WERR("seccomp 过滤器架构检查异常，退回全量 ptrace");
        g_cfg.seccomp = 0;
        wsl1_seccomp_disable();
        return;
    }
    WLOG("seccomp 过滤器自检通过：%d 条规则，%d 条 BPF 指令", n, k);
}

int wsl1_install_seccomp(void)
{
    struct sock_filter f[WSL1_SECCOMP_MAX_INSNS];
    struct wsf_entry ents[WSL1_SECCOMP_MAX_ENTRIES];
    struct sock_fprog prog;
    int n, k;

    n = build_seccomp_entries(ents, WSL1_SECCOMP_MAX_ENTRIES);
    k = wsl1_seccomp_build(ents, n, (uint32_t)AUDIT_ARCH_AARCH64, f,
                           (int)(sizeof(f) / sizeof(f[0])));
    if (k < 0) return -1;

    prog.len = (unsigned short)k;
    prog.filter = f;

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) return -1;
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog)) return -1;
    /*
     * 这里是 fork 出来的子进程：只做 async-signal-safe 的事。
     * 日志一律交给父进程打，__android_log_print 可能在 fork 瞬间撞上
     * 其它线程持有的锁，表现是子进程挂死在 exec 之前。
     */
    return 0;
}

/* ---------------- 等待 / 唤醒 + spawn 队列 ---------------- */

static pthread_mutex_t g_q_lock = PTHREAD_MUTEX_INITIALIZER;
static struct wsl1_spawn *g_q_head, *g_q_tail;
static int g_wake[2] = { -1, -1 };
static volatile int g_running = 0;
static pthread_t g_sup_thread;
static pthread_once_t g_once = PTHREAD_ONCE_INIT;

static void drain_fd(int fd)
{
    char b[256];
    while (read(fd, b, sizeof(b)) > 0) {}
}

/*
 * SIGCHLD 只用来"戳一下"监管线程。
 *
 * 不能用 signalfd：它要求 SIGCHLD 在进程的每个线程里都被阻塞，
 * 而 ART 进程里一堆 Java 线程都没阻塞 —— 内核把信号投给它们之后
 * 默认动作是忽略，signalfd 永远收不到。旧版就死在这里：子进程停在
 * 第一个 syscall 上没人恢复，终端一片空白。
 *
 * 改成"谁收到都往管道写一个字节"：write 是 async-signal-safe 的，
 * 且与收到信号的线程无关，监管线程 poll 管道就一定会醒。
 */
static void sigchld_poke(int sig)
{
    (void)sig;
    if (g_wake[1] >= 0) {
        char c = 1;
        ssize_t n = write(g_wake[1], &c, 1);
        (void)n;
    }
}

static void run_spawn_queue(void)
{
    pthread_mutex_lock(&g_q_lock);
    struct wsl1_spawn *q = g_q_head;
    g_q_head = g_q_tail = NULL;
    pthread_mutex_unlock(&g_q_lock);

    while (q) {
        struct wsl1_spawn *next = q->next;
        q->next = NULL;
        q->id = session_do_spawn(q);

        pthread_mutex_lock(&q->mtx);
        q->done = 1;
        pthread_cond_signal(&q->cv);
        pthread_mutex_unlock(&q->mtx);

        q = next;
    }
}

/* ---------------- 卡住现场转储 ---------------- */

/*
 * 用户看到的现象永远一样：「输出停了」。
 * 但停下来的原因只有两类，而且两类都表现为「停点/秒 = 0」：
 *
 *   1) 访客进程阻塞在内核里（等网络数据、等锁、等子进程）——
 *      这些 syscall（read/poll/futex/wait4）本来就不在翻译表里；
 *   2) 访客进程被停住（作业控制，或者我们漏了一次 resume）——
 *      停住的进程当然也不会产生停点。
 *
 * 光看「0 停点」分不出是哪一类，所以直接读内核视角的现场：
 *   state   —— R/S/D/T/t/Z，T 就是被信号停住（这一条最能定性）
 *   wchan   —— 内核里睡在哪个函数，sk_wait_data = 等 socket 数据，
 *              do_wait = 等子进程，futex_wait = 等锁
 *   syscall —— 当前停在哪个系统调用上（号 + 名字 + 第一个参数）
 *
 * 只在「3 秒内一个停点都没有」时读一次，一次读几个小文件，
 * 对正常路径零开销。
 */
static const char *sys_name(long nr)
{
    switch (nr) {
    case 63:  return "read";
    case 64:  return "write";
    case 65:  return "readv";
    case 66:  return "writev";
    case 67:  return "pread64";
    case 68:  return "pwrite64";
    case 56:  return "openat";
    case 57:  return "close";
    case 62:  return "lseek";
    case 79:  return "newfstatat";
    case 80:  return "fstat";
    case 61:  return "getdents64";
    case 25:  return "fcntl";
    case 29:  return "ioctl";
    case 73:  return "ppoll";
    case 72:  return "pselect6";
    case 22:  return "epoll_pwait";
    case 98:  return "futex";
    case 101: return "nanosleep";
    case 115: return "clock_nanosleep";
    case 260: return "wait4";
    case 95:  return "waitid";
    case 198: return "socket";
    case 203: return "connect";
    case 206: return "sendto";
    case 207: return "recvfrom";
    case 212: return "recvmsg";
    case 211: return "sendmsg";
    case 221: return "execve";
    case 220: return "clone";
    case 435: return "clone3";
    case 129: return "kill";
    case 131: return "tgkill";
    case 82:  return "fsync";
    case 83:  return "fdatasync";
    case 32:  return "flock";
    case 78:  return "readlinkat";
    case 35:  return "unlinkat";
    case 38:  return "renameat";
    case 276: return "renameat2";
    case 17:  return "getcwd";
    case 49:  return "chdir";
    case 167: return "prctl";
    case 278: return "getrandom";
    case 128: return "restart_syscall";
    default:  return "?";
    }
}

static int read_small(const char *path, char *buf, size_t cap)
{
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, buf, cap - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = 0;
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == ' ')) buf[--n] = 0;
    return (int)n;
}

struct taskinfo {
    pid_t tid;
    pid_t tgid;         /* 线程组 id：tid==tgid 才是进程主线程 */
    int   sess;
    int   threads;      /* /proc/<tid>/status 的 Threads */
    char  comm[40];
    char  state;
    char  wchan[48];
    char  sys[72];      /* 原样：futex(98) arg0=5 / 运行中 */
    char  sname[28];    /* 只看名字：futex / 运行中 —— 给线程组汇总用 */
    unsigned long long utime, stime;   /* clock ticks (100Hz) */
    char  fds[80];      /* 0/1/2 指向哪里：确认 shell 的 stdout 还是那个 pts */
    /*
     * TracerPid：0 = 这个进程已经不在 ptrace 手下了。
     *
     * 这是"进程在跑、我们却一个停点都收不到"的判决性证据：
     * 如果 tracer=0，说明 trace 关系在中途丢了，我们看到的"安静"根本不是
     * 它在等键盘，而是它已经脱离了我们 —— 那才需要去查 exec/事件处理。
     */
    int   tracer;
    /* fd0 的真身（rdev+ino）：和 master 的 pts 对照，判断是不是同一个终端 */
    unsigned fd0_major, fd0_minor;
    unsigned long long fd0_ino;
};

/*
 * 发现"有人在 ptrace 停点上没人管"就放行。
 *
 * 双保险：newborn/fresh 的修复解决的是已知的漏 resume 路径，这里解决的是
 * 还没想到的。判据是 /proc/<tid>/stat 的状态字母：小写 t 是 tracing stop
 * （只有 tracer 能放它走，我们不放就永远是死的），大写 T 是作业控制组停
 * （Ctrl-Z，必须保持）。放行前把状态机归零，宁可丢一次返回值修正，
 * 也不能让整个会话挂死。
 */
static int rescue_paused(void)
{
    char path[64], buf[256];
    int saved = 0;

    for (int i = 0; i < g_ts_hi; i++) {
        struct tstate *r = &g_tids[i];
        if (!r->tid) continue;

        snprintf(path, sizeof(path), "/proc/%d/stat", (int)r->tid);
        if (read_small(path, buf, sizeof(buf)) <= 0) continue;
        char *p = strrchr(buf, ')');
        if (!p || p[1] != ' ' || p[2] != 't') continue;   /* 只要小写 t */

        if (!r->traced) apply_trace_options(r->tid, r);
        r->stage = 0;
        r->expect = 0;
        r->newborn = 0;
        r->fix_kind = K_NONE;
        resume_cont(r->tid);
        WLOG("现场：tid=%d 停在 ptrace 停点上没人恢复（state=t），已自动放行", (int)r->tid);
        saved++;
    }
    return saved;
}

static void probe_task(pid_t tid, int sess, struct taskinfo *ti)
{
    char path[64], buf[256];

    ti->tid = tid;
    ti->tgid = tid;
    ti->sess = sess;
    ti->threads = 1;
    ti->utime = ti->stime = 0;
    ti->state = '?';
    ti->tracer = -1;
    ti->fd0_major = ti->fd0_minor = 0;
    ti->fd0_ino = 0;
    snprintf(ti->comm, sizeof(ti->comm), "?");
    snprintf(ti->wchan, sizeof(ti->wchan), "-");
    snprintf(ti->sys, sizeof(ti->sys), "-");
    snprintf(ti->sname, sizeof(ti->sname), "?");
    snprintf(ti->fds, sizeof(ti->fds), "-");

    /* TracerPid：确认它还归我们管（0 = trace 丢了）；顺带拿 Tgid/Threads */
    {
        char sbuf[1024];
        snprintf(path, sizeof(path), "/proc/%d/status", (int)tid);
        if (read_small(path, sbuf, sizeof(sbuf)) > 0) {
            char *p = strstr(sbuf, "TracerPid:");
            if (p) ti->tracer = (int)strtol(p + 10, NULL, 10);
            p = strstr(sbuf, "Tgid:");
            if (p) ti->tgid = (pid_t)strtol(p + 5, NULL, 10);
            p = strstr(sbuf, "Threads:");
            if (p) ti->threads = (int)strtol(p + 8, NULL, 10);
        }
    }

    /* fd0 的真身：和 master 的 pts 比 rdev/ino，能判定"读的是不是同一个终端" */
    {
        struct stat stt;
        char lp[64];
        snprintf(lp, sizeof(lp), "/proc/%d/fd/0", (int)tid);
        if (stat(lp, &stt) == 0) {
            ti->fd0_major = (unsigned)((stt.st_rdev >> 8) & 0xfff);
            ti->fd0_minor = (unsigned)(stt.st_rdev & 0xff);
            ti->fd0_ino = (unsigned long long)stt.st_ino;
        }
    }

    snprintf(path, sizeof(path), "/proc/%d/comm", (int)tid);
    if (read_small(path, buf, sizeof(buf)) > 0)
        snprintf(ti->comm, sizeof(ti->comm), "%s", buf);

    /*
     * 我们是拿 ld-linux-aarch64.so.1 起程序的，所以 /proc/<tid>/comm 永远
     * 是 "ld-linux-aarch6"（15 字符截断），所有动态程序一个名字，诊断时
     * 根本分不清谁是谁。从 cmdline 里把真正的可执行文件挑出来：
     *   ld-linux-aarch64.so.1 --library-path /lib --argv0 apt /real/apt-get -o ...
     *
     * 1.23 起多了 --argv0 <argv0> 这一对，而 cmdline 的 argv[0] 是 ld.so 自己。
     * 旧解析把第一个带 '/' 的 argv[0]（ld.so）当成程序名，于是所有进程都叫
     * ld-linux-aarch64.so.1，现场里 21 个 fd 行全是同一个名字。
     *
     * 规则：argv[0] 的 basename 是 ld.so 就跳过它，之后遇到选项跳过它的取值，
     * 第一个非选项参数才是被加载的程序（它总带 '/'，直接取 basename）。
     */
    {
        char cmdbuf[512];
        snprintf(path, sizeof(path), "/proc/%d/cmdline", (int)tid);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            ssize_t n = read(fd, cmdbuf, sizeof(cmdbuf) - 1);
            close(fd);
            if (n > 0) {
                cmdbuf[n] = 0;
                char *args[64];
                int an = 0;
                for (char *p = cmdbuf; p < cmdbuf + n && *p && an < 64;
                     p += strlen(p) + 1)
                    args[an++] = p;
                if (an > 0) {
                    char *b0 = strrchr(args[0], '/');
                    b0 = b0 ? b0 + 1 : args[0];
                    int is_ld = (strstr(b0, "ld-linux") != NULL) ||
                                (strncmp(b0, "ld.so", 5) == 0);
                    char *best = NULL;
                    int skip_next = 0;
                    for (int i = is_ld ? 1 : 0; i < an; i++) {
                        char *a = args[i];
                        if (skip_next) { skip_next = 0; continue; }
                        if (a[0] == '-') { skip_next = 1; continue; }   /* --library-path/--argv0 的取值 */
                        best = a;
                        break;
                    }
                    if (!best) best = is_ld ? (an > 1 ? args[1] : NULL) : args[0];
                    if (best) {
                        char *slash = strrchr(best, '/');
                        snprintf(ti->comm, sizeof(ti->comm), "%s", slash ? slash + 1 : best);
                        if (!ti->comm[0]) snprintf(ti->comm, sizeof(ti->comm), "?");
                    }
                }
            }
        }
    }

    snprintf(path, sizeof(path), "/proc/%d/stat", (int)tid);
    if (read_small(path, buf, sizeof(buf)) > 0) {
        /* comm 里可能有空格和括号，所以从最后一个 ')' 往后取 state */
        char *p = strrchr(buf, ')');
        if (p && p[1] == ' ' && p[2]) {
            ti->state = p[2];
            /* utime(14) stime(15)：判断是在真跑还是死睡的最直接数字 */
            unsigned long long ut = 0, st = 0;
            if (sscanf(p + 2, "%*c %*d %*d %*d %*d %*d %*u %*u %*u %*u %*u %llu %llu",
                       &ut, &st) == 2) {
                ti->utime = ut;
                ti->stime = st;
            }
        }
    }

    snprintf(path, sizeof(path), "/proc/%d/wchan", (int)tid);
    if (read_small(path, buf, sizeof(buf)) > 0 && buf[0])
        snprintf(ti->wchan, sizeof(ti->wchan), "%s", buf);

    snprintf(path, sizeof(path), "/proc/%d/syscall", (int)tid);
    if (read_small(path, buf, sizeof(buf)) > 0) {
        if (buf[0] == 'r') {
            snprintf(ti->sys, sizeof(ti->sys), "运行中");
            snprintf(ti->sname, sizeof(ti->sname), "运行中");
        } else if (buf[0] == '-') {
            snprintf(ti->sys, sizeof(ti->sys), "已返回用户态");
            snprintf(ti->sname, sizeof(ti->sname), "用户态");
        } else {
            char *end;
            long nr = strtol(buf, &end, 10);
            /* 第一个参数通常是 fd 或指针，单独打出来已经很有信息量 */
            long a0 = (*end) ? strtol(end, NULL, 0) : -1;
            snprintf(ti->sys, sizeof(ti->sys), "%s(%ld) arg0=%ld", sys_name(nr), nr, a0);
            snprintf(ti->sname, sizeof(ti->sname), "%s", sys_name(nr));
        }
    }

    /*
     * 0/1/2 分别指向哪里。
     *
     * 这条是给"能读到键盘、却看不到任何输出"准备的：若 1、2 不在同一个
     * pts 上，bash 的提示符就写到别处去了，而输入侧的内核回显照样正常 ——
     * 屏幕上就会表现为"打字有回显、回车只换行、什么都不执行"。
     */
    {
        int o = 0;
        for (int fdn = 0; fdn < 3 && o < (int)sizeof(ti->fds) - 24; fdn++) {
            char lp[64], tg[64];
            snprintf(lp, sizeof(lp), "/proc/%d/fd/%d", (int)tid, fdn);
            ssize_t n2 = readlink(lp, tg, sizeof(tg) - 1);
            if (n2 > 0) {
                tg[n2] = 0;
                o += snprintf(ti->fds + o, sizeof(ti->fds) - (size_t)o, "%s%d=%s",
                              fdn == 0 ? "" : " ", fdn, tg);
            }
        }
    }
}

static void dump_stuck(unsigned idle_ms, int force)
{
    struct taskinfo ti[96];
    int live = 0, n = 0, interesting = 0;
    int done[96];
    const char *tag = force ? "现场" : "卡住";

    for (int i = 0; i < g_ts_hi; i++)
        if (g_tids[i].tid) live++;
    if (!live) return;

    for (int i = 0; i < g_ts_hi && n < 96; i++) {
        if (!g_tids[i].tid) continue;
        probe_task(g_tids[i].tid, g_tids[i].sess, &ti[n]);
        /* 全部睡在 n_tty_read = 就是在等用户敲键盘，不是"卡住" */
        if (ti[n].state == 'T' || strcmp(ti[n].wchan, "n_tty_read") != 0)
            interesting = 1;
        n++;
    }

    /*
     * 自动看门狗只报"看起来不对劲"的现场；手动诊断（force）一律全量输出，
     * 哪怕全都睡在 n_tty_read —— 用户点按钮就是想看此刻每个人在哪一行。
     */
    /*
     * 兜底自愈：小写 t = tracing stop（被 ptrace 停住却没人恢复），
     * 大写 T 才是作业控制组停（Ctrl-Z，那种必须让它停着）。
     * 之前 apt 永久 0% [Working] 就是这里有个 tracee 挂在 tracing stop，
     * 父进程在 wait4/select 上一直等它。
     */
    rescue_paused();

    if (!interesting && !force) return;

    /*
     * 输出按线程组压缩。
     *
     * Node 一启动就十多个线程（V8 平台 + libuv），以前每个 tid 打三行
     * （state 行 + fd 行 + fd0 行），21 个任务就是 63 行，诊断一屏根本
     * 装不下，真正有用的 state/wchan/syscall 主线程行全被顶出屏幕。
     *
     * 现在：每个进程只打主线程（tid==tgid）一行，同进程的其它线程按
     * (state, wchan, syscall 名) 合并计数一行，fd 只对主线程打。
     * 文件名（comm）也改成正确解析出 ld.so 之后的真正程序名。
     */
    memset(done, 0, sizeof(done));

    for (int i = 0; i < n; i++) {
        if (done[i] || ti[i].tid != ti[i].tgid) continue;
        int g = i;
        done[g] = 1;

        WLOG("%s：%s pid=%d 线程=%d 会话=%d state=%c wchan=%s syscall=%s tracer=%d cpu=%.1fs",
             tag, ti[g].comm, (int)ti[g].tgid, ti[g].threads, ti[g].sess,
             ti[g].state, ti[g].wchan, ti[g].sys, ti[g].tracer,
             (double)(ti[g].utime + ti[g].stime) / 100.0);
        if (force) {
            WLOG("现场：  fd %s", ti[g].fds);
            WLOG("现场：  fd0 dev=%u:%u ino=%llu",
                 ti[g].fd0_major, ti[g].fd0_minor, ti[g].fd0_ino);
        }

        if (ti[g].threads > 1) {
            struct {
                char st;
                char wc[48];
                char sn[28];
                int cnt;
            } grp[12];
            int gn = 0;

            for (int j = 0; j < n; j++) {
                if (done[j] || j == g || ti[j].tgid != ti[g].tgid) continue;
                done[j] = 1;
                int k;
                for (k = 0; k < gn; k++)
                    if (grp[k].st == ti[j].state &&
                        !strcmp(grp[k].wc, ti[j].wchan) &&
                        !strcmp(grp[k].sn, ti[j].sname))
                        break;
                if (k < gn) { grp[k].cnt++; continue; }
                if (gn >= 12) continue;
                grp[gn].st = ti[j].state;
                snprintf(grp[gn].wc, sizeof(grp[gn].wc), "%s", ti[j].wchan);
                snprintf(grp[gn].sn, sizeof(grp[gn].sn), "%s", ti[j].sname);
                grp[gn].cnt = 1;
                gn++;
            }
            if (gn > 0) {
                char line[512];
                int o = snprintf(line, sizeof(line), "现场：  线程 %d 个：",
                                 ti[g].threads - 1);
                for (int k = 0; k < gn && o < (int)sizeof(line) - 64; k++)
                    o += snprintf(line + o, sizeof(line) - (size_t)o,
                                  "%s%d×%c/%s/%s", k ? "  " : "",
                                  grp[k].cnt, grp[k].st, grp[k].wc, grp[k].sn);
                WLOG("%s", line);
            }
        }
    }

    /* 主线程不在线程表里的孤儿任务（极少见）：按 tgid 合成一行，别漏掉 */
    for (int i = 0; i < n; i++) {
        if (done[i]) continue;
        pid_t tg = ti[i].tgid;
        char line[512];
        int o = snprintf(line, sizeof(line), "现场：pid=%d 线程=%d（主线程不在表内）：",
                         (int)tg, ti[i].threads);
        int cnt = 0;
        for (int j = i; j < n; j++) {
            if (done[j] || ti[j].tgid != tg) continue;
            done[j] = 1;
            if (cnt < 5 && o < (int)sizeof(line) - 80)
                o += snprintf(line + o, sizeof(line) - (size_t)o, "%s%c/%s/%s",
                              cnt ? "  " : "", ti[j].state, ti[j].wchan, ti[j].sname);
            cnt++;
        }
        WLOG("%s", line);
    }

    if (force) {
        if (g_last_exec[0])
            WLOG("现场：最近一次 exec %s", g_last_exec);
        /*
         * 手动诊断时顺带把 PTY 模式打出来：
         * raw = 交互式 bash 已经接管终端；canonical+ECHO = 还没进 readline。
         */
        session_dump_tty();
    }

    WLOG("%s：共 %d 个访客任务，已 %u ms 没有任何停点。"
         "state=T 表示被停住（作业控制/漏 resume），"
         "state=R 表示真在跑，state=S/D 看 wchan 定位置："
         "sk_wait_data/poll 在等网络，do_wait 在等子进程，futex 在等锁，"
         "n_tty_read 就是单纯在等键盘",
         tag, live, idle_ms);
}

static uint64_t g_last_act_ns;
static int      g_stall_reported;

static void watchdog_tick(void)
{
    uint64_t now, idle_ms;

    if (!g_last_act_ns) return;
    now = now_ns();
    if (now <= g_last_act_ns) return;

    idle_ms = (uint64_t)((now - g_last_act_ns) / 1000000ull);
    if (idle_ms < 3000) return;
    if (idle_ms > 180000) return;        /* 早就不用了，别一直刷 */

    /*
     * 每次静默 3 秒都先自愈一次，不受下面的"已报告"去抖影响：
     * 卡住一次可能会重复发生（apt 每轮下载都可能撞上），只报一次现场可以，
     * 但每次都该救。3 秒的窗口也足够保证没有待处理的停点还排在队列里，
     * 不会把"正等着我们翻译的 tracee"误放行。
     */
    rescue_paused();

    if (g_stall_reported) return;
    dump_stuck((unsigned)idle_ms, 0);
    g_stall_reported = 1;
}

/*
 * 手动现场探针：终端上点「诊断」触发。
 *
 * 不在调用方线程里直接读 /proc —— g_tids 是监管线程的表，从 JNI 线程摸
 * 它有并发风险。只置个标志 + 捅一下唤醒管道，让监管线程在下一轮自己转储，
 * 最坏 100ms（ppoll 超时）就出结果，实际通常几毫秒。
 */
static volatile int g_probe_req;

void wsl1_probe(void)
{
    g_probe_req = 1;
    if (g_wake[1] >= 0) {
        char c = 1;
        ssize_t n = write(g_wake[1], &c, 1);
        (void)n;
    }
}

static void *supervisor_main(void *arg)
{
    (void)arg;

    /*
     * 保证至少这个线程能收到 SIGCHLD。
     * 即使 ART 在别处把它屏蔽了，只要这里解屏蔽，信号就会投到这里，
     * 处理器照样写管道；反之若全进程都屏蔽着，谁都收不到。
     */
    sigset_t ss;
    sigemptyset(&ss);
    sigaddset(&ss, SIGCHLD);
    pthread_sigmask(SIG_UNBLOCK, &ss, NULL);

    /* 一行心跳：从终端上就能确认跑的是带看门狗的这一版核心 */
    WLOG("监管线程启动（构建 %s %s）：看门狗已启用，模式=%s",
         __DATE__, __TIME__, g_cfg.seccomp ? "seccomp-bpf" : "全量 ptrace");

    for (;;) {
        run_spawn_queue();

        if (g_probe_req) {
            g_probe_req = 0;
            unsigned long idle = g_last_act_ns
                    ? (unsigned long)((now_ns() - g_last_act_ns) / 1000000ull) : 0;
            dump_stuck((unsigned)idle, 1);
            /* 手动探针也要作废看门狗的"已报告"标志，否则下次真卡住不报了 */
            g_stall_reported = 0;
        }

        /*
         * 非阻塞地收已经就绪的停点。
         *
         * 关键在 handled 之后的"短自旋"：一次路径 syscall 的处理只要几微秒，
         * tracee 紧接着就会撞上下一个被拦的 syscall。如果每次都走
         * poll 睡下去 -> SIGCHLD -> 被唤醒 -> read 这一圈，光调度往返
         * 就比处理本身还贵。所以处理过一个停点之后先用 WNOHANG 自旋几次
         * （每次一条 waitpid，约 1 微秒），把这一串突发停点一口气收完，
         * 真正闲下来（比如 shell 在等键盘）再回去睡。
         */
        int handled = 0, more = 0;
        uint64_t spin_until = 0;
        int spin_iter = 0;
        for (;;) {
            int st = 0;
            pid_t pid = waitpid(-1, &st, __WALL | WNOHANG);
            if (pid > 0) {
                /*
                 * 每 32 个停点采样一次耗时：1/32 的 clock_gettime 开销，
                 * 换到"一次停点平均多少微秒"这个能直接判断瓶颈的数字。
                 */
                if ((g_stat_stops & 31) == 0) {
                    uint64_t t0 = now_ns();
                    handle_stop(pid, st);
                    g_stat_ns += (unsigned long)(now_ns() - t0);
                    g_stat_sampled++;
                } else {
                    handle_stop(pid, st);
                }
                handled++;
                if (handled > 1) g_stat_spin++;
                /*
                 * 自旋窗口按时间算而不是按次数：tracee 被 CONT 之后要跑
                 * 一段用户态才会撞上下一个 syscall。同一串里的间隔通常
                 * 只有几微秒（openat 之后紧跟 newfstatat/read），250 微秒
                 * 足够覆盖；1.33 以前是 1 毫秒，交互打字时每次回车都要
                 * 白烧 1 毫秒 CPU，在省电核上反而和访客抢时间。
                 */
                spin_until = now_ns() + 250000ull;
                spin_iter = 0;
                if (handled >= 512) { more = 1; break; }   /* 让出一次，避免饿死 spawn */
                continue;
            }
            if (pid < 0 && errno == EINTR) continue;
            /* 一个子进程都没有了（比如刚关闭了会话）：没必要再自旋等 */
            if (pid < 0 && errno == ECHILD) break;
            if (handled > 0) {
                /*
                 * 时钟只在每 8 圈查一次：时钟是 vDSO 也很便宜，但一圈
                 * waitpid 只有几百纳秒，每圈都取时间会让自旋的账算反。
                 */
                if (++spin_iter < 8) continue;
                spin_iter = 0;
                if (now_ns() < spin_until) continue;
            }
            break;
        }
        if (handled) {
            g_last_act_ns = now_ns();
            g_stall_reported = 0;
            stat_tick();
        }
        if (more) continue;               /* 还有积压，先别睡 */

        /*
         * 等下一个事件。
         *
         * 这里刻意用 ppoll 而不是 poll：把 SIGCHLD 的掩码在等待期间换成
         * "不阻塞"，这样即使 handler 因为 ART 的线程屏蔽而没被调起来，
         * 信号到达本身就会让 ppoll 返回 EINTR —— 停点一到就醒，不用等超时。
         *
         * 以前是 poll(1000ms)：一旦 handler 失效，每个停点都要等满 1 秒才
         * 被 waitpid 捞走，表现就是"每秒一个停点、152 us/停点、终端一个
         * 字节都不出"。bash 启动要几千次 syscall，这样就永远起不来。
         *
         * 100ms 是最后兜底：真丢信号了，最坏也有 10 停点/秒。
         */
        struct pollfd p = { g_wake[0], POLLIN, 0 };
        sigset_t waitmask;
        sigemptyset(&waitmask);
        sigaddset(&waitmask, SIGCHLD);
        /*
         * 超时自适应：有停点活动的忙期用 1ms（万一 SIGCHLD 被吞，最坏也有
         * 1000 停点/秒，bash 启动的几千个 syscall 才跑得完），
         * 空闲超过 0.5 秒就退到 100ms，别白耗电。
         */
        uint64_t nowp = now_ns();
        int wait_ms = (g_last_act_ns && nowp - g_last_act_ns < 500000000ull) ? 1 : 100;
        struct timespec to = { wait_ms / 1000, (long)(wait_ms % 1000) * 1000000L };
        int pr = ppoll(&p, 1, &to, &waitmask);
        if (pr < 0 && errno == EINTR) {
            g_poll_eintr++;
        } else if (pr < 0) {
            WERR("ppoll: %s", strerror(errno));
            usleep(20000);
        } else if (pr == 0) {
            g_poll_timeout++;
            watchdog_tick();
        } else {
            g_poll_wake++;
        }
        drain_fd(g_wake[0]);
    }
    g_running = 0;
    return NULL;
}

static void supervisor_init(void)
{
    if (pipe2(g_wake, O_NONBLOCK | O_CLOEXEC) != 0) {
        WERR("pipe2: %s", strerror(errno));
        return;
    }

    spec_init();
    seccomp_audit();
    if (clock_gettime(CLOCK_MONOTONIC_COARSE, &g_stat_last) == 0) g_stat_on = 1;

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = sigchld_poke;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;      /* 不加 SA_RESTART：要让它打断阻塞中的 poll/read */
    if (sigaction(SIGCHLD, &sa, NULL))
        WERR("sigaction(SIGCHLD): %s", strerror(errno));

    g_running = 1;
    if (pthread_create(&g_sup_thread, NULL, supervisor_main, NULL) != 0) {
        WERR("无法创建监管线程");
        g_running = 0;
        return;
    }
    pthread_detach(g_sup_thread);
}

int supervisor_start(void)
{
    g_cfg.seccomp = wsl1_seccomp_ok();
    pthread_once(&g_once, supervisor_init);
    return g_running ? 0 : -1;
}

int supervisor_submit(struct wsl1_spawn *req)
{
    if (!g_running) return -1;

    pthread_mutex_lock(&g_q_lock);
    req->next = NULL;
    if (g_q_tail) g_q_tail->next = req; else g_q_head = req;
    g_q_tail = req;
    pthread_mutex_unlock(&g_q_lock);

    char c = 1;
    ssize_t wn = write(g_wake[1], &c, 1);
    (void)wn;       /* 管道满也没关系：监管线程被唤醒后会整批取走 */

    pthread_mutex_lock(&req->mtx);
    while (!req->done) pthread_cond_wait(&req->cv, &req->mtx);
    pthread_mutex_unlock(&req->mtx);
    return req->id;
}
