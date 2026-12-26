/*
 * seccomp_filter.c - 见头文件注释。
 */
#include "seccomp_filter.h"
#include <stddef.h>

struct wsf_sorted {
    long nr;
    int  action;
};

struct wsf_builder {
    struct sock_filter *f;
    int n;
    int max;
};

/*
 * 在 [lo, hi] 上生成判定树，返回这段代码的起始下标。
 *
 * 每个内部节点用一条 JGT（跳转偏移是 8 位的，所以生成后要回填）：
 *   JGT pivot -> 右子树（> pivot）
 *   否则落到左子树（<= pivot）
 * 叶子：
 *   JEQ nr -> 下一条 RET <action>
 *   否则跳过 1 条 -> RET ALLOW
 *
 * 指令数：叶子 3 条、内部节点 1 条，n 条最多 4n-1；再加上头部 4 条。
 * 每一层的右子树偏移 = 左子树长度 + 1，n <= 64 时不超过 130，远在 255
 * 之内；超了就报错让调用方退回线性过滤器（不会生成半个错误过滤器）。
 */
static int emit_tree(struct wsf_builder *b, const struct wsf_sorted *e,
                     int lo, int hi)
{
    if (lo == hi) {
        if (b->n + 3 > b->max) return -1;
        int i = b->n;
        uint32_t ret = (e[lo].action == WSF_ERRNO0)
                     ? (SECCOMP_RET_ERRNO | 0u)
                     : SECCOMP_RET_TRACE;

        b->f[i]     = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K,
                                                   (uint32_t)e[lo].nr, 0, 1);
        b->f[i + 1] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, ret);
        b->f[i + 2] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
        b->n += 3;
        return i;
    }

    int m = lo + (hi - lo) / 2;
    if (b->n + 1 > b->max) return -1;
    int idx = b->n++;

    int left = emit_tree(b, e, lo, m);
    if (left < 0) return -1;
    int right = emit_tree(b, e, m + 1, hi);
    if (right < 0) return -1;

    long off = (long)right - (long)(idx + 1);
    if (off < 0 || off > 255) return -1;
    b->f[idx] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K,
                                             (uint32_t)e[m].nr,
                                             (uint8_t)off, 0);
    return idx;
}

int wsl1_seccomp_build(const struct wsf_entry *in, int n, uint32_t arch,
                       struct sock_filter *out, int max)
{
    struct wsf_sorted e[WSL1_SECCOMP_MAX_ENTRIES];
    int m = 0, k = 0;

    if (!out || max < 4) return -1;
    if (n < 0) n = 0;
    if (n > WSL1_SECCOMP_MAX_ENTRIES) n = WSL1_SECCOMP_MAX_ENTRIES;

    /* 插入排序 + 去重（同一个号保留先出现的那条，与 g_by_nr 的规则一致） */
    for (int i = 0; i < n; i++) {
        long nr = in[i].nr;
        int j = m;

        if (nr <= 0) continue;
        while (j > 0 && e[j - 1].nr > nr) { e[j] = e[j - 1]; j--; }
        if (j > 0 && e[j - 1].nr == nr) continue;
        e[j].nr = nr;
        e[j].action = in[i].action;
        m++;
    }

    /* 校验基准 */
    out[k++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                            (uint32_t)offsetof(struct seccomp_data, arch));
    out[k++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, arch, 1, 0);
    out[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS);
    out[k++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                            (uint32_t)offsetof(struct seccomp_data, nr));

    if (m == 0) {
        out[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
        return k;
    }

    struct wsf_builder b = { out, k, max };
    if (emit_tree(&b, e, 0, m - 1) < 0) return -1;
    return b.n;
}

/* ---------------- 测试用解释器 ---------------- */

uint32_t wsl1_seccomp_eval(const struct sock_filter *f, int n, uint32_t arch, int nr)
{
    uint32_t A = 0;

    for (int pc = 0; pc < n; pc++) {
        const struct sock_filter *ins = &f[pc];
        uint16_t code = ins->code;

        switch (code) {
        case BPF_LD | BPF_W | BPF_ABS:
            if (ins->k == (uint32_t)offsetof(struct seccomp_data, arch)) A = arch;
            else if (ins->k == (uint32_t)offsetof(struct seccomp_data, nr)) A = (uint32_t)nr;
            else return SECCOMP_RET_KILL_PROCESS;
            continue;
        case BPF_JMP | BPF_JEQ | BPF_K:
            pc += (A == ins->k) ? ins->jt : ins->jf;
            continue;
        case BPF_JMP | BPF_JGT | BPF_K:
            pc += (A > ins->k) ? ins->jt : ins->jf;
            continue;
        case BPF_JMP | BPF_JGE | BPF_K:
            pc += (A >= ins->k) ? ins->jt : ins->jf;
            continue;
        case BPF_JMP | BPF_JSET | BPF_K:
            pc += (A & ins->k) ? ins->jt : ins->jf;
            continue;
        case BPF_RET | BPF_K:
            return ins->k;
        case BPF_RET | BPF_A:
            return A;
        default:
            return SECCOMP_RET_KILL_PROCESS;   /* 解释器不认识的指令 */
        }
    }
    return SECCOMP_RET_KILL_PROCESS;
}
