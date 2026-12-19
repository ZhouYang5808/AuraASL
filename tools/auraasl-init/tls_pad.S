/*
 * bionic 的静态可执行文件要求 PT_TLS 的 p_align >= 64（aarch64），
 * 否则 __libc_init 在打印任何东西之前就 abort：
 *   "executable's TLS segment is underaligned: alignment is 8, needs 64"
 * C 里的 __thread 变量带 aligned(64) 也没用（lld 只按类型对齐算段对齐），
 * 所以这里用一个汇编段显式把 .tdata 的对齐顶到 64。
 */
    .section .tdata, "awT", %progbits
    .balign 64
    .globl  wsl1_tls_pad
    .hidden wsl1_tls_pad
    .type   wsl1_tls_pad, %object
    .size   wsl1_tls_pad, 64
wsl1_tls_pad:
    .zero   64
