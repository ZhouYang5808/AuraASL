package com.auraasl.core;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;

/**
 * 桌面「文件」应用的核心侧实现：直接读写 AuraASL rootfs 里的目录与文本文件。
 *
 * 路径用 Linux 访客视角（如 /root、/root/Downloads、/mnt/phone）；安全规则：
 *  - 所有路径先词法归一化，拒绝 NUL / 越界符号链接
 *  - 解析到 rootfs 内部后，落在 rootfs/mnt/phone 或 rootfs/sdcard 的路径
 *    自动映射到手机侧的共享文件夹 / 内部存储（与 native path.c 的直通语义一致）
 *  - /root/共享文件夹 是桌面侧虚拟入口（guest 内核不会二次翻译符号链接，
 *    所以不往 rootfs 里放符号链接），映射到手机共享文件夹
 *  - 返回简单的行协议（UTF-8），由桌面端解析：
 *      列目录： "OK\n" 后每行 "d|f\t<escapedName>\t<size>\n"；失败 "ERR\t<message>"
 *      读文件： "OK\t<size>\tT|B\t<0|1截断>\n<content>"；失败 "ERR\t<message>"
 *      写文件： "OK\t<newSize>"；失败 "ERR\t<message>"
 */
final class GuestFiles {
    private static final int MAX_READ = 512 * 1024;
    private static final int MAX_WRITE = 1024 * 1024;

    private final Context ctx;
    private final File rootfsDir;

    GuestFiles(Context ctx, File rootfsDir) {
        this.ctx = ctx.getApplicationContext();
        this.rootfsDir = rootfsDir;
    }

    // ------------------------------------------------------------------
    // 协议辅助（与桌面端 GuestFileProto 对应）
    // ------------------------------------------------------------------

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') b.append("\\\\");
            else if (c == '\t') b.append("\\t");
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else b.append(c);
        }
        return b.toString();
    }

    private static String err(String msg) {
        String m = msg == null ? "未知错误" : msg;
        m = m.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        return "ERR\t" + m;
    }

    // ------------------------------------------------------------------
    // 路径归一化与安全解析
    // ------------------------------------------------------------------

    /** 词法归一化访客路径：保证以 / 开头、没有 . / .. / 空段 */
    static String normGuest(String path) throws IOException {
        if (path == null) throw new IOException("路径为空");
        if (path.indexOf('\0') >= 0) throw new IOException("路径包含非法字符");
        String p = path.startsWith("/") ? path : "/" + path;
        ArrayList<String> parts = new ArrayList<>();
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (!parts.isEmpty()) parts.remove(parts.size() - 1);
                continue;
            }
            parts.add(seg);
        }
        StringBuilder b = new StringBuilder();
        b.append('/');
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) b.append('/');
            b.append(parts.get(i));
        }
        return b.toString();
    }

    /**
     * 把访客路径映射成真实 File：
     *  - rootfs 内路径 → rootfsDir 下（跟随安全符号链接）
     *  - rootfs/mnt/phone → 手机「内部存储/AuraASL」共享文件夹
     *  - rootfs/sdcard → 手机内部存储根目录
     */
    private File actualFor(String guest) throws IOException {
        String norm = normGuest(guest);
        // 桌面主目录里的「共享文件夹」虚拟入口 → 手机共享文件夹
        if (norm.equals("/root/共享文件夹") || norm.startsWith("/root/共享文件夹/")) {
            String sub = norm.length() > "/root/共享文件夹".length()
                    ? norm.substring("/root/共享文件夹/".length()) : "";
            return sharedFile(sub);
        }
        File raw = norm.equals("/") ? rootfsDir : new File(rootfsDir, norm.substring(1));
        String rootCanon = rootfsDir.getCanonicalPath();
        String canon = raw.getCanonicalPath();
        if (!canon.equals(rootCanon) && !canon.startsWith(rootCanon + "/")) {
            throw new IOException("路径超出 AuraASL 根文件系统");
        }
        String rel = canon.equals(rootCanon) ? "" : canon.substring(rootCanon.length() + 1);

        final String phoneRel = "mnt/phone";
        if (rel.equals(phoneRel) || rel.startsWith(phoneRel + "/")) {
            String sub = rel.length() > phoneRel.length() ? rel.substring(phoneRel.length() + 1) : "";
            return sharedFile(sub);
        }

        final String sdRel = "sdcard";
        if (rel.equals(sdRel) || rel.startsWith(sdRel + "/")) {
            String ext = SharedFolders.extRootOrNull(ctx);
            if (ext == null) throw new IOException("未授权手机存储权限，无法访问 /sdcard");
            String sub = rel.length() > sdRel.length() ? rel.substring(sdRel.length() + 1) : "";
            return sub.isEmpty() ? new File(ext) : new File(ext, sub);
        }
        return new File(canon);
    }

    private File sharedFile(String sub) throws IOException {
        if (!SharedFolders.hasPermission(ctx)) {
            throw new IOException("未授权手机存储权限，无法访问共享文件夹");
        }
        File share = SharedFolders.shareDir();
        if (share == null) throw new IOException("手机共享文件夹不可用");
        if (!share.isDirectory() && !share.mkdirs() && !share.isDirectory()) {
            throw new IOException("无法打开手机共享文件夹：" + share.getAbsolutePath());
        }
        return sub == null || sub.isEmpty() ? share : new File(share, sub);
    }

    // ------------------------------------------------------------------
    // 列目录
    // ------------------------------------------------------------------

    static final class Entry {
        String name;
        boolean dir;
        long size;
    }

    String list(String path) {
        try {
            String norm = normGuest(path);
            File dir = actualFor(norm);
            if (!dir.exists()) return err("目录不存在：" + norm);
            if (!dir.isDirectory()) return err("不是目录：" + norm);
            File[] arr = dir.listFiles();
            if (arr == null) return err("无法读取目录：" + norm);

            ArrayList<Entry> list = new ArrayList<>(arr.length);
            for (File f : arr) {
                String name = f.getName();
                if (name.isEmpty() || ".".equals(name) || "..".equals(name)) continue;
                Entry e = new Entry();
                e.name = name;
                try {
                    e.dir = f.isDirectory();
                    if (!e.dir) {
                        if (!f.isFile()) continue;   // 断链 / 设备文件等不展示
                        e.size = Math.max(0L, f.length());
                    }
                } catch (Throwable t) {
                    continue;
                }
                list.add(e);
            }
            // 桌面主目录追加「共享文件夹」入口（手机内部存储/AuraASL）
            if ("/root".equals(norm)) {
                boolean has = false;
                for (Entry e : list) {
                    if ("共享文件夹".equals(e.name)) { has = true; break; }
                }
                if (!has) {
                    Entry e = new Entry();
                    e.name = "共享文件夹";
                    e.dir = true;
                    list.add(e);
                }
            }
            Collections.sort(list, new Comparator<Entry>() {
                @Override public int compare(Entry a, Entry b) {
                    if (a.dir != b.dir) return a.dir ? -1 : 1;
                    int c = a.name.compareToIgnoreCase(b.name);
                    return c != 0 ? c : a.name.compareTo(b.name);
                }
            });

            StringBuilder sb = new StringBuilder(64 + list.size() * 24);
            sb.append("OK\n");
            for (Entry e : list) {
                sb.append(e.dir ? 'd' : 'f').append('\t')
                        .append(esc(e.name)).append('\t')
                        .append(e.size).append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            return err(msgOf(t));
        }
    }

    // ------------------------------------------------------------------
    // 读文本文件
    // ------------------------------------------------------------------

    String read(String path, int maxBytes) {
        try {
            String norm = normGuest(path);
            File f = actualFor(norm);
            if (!f.exists()) return err("文件不存在：" + norm);
            if (!f.isFile()) return err("不是普通文件：" + norm);

            long size = f.length();
            int lim = maxBytes <= 0 ? 256 * 1024 : Math.min(maxBytes, MAX_READ);
            int want = (int) Math.max(0L, Math.min(size, (long) lim));
            byte[] buf = new byte[want];
            int n = 0;
            try (FileInputStream in = new FileInputStream(f)) {
                while (n < want) {
                    int r = in.read(buf, n, want - n);
                    if (r <= 0) break;
                    n += r;
                }
            }
            boolean binary = false;
            for (int i = 0; i < n; i++) {
                if (buf[i] == 0) {
                    binary = true;
                    break;
                }
            }
            boolean truncated = size > n;
            if (binary) {
                return "OK\t" + size + "\tB\t" + (truncated ? "1" : "0") + "\n";
            }
            String text = new String(buf, 0, n, StandardCharsets.UTF_8);
            return "OK\t" + size + "\tT\t" + (truncated ? "1" : "0") + "\n" + text;
        } catch (Throwable t) {
            return err(msgOf(t));
        }
    }

    // ------------------------------------------------------------------
    // 写文本文件（覆盖，供桌面文本编辑器保存）
    // ------------------------------------------------------------------

    String write(String path, String text) {
        try {
            String norm = normGuest(path);
            if ("/".equals(norm)) return err("不能写入根目录");
            File f = actualFor(norm);
            if (f.isDirectory()) return err("目标是目录，无法写入：" + norm);
            String content = text == null ? "" : text;
            byte[] data = content.getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_WRITE) return err("文件内容过大（上限 1 MB）");
            File parent = f.getParentFile();
            if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
                return err("上级目录不存在：" + norm);
            }
            try (FileOutputStream out = new FileOutputStream(f, false)) {
                out.write(data);
            }
            return "OK\t" + data.length;
        } catch (Throwable t) {
            return err(msgOf(t));
        }
    }

    private static String msgOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        return m;
    }
}
