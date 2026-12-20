/*
 * stat / statx 结构体布局门禁。
 *
 * super.c 的 K_STATNLINK 用一个固定的字节偏移，往 tracee 的
 * statbuf 里写 st_nlink = 2（为了让 shadow 的锁文件逻辑认为
 * "复制版硬链接"真的把 nlink 加到了 2）。
 *
 * 这个偏移写错不会有任何编译错误、也不会有运行时错误 ——
 * 只会把 qword 里某个别的字段写坏，然后 groupadd 报一个完全
 * 不相干的错误。所以在这里用编译器把布局钉死。
 *
 * aarch64 用的是 asm-generic 的 struct stat（bionic 直接透传内核布局）：
 *    0  st_dev
 *    8  st_ino
 *   16  st_mode
 *   20  st_nlink   <-- 4 字节
 *   24  st_uid
 *   28  st_gid
 *
 * struct statx：
 *    0  stx_mask
 *    4  stx_blksize
 *    8  stx_attributes
 *   16  stx_nlink   <-- 4 字节
 */
#include <sys/stat.h>
#include <linux/stat.h>
#include <stddef.h>

_Static_assert(offsetof(struct stat, st_nlink) == 20,
               "aarch64 struct stat: st_nlink 必须在偏移 20，super.c 的补丁依赖它");
_Static_assert(offsetof(struct stat, st_mode) == 16,
               "aarch64 struct stat: st_mode 应该在 16（用来交叉验证布局没整体挪位）");
_Static_assert(offsetof(struct stat, st_uid) == 24,
               "aarch64 struct stat: st_uid 应该在 24（nlink 后面紧跟着它）");
_Static_assert(sizeof(((struct stat *)0)->st_nlink) == 4,
               "st_nlink 必须是 4 字节（我们按 32 位写）");

_Static_assert(offsetof(struct statx, stx_nlink) == 16,
               "struct statx: stx_nlink 必须在偏移 16");
_Static_assert(sizeof(((struct statx *)0)->stx_nlink) == 4,
               "stx_nlink 必须是 4 字节");
