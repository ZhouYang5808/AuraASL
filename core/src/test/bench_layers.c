/*
 * bench_layers.c - 分层基准：量化每个 ptrace 停点里"非必要开销"占多少
 *
 * 整条 syscall 翻译链的成本可以拆成三层：
 *   1) 内核/tracer 的固有成本（waitpid + GETREGSET + writev + SETREGSET + CONT）
 *      —— 这一层压不下去，除非减少停点数量
 *   2) 读 tracee 的路径字符串          —— 旧实现会在页尾退化成逐字 PEEKDATA
 *   3) 查每线程状态                    —— 旧实现是线性扫描 4096 槽
 *
 * 第 2、3 层是纯浪费，这个基准就是量它们。host 上可以直接链接真实的 mem.c
 * （-DWSL1_HOSTTEST 只为绕过 aarch64 的编译期断言，逻辑一字未改）。
 *
 * 编译运行：gcc -O2 -DWSL1_HOSTTEST -I core/src/main/cpp \
 *              core/src/main/cpp/mem.c core/src/test/bench_layers.c -o /tmp/bench && /tmp/bench
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <time.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include "wsl1.h"

/* ---------------- 计时 ---------------- */

static double now_us(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec * 1e6 + (double)ts.tv_nsec / 1e3;
}

/* ---------------- 第 2 层：读路径字符串 ---------------- */

/* 旧实现：一次读 128 字节，长度不符就整段退化成逐字 PEEKDATA */
static int readstr_old(pid_t tid, uintptr_t addr, char *out, size_t cap)
{
    size_t off = 0;
    if (!addr || cap == 0) return -1;
    while (off < cap - 1) {
        size_t chunk = cap - 1 - off;
        if (chunk > 128) chunk = 128;
        if (wmem_read(tid, addr + off, out + off, chunk)) {
            if (off == 0) return -1;
            break;
        }
        for (size_t i = 0; i < chunk; i++)
            if (out[off + i] == 0) return 0;
        off += chunk;
    }
    out[cap - 1] = 0;
    return 0;
}

#define MAPBASE ((void *)0x40000000UL)
#define NREAD   20000

static pid_t spawn_stopped_child(char *string)
{
    pid_t pid = fork();
    if (pid == 0) {
        char *p = mmap(MAPBASE, 4096, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
        if (p == MAP_FAILED) _exit(1);
        /*
         * 故意让字符串的 NUL 正好落在页尾：
         * 后面紧接着就是未映射页 —— 栈顶的 argv/env、堆块尾部都是这个样子。
         */
        strcpy(p + 4096 - (strlen(string) + 1), string);
        if (ptrace(PTRACE_TRACEME, 0, 0, 0)) _exit(2);
        raise(SIGSTOP);
        for (;;) pause();
    }
    if (pid < 0) { perror("fork"); exit(1); }
    int st = 0;
    while (waitpid(pid, &st, 0) < 0) { }
    return pid;
}

/* ---------------- 第 3 层：查线程状态 ---------------- */

struct fake_ts {
    int tid, sess, stage, expect, newborn, fix_kind;
    int64_t fix_ret;
    uintptr_t fix_buf, fix_len;
    char pad[16];
};

#define NSLOT 4096
static struct fake_ts tab[NSLOT];

static struct fake_ts *get_old(pid_t tid)
{
    int free_slot = -1;
    for (int i = 0; i < NSLOT; i++) {
        if (tab[i].tid == tid) return &tab[i];
        if (tab[i].tid == 0 && free_slot < 0) free_slot = i;
    }
    return free_slot >= 0 ? &tab[free_slot] : NULL;
}

#define CACHE 1024
static struct fake_ts *cache[CACHE];
static int hi;

static struct fake_ts *get_new(pid_t tid)
{
    unsigned h = (unsigned)tid & (CACHE - 1);
    struct fake_ts *c = cache[h];
    if (c && c->tid == tid) return c;
    for (int i = 0; i < hi; i++)
        if (tab[i].tid == tid) { cache[h] = &tab[i]; return &tab[i]; }
    return NULL;
}

int main(void)
{
    char out[4096];

    /* ---- 第 2 层 ---- */
    const char *sample = "/usr/lib/aarch64-linux-gnu/libc.so.6";
    pid_t child = spawn_stopped_child((char *)sample);
    uintptr_t addr = (uintptr_t)MAPBASE + 4096 - (strlen(sample) + 1);

    /* 预热 + 正确性检查 */
    memset(out, 0, sizeof(out));
    if (wmem_readstr(child, addr, out, sizeof(out)) || strcmp(out, sample)) {
        printf("读串失败，基准无效：%s\n", out);
        return 1;
    }
    memset(out, 0, sizeof(out));
    int old_rc = readstr_old(child, addr, out, sizeof(out));
    if (old_rc || strcmp(out, sample)) {
        /*
         * 这正是旧实现的真实行为：字符串贴着页尾时，128 字节整读会短读，
         * wmem_read 认定失败，于是整条路径"读不到" —— 上层把它当成
         * "无法改写"直接放行，这个 path 根本没有被翻译（功能性 bug，不只是慢）。
         */
        printf("  注意：旧实现在页尾返回 %d（放弃翻译这条路径）\n", old_rc);
    }

    double t0 = now_us();
    for (int i = 0; i < NREAD; i++) readstr_old(child, addr, out, sizeof(out));
    double t_old = now_us() - t0;
    (void)t_old;

    t0 = now_us();
    for (int i = 0; i < NREAD; i++) wmem_readstr(child, addr, out, sizeof(out));
    double t_new = now_us() - t0;

    printf("== 第 2 层：读 tracee 字符串（%d 字节路径，NUL 正好落在页尾）==\n", (int)strlen(sample));
    printf("  旧实现: 短读当成失败 -> 放弃翻译（功能问题，不产生正确结果，故不计速）\n");
    printf("  新实现: %7.2f us/次（1 次 process_vm_readv，按页对齐、接受短读）\n\n",
           t_new / NREAD);

    ptrace(PTRACE_KILL, child, 0, 0);
    waitpid(child, NULL, 0);

    /* ---- 第 4 层：exec argv 批量读写（1.33）---- */
    {
        enum { NB = 12, OFF = 64, REGION = 0x4000 };
        uintptr_t region = 0x60000000UL;
        const int niter = 5000;
        char raw[NB * OFF];
        char slots[NB * 512];
        char blob[NB * OFF];
        size_t offs[NB];
        uintptr_t outa[NB];
        size_t blen = 0;

        for (int i = 0; i < NB; i++) {
            snprintf(raw + i * OFF, OFF, "/usr/lib/aarch64-linux-gnu/libx%d.so", i);
            offs[i] = blen;
            memcpy(blob + blen, raw + i * OFF, strlen(raw + i * OFF) + 1);
            blen += strlen(raw + i * OFF) + 1;
        }

        pid_t c2 = fork();
        if (c2 == 0) {
            void *m = mmap((void *)0x60000000UL, REGION, PROT_READ | PROT_WRITE,
                           MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
            if (m == MAP_FAILED) _exit(1);
            if (ptrace(PTRACE_TRACEME, 0, 0, 0)) _exit(2);
            raise(SIGSTOP);
            for (;;) {
                /* 父进程通过 /proc/pid/mem 模式？不：直接在这里用 pause 循环即可，
                   区域内容由父进程在停点里用 process_vm_writev 填 */
                pause();
            }
        }
        (void)region;
        int st2 = 0;
        if (waitpid(c2, &st2, 0) < 0 || !WIFSTOPPED(st2)) {
            printf("第 4 层基准：子进程没有停下\n");
            ptrace(PTRACE_KILL, c2, 0, 0);
            waitpid(c2, NULL, 0);
            return 1;
        }
        /* 先把字符串写进子进程区域 */
        for (int i = 0; i < NB; i++)
            wmem_write(c2, region + (uintptr_t)i * OFF, raw + i * OFF,
                       strlen(raw + i * OFF) + 1);
        {
            uintptr_t base = region;
            uintptr_t ptrs[NB];
            for (int i = 0; i < NB; i++) ptrs[i] = base + (uintptr_t)i * OFF;
            uintptr_t sp = region + REGION;

            double t0b = now_us();
            for (int k = 0; k < niter; k++)
                for (int i = 0; i < NB; i++)
                    wmem_readstr(c2, ptrs[i], slots + i * 512, 512);
            double t_oldb = now_us() - t0b;

            t0b = now_us();
            for (int k = 0; k < niter; k++) {
                if (!wmem_readstrs(c2, ptrs, NB, slots, 512)) break;
            }
            double t_newb = now_us() - t0b;

            t0b = now_us();
            for (int k = 0; k < niter; k++) {
                wmem_scratch_reset_at(c2, sp);
                for (int i = 0; i < NB; i++)
                    if (!wmem_str(c2, raw + i * OFF)) break;
            }
            double t_oldw = now_us() - t0b;

            t0b = now_us();
            for (int k = 0; k < niter; k++) {
                wmem_scratch_reset_at(c2, sp);
                if (wmem_place_blob(c2, blob, blen, offs, NB, outa)) break;
            }
            double t_neww = now_us() - t0b;

            printf("== 第 4 层：exec %d 个 argv 字符串（1.33 批量调用）==\n", NB);
            printf("  读：逐串 %7.2f us/批 -> wmem_readstrs  %7.2f us/批（1 次 readv）\n",
                   t_oldb / niter, t_newb / niter);
            printf("  写：逐串 %7.2f us/批 -> wmem_place_blob %7.2f us/批（1 次 writev）\n\n",
                   t_oldw / niter, t_neww / niter);
        }
        ptrace(PTRACE_KILL, c2, 0, 0);
        waitpid(c2, NULL, 0);
    }

    /* ---- 第 3 层 ---- */
    const int live = 64;
    for (int i = 0; i < live; i++) { tab[i].tid = 1000 + i; tab[i].sess = 1; }
    hi = live;
    for (int i = 0; i < live; i++) get_new(tab[i].tid);

    const int NLOOK = 200000;
    volatile int sink = 0;

    t0 = now_us();
    for (int i = 0; i < NLOOK; i++) {
        struct fake_ts *p = get_old(1000 + (i % live));
        if (p) sink += p->sess;
    }
    t_old = now_us() - t0;

    t0 = now_us();
    for (int i = 0; i < NLOOK; i++) {
        struct fake_ts *p = get_new(1000 + (i % live));
        if (p) sink += p->sess;
    }
    t_new = now_us() - t0;

    printf("== 第 3 层：每线程状态查找（%d 个活跃线程，平均扫 %d 个槽）==\n", live, live / 2);
    printf("  旧实现（每次从 0 线性扫）: %7.3f us/次\n", t_old / NLOOK);
    printf("  新实现（直接映射缓存命中）: %7.3f us/次\n", t_new / NLOOK);
    printf("  每个停点要查 3 次（进入/退出/清理）\n\n");

    (void)sink;
    printf("结论：一条路径 syscall 的固定成本 ≈ waitpid + GETREGSET + writev + SETREGSET + CONT，\n");
    printf("      上面两层原本是纯浪费。真机上的实时数字看终端日志里的「性能：… 停点/秒」。\n");
    return 0;
}
