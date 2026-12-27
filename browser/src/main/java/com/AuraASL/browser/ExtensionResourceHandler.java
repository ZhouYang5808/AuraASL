package com.AuraASL.browser;

import android.net.Uri;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 扩展虚拟资源域名：https://aura-extension.invalid/<扩展ID>/<文件路径>。
 * 由 WebView 的 shouldInterceptRequest 在发出网络请求前直接返回扩展内文件，
 * 也用于后台宿主页 /_bg/index.html。
 */
final class ExtensionResourceHandler {
    static final String BG_HTML = "<!doctype html><html><head><meta charset=\"utf-8\"><title>AuraASL extension background</title></head><body></body></html>";

    private ExtensionResourceHandler() {}

    static boolean isExtensionUri(Uri uri) {
        if (uri == null) return false;
        String host = uri.getHost();
        return host != null && host.equalsIgnoreCase("aura-extension.invalid")
                && "https".equalsIgnoreCase(uri.getScheme());
    }

    static WebResourceResponse serve(ExtensionRuntime runtime, Uri uri, String method) {
        return serve(runtime, uri, method, null, true);
    }

    /**
     * @param initiatorUrl 发起请求的页面地址（用于 web_accessible_resources 校验）；
     * @param internalHost 是否来自应用自己的隐藏后台宿主页（只允许它访问 /_bg/）
     */
    static WebResourceResponse serve(ExtensionRuntime runtime, Uri uri, String method,
                                     String initiatorUrl, boolean internalHost) {
        if (!isExtensionUri(uri) || runtime == null) return null;
        String path = uri.getPath();
        if (path == null) path = "/";
        if (path.equals("/_bg") || path.equals("/_bg/") || path.equals("/_bg/index.html")) {
            return internalHost ? textResponse(200, "OK", "text/html", BG_HTML) : notFound();
        }
        List<String> segs = new ArrayList<>();
        for (String s : uri.getPathSegments()) if (s != null && !s.isEmpty()) segs.add(s);
        if (segs.isEmpty()) return notFound();
        String id = segs.get(0);
        File dir = runtime.enabledDir(id);
        if (dir == null) return notFound();
        ExtensionManifest manifest = runtime.enabledManifest(id);
        if (manifest == null) return notFound();
        StringBuilder rel = new StringBuilder();
        for (int i = 1; i < segs.size(); i++) {
            if (rel.length() > 0) rel.append('/');
            rel.append(segs.get(i));
        }
        if (rel.length() == 0 || path.endsWith("/")) {
            if (rel.length() > 0) rel.append('/');
            rel.append("index.html");
        }
        String relPath = rel.toString();
        if (!internalHost && !isOwnPage(initiatorUrl, id)
                && !manifest.isWebAccessible(relPath, initiatorUrl)) {
            return notFound();
        }
        try {
            byte[] data = ExtensionPackage.readFile(dir, relPath);
            String mime = mimeOf(relPath);
            String encoding = isTextMime(mime) ? "utf-8" : null;
            Map<String, String> headers = baseHeaders();
            headers.put("Content-Type", mime + (encoding == null ? "" : "; charset=utf-8"));
            if ("HEAD".equalsIgnoreCase(method)) data = new byte[0];
            return new WebResourceResponse(mime, encoding, 200, "OK", headers,
                    new ByteArrayInputStream(data));
        } catch (IOException e) {
            return notFound();
        }
    }

    /** 来源页是否是该扩展自己的页面（https://aura-extension.invalid/<id>/...）。 */
    private static boolean isOwnPage(String initiatorUrl, String extId) {
        if (initiatorUrl == null || extId == null) return false;
        String prefix = ExtensionRuntime.EXT_ORIGIN + "/" + extId;
        if (!initiatorUrl.startsWith(prefix)) return false;
        return initiatorUrl.length() == prefix.length() || initiatorUrl.charAt(prefix.length()) == '/'
                || initiatorUrl.charAt(prefix.length()) == '?' || initiatorUrl.charAt(prefix.length()) == '#';
    }

    private static Map<String, String> baseHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("X-Content-Type-Options", "nosniff");
        return headers;
    }

    private static WebResourceResponse textResponse(int code, String reason, String mime, String body) {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = baseHeaders();
        headers.put("Content-Type", mime + "; charset=utf-8");
        return new WebResourceResponse(mime, "utf-8", code, reason, headers, new ByteArrayInputStream(data));
    }

    private static WebResourceResponse notFound() {
        return textResponse(404, "Not Found", "text/plain", "扩展资源不存在");
    }

    private static boolean isTextMime(String mime) {
        return mime.startsWith("text/") || mime.equals("application/javascript") || mime.equals("application/json")
                || mime.equals("image/svg+xml") || mime.equals("application/xml");
    }

    static String mimeOf(String path) {
        String p = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".woff")) return "font/woff";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".ttf")) return "font/ttf";
        if (p.endsWith(".otf")) return "font/otf";
        if (p.endsWith(".wasm")) return "application/wasm";
        if (p.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }
}
