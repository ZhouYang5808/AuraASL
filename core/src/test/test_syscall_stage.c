/*
 * test_syscall_stage.c - 全量 ptrace 模式的入口/出口判定（host）
 *
 * 1.33 的 seccomp 自检失败时会退回全量 ptrace 模式；在这个模式下
 * supervisor 必须分清每个 (SIGTRAP|0x80) 停点是 syscall 入口还是出口。
 *
 * 以前靠 ts->stage 交替计数，并且 PTRACE_EVENT_EXEC 之后把 stage 清 0
 * （以为内核不会再报 execve 的出口停）。实际上内核在 EXEC 事件停解除后
 * 仍会补一个 execve 的 syscall-exit 停，于是从那一刻起入口/出口全部
 * 错位：出口停被当成入口去翻译、入口停被当成出口跑 exit_stop，延迟的
 * K_GETUID 等会把下一个 syscall 的 x0 改掉。
 *
 * 现在改用 PTRACE_GET_SYSCALL_INFO 由内核给出 op，stage 只是老内核的退路；
 * EXEC 事件保持 stage=1（还在等 execve 的出口停）。这个测试按超级visor
 * 的同一套规则走一遍「fork -> attach -> exec」，断言：
 *   - GET_SYSCALL_INFO 可用，EXEC 事件之后第一个 syscall 停是 EXIT；
 *   - 整个序列 stage 与内核报告的 op 永远一致（没有连续两个 ENTRY）。
 *
 * 退出码：0 通过，1 失败，77 环境不支持（不允许 ptrace）。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <signal.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <linux/ptrace.h>

static int fails;

int main(void)
{
    pid_t p;
    int st = 0, stage = 0, seen_exec = 0, seen_exit_after_exec = 0;

    p = fork();
    if (p < 0) { printf("SKIP: fork 失败\n"); return 77; }
    if (p == 0) {
        if (ptrace(PTRACE_TRACEME, 0, 0, 0)) _exit(77);
        raise(SIGSTOP);
        execl("/bin/true", "true", (char *)NULL);
        _exit(127);
    }

    if (waitpid(p, &st, 0) < 0 || !WIFSTOPPED(st)) {
        printf("SKIP: 无法停住子进程\n");
        return 77;
    }
    long opts = PTRACE_O_TRACESYSGOOD | PTRACE_O_TRACEEXEC | PTRACE_O_EXITKILL;
    if (ptrace(PTRACE_SETOPTIONS, p, 0, (void *)opts)) {
        printf("SKIP: SETOPTIONS 失败: %s\n", strerror(errno));
        return 77;
    }
    ptrace(PTRACE_SYSCALL, p, 0, 0);

    for (int it = 0; it < 200; it++) {
        pid_t q = waitpid(p, &st, __WALL);
        if (q < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (WIFEXITED(st) || WIFSIGNALED(st)) break;

        int sig = WSTOPSIG(st), ev = (unsigned)st >> 16;
        if (sig == SIGTRAP && ev) {
            if (ev == PTRACE_EVENT_EXEC) {
                seen_exec = 1;
                /* 与 super.c 一致：还在等 execve 自己的出口停 */
                if (stage != 1) {
                    printf("FAIL: EXEC 事件时 stage=%d（应为 1，执行 exec 的入口停刚过）\n",
                           stage);
                    fails++;
                }
                stage = 1;
            }
            ptrace(PTRACE_SYSCALL, q, 0, 0);
            continue;
        }
        if (sig == SIGSTOP) {
            stage = 0;
            ptrace(PTRACE_SYSCALL, q, 0, 0);
            continue;
        }
        if (sig == (SIGTRAP | 0x80)) {
            struct ptrace_syscall_info si;
            memset(&si, 0, sizeof(si));
            if (ptrace(PTRACE_GET_SYSCALL_INFO, q, (void *)sizeof(si), &si) < 0) {
                printf("SKIP: PTRACE_GET_SYSCALL_INFO 不可用: %s\n", strerror(errno));
                kill(p, SIGKILL);
                waitpid(p, &st, 0);
                return 77;
            }
            if (si.op == PTRACE_SYSCALL_INFO_ENTRY) {
                if (stage != 0) {
                    printf("FAIL: 入口停出现在 stage=%d（入口/出口错位）\n", stage);
                    fails++;
                }
                stage = 1;
            } else if (si.op == PTRACE_SYSCALL_INFO_EXIT) {
                if (seen_exec && !seen_exit_after_exec) seen_exit_after_exec = 1;
                if (stage != 1) {
                    printf("FAIL: 出口停出现在 stage=%d（入口/出口错位）\n", stage);
                    fails++;
                }
                stage = 0;
            }
            ptrace(PTRACE_SYSCALL, q, 0, 0);
            continue;
        }
        ptrace(PTRACE_SYSCALL, q, 0, (void *)(long)sig);
    }

    if (!seen_exec || !seen_exit_after_exec) {
        printf("FAIL: 没观察到 EXEC 事件或其后的 syscall-exit 停 (exec=%d exit=%d)\n",
               seen_exec, seen_exit_after_exec);
        fails++;
    }
    if (fails) {
        printf("SYSCALL STAGE: %d FAILED\n", fails);
        return 1;
    }
    printf("SYSCALL STAGE PASS\n");
    return 0;
}
