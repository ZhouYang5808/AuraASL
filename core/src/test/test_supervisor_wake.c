/*
 * test_supervisor_wake.c - 监管线程唤醒机制的回归测试（host 侧，x86_64 可跑）
 *
 * 复现的是真机上那个"终端一直空白"的根因：
 *   - 进程里有一堆 Java/ART 线程没阻塞 SIGCHLD
 *   - 内核把 SIGCHLD 投给它们，默认动作是忽略
 *   - 于是 signalfd 永远收不到，监管线程睡死，子进程停在第一个断点上
 *
 * 这里用 4 个"不阻塞 SIGCHLD 的线程"模拟 ART 线程，
 * 用同一个 pattern（SIGCHLD 处理器写 self-pipe + 非阻塞 waitpid + poll）
 * 去接管一个 TRACEME 子进程，要求完整走完 SIGSTOP -> exec -> exit。
 *
 * 编译：gcc -O1 -pthread -o /tmp/test_wake test_supervisor_wake.c
 * 运行：/tmp/test_wake     退出码 0 = 通过
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <signal.h>
#include <pthread.h>
#include <poll.h>
#include <fcntl.h>
#include <sys/ptrace.h>
#include <sys/wait.h>

static int g_wake[2] = { -1, -1 };
static volatile sig_atomic_t g_pokes;

/* 谁收到 SIGCHLD 都往管道写一个字节 —— 这正是修复的核心 */
static void on_sigchld(int sig)
{
    char c = 1;
    (void)sig;
    g_pokes++;
    if (write(g_wake[1], &c, 1) < 0) { /* 管道满：无所谓，读端会整批取走 */ }
}

/* 模拟 ART/Java 线程：不阻塞 SIGCHLD，并且长期睡在可中断的系统调用里 */
static void *java_like_thread(void *arg)
{
    (void)arg;
    for (;;) pause();
    return NULL;
}

static void drain(int fd)
{
    char b[64];
    while (read(fd, b, sizeof(b)) > 0) {}
}

int main(void)
{
    pthread_t th[4];
    struct sigaction sa;
    pid_t pid;
    int status = 0;
    int saw_exec = 0, saw_exit = 0, steps = 0;

    setvbuf(stdout, NULL, _IONBF, 0);
    if (pipe2(g_wake, O_NONBLOCK | O_CLOEXEC) != 0) { perror("pipe2"); return 1; }

    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_sigchld;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;                 /* 不要 SA_RESTART：要靠它打断阻塞 */
    if (sigaction(SIGCHLD, &sa, NULL) != 0) { perror("sigaction"); return 1; }

    for (int i = 0; i < 4; i++) pthread_create(&th[i], NULL, java_like_thread, NULL);

    pid = fork();
    if (pid == 0) {
        ptrace(PTRACE_TRACEME, 0, 0, 0);
        raise(SIGSTOP);
        execl("/bin/echo", "echo", "hello-wsl1", (char *)NULL);
        _exit(127);
    }
    if (pid < 0) { perror("fork"); return 1; }

    for (;;) {
        int handled = 0;

        for (; handled < 64; handled++) {
            int st = 0;
            pid_t w = waitpid(-1, &st, __WALL | WNOHANG);
            if (w > 0) {
                if (WIFEXITED(st) || WIFSIGNALED(st)) {
                    if (w == pid) {
                        saw_exit = 1;
                        status = st;
                    }
                    continue;
                }
                if (!WIFSTOPPED(st)) continue;
                steps++;

                int sig = WSTOPSIG(st);
                int event = (unsigned)st >> 16;

                if (sig == SIGTRAP && event == PTRACE_EVENT_EXEC) {
                    saw_exec = 1;
                    ptrace(PTRACE_CONT, w, 0, 0);
                } else if (sig == SIGTRAP && event) {
                    ptrace(PTRACE_CONT, w, 0, 0);
                } else if (sig == (SIGTRAP | 0x80)) {
                    ptrace(PTRACE_SYSCALL, w, 0, 0);
                } else if (sig == SIGSTOP && w == pid && steps == 1) {
                    /* 初始 attach 停：设置选项后放行，投递 0 号信号 */
                    long opts = PTRACE_O_TRACESYSGOOD | PTRACE_O_TRACEEXEC | PTRACE_O_EXITKILL;
                    if (ptrace(PTRACE_SETOPTIONS, w, 0, (void *)opts))
                        perror("SETOPTIONS");
                    ptrace(PTRACE_SYSCALL, w, 0, 0);
                } else {
                    /* 其它停点：把信号原样投递，不能吞掉 */
                    ptrace(PTRACE_SYSCALL, w, 0, (void *)(long)sig);
                }
                continue;
            }
            if (w < 0 && errno == EINTR) continue;
            break;
        }

        if (saw_exit) break;
        if (handled == 64) continue;

        struct pollfd p = { g_wake[0], POLLIN, 0 };
        int r = poll(&p, 1, 3000);
        if (r == 0) {
            printf("FAIL: 3 秒内没有等到停点（监管线程被饿死）\n");
            kill(pid, SIGKILL);
            return 1;
        }
        if (r < 0 && errno != EINTR) { perror("poll"); return 1; }
        drain(g_wake[0]);
    }

    printf("停点次数 = %d, SIGCHLD poke = %d, exec = %d, 退出码 = %d\n",
           steps, (int)g_pokes, saw_exec, WEXITSTATUS(status));

    if (!saw_exec) { printf("FAIL: 没看到 PTRACE_EVENT_EXEC\n"); return 1; }
    if (WEXITSTATUS(status) != 0) { printf("FAIL: 子进程非正常退出\n"); return 1; }
    printf("PASS\n");
    return 0;
}
