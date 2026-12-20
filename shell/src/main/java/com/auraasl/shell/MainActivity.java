package com.auraasl.shell;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.auraasl.core.IAuraCore;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 入口：连接核心服务，打开终端。
 *
 * 和核心 APK 的控制台一样：所有 Binder 调用都在后台线程，主线程只负责改 UI。
 * 主线程同步等 Binder 是 ANR 的头号来源。
 */
public class MainActivity extends Activity {

    private TextView status;
    private CoreClient client;
    private volatile IAuraCore core;

    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shell-io");
        t.setDaemon(true);
        return t;
    });
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean refreshing;
    private volatile long seq;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 允许截屏（本应用没有任何需要防截屏的内容）
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_main);

        status = findViewById(R.id.status);
        status.setText("连接核心服务…");
        Button term = findViewById(R.id.btn_term);
        Button connect = findViewById(R.id.btn_connect);

        term.setOnClickListener(v -> {
            if (core == null) {
                Toast.makeText(this, R.string.core_missing, Toast.LENGTH_LONG).show();
                return;
            }
            /* 把"能不能开终端"的判断也挪到后台，别在主线程问服务 */
            io.execute(() -> {
                boolean ready = false;
                try {
                    ready = core.isReady();
                } catch (Throwable ignored) {
                }
                final boolean r = ready;
                ui.post(() -> {
                    if (!r) {
                        Toast.makeText(this,
                                "Ubuntu 24.04 还没安装，请先打开「AuraASL 核心」安装",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    startActivity(new Intent(this, TerminalActivity.class));
                });
            });
        });

        connect.setOnClickListener(v -> {
            if (client != null) client.unbind();
            core = null;
            bind();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (client == null) bind();
        else refresh();
    }

    private void bind() {
        client = new CoreClient(this);
        boolean ok = client.bind(new CoreClient.Listener() {
            @Override
            public void onConnected(IAuraCore c) {
                core = c;
                ui.post(MainActivity.this::refresh);
            }

            @Override
            public void onDisconnected(String reason) {
                core = null;
                ui.post(() -> status.setText(reason));
            }
        });
        if (!ok) status.setText(R.string.core_missing);
    }

    private void refresh() {
        final IAuraCore c = core;
        if (c == null) return;
        if (refreshing) return;
        refreshing = true;
        final long my = ++seq;
        status.setText("读取状态…");

        io.execute(() -> {
            String text;
            try {
                boolean ready = c.isReady();
                text = (ready ? "● 已连接  " : "○ 未安装 rootfs  ")
                        + "\n" + pretty(c.statusJson())
                        + "\n\n" + c.coreVersion();
            } catch (Throwable e) {
                text = "读取状态失败: " + e;
            }
            final String out = text;
            ui.post(() -> {
                if (my != seq) return;
                refreshing = false;
                status.setText(out);
            });
        });

        /* 5 秒还没回来就说明服务端卡住了，别让界面一直"读取状态…" */
        ui.postDelayed(() -> {
            if (my == seq && refreshing) {
                refreshing = false;
                status.setText("○ 核心服务无响应\n\n回到「AuraASL 核心」点「启动核心服务」重新拉起。");
            }
        }, 5000);
    }

    private static String pretty(String json) {
        return json.replace(",", "\n").replace("{", "").replace("}", "").replace("\"", "");
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
        if (client != null) client.unbind();
        super.onDestroy();
    }
}
