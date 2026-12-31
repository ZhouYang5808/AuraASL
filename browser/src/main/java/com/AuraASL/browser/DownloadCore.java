package com.AuraASL.browser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 Java 下载核心（不依赖 Android，可在宿主 JVM 单测）：
 * - 支持 http / https（手动跟随最多 5 次重定向，取最后一跳的 Content-Disposition / URL 定文件名）
 *   与 data: URL；
 * - 文件名解析（Content-Disposition 的 filename* / filename）、非法字符清洗、重名自动加序号；
 * - 先写 .part 再改名，失败删除残留；进度回调由调用方节流上抛。
 */
public final class DownloadCore {
    public interface Listener {
        /** 文件名确定、开始写盘前调用一次；totalBytes 未知时为 -1 */
        void onStart(String fileName, long totalBytes);

        /** 已写入字节数（约每 250ms 或结束时回调一次） */
        void onProgress(long done, long totalBytes);
    }

    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_NAME_LEN = 120;

    private DownloadCore() {
    }

    /**
     * 下载到 dir，返回最终文件。调用线程执行 IO，调用方应放在后台线程。
     * listener 可为 null。
     */
    public static File download(String url, String userAgent, String cookieHeader,
                                String suggestedContentDisposition, File dir, Listener listener)
            throws IOException {
        if (url == null || url.trim().isEmpty()) throw new IOException("下载地址为空");
        url = url.trim();
        if (dir == null) throw new IOException("没有可用的下载目录");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建下载目录：" + dir.getAbsolutePath());
        }
        if (url.regionMatches(true, 0, "data:", 0, 5)) {
            return downloadDataUrl(url, suggestedContentDisposition, dir, listener);
        }
        if (url.regionMatches(true, 0, "blob:", 0, 5)) {
            throw new IOException("blob: 链接暂不支持下载");
        }
        if (!url.regionMatches(true, 0, "http://", 0, 7)
                && !url.regionMatches(true, 0, "https://", 0, 8)) {
            throw new IOException("不支持的下载地址：" + url);
        }

        String current = url;
        HttpURLConnection conn = null;
        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                conn = open(current, userAgent, cookieHeader);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (loc == null || loc.isEmpty()) throw new IOException("重定向缺少 Location");
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                if (code != 200 && code != 206) {
                    throw new IOException("服务器返回 HTTP " + code);
                }
                break;
            }
            if (conn == null) throw new IOException("重定向次数过多");

            String cd = conn.getHeaderField("Content-Disposition");
            String name = filenameFromContentDisposition(cd);
            if (name == null) name = filenameFromContentDisposition(suggestedContentDisposition);
            if (name == null) name = filenameFromUrl(current);
            name = sanitizeFileName(name);
            File target = uniqueFile(dir, name);
            long total = conn.getContentLengthLong();
            if (listener != null) listener.onStart(target.getName(), total);

            File part = new File(dir, target.getName() + ".part");
            long done = 0;
            long lastNotify = 0;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (listener != null && now - lastNotify >= 250) {
                        lastNotify = now;
                        listener.onProgress(done, total);
                    }
                }
                out.flush();
            } catch (IOException e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw e;
            }
            if (!part.renameTo(target)) {
                // 个别文件系统不支持改名覆盖，退回复制
                try (InputStream in = new java.io.FileInputStream(part);
                     FileOutputStream out = new FileOutputStream(target)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                }
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
            if (listener != null) listener.onProgress(done, total);
            return target;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String userAgent, String cookieHeader) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setRequestMethod("GET");
        c.setRequestProperty("User-Agent", userAgent == null || userAgent.isEmpty()
                ? "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
                : userAgent);
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (cookieHeader != null && !cookieHeader.isEmpty()) {
            c.setRequestProperty("Cookie", cookieHeader);
        }
        return c;
    }

    // ------------------------------------------------------------ data: URL

    private static File downloadDataUrl(String url, String suggestedContentDisposition, File dir,
                                        Listener listener) throws IOException {
        int comma = url.indexOf(',');
        if (comma < 0) throw new IOException("data: 链接格式无效");
        String meta = url.substring(5, comma);
        String payload = url.substring(comma + 1);
        boolean base64 = false;
        String mime = "";
        String[] parts = meta.split(";");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.equalsIgnoreCase("base64")) base64 = true;
            else if (i == 0 && p.contains("/")) mime = p;
        }
        byte[] data;
        if (base64) {
            try {
                data = Base64.getMimeDecoder().decode(payload);
            } catch (IllegalArgumentException e) {
                throw new IOException("data: base64 内容无效");
            }
        } else {
            data = percentDecode(payload).getBytes(StandardCharsets.UTF_8);
        }
        String name = filenameFromContentDisposition(suggestedContentDisposition);
        if (name == null) name = "download" + extensionForMime(mime);
        name = sanitizeFileName(name);
        File target = uniqueFile(dir, name);
        if (listener != null) listener.onStart(target.getName(), data.length);
        try (FileOutputStream out = new FileOutputStream(target)) {
            out.write(data);
        }
        if (listener != null) listener.onProgress(data.length, data.length);
        return target;
    }

    private static String extensionForMime(String mime) {
        if (mime == null) return ".bin";
        switch (mime.toLowerCase(Locale.ROOT)) {
            case "text/plain": return ".txt";
            case "text/html": return ".html";
            case "text/css": return ".css";
            case "application/json": return ".json";
            case "application/pdf": return ".pdf";
            case "image/png": return ".png";
            case "image/jpeg": return ".jpg";
            case "image/gif": return ".gif";
            case "image/webp": return ".webp";
            case "image/svg+xml": return ".svg";
            case "application/zip": return ".zip";
            default: return ".bin";
        }
    }

    // ------------------------------------------------------------ 文件名

    private static final Pattern FILENAME_STAR =
            Pattern.compile("filename\\*\\s*=\\s*(\"[^\"]*\"|[^;]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_PLAIN =
            Pattern.compile("filename\\s*=\\s*(\"((?:\\\\.|[^\"])*)\"|[^;]+)", Pattern.CASE_INSENSITIVE);

    /** 从 Content-Disposition 里取文件名；没有则返回 null。支持 RFC 5987 的 filename*。 */
    public static String filenameFromContentDisposition(String cd) {
        if (cd == null || cd.isEmpty()) return null;
        try {
            Matcher star = FILENAME_STAR.matcher(cd);
            if (star.find()) {
                String v = unquote(star.group(1).trim());
                int q1 = v.indexOf('\'');
                int q2 = q1 >= 0 ? v.indexOf('\'', q1 + 1) : -1;
                if (q1 >= 0 && q2 >= 0) {
                    String charset = v.substring(0, q1);
                    String enc = v.substring(q2 + 1);
                    String decoded = percentDecode(enc);
                    if (!charset.isEmpty() && !charset.equalsIgnoreCase("utf-8")
                            && !charset.equalsIgnoreCase("utf8")) {
                        try {
                            decoded = new String(decoded.getBytes(StandardCharsets.ISO_8859_1),
                                    java.nio.charset.Charset.forName(charset));
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!decoded.trim().isEmpty()) return decoded.trim();
                }
            }
            Matcher plain = FILENAME_PLAIN.matcher(cd);
            if (plain.find()) {
                String quoted = plain.group(2);
                String v = quoted != null ? quoted.replace("\\\"", "\"").replace("\\\\", "\\")
                        : unquote(plain.group(1).trim());
                v = v.trim();
                if (!v.isEmpty()) return v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 从 URL 路径末段取文件名（已做百分号解码）；取不到返回 null。 */
    public static String filenameFromUrl(String url) {
        if (url == null) return null;
        try {
            URL u = new URL(url);
            String path = u.getPath();
            if (path == null || path.isEmpty()) return null;
            int slash = path.lastIndexOf('/');
            String seg = slash >= 0 ? path.substring(slash + 1) : path;
            if (seg.isEmpty()) return null;
            seg = percentDecode(seg);
            return seg.trim().isEmpty() ? null : seg;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 清洗文件名：去掉路径分隔符、控制字符与 Windows/Android 非法字符，限制长度；无效时用 download。 */
    public static String sanitizeFileName(String raw) {
        if (raw == null) return "download";
        String s = raw.trim();
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '/' || c == '\\' || c == ':' || c == '*'
                    || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        s = sb.toString().trim();
        while (s.startsWith(".")) s = s.substring(1);
        while (s.endsWith(".") || s.endsWith(" ")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return "download";
        if (s.length() > MAX_NAME_LEN) {
            int dot = s.lastIndexOf('.');
            if (dot > MAX_NAME_LEN / 2 && s.length() - dot <= 16) {
                String ext = s.substring(dot);
                s = s.substring(0, MAX_NAME_LEN - ext.length()) + ext;
            } else {
                s = s.substring(0, MAX_NAME_LEN);
            }
        }
        return s;
    }

    /** 目标目录里不重名的文件：已存在就加 " (1)"、" (2)"… */
    public static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 10000; i++) {
            File c = new File(dir, base + " (" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return new File(dir, base + "-" + System.currentTimeMillis() + ext);
    }

    private static String unquote(String v) {
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }

    /** 百分号解码（不做 '+' → 空格：RFC 5987 / URL 路径中 '+' 是字面字符） */
    static String percentDecode(String s) {
        if (s == null || s.indexOf('%') < 0) return s == null ? "" : s;
        String fixed = s.replace("+", "%2B");
        try {
            return URLDecoder.decode(fixed, "UTF-8");
        } catch (Throwable t) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '%' && i + 2 < s.length()) {
                    try {
                        bos.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                        i += 2;
                        continue;
                    } catch (NumberFormatException ignored) {
                    }
                }
                bos.write(c & 0xff);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
