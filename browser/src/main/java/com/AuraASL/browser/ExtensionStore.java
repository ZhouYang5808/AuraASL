package com.AuraASL.browser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 扩展本地仓库（纯 Java，文件目录实现）：安装 / 覆盖更新 / 启停 / 卸载 / 读取 manifest / 扩展存储。
 * 目录结构：
 *   root/extensions.json          { "id": { enabled, installedAt } }（保持安装顺序）
 *   root/<id>/...                 解压后的扩展文件
 *   root/storage/<id>.json        chrome.storage.local 数据
 */
public final class ExtensionStore {
    public static final class Installed {
        public final String id;
        public final ExtensionManifest manifest;
        public final boolean enabled;
        public final long installedAt;
        public final File dir;

        Installed(String id, ExtensionManifest manifest, boolean enabled, long installedAt, File dir) {
            this.id = id;
            this.manifest = manifest;
            this.enabled = enabled;
            this.installedAt = installedAt;
            this.dir = dir;
        }
    }

    private static final class State {
        boolean enabled;
        long installedAt;
    }

    private final File root;
    private final LinkedHashMap<String, State> states = new LinkedHashMap<>();

    public ExtensionStore(File root) {
        this.root = root;
        loadState();
    }

    public File rootDir() {
        return root;
    }

    public File dirOf(String id) {
        return new File(root, id);
    }

    public File storageFile(String id) {
        return new File(new File(root, "storage"), id + ".json");
    }

    public static boolean validId(String id) {
        return id != null && id.matches("[a-p]{32}");
    }

    private File stateFile() {
        return new File(root, "extensions.json");
    }

    private synchronized void loadState() {
        states.clear();
        File f = stateFile();
        if (!f.isFile()) return;
        try {
            String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            Map<String, Object> m = MiniJson.asMap(MiniJson.parse(txt));
            if (m == null) return;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (!validId(e.getKey())) continue;
                Map<String, Object> v = MiniJson.asMap(e.getValue());
                if (v == null) continue;
                State st = new State();
                st.enabled = MiniJson.bool(v, "enabled", true);
                st.installedAt = v.get("installedAt") instanceof Number
                        ? ((Number) v.get("installedAt")).longValue() : 0L;
                states.put(e.getKey(), st);
            }
        } catch (Exception ignored) {
            // 状态文件损坏时按空仓库处理，已安装目录可被重新识别
        }
    }

    private synchronized void saveState() {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, State> e : states.entrySet()) {
            LinkedHashMap<String, Object> v = new LinkedHashMap<>();
            v.put("enabled", e.getValue().enabled);
            v.put("installedAt", e.getValue().installedAt);
            out.put(e.getKey(), v);
        }
        try {
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException("无法创建目录 " + root);
            writeAtomic(stateFile(), MiniJson.stringify(out).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private static void writeAtomic(File target, byte[] data) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
        }
        if (target.exists() && !target.delete()) {
            // 某些文件系统不允许覆盖重命名，先删再换
            Files.write(target.toPath(), data);
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(target)) {
            Files.write(target.toPath(), data);
            tmp.delete();
        }
    }

    /** 列出可读取的已安装扩展（目录存在且 manifest 合法），保持安装顺序。 */
    public synchronized List<Installed> list() {
        List<Installed> out = new ArrayList<>();
        for (Map.Entry<String, State> e : states.entrySet()) {
            String id = e.getKey();
            File dir = dirOf(id);
            if (!dir.isDirectory()) continue;
            try {
                ExtensionManifest manifest = ExtensionPackage.loadManifestFromDir(dir, id);
                out.add(new Installed(id, manifest, e.getValue().enabled, e.getValue().installedAt, dir));
            } catch (Exception ignored) {
                // 损坏的扩展不列出
            }
        }
        return Collections.unmodifiableList(out);
    }

    public synchronized Installed find(String id) {
        if (!validId(id) || !states.containsKey(id)) return null;
        File dir = dirOf(id);
        if (!dir.isDirectory()) return null;
        try {
            State st = states.get(id);
            ExtensionManifest manifest = ExtensionPackage.loadManifestFromDir(dir, id);
            return new Installed(id, manifest, st.enabled, st.installedAt, dir);
        } catch (Exception e) {
            return null;
        }
    }

    /** 安装或覆盖更新：保留原有启用状态，新装默认启用。 */
    public synchronized Installed install(ExtensionPackage pkg) throws IOException {
        String id = pkg.manifest.id;
        if (!validId(id)) throw new IOException("扩展 ID 非法：" + id);
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("无法创建扩展目录");
        File dir = dirOf(id);
        File tmp = new File(root, id + ".new");
        deleteRecursively(tmp);
        if (!tmp.mkdirs()) throw new IOException("无法创建临时目录");
        String rootPath = tmp.getCanonicalPath() + File.separator;
        long total = 0;
        try {
            for (Map.Entry<String, byte[]> e : pkg.files.entrySet()) {
                String name = ExtensionPackage.normalizeEntryName(e.getKey());
                if (name == null) throw new IOException("扩展内包含不安全路径：" + e.getKey());
                File f = new File(tmp, name);
                if (!f.getCanonicalPath().startsWith(rootPath)) {
                    throw new IOException("扩展内路径越界：" + name);
                }
                total += e.getValue().length;
                if (total > ExtensionPackage.MAX_TOTAL_BYTES) throw new IOException("扩展包总大小超限");
                File parent = f.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("无法创建目录：" + parent);
                }
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(e.getValue());
                }
            }
            deleteRecursively(dir);
            if (!tmp.renameTo(dir)) {
                // 极少数文件系统重命名失败时退回复制
                copyDir(tmp, dir);
                deleteRecursively(tmp);
            }
        } catch (IOException e) {
            deleteRecursively(tmp);
            throw e;
        }
        State st = states.get(id);
        if (st == null) {
            st = new State();
            st.enabled = true;
            st.installedAt = System.currentTimeMillis();
            states.put(id, st);
        } else {
            st.installedAt = System.currentTimeMillis();
        }
        saveState();
        return new Installed(id, pkg.manifest, st.enabled, st.installedAt, dir);
    }

    public synchronized boolean setEnabled(String id, boolean enabled) {
        State st = states.get(id);
        if (st == null) return false;
        if (st.enabled == enabled) return true;
        st.enabled = enabled;
        saveState();
        return true;
    }

    public synchronized boolean uninstall(String id) {
        if (!validId(id) || !states.containsKey(id)) return false;
        states.remove(id);
        saveState();
        deleteRecursively(dirOf(id));
        File sf = storageFile(id);
        if (sf.exists()) sf.delete();
        return true;
    }

    // ------------------------------------------------------------ chrome.storage 持久化

    public synchronized String readStorage(String id) {
        if (!validId(id)) return "{}";
        File f = storageFile(id);
        if (!f.isFile() || f.length() > 4 * 1024 * 1024) return "{}";
        try {
            String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            Map<String, Object> obj = MiniJson.asMap(MiniJson.parse(txt));
            if (obj != null) return MiniJson.stringify(obj);
        } catch (Exception ignored) {
        }
        return "{}";
    }

    public synchronized void writeStorage(String id, String json) throws IOException {
        if (!validId(id)) throw new IOException("非法扩展 ID");
        Map<String, Object> obj = MiniJson.asMap(MiniJson.parse(json == null ? "{}" : json));
        if (obj == null) throw new IOException("存储内容必须是 JSON 对象");
        String compact = MiniJson.stringify(obj);
        if (compact.length() > 4 * 1024 * 1024) throw new IOException("扩展存储超过 4MB");
        File dir = new File(root, "storage");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建存储目录");
        writeAtomic(storageFile(id), compact.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------ 文件工具

    public static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }

    private static void copyDir(File from, File to) throws IOException {
        if (!to.isDirectory() && !to.mkdirs()) throw new IOException("无法创建目录：" + to);
        File[] cs = from.listFiles();
        if (cs == null) return;
        for (File c : cs) {
            File d = new File(to, c.getName());
            if (c.isDirectory()) copyDir(c, d);
            else {
                try (FileInputStream in = new FileInputStream(c);
                     FileOutputStream out = new FileOutputStream(d)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                }
            }
        }
    }

    /** 用于导出 / 调试：把一个扩展文件读成字节。 */
    public static byte[] readExtensionFile(Installed ext, String path) throws IOException {
        return ExtensionPackage.readFile(ext.dir, path);
    }

    static byte[] readAll(File f) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }
}
