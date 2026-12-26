/*
 * test_seccomp_filter.c - 1.32/1.33 seccomp 过滤器的回归测试（host 侧，x86_64/aarch64）
 *
 * 覆盖：
 *   - 1.32：二分查找判定树；K_FAKE0/getuid 直接由内核返回 0；
 *   - 1.33：带参数门控的规则（socket 审计 netlink 直接 EAFNOSUPPORT、
 *     mknodat 设备节点直接返回 0），未命中时按 else_action 放行或 TRACE。
 *
 * 判定树是生成的，跳转偏移算错的话不是"慢一点"，而是**静默把 openat 当
 * 成 ALLOW**（路径不翻译、直接打到宿主的 /usr）或把 read 当成 TRACE
 * （没有 tracer 时全部 ENOSYS）。所以这里要：
 *   1) 用解释器把生成的每条指令走一遍，逐条核对每个数（以及带门控规则的
 *      各种参数组合）得到的动作；
 *   2) 真的装进内核里跑一次，验证 getuid/门控规则在内核直接生效、openat
 *      落到 ENOSYS（没有 tracer）、无关调用照常放行。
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
#define ACT_ENOSUP (SECCOMP_RET_ERRNO | 97u)

static struct wsf_entry ent(long nr, int act)
{
    struct wsf_entry e;
    memset(&e, 0, sizeof(e));
    e.nr = nr;
    e.action = act;
    return e;
}

static struct wsf_entry gate1(long nr, int act, int data,
                             int a0, uint32_t m0, uint32_t v0, int else_act)
{
    struct wsf_entry e = ent(nr, act);
    e.data = data;
    e.gate = WSF_GATE_ARG;
    e.gate_arg = a0;
    e.gate_mask = m0;
    e.gate_val = v0;
    e.else_action = else_act;
    return e;
}

static struct wsf_entry gate2(long nr, int act, int data,
                             int a0, uint32_t m0, uint32_t v0,
                             int a1, uint32_t m1, uint32_t v1, int else_act)
{
    struct wsf_entry e = gate1(nr, act, data, a0, m0, v0, else_act);
    e.gate = WSF_GATE_ARG2;
    e.gate2_arg = a1;
    e.gate2_mask = m1;
    e.gate2_val = v1;
    return e;
}

/* ---------------- 1) 解释器：逐条核对 ---------------- */

static void test_interp(void)
{
    /*
     * 造一张跟真实翻译表形状差不多的表：稀疏分布、混合各种动作，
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
        e[i] = ent(tab[NT - 1 - i].nr, tab[NT - 1 - i].act);
    }

    k = wsl1_seccomp_build(e, NT, AUDIT_ARCH_AARCH64, f, WSL1_SECCOMP_MAX_INSNS);
    check(k > 0 && k <= WSL1_SECCOMP_MAX_INSNS, "build 返回合法指令数");
    if (k <= 0) return;
    check(k <= 4 * NT + 8, "指令数在预期量级（二分树）");

    for (int i = 0; i < NT; i++) {
        uint32_t a = wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, (int)tab[i].nr, NULL);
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
        uint32_t a = wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, nr, NULL);
        if (a != ACT_ALLOW) {
            printf("FAIL: 未登记的 nr=%d got=0x%x（应为 ALLOW）\n", nr, a);
            fails++;
            break;
        }
    }

    /* 错误架构必须 KILL，决不能让非 aarch64 的调用漏过 */
    check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_X86_64, 79, NULL) == ACT_KILLP,
          "错误架构 -> KILL_PROCESS");

    /* 空表：只判架构，其它全部 ALLOW */
    k = wsl1_seccomp_build(e, 0, AUDIT_ARCH_AARCH64, f, WSL1_SECCOMP_MAX_INSNS);
    check(k >= 5, "空表也能生成");
    if (k > 0) {
        check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 56, NULL) == ACT_ALLOW,
              "空表：openat ALLOW");
        check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_X86_64, 56, NULL) == ACT_KILLP,
              "空表：错架构 KILL");
    }

    /* 重复号：保留先出现的那条 */
    {
        struct wsf_entry d[2] = { ent(56, WSF_TRACE), ent(56, WSF_ERRNO0) };
        k = wsl1_seccomp_build(d, 2, AUDIT_ARCH_AARCH64, f, WSL1_SECCOMP_MAX_INSNS);
        check(k > 0 && wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 56, NULL) == ACT_TRACE,
              "重复号保留先出现的那条");
    }

    /* 容量不足必须失败，而不是越界写 */
    {
        struct sock_filter small[8];
        k = wsl1_seccomp_build(e, NT, AUDIT_ARCH_AARCH64, small, 8);
        check(k < 0, "容量不足返回 -1");
    }

    /* ---- 1.33 门控规则 ---- */
    {
        struct wsf_entry g[4];
        uint32_t a1[6] = { 16, 0, 9, 0, 0, 0 };      /* socket(AF_NETLINK, _, NETLINK_AUDIT) */
        uint32_t a2[6] = { 16, 0, 1, 0, 0, 0 };      /* 同 domain，别的 protocol */
        uint32_t a3[6] = { 2, 0, 9, 0, 0, 0 };       /* AF_INET + 9（无关） */
        uint32_t a4[6] = { 2, 0, 1, 0, 0, 0 };
        uint32_t m1[6] = { 0, 0, 0x2000, 0, 0, 0 };  /* mknodat S_IFCHR */
        uint32_t m2[6] = { 0, 0, 0x6000, 0, 0, 0 };  /* S_IFBLK */
        uint32_t m3[6] = { 0, 0, 0xA000, 0, 0, 0 };  /* S_IFLNK：不是设备节点 */
        uint32_t m4[6] = { 0, 0, 0x8000, 0, 0, 0 };  /* S_IFREG */
        uint32_t m5[6] = { 0, 0, 0x1000, 0, 0, 0 };  /* S_IFIFO */
        uint32_t m6[6] = { 0, 0, 0x4000, 0, 0, 0 };  /* S_IFDIR */

        g[0] = gate2(198, WSF_ERRNO, 97, 0, 0xffffffffu, 16, 2, 0xffffffffu, 9,
                     WSF_ELSE_ALLOW);
        g[1] = gate2(33, WSF_ERRNO0, 0, 2, 0x9000u, 0, 2, 0x2000u, 0x2000u,
                     WSF_ELSE_TRACE);
        g[2] = ent(56, WSF_TRACE);
        g[3] = gate1(300, WSF_ERRNO0, 0, 3, 0x1000u, 0x1000u, WSF_ELSE_ALLOW);

        k = wsl1_seccomp_build(g, 4, AUDIT_ARCH_AARCH64, f, WSL1_SECCOMP_MAX_INSNS);
        check(k > 0, "门控表 build 成功");
        if (k > 0) {
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 198, a1) == ACT_ENOSUP,
                  "socket 审计 netlink -> EAFNOSUPPORT");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 198, a2) == ACT_ALLOW,
                  "socket 其它 netlink proto -> ALLOW");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 198, a3) == ACT_ALLOW,
                  "socket AF_INET -> ALLOW");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 198, a4) == ACT_ALLOW,
                  "socket 普通 -> ALLOW");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 198, NULL) == ACT_ALLOW,
                  "socket 参数全 0 -> ALLOW");

            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 33, m1) == ACT_ERRNO0,
                  "mknodat CHR -> 直接返回 0");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 33, m2) == ACT_ERRNO0,
                  "mknodat BLK -> 直接返回 0");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 33, m3) == ACT_TRACE,
                  "mknodat 符号链接 -> TRACE");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 33, m4) == ACT_TRACE,
                  "mknodat 普通文件 -> TRACE");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 33, m5) == ACT_TRACE,
                  "mknodat FIFO -> TRACE");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 33, m6) == ACT_TRACE,
                  "mknodat 目录 -> TRACE");

            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 300,
                                    (uint32_t[6]){0, 0, 0, 0x1000, 0, 0}) == ACT_ERRNO0,
                  "单参数门控：命中 -> ERRNO0");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 300,
                                    (uint32_t[6]){0, 0, 0, 0x0fff, 0, 0}) == ACT_ALLOW,
                  "单参数门控：未命中 -> ALLOW");

            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 56, NULL) == ACT_TRACE,
                  "门控表里的普通 TRACE 不受影响");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 99, NULL) == ACT_ALLOW,
                  "门控表里未登记号 -> ALLOW");

            /*
             * 门控叶里的"系统调用号不匹配"也必须放行。
             *
             * 1.33 初版把 JEQ nr 的不匹配分支引到 RET else，于是紧挨着
             * mknodat(33) / socket(198) / 300 这些门控楼的未登记号（31/32/
             * 34/197/199/299/301）会拿到门控的 else 动作（TRACE），
             * seccomp_audit() 因此在条目 31 上判失败、整套退回全量 ptrace。
             */
            {
                static const int near_nr[] = {
                    31, 32, 34, 197, 199, 299, 301, 54, 55, 57, 58,
                };
                for (size_t i = 0; i < sizeof(near_nr) / sizeof(near_nr[0]); i++) {
                    int nr = near_nr[i];
                    uint32_t a = wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, nr, NULL);
                    if (a != ACT_ALLOW) {
                        printf("FAIL: 门控叶旁的未登记号 nr=%d got=0x%x（应为 ALLOW）\n",
                               nr, a);
                        fails++;
                    }
                }
                /* 不管参数是什么，未登记的号都不能被门控逻辑带跑 */
                uint32_t chr[6] = { 0, 0, 0x2000, 0, 0, 0 };
                uint32_t aud[6] = { 16, 0, 9, 0, 0, 0 };
                if (wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 32, chr) != ACT_ALLOW ||
                    wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 199, aud) != ACT_ALLOW) {
                    printf("FAIL: 未登记号即使参数与门控命中形状相同也必须 ALLOW\n");
                    fails++;
                }
            }
        }
    }

    /* 门控项混在大表里时跳转偏移仍然正确（各位置都查一遍） */
    {
        struct wsf_entry big[80];
        int n = 0;
        for (int i = 0; i < 80; i++)
            big[n++] = ent(20 + i * 5, (i % 3 == 0) ? WSF_ERRNO0 : WSF_TRACE);
        /* 插到不同位置的门控规则 */
        big[n++] = gate2(56, WSF_ERRNO, 97, 0, 0xffffffffu, 16, 2, 0xffffffffu, 9,
                         WSF_ELSE_ALLOW);
        big[n++] = gate2(221, WSF_ERRNO0, 0, 2, 0x9000u, 0, 2, 0x2000u, 0x2000u,
                         WSF_ELSE_TRACE);
        big[n++] = gate1(439, WSF_ERRNO0, 0, 1, 0xffu, 7, WSF_ELSE_ALLOW);
        k = wsl1_seccomp_build(big, n, AUDIT_ARCH_AARCH64, f, WSL1_SECCOMP_MAX_INSNS);
        check(k > 0 && k <= WSL1_SECCOMP_MAX_INSNS, "大表（含门控）build 成功");
        if (k > 0) {
            uint32_t sa[6] = { 16, 0, 9, 0, 0, 0 };
            uint32_t sd[6] = { 0, 0, 0x2000, 0, 0, 0 };
            uint32_t dr[6] = { 0, 7, 0, 0, 0, 0 };
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 56, sa) == ACT_ENOSUP,
                  "大表：56 门控命中");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 56, NULL) == ACT_ALLOW,
                  "大表：56 门控未命中");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 221, sd) == ACT_ERRNO0,
                  "大表：221 设备节点");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 221, NULL) == ACT_TRACE,
                  "大表：221 非设备节点");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 439, dr) == ACT_ERRNO0,
                  "大表：439 门控命中");
            check(wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, 439, NULL) == ACT_ALLOW,
                  "大表：439 门控未命中");
            int bad = 0;
            for (int i = 0; i < 80; i++) {
                long nr = 20 + i * 5;
                uint32_t want = (i % 3 == 0) ? ACT_ERRNO0 : ACT_TRACE;
                if (nr == 56 || nr == 221 || nr == 439) continue;
                if (wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, (int)nr, NULL) != want)
                    bad++;
            }
            check(bad == 0, "大表：其余 80 条普通规则动作全部正确");

            /* 大表里所有未登记号（含紧挨门控条的号）必须全部 ALLOW */
            bad = 0;
            for (int nr = 0; nr < 1024; nr++) {
                if (nr == 56 || nr == 221 || nr == 439) continue;
                if ((nr >= 20 && nr < 20 + 80 * 5 && (nr - 20) % 5 == 0)) continue;
                uint32_t a = wsl1_seccomp_eval(f, k, AUDIT_ARCH_AARCH64, nr, NULL);
                if (a != ACT_ALLOW) {
                    bad++;
                    if (bad <= 3)
                        printf("FAIL: 大表未登记 nr=%d got=0x%x（应为 ALLOW）\n", nr, a);
                }
            }
            check(bad == 0, "大表：未登记号全部 ALLOW");
        }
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
    e[n++] = ent(SYS_getuid, WSF_ERRNO0);
    e[n++] = ent(SYS_geteuid, WSF_ERRNO0);
    e[n++] = ent(SYS_openat, WSF_TRACE);
    e[n++] = ent(SYS_newfstatat, WSF_TRACE);
    /* 门控：假号 1000（内核未实现）：args[0]==7 -> 返回 0，否则 ALLOW（落到内核 ENOSYS） */
    e[n++] = gate1(1000, WSF_ERRNO0, 0, 0, 0xffffffffu, 7, WSF_ELSE_ALLOW);
    /* 门控：假号 1001：args[0]==3 -> EAFNOSUPPORT(97)，否则 ALLOW */
    e[n++] = gate2(1001, WSF_ERRNO, 97, 0, 0xffffffffu, 3, 1, 0xffu, 0, WSF_ELSE_ALLOW);
    /* 一堆不存在的号凑出树的结构（1000+ 在两种架构上都不是合法 syscall） */
    for (int i = 0; i < 40; i++) {
        e[n] = ent(2000 + i * 3, (i & 1) ? WSF_TRACE : WSF_ERRNO0);
        n++;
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

        /* 4) 门控命中：假号 1000 + args[0]=7 -> 直接返回 0（不会到达内核派发） */
        errno = 0;
        r = syscall(1000, 7L, 0L, 0L, 0L, 0L, 0L);
        if (r != 0) _exit(13);
        /* 门控未命中：放行到内核 -> ENOSYS */
        errno = 0;
        r = syscall(1000, 8L, 0L, 0L, 0L, 0L, 0L);
        if (r != -1 || errno != ENOSYS) _exit(14);

        /* 5) 双参数门控：args[0]==3 且 args[1]&0xff==0 -> EAFNOSUPPORT */
        errno = 0;
        r = syscall(1001, 3L, 0L, 0L, 0L, 0L, 0L);
        if (r != -1 || errno != EAFNOSUPPORT) _exit(15);
        /* 第一个参数不匹配 -> 放行 -> 内核 ENOSYS */
        errno = 0;
        r = syscall(1001, 4L, 0L, 0L, 0L, 0L, 0L);
        if (r != -1 || errno != ENOSYS) _exit(16);
        /* 第二个参数不匹配 -> 放行 -> 内核 ENOSYS */
        errno = 0;
        r = syscall(1001, 3L, 1L, 0L, 0L, 0L, 0L);
        if (r != -1 || errno != ENOSYS) _exit(17);

        /* 6) 门控条旁边的未登记号 999 / 1999：必须放行到内核 -> ENOSYS
         *    （1.33 初版这里会被门控叶的 else 动作带成 TRACE/ERRNO0） */
        errno = 0;
        r = syscall(999, 0L, 0L, 0L, 0L, 0L, 0L);
        if (r != -1 || errno != ENOSYS) _exit(18);
        errno = 0;
        r = syscall(1999, 0L, 0L, 0L, 0L, 0L, 0L);
        if (r != -1 || errno != ENOSYS) _exit(19);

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
