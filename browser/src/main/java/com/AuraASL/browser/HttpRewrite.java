package com.AuraASL.browser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** 响应的字符集 / 压缩 / 正文替换工具（纯 Java，可宿主单测）。 */
public final class HttpRewrite {
    private HttpRewrite() {}

    public static boolean isTextual(String contentType) {
        if (contentType == null) return false;
        String ct = contentType.toLowerCase(Locale.ROOT);
        return ct.startsWith("text/") || ct.contains("json") || ct.contains("javascript")
                || ct.contains("xml") || ct.contains("x-www-form-urlencoded") || ct.contains("html");
    }

    public static String mimeOf(String contentType) {
        if (contentType == null) return null;
        int semi = contentType.indexOf(';');
        return (semi >= 0 ? contentType.substring(0, semi) : contentType).trim();
    }

    public static String charsetOf(String contentType) {
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String p = part.trim();
                if (p.toLowerCase(Locale.ROOT).startsWith("charset=")) {
                    String cs = p.substring(8).trim().replace("\"", "").replace("'", "");
                    try {
                        if (Charset.isSupported(cs)) return cs;
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return "UTF-8";
    }

    /** 解压 gzip / deflate；不支持的编码（如 br）返回 null，调用方应放弃改写并原样透传。 */
    public static byte[] decode(byte[] body, String contentEncoding) {
        String enc = contentEncoding == null ? "" : contentEncoding.trim().toLowerCase(Locale.ROOT);
        if (enc.isEmpty() || enc.equals("identity")) return body;
        try {
            if (enc.equals("gzip") || enc.equals("x-gzip")) {
                return readAll(new GZIPInputStream(new ByteArrayInputStream(body)), 16 * 1024 * 1024);
            }
            if (enc.equals("deflate")) {
                return readAll(new InflaterInputStream(new ByteArrayInputStream(body)), 16 * 1024 * 1024);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 按文本替换正文；非文本内容原样返回。 */
    public static byte[] rewriteText(byte[] body, String contentType, List<RuleEngine.Replacement> reps) {
        if (reps == null || reps.isEmpty() || body == null || body.length == 0) return body;
        if (!isTextual(contentType)) return body;
        Charset cs = Charset.forName(charsetOf(contentType));
        String text = new String(body, cs);
        String out = text;
        for (RuleEngine.Replacement r : reps) {
            if (r.find != null && !r.find.isEmpty()) {
                out = out.replace(r.find, r.replace == null ? "" : r.replace);
            }
        }
        if (out.equals(text)) return body;
        return out.getBytes(cs);
    }

    public static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (bos.size() + n > limit) throw new IOException("body too large");
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }
}
