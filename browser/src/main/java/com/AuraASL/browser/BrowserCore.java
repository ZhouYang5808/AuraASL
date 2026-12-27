package com.AuraASL.browser;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import java.util.ArrayList;
import java.util.List;

/**
 * 浏览器内核（不依赖 Application 子类，可被独立浏览器 APK 与桌面内嵌浏览器共用）：
 * 读取本地规则 → 启动 127.0.0.1 本地代理并挂到本进程 WebView，加载扩展仓库。
 */
public final class BrowserCore {
    private static final String TAG = "AuraBrowserCore";
    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<Runnable> waiters = new ArrayList<>();
    private final RuleStore ruleStore;

    private volatile RuleEngine engine = RuleEngine.parse("");
    private volatile ExtensionRuntime extensions;
    private volatile LocalProxy proxy;
    private volatile String proxyMessage = "正在启动本地代理…";
    private volatile boolean proxyReady;
    private volatile boolean proxyApplied;
    private volatile boolean started;

    public BrowserCore(Context context) {
        this.appContext = context.getApplicationContext();
        this.ruleStore = new RuleStore(appContext);
    }

    /** 在主线程调用：读取规则、启动本地代理并把本应用 WebView 指向它。可重复调用（只启动一次）。 */
    public void start() {
        if (started) return;
        started = true;
        try {
            engine = RuleEngine.parse(ruleStore.loadText());
        } catch (Exception e) {
            try {
                engine = RuleEngine.parse(RuleStore.defaultText(appContext));
            } catch (Exception ignored) {
                engine = RuleEngine.parse("");
            }
        }
        try {
            ExtensionRuntime ext = new ExtensionRuntime(appContext);
            extensions = ext;
            LocalProxy p = new LocalProxy(engine);
            p.setExtensionPolicy(ext);
            int port = p.start();
            proxy = p;
            p.setLogger(line -> Log.d(TAG, line));
            proxyMessage = "本地代理已启动 127.0.0.1:" + port;
            ProxySetup.applyAsync(port, this::finishProxy);
        } catch (Throwable t) {
            finishProxy(false, "本地代理启动失败：" + t.getMessage());
        }
    }

    private void finishProxy(boolean applied, String message) {
        mainHandler.post(() -> {
            proxyApplied = applied;
            proxyMessage = message;
            proxyReady = true;
            List<Runnable> run = new ArrayList<>(waiters);
            waiters.clear();
            for (Runnable r : run) r.run();
        });
    }

    /** 在本地代理就绪（或确认不可用）后再执行，避免首屏绕过规则。 */
    public void whenProxyReady(Runnable action) {
        if (action == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> whenProxyReady(action));
            return;
        }
        if (proxyReady) action.run();
        else waiters.add(action);
    }

    public RuleEngine getEngine() {
        return engine;
    }

    public ExtensionRuntime getExtensions() {
        return extensions;
    }

    public boolean isProxyReady() {
        return proxyReady;
    }

    public boolean isProxyApplied() {
        return proxyApplied;
    }

    public void reloadRules(String text) {
        RuleEngine e = RuleEngine.parse(text);
        engine = e;
        LocalProxy p = proxy;
        if (p != null) p.setEngine(e);
    }

    /** 规则文本（桌面内嵌规则页使用）。 */
    public String rulesText() {
        try {
            return ruleStore.loadText();
        } catch (Throwable t) {
            return "";
        }
    }

    public void saveRules(String text) {
        ruleStore.saveText(text);
        reloadRules(text);
    }

    public void resetRules() {
        ruleStore.resetDefault();
        reloadRules(RuleStore.defaultText(appContext));
    }

    public String statusText() {
        LocalProxy p = proxy;
        StringBuilder sb = new StringBuilder();
        sb.append(proxyMessage);
        sb.append("\n代理覆盖：").append(proxyApplied ? "已生效" : "未生效");
        if (p != null) {
            sb.append("\n监听：127.0.0.1:").append(p.port());
            sb.append("\nHTTP ").append(p.httpCount.get())
                    .append(" · CONNECT ").append(p.connectCount.get())
                    .append(" · 改写 ").append(p.rewrittenCount.get())
                    .append(" · 拦截 ").append(p.blockedCount.get());
        }
        ExtensionRuntime ext = extensions;
        if (ext != null) sb.append('\n').append(ext.statusText());
        return sb.toString();
    }

    /** 给 WebView 挂扩展隔离世界桥（配置变化后重新调用即可）。 */
    public boolean attachExtensions(WebView webView, boolean background) {
        ExtensionRuntime ext = extensions;
        if (ext == null || webView == null) return false;
        return ExtensionBridge.attach(webView, ext, background);
    }

    public Context context() {
        return appContext;
    }

    /** 隐藏后台宿主页 / 扩展页面资源（桌面内嵌浏览器用）。 */
    public WebResourceResponse serveExtensionResource(Uri uri, String method) {
        ExtensionRuntime ext = extensions;
        if (ext == null || uri == null) return null;
        return ExtensionResourceHandler.serve(ext, uri, method == null ? "GET" : method);
    }

    public boolean isExtensionUri(Uri uri) {
        return ExtensionResourceHandler.isExtensionUri(uri);
    }

    /** 应用退出 / 桌面销毁时关闭本地代理，避免端口与线程泄漏。 */
    public void shutdown() {
        LocalProxy p = proxy;
        proxy = null;
        if (p != null) {
            try {
                p.close();
            } catch (Throwable ignored) {
            }
        }
        proxyReady = true;
    }
}
