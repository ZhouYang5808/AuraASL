/*
 * mem.c - tracee 内存读写 + 栈上临时区
 *
 * 翻译后的路径/argv 必须写回 tracee 自己的地址空间，否则内核读不到。
 * 早期做法是在 tracee 里 mmap 一块"竞技场"，但那要求 tracee 正处于
 * 可注入的停点，并且每次 exec 后都要重建，实际非常脆弱：
 *   - 在 syscall 停点上注入会踩掉正在处理的这次 syscall
 *   - exec 后地址空间被换掉，必须抢在新程序第一个 syscall 之前重新注入
 * 这里改成直接用 tracee 的栈：sp 下方（red zone 之外）本来就是未使用区域，
 * 只要在 syscall 入口停点上写入，内核执行该 syscall 时一定能读到。
 * 代价是每次 syscall 都要重置游标，但完全不碰 tracee 的映射布局。
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <elf.h>
#include <sys/ptrace.h>
#include <sys/uio.h>
#include <asm/ptrace.h>
#include <asm/unistd.h>
#include "wsl1.h"
#include "log.h"

#ifndef __NR_process_vm_readv
#define __NR_process_vm_readv  270
#define __NR_process_vm_writev 271
#endif

#if !defined(__aarch64__) && !defined(WSL1_HOSTTEST)
#error "core 目前只实现 aarch64（Android 14 arm64-v8a）"
#endif

int getregs(pid_t tid, struct wsl1_regs *r)
{
    struct iovec iov = { r, sizeof(*r) };
    return ptrace(PTRACE_GETREGSET, tid, (void *)(uintptr_t)NT_PRSTATUS, &iov);
}

int setregs(pid_t tid, const struct wsl1_regs *r)
{
    struct iovec iov = { (void *)r, sizeof(*r) };
    return ptrace(PTRACE_SETREGSET, tid, (void *)(uintptr_t)NT_PRSTATUS, &iov);
}

/* ---------------- 原始内存访问 ---------------- */

static ssize_t vm_read(pid_t tid, uintptr_t addr, void *buf, size_t len)
{
    struct iovec local = { buf, len };
    struct iovec remote = { (void *)addr, len };
    long n = syscall(__NR_process_vm_readv, tid, &local, 1, &remote, 1, 0);
    if (n < 0) return -1;
    return n;
}

static ssize_t vm_write(pid_t tid, uintptr_t addr, const void *buf, size_t len)
{
    struct iovec local = { (void *)buf, len };
    struct iovec remote = { (void *)addr, len };
    long n = syscall(__NR_process_vm_writev, tid, &local, 1, &remote, 1, 0);
    if (n < 0) return -1;
    return n;
}

int wmem_read(pid_t tid, uintptr_t addr, void *buf, size_t len)
{
    if (!addr) return -1;
    if (vm_read(tid, addr, buf, len) == (ssize_t)len) return 0;
    /* 回退到 PEEKDATA（某些 SELinux 策略会拦 process_vm_readv） */
    uint8_t *p = buf;
    while (len) {
        errno = 0;
        long w = ptrace(PTRACE_PEEKDATA, tid, (void *)addr, 0);
        if (w == -1 && errno) return -1;
        size_t n = len < sizeof(w) ? len : sizeof(w);
        memcpy(p, &w, n);
        p += n; addr += n; len -= n;
    }
    return 0;
}

int wmem_write(pid_t tid, uintptr_t addr, const void *buf, size_t len)
{
    if (!addr) return -1;
    if (vm_write(tid, addr, buf, len) == (ssize_t)len) return 0;
    const uint8_t *p = buf;
    while (len) {
        size_t n = len < sizeof(long) ? len : sizeof(long);
        long w = 0;
        if (n < sizeof(long)) {
            if (wmem_read(tid, addr, &w, sizeof(long))) return -1;
        }
        memcpy(&w, p, n);
        if (ptrace(PTRACE_POKEDATA, tid, (void *)addr, (void *)w)) return -1;
        p += n; addr += n; len -= n;
    }
    return 0;
}

/*
 * 逐字 PEEKDATA 兜底：只在 process_vm_readv 完全不可用时才会走到。
 * 一次 8 字节，代价很高，所以主路径一定要避免落到这里。
 */
static int readstr_words(pid_t tid, uintptr_t addr, char *out, size_t cap)
{
    size_t o = 0;

    while (o + sizeof(long) <= cap) {
        long w = 0;
        if (wmem_read(tid, addr + o, &w, sizeof(w))) {
            if (o == 0) return -1;
            break;
        }
        const char *p = (const char *)&w;
        for (size_t i = 0; i < sizeof(w); i++) {
            if (o + i >= cap - 1) { out[o + i < cap ? o + i : cap - 1] = 0; return 0; }
            out[o + i] = p[i];
            if (!p[i]) return 0;
        }
        o += sizeof(w);
    }
    out[o < cap ? o : cap - 1] = 0;
    return 0;
}

/*
 * 读 tracee 的 C 字符串。
 *
 * 这里是每个被拦截的 syscall 都要跑的热路径，所以读法必须容忍"短读"。
 * 早期实现一次要 128 字节，只要路径字符串后面紧跟着未映射的页
 * （栈顶的 argv/env、堆块尾部都很常见），读回长度就小于请求长度，
 * 于是整段被判成"读不到"——上层只好把这条路径原样放行，
 * 等于**完全没有翻译**（`core/src/test/bench_layers.c` 把这条行为钉住了）。
 *
 * 现在按页对齐、每段最多 512 字节地读：
 *   - 读到的字节里出现 NUL 就算成功；
 *   - 短读说明这一页就是 VMA 的尽头，字符串必然已经在里面结束。
 */
int wmem_readstr(pid_t tid, uintptr_t addr, char *out, size_t cap)
{
    const size_t page = 4096;
    size_t off = 0;

    if (!addr || cap < 2) return -1;

    while (off < cap - 1) {
        size_t room = cap - 1 - off;
        size_t to_page = page - (size_t)((addr + off) & (page - 1));
        size_t want = room < to_page ? room : to_page;
        ssize_t n;

        if (want > 512) want = 512;
        n = vm_read(tid, addr + off, out + off, want);
        if (n <= 0) {
            if (off == 0) return readstr_words(tid, addr, out, cap);
            break;
        }
        if (memchr(out + off, 0, (size_t)n)) return 0;
        off += (size_t)n;
        if ((size_t)n < want) break;     /* 这页读完了，后面没有映射 */
    }
    out[off < cap ? off : cap - 1] = 0;
    return 0;
}

/*
 * 批量读指针数组（exec 的 argv）：一条 process_vm_readv 读一整段，
 * 代替"每个指针一次系统调用"。
 *
 * handle_exec 以前对每个 argv 指针各调一次 wmem_read —— 一个 20 个参数
 * 的命令就是 20 次 process_vm_readv 外加 20 次 syscall 进出。命令行越长
 * 越贵，而 dpkg/apt 的维护脚本命令行普遍不短。
 *
 * 返回读到的指针个数（遇到 NULL 即停，不含结尾 NULL）；首读失败会退回
 * 单指针读取，保证 SELinux 拦 process_vm_readv 的环境仍可用。
 */
int wmem_read_ptrs(pid_t tid, uintptr_t addr, uintptr_t *out, int max)
{
    int got = 0;

    if (!addr || max <= 0) return 0;

    while (got < max) {
        size_t room = (size_t)(max - got) * sizeof(uintptr_t);
        size_t to_page = 4096 - (size_t)(addr & 4095);
        size_t want = room < 2048 ? room : 2048;
        ssize_t n;

        if (want > to_page) {
            if (to_page >= sizeof(uintptr_t)) want = to_page;
            else want = sizeof(uintptr_t);
        }

        n = vm_read(tid, addr, out + got, want);
        if (n <= 0) {
            if (got == 0) {
                uintptr_t p = 0;
                if (wmem_read(tid, addr, &p, sizeof(p)) || !p) return 0;
                out[0] = p;
                return 1;
            }
            break;
        }

        int cnt = (int)((size_t)n / sizeof(uintptr_t));
        if (cnt <= 0) break;
        if (cnt > max - got) cnt = max - got;

        for (int i = 0; i < cnt; i++) {
            if (out[got] == 0) return got;
            got++;
        }
        addr += (size_t)cnt * sizeof(uintptr_t);
        if (got >= max) break;

        /* 短读且不在指针边界：说明这一段到映射尽头了 */
        if ((size_t)n < want || (size_t)n % sizeof(uintptr_t)) break;
    }
    return got;
}

/*
 * 批量读 n 个字符串（exec 的 argv）。
 *
 * 每个指针一个 process_vm_readv 在一条 20 个参数的命令上就是 20 次系统调用。
 * process_vm_readv 本身就支持多组远程 iovec：这里给每个字符串准备一个固定
 * 槽（slot 字节，不跨页），一次调用全部读回来。任一槽读失败或字符串长到
 * 槽里放不下就整批返回 0，调用方回退到逐个 wmem_readstr（慢但一定正确）。
 */
static uintptr_t stack_alloc(pid_t tid, size_t len);

int wmem_readstrs(pid_t tid, const uintptr_t *ptrs, int n, char *slots, size_t slot)
{
    struct iovec li[256], ri[256];
    size_t lens[256];
    size_t total = 0;
    long got;

    if (!ptrs || !slots || n <= 0 || n > 256) return 0;
    if (slot < 2 || slot > 4096) return 0;

    for (int i = 0; i < n; i++) {
        uintptr_t a = ptrs[i];
        size_t to_page, len;

        if (!a) return 0;
        to_page = 4096 - (size_t)(a & 4095);
        len = slot - 1;
        if (to_page < len) len = to_page;
        if (len == 0) return 0;

        li[i].iov_base = slots + (size_t)i * slot;
        li[i].iov_len = len;
        ri[i].iov_base = (void *)a;
        ri[i].iov_len = len;
        lens[i] = len;
        total += len;
    }

    got = syscall(__NR_process_vm_readv, tid, li, (unsigned long)n,
                  ri, (unsigned long)n, 0);
    if (got < 0 || (size_t)got != total) return 0;

    for (int i = 0; i < n; i++) {
        char *b = slots + (size_t)i * slot;
        if (memchr(b, 0, lens[i]) == NULL) return 0;
        b[slot - 1] = 0;               /* 兜底终止（正常 NUL 已在读到的范围内） */
    }
    return 1;
}

/*
 * 把字符串池一次性写进 tracee 的栈（一次 process_vm_writev）。
 * exec 计划里的 ld.so 路径、--library-path、argv[0]、所有参数以前是每个串
 * 一次 wmem_str（一次系统调用），现在拼进一块连续内存一次写完。
 */
int wmem_place_blob(pid_t tid, const char *blob, size_t len,
                    const size_t *offs, int n, uintptr_t *out)
{
    uintptr_t base;

    if (!blob || len == 0) return -1;
    base = stack_alloc(tid, len);
    if (!base) return -1;
    if (wmem_write(tid, base, blob, len)) return -1;
    for (int i = 0; i < n; i++) out[i] = base + offs[i];
    return 0;
}

pid_t wsl1_tgid(pid_t tid)
{
    static struct { pid_t tid, tgid; } cache[256];
    static int ci;
    char path[64], buf[1024];
    pid_t tgid = tid;
    int fd, n;

    for (int i = 0; i < 256; i++)
        if (cache[i].tid == tid && cache[i].tid) return cache[i].tgid;

    snprintf(path, sizeof(path), "/proc/%d/status", (int)tid);
    fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        n = (int)read(fd, buf, sizeof(buf) - 1);
        close(fd);
        if (n > 0) {
            buf[n] = 0;
            char *p = strstr(buf, "\nTgid:");
            if (p && sscanf(p + 6, "%d", &tgid) != 1) tgid = tid;
        }
    }
    cache[ci].tid = tid;
    cache[ci].tgid = tgid;
    ci = (ci + 1) & 255;
    return tgid;
}

/* ---------------- 栈上临时区 ---------------- */

static __thread pid_t   g_stk_tid;
static __thread uintptr_t g_stk_base;
static __thread size_t  g_stk_used;

/*
 * 每个 syscall 入口停点调用一次。
 * sp 直接把已经在手的寄存器值传进来，省掉一次 PTRACE_GETREGSET ——
 * 早期版本在这里重新 getregs，等于每个路径 syscall 多两次上下文切换。
 */
void wmem_scratch_reset_at(pid_t tid, uintptr_t sp)
{
    g_stk_tid = tid;
    g_stk_used = 0;
    /* 留出 128 字节 red zone 和一页余量，避免碰到 tracee 正在用的栈帧 */
    g_stk_base = sp ? ((sp - 512) & ~(uintptr_t)15) : 0;
}

void wmem_scratch_reset(pid_t tid)
{
    struct wsl1_regs r;
    if (getregs(tid, &r)) { wmem_scratch_reset_at(tid, 0); return; }
    wmem_scratch_reset_at(tid, (uintptr_t)r.sp);
}

/*
 * 从 sp 下方往下分配。
 * 这里不再"先探测一字节能不能读"：探测本身是一次 process_vm_readv 往返，
 * 而紧接着的写入一定会把不可读暴露出来（写失败就当作无法改写，拒绝这次调用）。
 */
static uintptr_t stack_alloc(pid_t tid, size_t len)
{
    if (!g_stk_base || g_stk_tid != tid) return 0;
    len = (len + 15) & ~(size_t)15;
    if (!len || len > WSL1_SCRATCH_MAX) return 0;

    /*
     * 超限必须"失败"，绝不能回绕到起点。
     *
     * 以前这里是 g_stk_used = 0 后继续分配，于是新字符串会盖掉刚刚写好的
     * argv 指针数组（exec 时先写几百个字符串再写数组，一次长命令行就能
     * 超过 64KB）。表现是 execve 拿到一串垃圾指针 -> EFAULT，或者更糟：
     * 跑起了完全不相干的程序。分配失败至少是可见的、可拒绝的。
     */
    if (g_stk_used + len > WSL1_SCRATCH_MAX) return 0;

    g_stk_used += len;
    return g_stk_base - g_stk_used;
}

uintptr_t wmem_str(pid_t tid, const char *s)
{
    size_t len = strlen(s) + 1;
    uintptr_t a = stack_alloc(tid, len);
    if (!a) return 0;
    if (wmem_write(tid, a, s, len)) return 0;
    return a;
}

uintptr_t wmem_ptrs(pid_t tid, const uintptr_t *p, size_t n)
{
    uintptr_t a = stack_alloc(tid, (n + 1) * sizeof(uintptr_t));
    if (!a) return 0;
    /* 常见规模（<= 258 项）拼成一块一次写：以前写数组和写结尾 0 是两次系统调用 */
    if (n + 1 <= 260) {
        uintptr_t tmp[260];
        if (n) memcpy(tmp, p, n * sizeof(uintptr_t));
        tmp[n] = 0;
        if (wmem_write(tid, a, tmp, (n + 1) * sizeof(uintptr_t))) return 0;
        return a;
    }
    if (n && wmem_write(tid, a, p, n * sizeof(uintptr_t))) return 0;
    uintptr_t zero = 0;
    if (wmem_write(tid, a + n * sizeof(uintptr_t), &zero, sizeof(zero))) return 0;
    return a;
}
