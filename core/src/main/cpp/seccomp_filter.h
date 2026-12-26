/*
 * seccomp_filter.h - 生成 AuraASL 的 seccomp-bpf 过滤器
 *
 * 设计目标（1.32 / 1.33）：
 *
 *   1) 只拦翻译表里的 syscall，其余 ALLOW。
 *   2) 查找用按号二分：read/write/futex 这类高频但不拦的调用最多 6 条
 *      比较就落到 ALLOW。过滤器在**每一次**系统调用上都会执行。
 *   3) 能在过滤器里直接给出结果的调用不再进 ptrace：
 *        - K_FAKE0（mount/chroot/setuid/fchown 家族…）：本来就是"丢弃
 *          这次调用、返回 0"，用 SECCOMP_RET_ERRNO|0 让内核直接返回 0；
 *        - fake_root 下的 getuid/geteuid/getgid/getegid：同样直接返回 0；
 *        - 1.33 起支持**参数门控**（gate）：在同一条规则里看 syscall 的
 *          参数（低 32 位）再决定动作：
 *            socket(AF_NETLINK, *, NETLINK_AUDIT) -> 直接返回 EAFNOSUPPORT
 *              （其余 socket 一律 ALLOW，不再为每一次 socket() 付一个停点）
 *            mknodat(..., S_IFCHR/S_IFBLK, ...)     -> 设备节点直接返回 0
 *              （其余 mknodat 仍然 TRACE，因为路径还要翻译）
 *          门未命中时既可 ALLOW，也可 TRACE（见 else_action）。
 *   4) 判定树的内部节点先展开较小子树，跳转偏移取"近的一侧"，把最坏
 *      跳转距离压到整棵树的一半以内（BPF 跳转偏移只有 8 位）。
 *
 * 这个文件不依赖 Android 头，可以在 host 上用 test_seccomp_filter.c
 * 直接跑（解释器校验 + 真内核装载验证），所以单独拆出来。
 */
#ifndef WSL1_SECCOMP_FILTER_H
#define WSL1_SECCOMP_FILTER_H

#include <stdint.h>
#include <stddef.h>
#include <linux/filter.h>
#include <linux/seccomp.h>

/* 单条规则命中时的动作 */
#define WSF_TRACE   0       /* SECCOMP_RET_TRACE：产生停点交给 ptrace */
#define WSF_ALLOW   1       /* SECCOMP_RET_ALLOW：直接放行 */
#define WSF_ERRNO0  2       /* SECCOMP_RET_ERRNO|0：直接返回 0，不产生停点 */
#define WSF_ERRNO   3       /* SECCOMP_RET_ERRNO|data：直接返回 -data */

/* 参数门控类型 */
#define WSF_GATE_NONE 0     /* 不检查参数（默认，零初始化即此值） */
#define WSF_GATE_ARG  1     /* (args[gate_arg] & gate_mask) == gate_val */
#define WSF_GATE_ARG2 2     /* 上面这条 且 (args[gate2_arg] & gate2_mask) == gate2_val */

/* 门未命中时的动作（默认 ALLOW） */
#define WSF_ELSE_ALLOW 0
#define WSF_ELSE_TRACE 1

struct wsf_entry {
    long nr;
    int  action;        /* 命中时：WSF_TRACE / WSF_ALLOW / WSF_ERRNO0 / WSF_ERRNO */
    int  data;          /* WSF_ERRNO 时为正数 errno（如 97 = EAFNOSUPPORT） */
    int  gate;          /* WSF_GATE_NONE / WSF_GATE_ARG / WSF_GATE_ARG2 */
    int  gate_arg;      /* 第一个参数下标 0..5 */
    uint32_t gate_mask;
    uint32_t gate_val;
    int  gate2_arg;     /* 第二个参数下标 0..5 */
    uint32_t gate2_mask;
    uint32_t gate2_val;
    int  else_action;   /* 门未命中：WSF_ELSE_ALLOW(0) / WSF_ELSE_TRACE(1) */
};

#define WSL1_SECCOMP_MAX_ENTRIES 128
#define WSL1_SECCOMP_MAX_INSNS   768

/*
 * 生成过滤器。entries 不必有序（内部用插入排序 + 去重，全部栈上完成，
 * 因为调用点在 fork 出来的子进程里，不能碰 malloc）。
 * 返回值：写入 out 的指令数（>=4）；容量不足/跳转越界返回 -1。
 */
int wsl1_seccomp_build(const struct wsf_entry *in, int n, uint32_t arch,
                       struct sock_filter *out, int max);

/*
 * 指令解释器（只覆盖本模块生成的几种指令），测试用：
 * 返回该次调用最终得到的 SECCOMP_RET_* 动作（含低 16 位 data）。
 * args 可为 NULL（视为全 0），否则是 6 个 syscall 参数（64 位，与
 * seccomp_data.args 一致；过滤器只能看到低 32 位）。
 */
uint32_t wsl1_seccomp_eval(const struct sock_filter *f, int n,
                           uint32_t arch, int nr, const uint32_t args[6]);

#endif
