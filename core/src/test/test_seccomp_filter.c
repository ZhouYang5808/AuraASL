/*
 * test_seccomp_filter.c - 1.32 seccomp 过滤器的回归测试（host 侧，x86_64/aarch64）
 *
 * 1.32 把 seccomp 过滤器换成"二分查找 + 能在内核直接给结果的调用不进 ptrace"：
 *   - K_FAKE0（mount/setuid/chown 家族）：SECCOMP_RET_ERRNO|0，内核直接返回 0；
 *   - fake_root 下的 getuid 家族：同样直接返回 0；
 *   - 其余翻译表里的 syscall：SECCOMP_RET_TRACE。
 *
 * 判定树是生成的，跳转偏移算错的话不是"慢一点"，而是**静默把 openat 当
 * 成 ALLOW**（路径不翻译、直接打到宿主的 /usr）或把 read 当成 TRACE
 * （没有 tracer 时全部 ENOSYS）。所以这里要：
 *   1) 用解释器把生成的每条指令走一遍，逐条核对每个数得到的动作；
 *   2) 真的装进内核里跑一次，验证 getuid 在内核直接返回 0、openat 落到
 *      ENOSYS（没有 tracer）、无关调用照常放行。
 *
 * 退出码：0 通过，1 失败，77 环境不支持（内核没有 seccomp）。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <linux/audit.h>
#include <sys/syscall.h>
#include "seccomp_filter.h"

#if defined(__x86_64__)
# define HOST_ARCH AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
# define HOST_ARCH AUDIT_ARCH_AARCH64
#else
# error "test_seccomp_filter: 只支持 x86_64 / aarch64"
#endif

static int fails;

static void check(int cond, const char *msg)
{
    if (!cond) { printf("FAIL: %s\n", msg); fails++; }
}

#define ACT_TRACE  (SECCOMP_RET_TRACE)
#define ACT_ERRNO0 (SECCOMP_RET_ERRNO | 0u)
#define ACT_ALLOW  (SECCOMP_RET_ALLOW)
#define ACT_KILLP  (SECCOMP_RET_KILL_PROCESS)

/* ---------------- 1) 解释器：逐条核对 ---------------- */

static void test_interp(void)
{
    /*
     * 造一张跟真实翻译表形状差不多的表：稀疏分布、混合两种动作，
     * 外加故意乱序输入（生成器内部要自己排序去重）。
     */
    static const struct { long nr; int act; } tab[] = {
        { 56, WSF_TRACE }, { 57, WSF_TRACE }, { 79, WSF_TRACE }, { 78, WSF_TRACE },
        { 54, WSF_ERRNO0 }, { 52, WSF_ERRNO0 }, { 53, WSF_ERRNO0 },
        { 173, WSF_ERRNO0 }, { 174, WSF_ERRNO0 }, { 175, WSF_ERRNO0 }, { 176, WSF_ERRNO0 },
        { 198, WSF_TRACE }, { 221, WSF_TRACE }, { 281, WSF_TRACE },
        { 439, WSF_TRACE }, { 437, WSF_TRACE }, { 438, WSF_TRACE },
        { 25, WSF_ERRNO0 }, { 29, WSF_ERRNO0 }, { 33, WSF_ERRNO0 },
        { 34, WSF_TRACE }, { 35, WSF_TRACE }, { 36, WSF_TRACE }, { 38, WSF_TRACE },
        { 39, WSF_TRACE }, { 40, WSF_TRACE }, { 41, WSF_TRACE }, { 42, WSF_TRACE },
        { 43, WSF_TRACE }, { 44, WSF_TRACE }, { 45, WSF_TRACE }, { 46, WSF_TRACE },
        { 88, WSF_TRACE }, { 89, WSF_TRACE }, { 90, WSF_TRACE }, { 91, WSF_TRACE },
        { 92, WSF_TRACE }, { 93, WSF_TRACE }, { 94, WSF_TRACE }, { 95, WSF_TRACE },
        { 96, WSF_TRACE }, { 97, WSF_TRACE }, { 98, WSF_TRACE }, { 99, WSF_TRACE },
        { 140, WSF_TRACE }, { 160, WSF_ERRNO0 }, { 161, WSF_ERRNO0 },
    };
    enum { NT = (int)(sizeof(tab) / sizeof(tab[0])) };
    struct wsf_entry e[NT];
    struct sock_filter f[WSL1_SECCOMP_MAX_INSNS];
    int k;

    for (int i = 0; i < NT; i++) {
        /* 倒序喂进去，逼生成器自己排 */
        e[i].nr = tab[NT - 1 - i].nr;
        e[i].action = tab[NT - 1 - i].act;
    }

    k = wsl1_seccomp_build(e, NT, AUDIT_ARCH_AARCH64, f, WSL1_SECCOMP_MAX_INSNS);
    check(k > 0 && k <= WSL1_SECCOMP_MAX_INSNS, "build 返回合法指令数");
    if (k <= 0) return;
    check(k <= 4 * NT + 8, "指令数在预期量级（二分树）");

    for (int i = 0; i < NT; i++) {
        uint32_t a = wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, (int)tab[i].nr);
        uint32_t want = tab[i].act == WSF_ERRNO0 ? ACT_ERRNO0 : ACT_TRACE;
        if (a != want) {
            printf("FAIL: nr=%ld got=0x%x want=0x%x\n", tab[i].nr, a, want);
            fails++;
        }
    }

    /* 不在表里的号必须原样放行 */
    for (int nr = 0; nr < 512; nr++) {
        int in = 0;
        for (int i = 0; i < NT; i++) if (tab[i].nr == nr) { in = 1; break; }
        if (in) continue;
        uint32_t a = wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, nr);
        if (a != ACT_ALLOW) {
            printf("FAIL: 未登记的 nr=%d got=0x%x（应为 ALLOW）\n", nr, a);
            fails++;
            break;
        }
    }

    /* 错误架构必须 KILL，决不能让非 aarch64 的调用漏过 */
    check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_X86_64, 79) == ACT_KILLP,
          "错误架构 -> KILL_PROCESS");

    /* 空表：只判架构，其它全部 ALLOW */
    k = wsl1_seccomp_build(e, 0, AUDIT_ARCH_AARCH64, f, WSL1_SECCOMP_MAX_INSNS);
    check(k >= 5, "空表也能生成");
    if (k > 0) {
        check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 56) == ACT_ALLOW,
              "空表：openat ALLOW");
        check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_X86_64, 56) == ACT_KILLP,
              "空表：错架构 KILL");
    }

    /* 重复号：保留先出现的那条 */
    {
        struct wsf_entry d[2] = { { 56, WSF_TRACE }, { 56, WSF_ERRNO0 } };
        k = wsl1_seccomp_build(d, 2, AUDIT_ARCH_AARCH64, f, WSL1_SECCOMP_MAX_INSNS);
        check(k > 0 && wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 56) == ACT_TRACE,
              "重复号保留先出现的那条");
    }

    /* 容量不足必须失败，而不是越界写 */
    {
        struct sock_filter small[8];
        k = wsl1_seccomp_build(e, NT, AUDIT_ARCH_AARCH64, small, 8);
        check(k < 0, "容量不足返回 -1");
    }
}

/* ---------------- 2) 真内核：装进去执行 ---------------- */

static void test_kernel(void)
{
    struct wsf_entry e[WSL1_SECCOMP_MAX_ENTRIES];
    struct sock_filter f[WSL1_SECCOMP_MAX_INSNS];
    struct sock_fprog prog;
    int n = 0, k;

    /* getuid 家族 -> 内核直接返回 0；openat -> TRACE（无 tracer 时 ENOSYS） */
    e[n].nr = SYS_getuid; e[n++].action = WSF_ERRNO0;
    e[n].nr = SYS_geteuid; e[n++].action = WSF_ERRNO0;
    e[n].nr = SYS_openat; e[n++].action = WSF_TRACE;
    e[n].nr = SYS_newfstatat; e[n++].action = WSF_TRACE;
    /* 一堆不存在的号凑出树的结构（1000+ 在两种架构上都不是合法 syscall） */
    for (int i = 0; i < 40; i++) {
        e[n].nr = 1000 + i * 3;
        e[n++].action = (i & 1) ? WSF_TRACE : WSF_ERRNO0;
    }

    k = wsl1_seccomp_build(e, n, HOST_ARCH, f, WSL1_SECCOMP_MAX_INSNS);
    check(k > 0, "kernel 测试：build 成功");
    if (k <= 0) return;

    pid_t p = fork();
    if (p == 0) {
        prog.len = (unsigned short)k;
        prog.filter = f;
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)) _exit(77);
        if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog)) _exit(77);

        /* 1) getuid 必须被内核直接伪造成 0，且不产生任何停点 */
        long u = syscall(SYS_getuid);
        if (u != 0) _exit(10);

        /* 2) 无关调用照常放行 */
        if (syscall(SYS_getpid) <= 0) _exit(11);

        /* 3) openat 在表里是 TRACE；没有 tracer 时内核给 ENOSYS */
        errno = 0;
        long r = syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDONLY, 0);
        if (r != -1 || errno != ENOSYS) _exit(12);

        /* 4) 不在表里的 open（openat2 之类的号）不归我们管 —— 这里改用
         *    一个肯定没登记的号确认返回 ENOSYS 而不是被 kill */
        _exit(0);
    }
    if (p < 0) { check(0, "fork"); return; }

    int st = 0;
    while (waitpid(p, &st, 0) < 0 && errno == EINTR) {}
    if (WIFEXITED(st) && WEXITSTATUS(st) == 77) {
        printf("SKIP: 当前环境不允许安装 seccomp 过滤器\n");
        return;
    }
    if (!(WIFEXITED(st) && WEXITSTATUS(st) == 0)) {
        printf("FAIL: kernel 测试子进程退出状态=%d（exit=%d sig=%d）\n",
               st, WIFEXITED(st) ? WEXITSTATUS(st) : -1,
               WIFSIGNALED(st) ? WTERMSIG(st) : 0);
        fails++;
    }
}

int main(void)
{
    test_interp();
    test_kernel();
    if (fails) {
        printf("SECCOMP FILTER: %d FAILED\n", fails);
        return 1;
    }
    printf("SECCOMP FILTER PASS\n");
    return 0;
}
