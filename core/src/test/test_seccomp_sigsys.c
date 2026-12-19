/*
 * test_seccomp_sigsys.c - 回归测试：应用层 seccomp 的 SIGSYS 必须被"接住"
 *
 * 背景：Android 给每个 app 进程装了一层 seccomp 白名单，名单外的 syscall 返回
 * SECCOMP_RET_TRAP，也就是发 SIGSYS（默认动作 = 终止 + core dump）。
 * 过滤器是链式叠加、取最严格动作的，所以我们自己的 RET_TRACE 轮不到，
 * 这些 syscall 只会以 SIGSYS 停点出现在 tracer 面前。
 * Ubuntu 24.04 的 glibc 一启动就调 rseq / set_robust_list，正好都在黑名单里，
 * 于是 execve 成功、ld.so 刚跑起来就被打死 —— 终端一个字节都收不到。
 *
 * 这个测试把同样的局面搭出来（叠加一个 RET_TRAP 过滤器），检查 tracer 能不能：
 *   1) 在 waitpid 里看到 SIGSYS；
 *   2) 用 PTRACE_GETSIGINFO 认出 si_code == SYS_SECCOMP；
 *   3) 把返回值改成 -ENOSYS 并吞掉信号，让 guest 继续跑。
 *
 * 退出码：0 通过，1 失败，77 环境不支持（内核没有 seccomp，或不允许 ptrace），
 * 由 build.sh 视为"跳过"。
 */
#define _GNU_SOURCE 1
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <signal.h>
#include <stddef.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <linux/audit.h>

#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif
#ifndef SECCOMP_RET_KILL_PROCESS
#define SECCOMP_RET_KILL_PROCESS 0x80000000U
#endif

#if defined(__x86_64__)
# include <sys/user.h>
# define TEST_ARCH  AUDIT_ARCH_X86_64
# define REG_NR(r)  ((long)(r).orig_rax)
# define REG_SET0(r, v) ((r).rax = (unsigned long long)(v))
#elif defined(__aarch64__)
# define TEST_ARCH  AUDIT_ARCH_AARCH64
# define REG_NR(r)  ((long)(r).regs[8])
# define REG_SET0(r, v) ((r).regs[0] = (unsigned long long)(v))
#else
# error "test_seccomp_sigsys: 只支持 x86_64 / aarch64"
#endif

/* ---------------- guest：模拟 glibc 启动时撞黑名单 ---------------- */
static int run_guest(void)
{
    errno = 0;
    long a = syscall(SYS_getuid);
    int e1 = errno;
    errno = 0;
    long b = syscall(SYS_getuid);
    int e2 = errno;

    /* 两次都必须是 ENOSYS：既证明信号被吞掉，也证明进程还活着能继续调 */
    int ok = (a == -1 && e1 == ENOSYS && b == -1 && e2 == ENOSYS);
    printf("[guest] getuid #1 = %ld (errno=%d), #2 = %ld (errno=%d) -> %s\n",
           a, e1, b, e2, ok ? "ENOSYS，进程存活" : "不符合预期");
    return ok ? 0 : 1;
}

/* ---------------- 过滤器 ---------------- */

/* Android 应用层白名单的替身：getuid/setuid 直接 TRAP */
static int install_app_filter(void)
{
    struct sock_filter f[16];
    struct sock_fprog prog;
    int k = 0;

    f[k++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                          (uint32_t)offsetof(struct seccomp_data, nr));
    f[k++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)SYS_getuid, 0, 1);
    f[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);
    f[k++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)SYS_setuid, 0, 1);
    f[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);
    f[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);

    prog.len = (unsigned short)k;
    prog.filter = f;
    return prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog);
}

/* 我们自己的翻译表过滤器：同样的 syscall 返回 TRACE，看谁更严格 */
static int install_our_filter(void)
{
    static const int watched[] = { __NR_execve, __NR_openat, __NR_getuid, __NR_setuid, -1 };
    struct sock_filter f[64];
    struct sock_fprog prog;
    int k = 0;

    f[k++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                          (uint32_t)offsetof(struct seccomp_data, arch));
    f[k++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)TEST_ARCH, 1, 0);
    f[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS);
    f[k++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                          (uint32_t)offsetof(struct seccomp_data, nr));
    for (int i = 0; watched[i] >= 0; i++) {
        f[k++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)watched[i], 0, 1);
        f[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRACE);
    }
    f[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);

    prog.len = (unsigned short)k;
    prog.filter = f;
    return prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog);
}

/* ---------------- tracer ---------------- */

struct stats {
    int sigsys_faked;
    int seccomp_trace;
    int exec_seen;
    int guest_exit;
    int guest_signal;
};

static int regs_get(pid_t pid, void *buf, size_t len)
{
    return ptrace(PTRACE_GETREGS, pid, 0, buf);
}

static int run_tracer(pid_t pid, int gofd, struct stats *st)
{
#if defined(__x86_64__)
    struct user_regs_struct r;
#else
    struct user_pt_regs r;
#endif
    memset(st, 0, sizeof(*st));

    long opts = PTRACE_O_TRACESYSGOOD | PTRACE_O_TRACECLONE | PTRACE_O_TRACEFORK
              | PTRACE_O_TRACEVFORK | PTRACE_O_TRACEEXEC | PTRACE_O_TRACESECCOMP
              | PTRACE_O_EXITKILL;
    if (ptrace(PTRACE_SEIZE, pid, 0, (void *)opts)) return 77;

    if (write(gofd, "x", 1) < 0) return 1;
    close(gofd);

    for (int guard = 0; guard < 5000; guard++) {
        int status = 0;
        pid_t w = waitpid(-1, &status, __WALL);
        if (w < 0) return 1;

        if (WIFEXITED(status)) {
            if (w == pid) { st->guest_exit = WEXITSTATUS(status); break; }
            continue;
        }
        if (WIFSIGNALED(status)) {
            if (w == pid) { st->guest_signal = WTERMSIG(status); break; }
            continue;
        }
        if (!WIFSTOPPED(status)) continue;

        int sig = WSTOPSIG(status);
        int ev = (unsigned)status >> 16;

        if (sig == SIGSYS) {
            siginfo_t si;
            memset(&si, 0, sizeof(si));
            if (ptrace(PTRACE_GETSIGINFO, w, 0, &si) == 0 && si.si_code == SYS_SECCOMP) {
                if (regs_get(w, &r, sizeof(r)) == 0) {
                    /* 这就是 super.c 里 handle_sigsys() 做的事 */
                    REG_SET0(r, -ENOSYS);
                    ptrace(PTRACE_SETREGS, w, 0, &r);
                    st->sigsys_faked++;
                }
                ptrace(PTRACE_CONT, w, 0, 0);
                continue;
            }
            /* 不是 seccomp 来的 SIGSYS 就按普通信号投递 */
            ptrace(PTRACE_CONT, w, 0, (void *)(long)sig);
            continue;
        }
        if (sig == SIGTRAP && ev == PTRACE_EVENT_SECCOMP) {
            st->seccomp_trace++;
            ptrace(PTRACE_CONT, w, 0, 0);
        } else if (sig == SIGTRAP && ev == PTRACE_EVENT_EXEC) {
            st->exec_seen = 1;
            ptrace(PTRACE_CONT, w, 0, 0);
        } else if (sig == SIGTRAP && ev) {
            ptrace(PTRACE_CONT, w, 0, 0);
        } else if (sig == (SIGTRAP | 0x80)) {
            ptrace(PTRACE_CONT, w, 0, 0);
        } else {
            ptrace(PTRACE_CONT, w, 0, (void *)(long)sig);
        }
    }
    return 0;
}

int main(int argc, char **argv)
{
    if (argc > 1 && !strcmp(argv[1], "guest")) return run_guest();

    int go[2];
    if (pipe(go)) { perror("pipe"); return 1; }

    pid_t pid = fork();
    if (pid < 0) { perror("fork"); return 1; }

    if (pid == 0) {
        char c;
        close(go[1]);
        if (read(go[0], &c, 1) != 1) _exit(125);
        close(go[0]);

        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) _exit(126);
        if (install_app_filter()) _exit(126);      /* Android 的；先装 = 更靠后执行 */
        if (install_our_filter()) _exit(126);      /* 我们的 */

        char *av[] = { (char *)"/proc/self/exe", (char *)"guest", NULL };
        execv(av[0], av);
        _exit(127);
    }

    close(go[0]);
    struct stats st;
    int rc = run_tracer(pid, go[1], &st);

    if (rc == 77) {
        printf("SKIP: 当前环境不允许 PTRACE_SEIZE / seccomp\n");
        return 77;
    }

    printf("[tracer] exec 事件=%d, seccomp-trace=%d, SIGSYS 改写=%d, guest 退出=%d(信号 %d)\n",
           st.exec_seen, st.seccomp_trace, st.sigsys_faked, st.guest_exit, st.guest_signal);

    int ok = (st.guest_signal == 0 && st.guest_exit == 0 && st.sigsys_faked >= 2);
    printf("%s\n", ok ? "PASS: SIGSYS 被改写成 ENOSYS，guest 继续运行"
                      : "FAIL: SIGSYS 没被接住（guest 被信号杀死或返回值不对）");
    return ok ? 0 : 1;
}
