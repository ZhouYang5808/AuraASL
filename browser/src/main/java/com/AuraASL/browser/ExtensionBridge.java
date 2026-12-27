package com.AuraASL.browser;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import android.webkit.WebView;

import androidx.webkit.JavaScriptExecutionWorld;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.ScriptHandler;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * WebView 隔离世界桥：
 * - 通过 androidx.webkit 1.16 的 JavaScriptExecutionWorld，把 runner / shim / 内容脚本放进独立的 aura_ext 世界；
 * - 原生消息对象 auraNative 只存在于该世界（扩展页面无法接触原生桥，网页主世界也看不到）；
 * - 所有扩展 API 调用都走 JSON 消息回到 ExtensionRuntime 处理。
 */
final class ExtensionBridge {
    private static final String TAG = "AuraExtBridge";
    private static final String WORLD = "aura_ext";
    private static final String BRIDGE_NAME = "auraNative";
    private static final Map<WebView, Attachment> ATTACHMENTS = new WeakHashMap<>();

    private static final class Attachment {
        final ScriptHandler runner;
        final JavaScriptExecutionWorld world;

        Attachment(ScriptHandler runner, JavaScriptExecutionWorld world) {
            this.runner = runner;
            this.world = world;
        }
    }

    private ExtensionBridge() {}

    static String readAsset(Context ctx, String name) {
        try (InputStream in = ctx.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(TAG, "读取 assets/" + name + " 失败: " + e);
            return "";
        }
    }

    /** 为 WebView 挂上隔离世界注入与消息桥；系统 WebView 不支持隔离世界时返回 false。 */
    static boolean attach(WebView webView, ExtensionRuntime runtime, boolean background) {
        if (webView == null || runtime == null) return false;
        boolean supported;
        try {
            supported = WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD);
        } catch (Throwable t) {
            supported = false;
        }
        if (!supported) {
            if (!background) runtime.setInjectionUnsupported();
            return false;
        }
        try {
            Attachment old = ATTACHMENTS.remove(webView);
            if (old != null) {
                try {
                    if (old.runner != null) old.runner.remove();
                } catch (Throwable ignored) {
                }
                try {
                    WebViewCompat.removeWebMessageListener(webView, old.world, BRIDGE_NAME);
                } catch (Throwable ignored) {
                }
            }
            JavaScriptExecutionWorld world = WebViewCompat.getExecutionWorld(webView, WORLD);
            // 内容脚本要跑在所有站点上（是否真正注入由原生按 matches 决定）；
            // 后台宿主页只允许扩展资源源，避免把后台页面上的桥暴露给其它源。
            Set<String> origins = Collections.singleton(background ? ExtensionRuntime.EXT_ORIGIN : "*");
            String runner = readAsset(webView.getContext(), "ext_runner.js");
            if (runner.isEmpty()) return false;

            WebViewCompat.addWebMessageListener(webView, BRIDGE_NAME, origins, world,
                    new WebViewCompat.WebMessageListener() {
                        @Override
                        public void onPostMessage(WebView view, WebMessageCompat message, Uri sourceOrigin,
                                                  boolean isMainFrame, JavaScriptReplyProxy replyProxy) {
                            String data = message == null ? null : message.getData();
                            if (data == null) return;
                            Map<String, Object> m;
                            try {
                                m = MiniJson.asMap(MiniJson.parse(data));
                            } catch (RuntimeException e) {
                                return;
                            }
                            if (m == null) return;
                            String type = MiniJson.str(m, "type", "");
                            if ("hello".equals(type)) {
                                String url = MiniJson.str(m, "url", "");
                                boolean top = MiniJson.bool(m, "top", isMainFrame);
                                try {
                                    runtime.onHello(url, top, replyProxy, background);
                                } catch (Throwable t) {
                                    Log.w(TAG, "hello 处理失败: " + t);
                                }
                            } else if ("api".equals(type)) {
                                int id = MiniJson.integer(m.get("id"), 0);
                                String ext = MiniJson.str(m, "ext", "");
                                String method = MiniJson.str(m, "method", "");
                                Map<String, Object> args = MiniJson.asMap(m.get("args"));
                                try {
                                    runtime.handleApi(ext, method,
                                            args == null ? new LinkedHashMap<String, Object>() : args,
                                            replyProxy, id, background);
                                } catch (Throwable t) {
                                    Log.w(TAG, "api 处理失败: " + t);
                                    sendApiError(replyProxy, id, "原生处理异常: " + t.getMessage());
                                }
                            }
                        }
                    });
            ScriptHandler runnerHandler = WebViewCompat.addJavaScriptOnEvent(webView, runner,
                    WebViewCompat.INJECTION_EVENT_DOCUMENT_START, origins, world);
            ATTACHMENTS.put(webView, new Attachment(runnerHandler, world));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "隔离世界注入不可用: " + t);
            if (!background) runtime.setInjectionUnsupported();
            return false;
        }
    }

    private static void send(JavaScriptReplyProxy reply, Map<String, Object> payload) {
        if (reply == null) return;
        try {
            reply.postMessage(MiniJson.stringify(payload));
        } catch (Throwable t) {
            Log.w(TAG, "向隔离世界发送消息失败: " + t);
        }
    }

    static void sendEval(JavaScriptReplyProxy reply, String name, String code) {
        if (code == null || code.isEmpty()) return;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "eval");
        m.put("name", name == null ? "aura-ext" : name);
        m.put("code", code);
        send(reply, m);
    }

    static void sendApiOk(JavaScriptReplyProxy reply, int reqId, Object result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "apiReply");
        m.put("id", reqId);
        m.put("ok", true);
        m.put("result", result);
        send(reply, m);
    }

    static void sendApiError(JavaScriptReplyProxy reply, int reqId, String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "apiReply");
        m.put("id", reqId);
        m.put("ok", false);
        m.put("error", error == null ? "未知错误" : error);
        send(reply, m);
    }

    static void sendDeliver(JavaScriptReplyProxy reply, String extId, Object message, String token,
                            Object sender) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "deliver");
        m.put("extId", extId);
        m.put("message", message);
        m.put("token", token);
        m.put("sender", sender);
        send(reply, m);
    }

    static void sendEvent(JavaScriptReplyProxy reply, String extId, String event, Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "event");
        m.put("extId", extId);
        m.put("event", event);
        m.put("data", data);
        send(reply, m);
    }
}
