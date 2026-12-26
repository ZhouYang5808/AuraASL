/*
 * seccomp_filter.c - 见头文件注释。
 *
 * 生成的指令形态（A = seccomp_data.nr）：
 *   头部：LD arch; JEQ arch; RET KILL_PROCESS; LD nr
 *   内部节点：JGT pivot, near, far —— 先展开较小子树，远的一侧偏移 = 较小子树长度
 *   叶子（无门控）：JEQ nr; RET action; RET ALLOW
 *   叶子（1 个参数门控）：
 *       JEQ nr → 不匹配跳到末尾 RET ALLOW（未登记的号必须放行）
 *       → 检查 args[g] & mask == val → RET action，否则 RET else
 *   叶子（2 个参数门控）：同上，多一组 LD/AND/JEQ
 * 所有分支最终都是 RET，不存在落空。
 */
#include "seccomp_filter.h"
#include <stddef.h>

struct wsf_builder {
    struct sock_filter *f;
    int n;
    int max;
};

static uint32_t action_ret(int action, int data)
{
    switch (action) {
    case WSF_TRACE:  return SECCOMP_RET_TRACE;
    case WSF_ALLOW:  return SECCOMP_RET_ALLOW;
    case WSF_ERRNO0: return SECCOMP_RET_ERRNO | 0u;
    case WSF_ERRNO:  return SECCOMP_RET_ERRNO | ((uint32_t)data & 0x0000ffffu);
    default:         return SECCOMP_RET_KILL_PROCESS;
    }
}

static int leaf_size(const struct wsf_entry *e)
{
    if (e->gate == WSF_GATE_ARG2) return 10;
    if (e->gate == WSF_GATE_ARG) return 7;
    return 3;
}

static int emit_leaf(struct wsf_builder *b, const struct wsf_entry *e)
{
    uint32_t ret = action_ret(e->action, e->data);
    int need = leaf_size(e);
    int i = b->n;

    if (b->n + need > b->max) return -1;

    if (e->gate == WSF_GATE_ARG || e->gate == WSF_GATE_ARG2) {
        int two = (e->gate == WSF_GATE_ARG2);
        uint32_t else_ret = (e->else_action == WSF_ELSE_TRACE)
                          ? (uint32_t)SECCOMP_RET_TRACE : (uint32_t)SECCOMP_RET_ALLOW;
        const uint32_t args_off = (uint32_t)offsetof(struct seccomp_data, args);
        /*
         * 门控叶的两条 RET：else 放在 ret 之后，最后再放一条 RET ALLOW。
         *
         * 1.33 初版把 JEQ nr 的不匹配分支也引到 RET else —— 对
         * else_action=TRACE 的 mknodat(33) 来说，二分树凡是落到这个叶子
         * 的未登记号（实测 31 ioprio_get、32 flock）都会变成 TRACE 而不是
         * ALLOW，seccomp_audit() 必然判"未登记号没放行"并退回全量 ptrace。
         * 未登记的号必须原样放行，和"无门控叶"的语义保持一致。
         */
        int else_idx = two ? 8 : 5;
        int allow_idx = need - 1;          /* 最后一条 RET ALLOW */

        /* JEQ nr：匹配继续查参数；不匹配直接跳到末尾 RET ALLOW */
        b->f[i] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K,
                                               (uint32_t)e->nr, 0,
                                               (uint8_t)(allow_idx - 1));
        b->f[i + 1] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                                   args_off + (uint32_t)e->gate_arg * 8u);
        b->f[i + 2] = (struct sock_filter)BPF_STMT(BPF_ALU | BPF_AND | BPF_K,
                                                   e->gate_mask);
        b->f[i + 3] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K,
                                                   e->gate_val, 0,
                                                   (uint8_t)(else_idx - 4));
        if (two) {
            b->f[i + 4] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                                                       args_off + (uint32_t)e->gate2_arg * 8u);
            b->f[i + 5] = (struct sock_filter)BPF_STMT(BPF_ALU | BPF_AND | BPF_K,
                                                       e->gate2_mask);
            b->f[i + 6] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K,
                                                       e->gate2_val, 0, 1);
            b->f[i + 7] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, ret);
            b->f[i + 8] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, else_ret);
        } else {
            b->f[i + 4] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, ret);
            b->f[i + 5] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, else_ret);
        }
        b->f[i + allow_idx] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K,
                                                           SECCOMP_RET_ALLOW);
        b->n += need;
        return i;
    }

    /* 无门控：JEQ nr → RET action；否则 RET ALLOW */
    b->f[i]     = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K,
                                               (uint32_t)e->nr, 0, 1);
    b->f[i + 1] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, ret);
    b->f[i + 2] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    b->n += 3;
    return i;
}

static int tree_size(const struct wsf_entry *e, int lo, int hi)
{
    if (lo == hi) return leaf_size(&e[lo]);
    int m = lo + (hi - lo) / 2;
    return 1 + tree_size(e, lo, m) + tree_size(e, m + 1, hi);
}

/*
 * 在 [lo, hi] 上生成判定树，返回这段代码的起始下标。
 *
 * 跳转偏移只有 8 位，所以把**较小**的子树紧接着节点放（偏移 0），
 * 较大的子树放在后面（偏移 = 较小子树长度）。这样任意一跳的最远距离
 * 都不超过所在子树的一半。
 */
static int emit_tree(struct wsf_builder *b, const struct wsf_entry *e,
                     int lo, int hi)
{
    if (lo == hi) return emit_leaf(b, &e[lo]);

    int m = lo + (hi - lo) / 2;
    int ls = tree_size(e, lo, m);
    int rs = tree_size(e, m + 1, hi);
    if (b->n + 1 > b->max) return -1;
    int idx = b->n++;

    int near_left = (ls <= rs);
    int near_size = near_left ? ls : rs;
    if (near_size > 255) return -1;

    int first = near_left ? emit_tree(b, e, lo, m)
                          : emit_tree(b, e, m + 1, hi);
    if (first != idx + 1) return -1;
    int second = near_left ? emit_tree(b, e, m + 1, hi)
                           : emit_tree(b, e, lo, m);
    if (second != idx + 1 + near_size) return -1;

    /* JGT pivot -> 右子树（严格大于），否则左子树 */
    uint8_t jt = near_left ? (uint8_t)near_size : 0;
    uint8_t jf = near_left ? 0 : (uint8_t)near_size;
    b->f[idx] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K,
                                             (uint32_t)e[m].nr, jt, jf);
    return idx;
}

int wsl1_seccomp_build(const struct wsf_entry *in, int n, uint32_t arch,
                       struct sock_filter *out, int max)
{
    struct wsf_entry e[WSL1_SECCOMP_MAX_ENTRIES];
    int m = 0, k = 0;

    if (!out || max < 4) return -1;
    if (n < 0) n = 0;
    if (n > WSL1_SECCOMP_MAX_ENTRIES) n = WSL1_SECCOMP_MAX_ENTRIES;

    /* 插入排序 + 去重（同一个号保留先出现的那条，与 g_by_nr 的规则一致） */
    for (int i = 0; i < n; i++) {
        struct wsf_entry v = in[i];
        long nr = v.nr;
        int j = m;

        if (nr <= 0) continue;
        if (v.gate != WSF_GATE_ARG && v.gate != WSF_GATE_ARG2) {
            v.gate = WSF_GATE_NONE;
        } else if (v.gate_arg < 0 || v.gate_arg > 5 ||
                   (v.gate == WSF_GATE_ARG2 &&
                    (v.gate2_arg < 0 || v.gate2_arg > 5))) {
            v.gate = WSF_GATE_NONE;
        }
        while (j > 0 && e[j - 1].nr > nr) { e[j] = e[j - 1]; j--; }
        if (j > 0 && e[j - 1].nr == nr) continue;
        e[j] = v;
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
        if (k + 1 > max) return -1;
        out[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
        return k;
    }

    struct wsf_builder b = { out, k, max };
    if (emit_tree(&b, e, 0, m - 1) < 0) return -1;
    return b.n;
}

/* ---------------- 测试用解释器 ---------------- */

uint32_t wsl1_seccomp_eval(const struct sock_filter *f, int n, uint32_t arch,
                           int nr, const uint32_t args[6])
{
    uint32_t A = 0;

    for (int pc = 0; pc < n; pc++) {
        const struct sock_filter *ins = &f[pc];
        uint16_t code = ins->code;

        switch (code) {
        case BPF_LD | BPF_W | BPF_ABS: {
            if (ins->k == (uint32_t)offsetof(struct seccomp_data, arch)) {
                A = arch;
            } else if (ins->k == (uint32_t)offsetof(struct seccomp_data, nr)) {
                A = (uint32_t)nr;
            } else if (ins->k >= (uint32_t)offsetof(struct seccomp_data, args) &&
                       ins->k < (uint32_t)sizeof(struct seccomp_data)) {
                uint32_t off = ins->k - (uint32_t)offsetof(struct seccomp_data, args);
                uint32_t idx = off / 8u;
                if (idx >= 6u) return SECCOMP_RET_KILL_PROCESS;
                /* 只模拟 32 位参数（测试里 args 只有低 32 位有意义） */
                A = (off & 4u) ? 0u : (args ? args[idx] : 0u);
            } else {
                return SECCOMP_RET_KILL_PROCESS;
            }
            continue;
        }
        case BPF_ALU | BPF_AND | BPF_K:
            A &= ins->k;
            continue;
        case BPF_ALU | BPF_OR | BPF_K:
            A |= ins->k;
            continue;
        case BPF_ALU | BPF_XOR | BPF_K:
            A ^= ins->k;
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
        case BPF_JMP | BPF_JA:
            pc += (int)ins->k;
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
