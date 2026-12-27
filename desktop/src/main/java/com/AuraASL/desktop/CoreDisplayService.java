package com.AuraASL.desktop;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.auraasl.core.IAuraCore;

/**
 * 桌面 ↔ 核心的显示服务注册：绑定 AuraASL 核心，连上后把 {@link DesktopDisplay}
 * 交给核心（registerDisplay），核心据此把 rootfs 客户程序的窗口请求转给桌面。
 * 核心重启 / 进程退出时自动重连并在重连后重新注册。
 */
final class CoreDisplayService {
    private static final String TAG = "auraasl-desktop";
    private static final long RETRY_MS = 2500;

    private final Context app;
    private final DesktopDisplay display;
    private final Handler main = new Handler(Looper.getMainLooper());
    private CoreClient client;
    private boolean started;
    private boolean registered;

    private final Runnable retry = new Runnable() {
        @Override public void run() {
            if (started && !registered) bind();
        }
    };

    CoreDisplayService(Context ctx, DesktopDisplay display) {
        this.app = ctx.getApplicationContext();
        this.display = display;
    }

    void start() {
        if (started) return;
        started = true;
        bind();
    }

    void stop() {
        started = false;
        registered = false;
        main.removeCallbacks(retry);
        if (client != null) {
            try {
                client.unbind();
            } catch (Throwable ignored) {
            }
            client = null;
        }
    }

    private void bind() {
        main.removeCallbacks(retry);
        if (!started) return;
        final CoreClient c = new CoreClient(app);
        client = c;
        boolean ok = c.bind(new CoreClient.Listener() {
            @Override public void onConnected(IAuraCore core) {
                if (!started) return;
                try {
                    core.registerDisplay(display, 1);
                    registered = true;
                } catch (Throwable t) {
                    Log.w(TAG, "registerDisplay: " + t);
                    registered = false;
                    scheduleRetry();
                }
            }

            @Override public void onDisconnected(String reason) {
                registered = false;
                // 核心没了：原窗口的客户端连接已失效，清掉外部窗口，等重连后重新注册
                try {
                    display.onCoreLost();
                } catch (Throwable ignored) {
                }
                scheduleRetry();
            }
        });
        if (!ok) scheduleRetry();
    }

    private void scheduleRetry() {
        if (!started) return;
        main.removeCallbacks(retry);
        main.postDelayed(retry, RETRY_MS);
    }
}
