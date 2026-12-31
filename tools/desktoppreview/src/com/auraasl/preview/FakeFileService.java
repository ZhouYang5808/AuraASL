package com.auraasl.preview;

import com.AuraASL.desktop.GuestFileService;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;

/**
 * 宿主端预览用的内存文件服务：模拟 AuraASL 核心 rootfs 的家目录 / 子目录 /
 * 共享文件夹，用来截图核对真实目录浏览、打开文本与保存交互。
 */
public final class FakeFileService implements GuestFileService {

    public static Factory factory() {
        return FakeFileService::new;
    }

    private final HashMap<String, ArrayList<Entry>> dirs = new HashMap<>();
    private final HashMap<String, String> texts = new HashMap<>();
    private final HashMap<String, Long> sizes = new HashMap<>();

    private String lastWritePath = "";
    private String lastWriteText = "";

    public FakeFileService() {
        // 根文件系统
        dirs.put("/", listOf(
                ent("bin", true, 0), ent("boot", true, 0), ent("dev", true, 0),
                ent("etc", true, 0), ent("home", true, 0), ent("mnt", true, 0),
                ent("root", true, 0), ent("tmp", true, 0), ent("usr", true, 0),
                ent("var", true, 0)));
        // 主目录（与核心 RootfsManager.ensureGuestHomeSkeleton 对应）
        dirs.put("/root", listOf(
                ent("Desktop", true, 0), ent("Documents", true, 0),
                ent("Downloads", true, 0), ent("Music", true, 0),
                ent("Pictures", true, 0), ent("Videos", true, 0),
                ent("共享文件夹", true, 0), ent("README.txt", false, 0)));
        setText("/root/README.txt",
                "AuraASL 桌面文件 1.3\n\n"
                        + "这里的目录直接来自 AuraASL 核心的 Ubuntu rootfs：\n"
                        + "  Desktop / Documents / Downloads / Music / Pictures / Videos\n"
                        + "  「共享文件夹」→ Linux /mnt/phone → 手机内部存储/AuraASL\n\n"
                        + "在终端里 cd ~/Desktop && echo hi > a.txt，这里就能看到 a.txt。\n");

        dirs.put("/root/Desktop", listOf(ent("欢迎.txt", false, 0)));
        setText("/root/Desktop/欢迎.txt", "欢迎使用 AuraASL 桌面！\n长按终端内容可以选词复制。\n");

        dirs.put("/root/Documents", listOf(ent("读书笔记.md", false, 0), ent("计划.txt", false, 0)));
        setText("/root/Documents/读书笔记.md", "# 读书笔记\n\n- 第一章：Linux 文件系统\n- 第二章：PTY 与终端\n");
        setText("/root/Documents/计划.txt", "1. 终端接入核心 PTY\n2. 文件管理器接入 rootfs\n3. 下一步：窗口缩放\n");

        dirs.put("/root/Downloads", listOf(ent("notes.txt", false, 0), ent("ubuntu-24.04-rootfs.tar.gz", false, 0)));
        setText("/root/Downloads/notes.txt",
                "AuraASL 核心目录已接入桌面「文件」。\n\n"
                        + "· 长按终端选词 → 双击进入 文件\n"
                        + "· 点文件 → 文本编辑器打开 → 点「保存」写回 rootfs\n");
        setBinary("/root/Downloads/ubuntu-24.04-rootfs.tar.gz", 35L * 1024 * 1024);

        dirs.put("/root/Music", listOf());
        dirs.put("/root/Pictures", listOf());
        dirs.put("/root/Videos", listOf());
        dirs.put("/root/共享文件夹", listOf(
                ent("Download", true, 0), ent("相机", true, 0), ent("aura-note.txt", false, 0)));
        setText("/root/共享文件夹/aura-note.txt", "手机共享文件夹（内部存储/AuraASL）\n");

        // /mnt 与 /mnt/phone（共享文件夹的另一种入口）
        dirs.put("/mnt", listOf(ent("phone", true, 0)));
        dirs.put("/mnt/phone", listOf(
                ent("Download", true, 0), ent("相机", true, 0), ent("aura-note.txt", false, 0)));
        dirs.put("/mnt/phone/Download", listOf(
                ent("aura-download.txt", false, 0),
                ent("code_1.151.1-1797643246_amd64.deb", false, 0)));
        setText("/mnt/phone/Download/aura-download.txt", "Inbox → /mnt/phone/Download\n");
        setBinary("/mnt/phone/Download/code_1.151.1-1797643246_amd64.deb", 263L * 1024 * 1024);
        dirs.put("/mnt/phone/相机", listOf(ent("IMG_20261227.jpg", false, 0)));
        setBinary("/mnt/phone/相机/IMG_20261227.jpg", 3L * 1024 * 1024);
    }

    private static Entry ent(String name, boolean dir, long size) {
        return new Entry(name, dir, size);
    }

    private static ArrayList<Entry> listOf(Entry... es) {
        ArrayList<Entry> l = new ArrayList<>();
        Collections.addAll(l, es);
        return l;
    }

    private void setText(String path, String text) {
        String p = norm(path);
        texts.put(p, text);
        sizes.put(p, (long) text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
    }

    private void setBinary(String path, long size) {
        sizes.put(norm(path), size);
    }

    /** 把 /root/共享文件夹/... 归一到 /mnt/phone/...，与核心符号链接语义一致 */
    private static String norm(String path) {
        if (path == null || path.isEmpty()) return "/";
        if (path.equals("/root/共享文件夹")) return "/mnt/phone";
        if (path.startsWith("/root/共享文件夹/")) return "/mnt/phone/" + path.substring("/root/共享文件夹/".length());
        return path;
    }

    private long sizeOf(String path) {
        Long s = sizes.get(path);
        if (s != null) return s;
        ArrayList<Entry> l = dirs.get(path);
        return l == null ? 0 : l.size() * 4096L;
    }

    @Override
    public void list(String path, ListCallback cb) {
        String p = norm(path);
        ArrayList<Entry> base = dirs.get(p);
        if (base == null) {
            cb.onList(path, null, "目录不存在：" + path);
            return;
        }
        ArrayList<Entry> out = new ArrayList<>();
        for (Entry e : base) {
            if (e.dir) out.add(new Entry(e.name, true, 0));
            else out.add(new Entry(e.name, false, sizeOf(p.equals("/") ? "/" + e.name : p + "/" + e.name)));
        }
        Collections.sort(out, new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) {
                if (a.dir != b.dir) return a.dir ? -1 : 1;
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        cb.onList(path, out, null);
    }

    @Override
    public void read(String path, int maxBytes, ReadCallback cb) {
        String p = norm(path);
        String t = texts.get(p);
        if (t != null) {
            cb.onRead(path, t, t.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, false, null);
            return;
        }
        Long sz = sizes.get(p);
        if (sz != null) {
            cb.onRead(path, null, sz, false, null);
            return;
        }
        cb.onRead(path, null, 0, false, "文件不存在：" + path);
    }

    @Override
    public void write(String path, String text, WriteCallback cb) {
        String p = norm(path);
        if (!texts.containsKey(p)) {
            cb.onWrite(path, false, "文件不存在：" + path);
            return;
        }
        String t = text == null ? "" : text;
        texts.put(p, t);
        sizes.put(p, (long) t.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        lastWritePath = p;
        lastWriteText = t;
        cb.onWrite(path, true, null);
    }

    @Override
    public void shutdown() {}

    /** 预览机用：核对保存操作确实写回了目标文件 */
    public String lastWritePath() { return lastWritePath; }

    public String lastWriteText() { return lastWriteText; }
}
