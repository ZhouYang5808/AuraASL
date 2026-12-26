/*
 * seccomp_filter.h - 生成 AuraASL 的 seccomp-bpf 过滤器
 *
 * 设计目标（1.32）：
 *
 *   1) 只拦翻译表里的 syscall，其余 ALLOW（1.x 起就如此）。
 *   2) 查找从"逐条线性比较"改成按号二分：read/write/futex 这类高频但
 *      不拦的调用，以前要把整张表 60 多条比较全部走完；现在最多 7 条
 *      JGT。过滤器在**每一次**系统调用上都会执行，这层开销是乘在所有
 *      syscall 上的，省下来最划算。
 *   3) 能在过滤器里直接给出结果的调用不再进 ptrace：
 *        - K_FAKE0（mount/chroot/setuid/fchown 家族…）：本来就是"丢弃
 *          这次调用、返回 0"，用 SECCOMP_RET_ERRNO|0 让内核直接返回 0；
 *        - fake_root 下的 getuid/geteuid/getgid/getegid：同样直接返回 0。
 *      dpkg 解包每个文件都要 fchownat，以前每次都是 入口+出口 两个
 *      ptrace 停点；现在一个都没有。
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

/* 单个 syscall 在过滤器里的处理方式 */
#define WSF_TRACE   0       /* SECCOMP_RET_TRACE：产生停点交给 ptrace */
#define WSF_ERRNO0  1       /* SECCOMP_RET_ERRNO|0：直接返回 0，不产生停点 */

struct wsf_entry {
    long nr;
    int  action;
};

#define WSL1_SECCOMP_MAX_ENTRIES 128
#define WSL1_SECCOMP_MAX_INSNS   640

/*
 * 生成过滤器。entries 不必有序（内部用插入排序 + 去重，全部栈上完成，
 * 因为调用点在 fork 出来的子进程里，不能碰 malloc）。
 * 返回值：写入 out 的指令数（>=2）；容量不足/跳转越界返回 -1。
 */
int wsl1_seccomp_build(const struct wsf_entry *in, int n, uint32_t arch,
                       struct sock_filter *out, int max);

/*
 * 指令解释器（只覆盖本模块生成的几种指令），测试用：
 * 返回该次调用最终得到的 SECCOMP_RET_* 动作（含低 16 位 data）。
 */
uint32_t wsl1_seccomp_eval(const struct sock_filter *f, int n,
                           uint32_t arch, int nr);

#endif
