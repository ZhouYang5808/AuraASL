/*
 * test_audit.c —— 审计 socket 判定（host 测试）
 *
 * 背景：shadow 4.13 的 lib/audit_help.c 是这样的
 *
 *     audit_fd = audit_open();
 *     if (audit_fd < 0) {
 *         if (errno == EINVAL || errno == EPROTONOSUPPORT || errno == EAFNOSUPPORT)
 *             return;                       // 当成"内核没编审计"，继续干活
 *         fputs("Cannot open audit interface - aborting.\n", stderr);
 *         exit(EXIT_FAILURE);
 *     }
 *
 * Android 的 app 沙箱不允许 socket(AF_NETLINK, SOCK_RAW, NETLINK_AUDIT)，
 * 内核给的是 EACCES/EPERM —— 正好落在"致命"那一支，于是 apt 解包时
 * groupadd 直接退出 1，postinst 以 82 失败。
 *
 * 翻译层因此对这一种 socket 直接回 EAFNOSUPPORT。这个测试守两件事：
 *   1) 我们硬编码的 AF_NETLINK / NETLINK_AUDIT 与系统头一致；
 *   2) 返回的 errno 确实在 shadow 的容忍集合里，而 Android 原本会给的
 *      EACCES/EPERM 确实不在。
 */
#include <stdio.h>
#include <errno.h>
#include <string.h>
#include <sys/socket.h>
#include <linux/netlink.h>

#include "wsl1.h"

static int fails;

#define CK(c, fmt, ...)                                  \
    do {                                                 \
        if (!(c)) {                                      \
            fails++;                                     \
            printf("  FAIL: " fmt "\n", ##__VA_ARGS__);  \
        }                                                \
    } while (0)

/* shadow audit_help_open() 的判定，一字不差地抄过来 */
static int shadow_tolerates(int err)
{
    return err == EINVAL || err == EPROTONOSUPPORT || err == EAFNOSUPPORT;
}

int main(void)
{
    printf("[audit-socket]\n");

    /* 1) 常数和内核 uapi 对齐 */
    CK(WSL1_AF_NETLINK == AF_NETLINK, "AF_NETLINK 硬编码 %d，头文件 %d",
       WSL1_AF_NETLINK, AF_NETLINK);
    CK(WSL1_NETLINK_AUDIT == NETLINK_AUDIT, "NETLINK_AUDIT 硬编码 %d，头文件 %d",
       WSL1_NETLINK_AUDIT, NETLINK_AUDIT);

    /* 2) 只认审计那一个组合 */
    CK(wsl1_is_audit_socket(AF_NETLINK, NETLINK_AUDIT), "审计 socket 没被识别");
    CK(!wsl1_is_audit_socket(AF_NETLINK, NETLINK_ROUTE), "NETLINK_ROUTE 被误判成审计");
    CK(!wsl1_is_audit_socket(AF_NETLINK, NETLINK_KOBJECT_UEVENT), "uevent 被误判成审计");
    CK(!wsl1_is_audit_socket(AF_INET, NETLINK_AUDIT), "AF_INET 被误判成审计");
    CK(!wsl1_is_audit_socket(AF_UNIX, 0), "AF_UNIX 被误判成审计");

    /* 3) 我们返回的 errno 在 shadow 的容忍集合里 */
    CK(shadow_tolerates(EAFNOSUPPORT), "EAFNOSUPPORT 不在 shadow 容忍集合里");
    /* 4) Android 原本给的两种，确实会让 shadow abort —— 这是修的理由 */
    CK(!shadow_tolerates(EACCES), "EACCES 竟然被容忍了？那就不需要这条修正");
    CK(!shadow_tolerates(EPERM), "EPERM 竟然被容忍了？那就不需要这条修正");

    if (fails) {
        printf("AUDIT FAIL\n");
        return 1;
    }
    printf("AUDIT PASS\n");
    return 0;
}
