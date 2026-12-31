package com.AuraASL.browser;

import android.os.Handler;
import android.os.Looper;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import java.util.concurrent.atomic.AtomicBoolean;

/** 通过 AndroidX WebKit 的 ProxyController 把本应用 WebView 的网络出口指向进程内本地代理。 */
final class ProxySetup {
    interface Callback {
        void onDone(boolean applied, String message);
    }

    private ProxySetup() {}

    static void applyAsync(int port, Callback callback) {
        Handler main = new Handler(Looper.getMainLooper());
        AtomicBoolean done = new AtomicBoolean(false);
        Callback once = new Callback() {
            @Override
            public void onDone(boolean applied, String message) {
                if (done.compareAndSet(false, true)) callback.onDone(applied, message);
            }
        };
        boolean supported;
        try {
            supported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
        } catch (Throwable t) {
            supported = false;
        }
        if (!supported) {
            main.post(() -> once.onDone(false,
                    "系统 WebView 不支持代理覆盖：明文 HTTP 改写未启用，HTTPS GET/HEAD 拦截改写仍可用"));
            return;
        }
        main.post(() -> {
            try {
                // 本地代理优先；万一代理端口不可用（例如桌面 Activity 被系统重建、旧端口已关）
                // 自动回退直连，不至于所有页面都卡死或报网络错误。
                ProxyConfig config = new ProxyConfig.Builder()
                        .addProxyRule("http://127.0.0.1:" + port)
                        .addDirect()
                        .build();
                ProxyController.getInstance().setProxyOverride(config, main::post,
                        () -> once.onDone(true, "WebView 已自动指向本地代理 127.0.0.1:" + port));
                // 回调迟迟不来时按直连放行，避免界面卡在空白页
                main.postDelayed(() -> once.onDone(false,
                        "等待系统 WebView 应用代理超时：已按直连运行（HTTPS 拦截仍可用）"), 6000);
            } catch (Throwable t) {
                once.onDone(false, "设置 WebView 代理失败：" + t);
            }
        });
    }
}
