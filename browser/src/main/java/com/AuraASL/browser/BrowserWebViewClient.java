package com.AuraASL.browser;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.http.SslError;
import android.webkit.CookieManager;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * WebView 拦截层：对命中规则的 HTTPS GET/HEAD 请求用应用内 HTTP 客户端正常校验证书重发，
 * 改写请求头 / 状态码 / 响应头 / 文本正文后交回 WebView；Cookie 从 CookieManager 读取并写回。
 * 未命中规则的请求返回 null，交给 WebView 走本地代理的 CONNECT 隧道。
 */
public class BrowserWebViewClient extends WebViewClient {
    public interface PageCallback {
        void onPageStarted(String url);
        void onPageFinished(String url);
    }

    private static final int MAX_INTERCEPT_BODY = 4 * 1024 * 1024;
    private final Context appContext;
    private final BrowserCore core;
    private final PageCallback callback;
    private volatile String defaultUserAgent;

    public BrowserWebViewClient(Context ctx, BrowserCore core, PageCallback callback) {
        this.appContext = ctx.getApplicationContext();
        this.core = core;
        this.callback = callback;
    }

    private String userAgent() {
        String ua = defaultUserAgent;
        if (ua == null) {
            try {
                ua = WebSettings.getDefaultUserAgent(appContext);
            } catch (Throwable ignored) {
                ua = null;
            }
            defaultUserAgent = ua;
        }
        return ua;
    }

    @Override
    public void onPageStarted(WebView view, String url, Bitmap favicon) {
        if (callback != null) callback.onPageStarted(url);
    }

    @Override
    public void onPageFinished(WebView view, String url) {
        if (callback != null) callback.onPageFinished(url);
    }

    @Override
    public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
        // 不忽略证书错误；本地 TLS 改写属于后续独立高级开关，不会降低默认安全性
        handler.cancel();
        if (appContext != null) {
            Toast.makeText(appContext, "证书校验失败，已阻止加载", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        try {
            String method = request.getMethod();
            if (method == null) return null;
            String upper = method.toUpperCase(Locale.ROOT);
            String url = request.getUrl().toString();
            ExtensionRuntime extRuntime = core == null ? null : core.getExtensions();
            boolean https = url.startsWith("https://");

            // 扩展虚拟资源域名（扩展页面、图标等）不走网络
            if (extRuntime != null) {
                WebResourceResponse served = ExtensionResourceHandler.serve(extRuntime, request.getUrl(), upper);
                if (served != null) return served;
            }
            if (!https) return null; // 明文 HTTP 全部由本地代理改写（含扩展 DNR）

            RuleEngine.Plan plan = core == null ? null : core.getEngine().match(url);
            ExtensionNetwork.Combined ext = null;
            if (extRuntime != null) {
                String type = request.isForMainFrame() ? "main_frame"
                        : ExtensionNetwork.guessResourceType(upper, url, request.getRequestHeaders(), false);
                String initiator = request.isForMainFrame() ? null
                        : ExtensionManifest.hostOf(extRuntime.activeUrl());
                ext = extRuntime.check(url, type, upper, initiator, request.isForMainFrame());
            }
            if (ext != null && ext.blocked && !ext.allowed) {
                return blockedResponse("已被扩展规则拦截");
            }
            if (ext != null && !ext.allowed && (ext.redirectUrl != null || ext.redirectPath != null)) {
                String target = extRuntime == null ? null : extRuntime.resolveRedirectUrl(ext);
                if (target != null) return redirectResponse(target);
            }
            if (plan != null && plan.block) return blockedResponse("已被 AuraASL 规则拦截");
            if (!upper.equals("GET") && !upper.equals("HEAD")) return null;
            boolean hasRuleFetch = plan != null && plan.needsFetch();
            boolean hasExtHeaders = ext != null && !ext.allowed
                    && (!ext.requestHeaders.isEmpty() || !ext.responseHeaders.isEmpty());
            if (!hasRuleFetch && !hasExtHeaders) return null;
            return fetchAndRewrite(url, upper, request.getRequestHeaders(), plan,
                    hasExtHeaders ? ext : null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static WebResourceResponse blockedResponse(String message) {
        String safe = message == null ? "已被拦截" : message.replace("&", "&amp;").replace("<", "&lt;");
        byte[] html = ("<!doctype html><meta charset=\"utf-8\"><title>已拦截</title>"
                + "<body style=\"background:#0f1319;color:#e6edf3;font-family:sans-serif;padding:40px\">"
                + "<h2>" + safe + "</h2></body>").getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "text/html; charset=utf-8");
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/html", "utf-8", 403, "Blocked",
                headers, new ByteArrayInputStream(html));
    }

    private static WebResourceResponse redirectResponse(String location) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Location", location);
        headers.put("Content-Type", "text/html; charset=utf-8");
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/html", "utf-8", 302, "Found",
                headers, new ByteArrayInputStream(new byte[0]));
    }

    private static boolean isForbiddenRequestHeader(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.equals("host") || n.equals("connection") || n.equals("content-length")
                || n.equals("transfer-encoding") || n.equals("keep-alive") || n.equals("proxy-connection")
                || n.equals("upgrade") || n.equals("expect") || n.equals("accept-encoding") || n.equals("te");
    }

    private WebResourceResponse fetchAndRewrite(String url, String method,
                                                Map<String, String> requestHeaders,
                                                RuleEngine.Plan plan,
                                                ExtensionNetwork.Combined ext) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(20_000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod(method);

            TreeMap<String, String> req = RuleEngine.caseInsensitiveMap();
            if (requestHeaders != null) {
                for (Map.Entry<String, String> e : requestHeaders.entrySet()) {
                    String k = e.getKey();
                    if (k == null || e.getValue() == null || isForbiddenRequestHeader(k)) continue;
                    req.put(k, e.getValue());
                }
            }
            // WebView 传入的请求头不保证带 UA，缺了就补回浏览器 UA，避免站点按 UA 返回不同页面
            if (!req.containsKey("User-Agent")) {
                String ua = userAgent();
                if (ua != null && !ua.isEmpty()) req.put("User-Agent", ua);
            }
            req.put("Accept-Encoding", "identity");
            String cookie = null;
            try {
                cookie = CookieManager.getInstance().getCookie(url);
            } catch (Throwable ignored) {
            }
            if (cookie != null && !cookie.isEmpty()) req.put("Cookie", cookie);
            if (plan != null) RuleEngine.applyHeaderRules(req, plan.requestHeaders);
            if (ext != null && !ext.allowed) ExtensionNetwork.applyRequestOps(req, ext.requestHeaders);
            for (Map.Entry<String, String> e : req.entrySet()) {
                try {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                } catch (IllegalArgumentException ignored) {
                }
            }
            conn.connect();
            int code = conn.getResponseCode();
            if (code < 0) return null;
            String reason = conn.getResponseMessage();

            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] rawBody = new byte[0];
            if (in != null) {
                try {
                    if (!"HEAD".equals(method)) {
                        rawBody = HttpRewrite.readAll(in, MAX_INTERCEPT_BODY);
                    }
                } catch (IOException tooLarge) {
                    return null; // 放弃拦截，交回 WebView 原样加载
                } finally {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
            }

            TreeMap<String, String> orig = RuleEngine.caseInsensitiveMap();
            List<String> setCookies = new ArrayList<>();
            Map<String, List<String>> fields = conn.getHeaderFields();
            if (fields != null) {
                for (Map.Entry<String, List<String>> e : fields.entrySet()) {
                    String name = e.getKey();
                    List<String> vals = e.getValue();
                    if (name == null || vals == null) continue;
                    if (name.equalsIgnoreCase("Set-Cookie")) {
                        for (String c : vals) if (c != null) setCookies.add(c);
                        continue; // 单独处理，避免逗号拼接破坏 Expires
                    }
                    orig.put(name, String.join(", ", vals));
                }
            }
            for (String c : setCookies) {
                try {
                    CookieManager.getInstance().setCookie(url, c);
                } catch (Throwable ignored) {
                }
            }
            if (!setCookies.isEmpty()) {
                try {
                    CookieManager.getInstance().flush();
                } catch (Throwable ignored) {
                }
            }

            String ct = orig.get("Content-Type");
            String enc = orig.get("Content-Encoding");
            String encTrim = enc == null ? "" : enc.trim();
            boolean canDecode = encTrim.isEmpty() || encTrim.equalsIgnoreCase("identity");
            if (!canDecode) {
                byte[] plain = HttpRewrite.decode(rawBody, encTrim);
                if (plain != null) {
                    rawBody = plain;
                    canDecode = true;
                }
            }
            byte[] body = rawBody;
            if (canDecode && plan != null && !plan.replacements.isEmpty()) {
                body = HttpRewrite.rewriteText(body, ct, plan.replacements);
            }

            int outCode = plan != null && plan.status != 0 ? plan.status : code;
            TreeMap<String, String> outTree = RuleEngine.caseInsensitiveMap();
            for (Map.Entry<String, String> e : orig.entrySet()) {
                String lower = e.getKey().toLowerCase(Locale.ROOT);
                if (lower.equals("content-length") || lower.equals("transfer-encoding")
                        || lower.equals("connection") || lower.equals("keep-alive")) continue;
                if (canDecode && lower.equals("content-encoding")) continue;
                outTree.put(e.getKey(), e.getValue());
            }
            if (plan != null) RuleEngine.applyHeaderRules(outTree, plan.responseHeaders);
            if (ext != null && !ext.allowed) {
                ExtensionNetwork.applyResponseOpsToMap(outTree, ext.responseHeaders);
            }
            Map<String, String> outHeaders = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : outTree.entrySet()) outHeaders.put(e.getKey(), e.getValue());

            String mime = HttpRewrite.mimeOf(ct);
            if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
            String charset = HttpRewrite.charsetOf(ct);
            return new WebResourceResponse(mime, charset, outCode, reason == null ? "" : reason,
                    outHeaders, new ByteArrayInputStream(body));
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
