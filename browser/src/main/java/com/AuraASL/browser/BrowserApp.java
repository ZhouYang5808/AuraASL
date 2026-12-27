package com.AuraASL.browser;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/** 进程入口：加载规则、启动 127.0.0.1 本地代理并自动挂到系统 WebView。 */
public class BrowserApp extends Application {
    private static final String TAG = "AuraBrowser";
    private static BrowserApp instance;

    private volatile RuleEngine engine = RuleEngine.parse("");
    private volatile ExtensionRuntime extensions;
    private volatile LocalProxy proxy;
    private volatile String proxyMessage = "正在启动本地代理…";
    private volatile boolean proxyReady;
    private volatile boolean proxyApplied;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<Runnable> waiters = new ArrayList<>();

    public static BrowserApp get() {
        return instance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        RuleStore store = new RuleStore(this);
        try {
            engine = RuleEngine.parse(store.loadText());
        } catch (Exception e) {
            try {
                engine = RuleEngine.parse(RuleStore.defaultText(this));
            } catch (Exception ignored) {
                engine = RuleEngine.parse("");
            }
        }
        try {
            ExtensionRuntime ext = new ExtensionRuntime(this);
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

    public void reloadRules(String text) {
        RuleEngine e = RuleEngine.parse(text);
        engine = e;
        LocalProxy p = proxy;
        if (p != null) p.setEngine(e);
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
        return sb.toString();
    }
}
