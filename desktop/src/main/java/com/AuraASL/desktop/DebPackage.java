package com.AuraASL.desktop;

import java.util.Locale;

/**
 * Debian 安装包（.deb）元信息辅助：
 *  - 从文件名解析包架构（code_1.151.1-1797643246_amd64.deb → amd64）
 *  - 映射当前系统（Android / rootfs 同内核，都是 aarch64 → arm64）
 *  - 判断「架构不兼容」：在 arm64 手机上装 amd64 包，dpkg / apt 会直接拒绝
 *  - 常见软件（VS Code）给出官方 arm64 下载地址
 */
public final class DebPackage {
    static final int ACT_CANCEL = 0;
    static final int ACT_INSTALL = 1;         // apt install -y（架构一致）
    static final int ACT_EDITOR = 2;          // 文本编辑器打开
    static final int ACT_DOWNLOAD_ARM64 = 3;  // 用浏览器打开 arm64 下载页
    static final int ACT_FORCE_INSTALL = 4;   // 架构不一致仍尝试安装（给用户留后路）

    private DebPackage() {}

    /** 把各种架构写法归一到 Debian 架构名 */
    static String normalizeArch(String raw) {
        if (raw == null) return null;
        String a = raw.trim().toLowerCase(Locale.ROOT);
        if (a.isEmpty()) return null;
        switch (a) {
            case "aarch64":
            case "arm64":
            case "armv8":
            case "armv8a":
            case "arm64-v8a":
                return "arm64";
            case "x86_64":
            case "amd64":
            case "x64":
                return "amd64";
            case "armv7l":
            case "armv7a":
            case "armhf":
            case "armv7":
                return "armhf";
            case "i386":
            case "i486":
            case "i586":
            case "i686":
            case "x86":
                return "i386";
            case "loongarch64":
                return "loong64";
            default:
                return a;
        }
    }

    /** 从文件名里取架构：取最后一个下划线后的词，如 foo_1.0_arm64.deb → arm64；没有则 null */
    static String archFromName(String name) {
        if (name == null) return null;
        String n = name.trim().toLowerCase(Locale.ROOT);
        if (!n.endsWith(".deb")) return null;
        String base = n.substring(0, n.length() - 4);
        int us = base.lastIndexOf('_');
        if (us < 0 || us == base.length() - 1) return null;
        String tail = base.substring(us + 1);
        if (!tail.matches("[a-z0-9]+")) return null;
        return normalizeArch(tail);
    }

    /** 仅预览机 / 单测用：伪装当前系统架构（真机始终用 System.getProperty("os.arch")） */
    public static void overrideHostArchForPreview(String arch) {
        hostOverride = normalizeArch(arch);
    }

    private static String hostOverride;

    /** 当前设备架构（与 rootfs 一致，都是同一内核的 aarch64） */
    static String hostArch() {
        if (hostOverride != null) return hostOverride;
        return normalizeArch(System.getProperty("os.arch", ""));
    }

    /** deb 架构与当前系统是否不兼容（"all" 表示架构无关包，永远兼容） */
    static boolean isForeign(String debArch, String hostArch) {
        if (debArch == null || hostArch == null) return false;
        if ("all".equals(debArch) || "all".equals(hostArch)) return false;
        return !debArch.equals(hostArch);
    }

    /** 常见软件官方 arm64 包下载地址（认不出来返回 null） */
    static String arm64Url(String name) {
        if (name == null) return null;
        String n = name.trim().toLowerCase(Locale.ROOT);
        if (n.startsWith("code-insiders_")) {
            return "https://code.visualstudio.com/sha/download?build=insider&os=linux-deb-arm64";
        }
        if (n.startsWith("code_")) {
            // VS Code 官方直链：按 os 参数返回对应架构的 .deb
            return "https://code.visualstudio.com/sha/download?build=stable&os=linux-deb-arm64";
        }
        return null;
    }

    /** 体积短格式：263 MB / 1.2 GB，与系统 Formatter 的风格接近（不依赖 Android 运行时，方便单测） */
    static String formatSize(long bytes) {
        if (bytes < 0) bytes = 0;
        if (bytes < 1024) return bytes + " B";
        double v = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int u = -1;
        do {
            v /= 1024.0;
            u++;
        } while (v >= 1024.0 && u < units.length - 1);
        if (v >= 100) return String.format(Locale.ROOT, "%.0f %s", v, units[u]);
        return String.format(Locale.ROOT, "%.1f %s", v, units[u]);
    }
}
