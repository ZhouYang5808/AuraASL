package com.AuraASL.browser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 扩展安装包解析（纯 Java）：ZIP / XPI / CRX(2、3) 解包、路径安全校验、manifest 与本地化读取。
 * 不解码图片、不执行任何扩展代码。
 */
public final class ExtensionPackage {
    public static final int MAX_ENTRIES = 4000;
    public static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    public static final int MAX_TOTAL_BYTES = 48 * 1024 * 1024;

    public final ExtensionManifest manifest;
    public final Map<String, byte[]> files;

    private ExtensionPackage(ExtensionManifest manifest, Map<String, byte[]> files) {
        this.manifest = manifest;
        this.files = Collections.unmodifiableMap(files);
    }

    /** 解析一个扩展包（.zip / .xpi / 解压后 zip 的 .crx 均可）。 */
    public static ExtensionPackage parse(byte[] data) {
        if (data == null || data.length < 4) throw new IllegalArgumentException("扩展文件为空或过小");
        int zipStart = zipStartOf(data);
        LinkedHashMap<String, byte[]> files = new LinkedHashMap<>();
        int total = 0;
        int count = 0;
        try (ZipInputStream zin = new ZipInputStream(
                new ByteArrayInputStream(data, zipStart, data.length - zipStart))) {
            ZipEntry entry;
            byte[] buf = new byte[8192];
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory() || name.endsWith("/")) continue;
                count++;
                if (count > MAX_ENTRIES) throw new IllegalArgumentException("扩展包条目过多（超过 " + MAX_ENTRIES + "）");
                String normalized = normalizeEntryName(name);
                if (normalized == null) {
                    // 目录遍历 / 绝对路径：直接拒绝整个包
                    if (name.contains("..") || name.startsWith("/") || name.startsWith("\\")) {
                        throw new IllegalArgumentException("扩展包包含不安全路径：" + name);
                    }
                    continue;
                }
                if (normalized.startsWith("__MACOSX/")) continue;
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                int n;
                while ((n = zin.read(buf)) >= 0) {
                    if (bos.size() + n > MAX_FILE_BYTES) {
                        throw new IllegalArgumentException("扩展包内单个文件过大（>8MB）：" + name);
                    }
                    bos.write(buf, 0, n);
                }
                total += bos.size();
                if (total > MAX_TOTAL_BYTES) {
                    throw new IllegalArgumentException("扩展包解压后总大小超过 48MB");
                }
                // 同名条目后者覆盖前者（与常见解压库一致）
                files.put(normalized, bos.toByteArray());
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("扩展包不是有效的 ZIP / CRX：" + e.getMessage());
        }
        if (files.isEmpty()) {
            // ZipInputStream 对非 ZIP 数据常直接返回 null 而不抛异常，这里区分“空 ZIP”和“根本不是包”
            boolean zipMagic = zipStart + 4 <= data.length
                    && data[zipStart] == 'P' && data[zipStart + 1] == 'K'
                    && ((data[zipStart + 2] == 3 && data[zipStart + 3] == 4)
                    || (data[zipStart + 2] == 5 && data[zipStart + 3] == 6));
            if (!zipMagic) throw new IllegalArgumentException("扩展包不是有效的 ZIP / CRX 文件");
            throw new IllegalArgumentException("扩展包内没有文件");
        }

        // 兼容压缩包内套了一层目录：manifest.json 唯一存在时剥掉该前缀
        if (!files.containsKey("manifest.json")) {
            String prefix = singleManifestPrefix(files);
            if (prefix == null) throw new IllegalArgumentException("扩展包缺少 manifest.json");
            LinkedHashMap<String, byte[]> stripped = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                String k = e.getKey();
                if (k.startsWith(prefix)) stripped.put(k.substring(prefix.length()), e.getValue());
            }
            files = stripped;
        }
        byte[] manifestBytes = files.get("manifest.json");
        if (manifestBytes == null) throw new IllegalArgumentException("扩展包缺少 manifest.json");
        if (manifestBytes.length > 1024 * 1024) throw new IllegalArgumentException("manifest.json 过大");
        String manifestJson = new String(manifestBytes, StandardCharsets.UTF_8);
        String defaultLocale = "";
        try {
            Map<String, Object> root = MiniJson.asMap(MiniJson.parse(manifestJson));
            if (root != null) defaultLocale = MiniJson.str(root, "default_locale", "");
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("manifest.json 不是合法 JSON：" + e.getMessage());
        }
        Map<String, String> messages = messagesForEntries(files, defaultLocale);
        ExtensionManifest manifest = ExtensionManifest.parse(manifestJson, messages, null);
        return new ExtensionPackage(manifest, files);
    }

    /** 仅从已解压目录读取 manifest（列表 / 启动时用，不把全部文件读进内存）。 */
    public static ExtensionManifest loadManifestFromDir(File dir) throws IOException {
        return loadManifestFromDir(dir, null);
    }

    /** forcedId 非空时以安装目录 ID 为准（扩展改名后运行时 ID 仍保持稳定）。 */
    public static ExtensionManifest loadManifestFromDir(File dir, String forcedId) throws IOException {
        File mf = new File(dir, "manifest.json");
        if (!mf.isFile()) throw new IOException("缺少 manifest.json");
        if (mf.length() > 1024 * 1024) throw new IOException("manifest.json 过大");
        String json = new String(readLimited(new FileInputStream(mf), 1024 * 1024), StandardCharsets.UTF_8);
        String defaultLocale = "";
        try {
            Map<String, Object> root = MiniJson.asMap(MiniJson.parse(json));
            if (root != null) defaultLocale = MiniJson.str(root, "default_locale", "");
        } catch (RuntimeException e) {
            throw new IOException("manifest.json 不是合法 JSON：" + e.getMessage());
        }
        Map<String, String> messages = ExtensionManifest.readMessagesFromDir(dir, defaultLocale);
        return ExtensionManifest.parse(json, messages, forcedId);
    }

    /** 读取已解压目录里某个资源的字节（限制 8MB，并拒绝越界路径）。 */
    public static byte[] readFile(File dir, String relativePath) throws IOException {
        String norm = normalizeEntryName(relativePath);
        if (norm == null || norm.isEmpty()) throw new IOException("非法资源路径：" + relativePath);
        File f = new File(dir, norm);
        String canonicalDir = dir.getCanonicalPath();
        String canonicalFile = f.getCanonicalPath();
        if (!canonicalFile.startsWith(canonicalDir + File.separator)) {
            throw new IOException("资源路径越界：" + relativePath);
        }
        if (!f.isFile()) throw new IOException("扩展文件不存在：" + norm);
        if (f.length() > MAX_FILE_BYTES) throw new IOException("扩展文件过大：" + norm);
        return readLimited(new FileInputStream(f), MAX_FILE_BYTES);
    }

    private static byte[] readLimited(InputStream in, int limit) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) >= 0) {
                if (bos.size() + n > limit) throw new IOException("文件过大");
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    /** 识别 CRX2 / CRX3 文件头并返回 ZIP 数据起始偏移；普通 ZIP 返回 0。 */
    public static int zipStartOf(byte[] data) {
        if (data.length >= 16 && data[0] == 'C' && data[1] == 'r' && data[2] == '2' && data[3] == '4') {
            int version = le32(data, 4);
            int offset;
            if (version == 2) {
                long pubLen = le32u(data, 8);
                long sigLen = le32u(data, 12);
                if (pubLen > Integer.MAX_VALUE || sigLen > Integer.MAX_VALUE) return 0;
                long o = 16L + pubLen + sigLen;
                offset = o > data.length ? 0 : (int) o;
            } else if (version == 3) {
                long headerSize = le32u(data, 8);
                long o = 12L + headerSize;
                offset = o > data.length ? 0 : (int) o;
            } else {
                return 0;
            }
            // 偏移处应能看见 ZIP 本地文件头 PK\x03\x04（某些包是空 zip 则看 PK\x05\x06）
            if (offset > 0 && offset + 4 <= data.length
                    && data[offset] == 'P' && data[offset + 1] == 'K') {
                return offset;
            }
        }
        return 0;
    }

    private static int le32(byte[] d, int off) {
        return (d[off] & 0xFF) | ((d[off + 1] & 0xFF) << 8)
                | ((d[off + 2] & 0xFF) << 16) | ((d[off + 3] & 0xFF) << 24);
    }

    private static long le32u(byte[] d, int off) {
        return le32(d, off) & 0xFFFFFFFFL;
    }

    /** 归一化 ZIP 条目名：反斜杠转 /、去掉开头的 ./；不安全路径返回 null。 */
    static String normalizeEntryName(String raw) {
        if (raw == null) return null;
        String s = raw.replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        if (s.isEmpty() || s.startsWith("/") || s.indexOf('\0') >= 0) return null;
        if (s.length() > 512) return null;
        int colon = s.indexOf(':');
        if (colon == 1) return null; // 盘符
        String[] parts = s.split("/");
        int depth = 0;
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) return null;
            if (depth > 0) sb.append('/');
            sb.append(part);
            depth++;
            if (depth > 32) return null;
        }
        return depth == 0 ? null : sb.toString();
    }

    private static String singleManifestPrefix(Map<String, byte[]> files) {
        String prefix = null;
        for (String name : files.keySet()) {
            if (name.equals("manifest.json") || name.endsWith("/manifest.json")) continue;
            if (name.equals("manifest.json")) return "";
        }
        for (String name : files.keySet()) {
            if (name.equals("manifest.json")) {
                if (prefix == null) prefix = "";
                else if (!prefix.equals("")) return null;
            } else if (name.endsWith("/manifest.json")) {
                String p = name.substring(0, name.length() - "manifest.json".length());
                if (prefix == null) prefix = p;
                else if (!prefix.equals(p)) return null;
            }
        }
        return prefix == null || prefix.isEmpty() ? null : prefix;
    }

    static Map<String, String> messagesForEntries(Map<String, byte[]> files, String defaultLocale) {
        String[] candidates = new String[]{defaultLocale, "zh_CN", "zh", "en", "en_US"};
        for (String c : candidates) {
            if (c == null || c.isEmpty()) continue;
            byte[] mb = files.get("_locales/" + c + "/messages.json");
            if (mb != null) {
                Map<String, String> m = ExtensionManifest.parseMessages(
                        new String(mb, StandardCharsets.UTF_8));
                if (!m.isEmpty()) return m;
            }
        }
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("_locales/") && k.endsWith("/messages.json")) {
                Map<String, String> m = ExtensionManifest.parseMessages(
                        new String(e.getValue(), StandardCharsets.UTF_8));
                if (!m.isEmpty()) return m;
            }
        }
        return Collections.emptyMap();
    }
}
