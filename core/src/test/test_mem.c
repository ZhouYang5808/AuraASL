/*
 * test_mem.c - 1.33 tracee 内存批量读写的正确性测试（host，需 ptrace）
 *
 * 覆盖：
 *   - wmem_read_ptrs：一次读出 argv 指针数组（遇 NULL 停）；
 *   - wmem_readstrs：多 iovec 一次读多个字符串；字符串放不下 / 跨页时返回 0
 *     让调用方回退；逐个 wmem_readstr 跨页仍能读全；
 *   - wmem_place_blob：把字符串池一次写进 tracee 栈，偏移正确；
 *   - wmem_ptrs：数组 + 结尾 NULL 一次写入（读回校验）。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include "wsl1.h"

static int fails;

static void check(int cond, const char *msg)
{
    if (!cond) { fails++; printf("FAIL: %s\n", msg); }
}

#define SLOT 512

int main(void)
{
    char *base = mmap(NULL, 0x4000, PROT_READ | PROT_WRITE,
                      MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (base == MAP_FAILED) { perror("mmap"); return 1; }

    /* 三个普通字符串 */
    strcpy(base + 0, "alpha");
    strcpy(base + 64, "/usr/lib/aarch64-linux-gnu/libc.so.6");
    strcpy(base + 160, "");
    /* 超长字符串（> SLOT-1）：批量读应失败并要求回退 */
    memset(base + 0x800, 'x', 600);
    base[0x800 + 600] = 0;
    /* 跨页字符串：起点在页尾前 10 字节，字符串本身 11 字节 + NUL */
    memcpy(base + 0x2000 - 10, "0123456789X", 12);

    uintptr_t *ptrs = (uintptr_t *)(base + 256);
    ptrs[0] = (uintptr_t)(base + 0);
    ptrs[1] = (uintptr_t)(base + 64);
    ptrs[2] = (uintptr_t)(base + 160);
    ptrs[3] = 0;

    pid_t pid = fork();
    if (pid < 0) { perror("fork"); return 1; }
    if (pid == 0) {
        if (ptrace(PTRACE_TRACEME, 0, 0, 0)) _exit(2);
        raise(SIGSTOP);
        for (;;) pause();
    }

    int st = 0;
    if (waitpid(pid, &st, 0) < 0 || !WIFSTOPPED(st)) {
        printf("FAIL: 子进程没有停在初始 stop\n");
        return 1;
    }

    /* ---- 1) 指针数组 ---- */
    uintptr_t out_ptrs[8];
    int np = wmem_read_ptrs(pid, (uintptr_t)ptrs, out_ptrs, 8);
    check(np == 3, "wmem_read_ptrs 读到的个数应为 3");
    check(out_ptrs[0] == (uintptr_t)(base + 0) &&
          out_ptrs[1] == (uintptr_t)(base + 64) &&
          out_ptrs[2] == (uintptr_t)(base + 160), "wmem_read_ptrs 内容正确");

    /* ---- 2) 批量读字符串 ---- */
    char *slots = malloc((size_t)8 * SLOT);
    int ok = wmem_readstrs(pid, out_ptrs, 3, slots, SLOT);
    check(ok == 1, "wmem_readstrs 3 个普通串成功");
    if (ok) {
        check(strcmp(slots + 0 * SLOT, "alpha") == 0, "slot0 = alpha");
        check(strcmp(slots + 1 * SLOT, "/usr/lib/aarch64-linux-gnu/libc.so.6") == 0,
              "slot1 路径正确");
        check(slots[2 * SLOT] == 0, "slot2 空串");
    }

    /* 含空字符串也必须是成功（空串在槽里只有一个 NUL） */
    /* 超长字符串：批量失败，回退逐串读能读全 */
    {
        uintptr_t bad[2] = { (uintptr_t)(base + 0x800), (uintptr_t)(base + 64) };
        check(wmem_readstrs(pid, bad, 2, slots, SLOT) == 0,
              "超长字符串让批量读返回 0（调用方回退）");
        char one[4096], two[4096];
        check(wmem_readstr(pid, bad[0], one, sizeof(one)) == 0 && strlen(one) == 600,
              "回退 wmem_readstr 能读全 600 字节");
        check(wmem_readstr(pid, bad[1], two, sizeof(two)) == 0 &&
              strcmp(two, "/usr/lib/aarch64-linux-gnu/libc.so.6") == 0,
              "回退 wmem_readstr 读普通串");
    }

    /* 跨页字符串：批量读在页边界处读不到 NUL -> 返回 0；逐个读能读全 */
    {
        uintptr_t cross[1] = { (uintptr_t)(base + 0x2000 - 10) };
        check(wmem_readstrs(pid, cross, 1, slots, SLOT) == 0,
              "跨页字符串批量读返回 0（页内没有 NUL）");
        char one[256];
        check(wmem_readstr(pid, cross[0], one, sizeof(one)) == 0 &&
              strcmp(one, "0123456789X") == 0,
              "跨页字符串逐个读取完整");
    }

    /* ---- 3) 字符串池一次写入 + 指针数组 ---- */
    {
        const char blob[] = "one\0/two/path\0three\0";
        size_t offs[3] = { 0, 4, 14 };
        /* 偏移校验：blob[0]="one" len4; blob[4]="/two/path" len10; blob[14]="three" */
        uintptr_t addrs[3];
        check(offs[1] == 4 && offs[2] == 14, "测试自身偏移");
        check(memcmp(blob + 14, "three", 6) == 0, "测试自身池布局");

        /* host 测试里 wsl1_regs 布局与 x86_64 不同，直接给一个已知可写的 sp */
        wmem_scratch_reset_at(pid, (uintptr_t)(base + 0x4000));
        int rc = wmem_place_blob(pid, blob, sizeof(blob), offs, 3, addrs);
        check(rc == 0, "wmem_place_blob 成功");
        if (rc == 0) {
            char got[3][64];
            check(wmem_readstr(pid, addrs[0], got[0], sizeof(got[0])) == 0 &&
                  strcmp(got[0], "one") == 0, "池写入 addr0 = one");
            check(wmem_readstr(pid, addrs[1], got[1], sizeof(got[1])) == 0 &&
                  strcmp(got[1], "/two/path") == 0, "池写入 addr1 = /two/path");
            check(wmem_readstr(pid, addrs[2], got[2], sizeof(got[2])) == 0 &&
                  strcmp(got[2], "three") == 0, "池写入 addr2 = three");

            uintptr_t arr = wmem_ptrs(pid, addrs, 3);
            check(arr != 0, "wmem_ptrs 成功");
            if (arr) {
                uintptr_t back[4] = { 0, 0, 0, 0 };
                check(wmem_read(pid, arr, back, sizeof(back)) == 0, "读回指针数组");
                check(back[0] == addrs[0] && back[1] == addrs[1] && back[2] == addrs[2],
                      "指针数组内容正确");
                check(back[3] == 0, "指针数组以 NULL 结尾");
            }
        }
    }

    /* ---- 4) n=0 / 边界 ---- */
    check(wmem_readstrs(pid, out_ptrs, 0, slots, SLOT) == 0, "n=0 返回 0");
    check(wmem_readstrs(pid, NULL, 2, slots, SLOT) == 0, "空指针返回 0");

    free(slots);
    ptrace(PTRACE_KILL, pid, 0, 0);
    waitpid(pid, NULL, 0);

    if (fails) {
        printf("MEM BATCH: %d FAILED\n", fails);
        return 1;
    }
    printf("MEM BATCH PASS\n");
    return 0;
}
