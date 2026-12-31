/*
 * wsl1.h - AuraASL (Aura Android Subsystem of Linux): syscall translation layer (core)
 *
 * 设计说明见 README.md。这里只强调一点：
 * Android 内核本身就是 Linux，syscall ABI 与 Ubuntu 完全一致，
 * 所以"翻译"不是指令级翻译，而是：
 *   1) 命名空间翻译：把 chroot 语义用 ptrace 逐 syscall 改写路径实现
 *   2) 受限 syscall 的语义仿真：uid/gid、mount、uname、chown ...
 *   3) 执行链翻译：ELF 解释器 / shebang 手工引导
 *   4) 设备与 /proc 重定向：把 Android 受限的节点桥接给 Linux 用户态
 */
#ifndef WSL1_CORE_H
#define WSL1_CORE_H

#ifndef _GNU_SOURCE
#define _GNU_SOURCE 1
#endif

#include <stdint.h>
#include <stddef.h>
#include <pthread.h>
#include <sys/types.h>
#include <limits.h>

#define WSL1_MAXPATH 4096
/* 栈上临时区上限：每次 syscall 从这里往下分配字符串 */
#define WSL1_SCRATCH_MAX (64 * 1024)

struct wsl1_config {
    char rootfs[PATH_MAX];   /* <files>/rootfs            */
    char fakedir[PATH_MAX];  /* <files>/rootfs/.auraasl      */
    /*
     * 手机共享目录直通（可留空 = 未授权存储权限时不映射）：
     *   shared     = 内部存储/AuraASL，guest 里是 /mnt/phone（交换文件夹）
     *   extstorage = 内部存储（/storage/emulated/0），guest 里是 /sdcard 等
     * 两条都是真实路径直通，不进 rootfs，不需要复制文件。
     */
    char shared[PATH_MAX];
    char extstorage[PATH_MAX];
    int  fake_root;          /* 把 uid/gid 伪装成 0        */
    int  fake_uname;         /* 伪造 uname 结果            */
    int  seccomp;            /* 用 seccomp-bpf 只拦关心的 syscall */
    int  verbose;
};

extern struct wsl1_config g_cfg;

/* ---------- 审计 socket ---------- */
/*
 * 内核 uapi 里 AF_NETLINK = 16、NETLINK_AUDIT = 9。super.c 不直接包含
 * <linux/netlink.h>（bionic 的 socket.h 与内核 uapi 头混用容易撞宏），
 * 所以常数和判断放在这里，由 host 测试拿去跟真头文件对一遍。
 *
 * shadow 的 groupadd/useradd/passwd 启动时都要开这个 socket 写审计日志，
 * Android 的 app 沙箱一律拒绝；判断抽成函数就是为了让这条分支可测。
 */
#define WSL1_AF_NETLINK     16
#define WSL1_NETLINK_AUDIT  9

static inline int wsl1_is_audit_socket(long domain, long proto)
{
    return domain == WSL1_AF_NETLINK && proto == WSL1_NETLINK_AUDIT;
}

/* aarch64 的 user_pt_regs 布局（与内核 struct user_pt_regs 完全一致） */
struct wsl1_regs {
    uint64_t regs[31];
    uint64_t sp;
    uint64_t pc;
    uint64_t pstate;
};

int getregs(pid_t tid, struct wsl1_regs *r);
int setregs(pid_t tid, const struct wsl1_regs *r);

/* ---------- tracee 内存访问 (mem.c) ---------- */
int  wmem_read(pid_t tid, uintptr_t addr, void *buf, size_t len);
int  wmem_write(pid_t tid, uintptr_t addr, const void *buf, size_t len);
int  wmem_readstr(pid_t tid, uintptr_t addr, char *out, size_t cap);
/* 批量读指针数组（exec 的 argv）：一条 readv 读一段，返回个数（遇 NULL 停） */
int  wmem_read_ptrs(pid_t tid, uintptr_t addr, uintptr_t *out, int max);
/*
 * 批量读 n 个字符串到固定槽（slots + i*slot，每槽最多 slot-1 字节 + NUL）。
 * 一条 process_vm_readv 用多组远程 iovec 一次读完；任何一槽失败/放不下
 * （返回 0）调用方退回逐个 wmem_readstr。成功返回 1，槽 i 的起点就是
 * 第 i 个字符串。
 */
int  wmem_readstrs(pid_t tid, const uintptr_t *ptrs, int n, char *slots, size_t slot);
/*
 * 把一整块字符串池一次写进 tracee 栈（一次 process_vm_writev）。
 * blob 里是连续拼接的 n 个字符串，offs[i] 是第 i 个串在 blob 里的偏移；
 * out[i] 返回它在 tracee 里的绝对地址。0 成功，-1 失败（栈空间不足）。
 */
int  wmem_place_blob(pid_t tid, const char *blob, size_t len,
                     const size_t *offs, int n, uintptr_t *out);

/*
 * 把字符串/指针数组临时放到 tracee 的栈上（sp 下方未使用的区域）。
 * 相比在 tracee 里 mmap 一块"竞技场"，这样不用注入 syscall、
 * 不用在 exec 后重建，也没有嵌套注入踩掉当前 syscall 的风险。
 * 每次 syscall 入口停点开始时用 wmem_scratch_reset() 重置游标。
 */
uintptr_t wmem_str(pid_t tid, const char *s);
uintptr_t wmem_ptrs(pid_t tid, const uintptr_t *p, size_t n);
void      wmem_scratch_reset(pid_t tid);
/* 同上，但复用调用方已经读到的 sp，省一次 PTRACE_GETREGSET */
void      wmem_scratch_reset_at(pid_t tid, uintptr_t sp);

pid_t wsl1_tgid(pid_t tid);

/* ---------- 路径翻译 (path.c) ---------- */
void wpath_canon(const char *in, char *out, size_t cap);
int  wpath_redirect(pid_t tid, const char *in, char *out, size_t cap);
void wpath_translate(pid_t tid, const char *in, char *out, size_t cap);
/*
 * 带 dirfd 的版本：相对路径里的 ".." 必须相对 dirfd 解析，不能拿
 * /proc/<tid>/cwd 代替（fts / rm 用 openat(dirfd, "..") 时会被算错）。
 * dirfd 传 AT_FDCWD（-100 由调用方包含 fcntl.h）表示相对进程 cwd。
 */
void wpath_translate_at(pid_t tid, int dirfd, const char *in, char *out, size_t cap);

/*
 * 这个 tid 所在会话的终端设备（"/dev/pts/N"）。
 * /dev/tty 在 Android 上是 tty_device，app 打不开；但同一台 pts 的从设备
 * 标签是 devpts，app 可以读写。所以 guest 打开 /dev/tty 时我们把它换成
 * 这个路径 —— less/man/top/ssh 这些"要一个终端"的程序才正常。
 */
int  wsl1_tty_path(pid_t tid, char *out, size_t cap);
int  session_tty_path(int id, char *out, size_t cap);
void wpath_detranslate(char *buf);
int  wpath_relativize(const char *linkpath, const char *target, char *out, size_t cap);
/* /proc/sys 的仿真文件：安装 rootfs 时生成，读写都落在 rootfs 内 */
void wpath_sysctl_path(const char *in, char *out, size_t cap);

/* ---------- 执行链 (elf.c) ---------- */
struct exec_plan {
    char      path[WSL1_MAXPATH];  /* 要交给内核的（翻译后）路径 */
    char      exe[WSL1_MAXPATH];   /* 1.37：guest 视角的逻辑可执行文件路径（/proc/self/exe 用） */
    uintptr_t argv_addr;           /* tracee 里的 argv 数组 */
    uintptr_t path_addr;           /* 非 0 = path 已随字符串池写在 tracee 栈里 */
    int       argc;
    int       valid;               /* 1 = 需要替换 argv */
};

int exec_build_plan(pid_t tid, const char *orig_path, const char *translated,
                    char *const *argv, struct exec_plan *plan);
void exec_free_plan(struct exec_plan *plan);

/* ---------- 会话 (session.c) ---------- */
struct wsl1_session {
    int          id;
    pid_t        root_pid;
    int          master_fd;
    int          owned;
    int          refcount;
    struct wsl1_session *next;
};

/* 一次 spawn 请求：由 JNI 线程填好，交给 supervisor 线程执行 fork */
struct wsl1_spawn {
    char rootfs[PATH_MAX];
    char fakedir[PATH_MAX];
    char shared[PATH_MAX];
    char extstorage[PATH_MAX];
    char *argv[64];
    char *envp[64];
    int   argc, envc;
    int   cols, rows;
    int   fake_root, verbose;

    int   id;            /* 输出：>=0 成功 */
    int   master_fd;     /* 输出 */
    int   done;
    pthread_mutex_t mtx;
    pthread_cond_t  cv;
    struct wsl1_spawn *next;
};

/* binder 线程调用：填请求、投递给监管线程、阻塞等结果 */
int  session_spawn(const char *rootfs, const char *fakedir,
                   const char *shared, const char *extstorage,
                   char *const argv[], char *const envp[],
                   int cols, int rows, int fake_root, int verbose,
                   int *out_master_fd);

/* 在 supervisor 线程里真正执行 fork/PTY/首次 ptrace 设置 */
int  session_do_spawn(struct wsl1_spawn *req);
void session_close(int id);

/* ---------- 监管器 (super.c) ---------- */
int  supervisor_start(void);
int  supervisor_submit(struct wsl1_spawn *req);
int  wsl1_install_seccomp(void);   /* 子进程 exec 前调用，0 = 成功 */
int  wsl1_seccomp_ok(void);
void wsl1_seccomp_disable(void);

/* 手动现场探针：让监管线程把当前所有访客进程的 state/wchan/syscall 转储到日志 */
void wsl1_probe(void);

/* 把每个会话的 PTY 模式（ICANON/ECHO/前台进程组）写进日志 */
void session_dump_tty(void);

/* 终端「自检」：报告 PTY 模式，并从 master 直接写一行命令进去，返回人类可读结果 */
int  session_selftest(int id, char *out, size_t cap);

#endif /* WSL1_CORE_H */
