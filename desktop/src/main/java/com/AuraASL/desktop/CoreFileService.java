package com.AuraASL.desktop;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.auraasl.core.IAuraCore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 桌面「文件」应用的正式后端：绑定 AuraASL 核心服务，通过 Binder 调用
 * listGuestDir / readGuestFile / writeGuestFile 访问真实 rootfs 与手机共享目录。
 *
 * 绑定是异步的：连接建立前的请求先排队，连上加进单线程执行；
 * 连接失败 / 断开 / 超时则让排队请求立刻收到错误（界面可点按重试）。
 */
final class CoreFileService implements GuestFileService {
    private static final String TAG = "auraasl-desktop";
    private static final long CONNECT_TIMEOUT_MS = 8000;

    static final class Factory implements GuestFileService.Factory {
        private final Context appCtx;

        Factory(Context ctx) {
            this.appCtx = ctx.getApplicationContext();
        }

        @Override
        public GuestFileService create() {
            return new CoreFileService(appCtx);
        }
    }

    private final CoreClient client;
    private final ExecutorService exec;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final ArrayDeque<Runnable> pending = new ArrayDeque<>();

    private volatile IAuraCore core;
    private volatile String deadMsg;
    private boolean dead;

    private final Runnable timeout = new Runnable() {
        @Override public void run() {
            boolean shouldFail;
            synchronized (lock) {
                shouldFail = !dead && core == null;
            }
            if (shouldFail) failAll("连接 AuraASL 核心超时");
        }
    };

    CoreFileService(Context ctx) {
        Context app = ctx.getApplicationContext();
        exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "desk-files");
            t.setDaemon(true);
            return t;
        });
        client = new CoreClient(app);
        boolean bound = client.bind(new CoreClient.Listener() {
            @Override public void onConnected(IAuraCore service) {
                ArrayList<Runnable> drain;
                synchronized (lock) {
                    if (dead) return;
                    core = service;
                    drain = new ArrayList<>(pending);
                    pending.clear();
                }
                main.removeCallbacks(timeout);
                for (Runnable r : drain) post(r);
            }

            @Override public void onDisconnected(String reason) {
                failAll(reason == null ? "核心服务已断开" : reason);
            }
        });
        if (!bound) {
            failAll("无法绑定核心服务，请确认已安装「AuraASL 核心」");
        } else {
            main.postDelayed(timeout, CONNECT_TIMEOUT_MS);
        }
    }

    private void failAll(String msg) {
        ArrayList<Runnable> drain;
        synchronized (lock) {
            if (dead) return;
            dead = true;
            deadMsg = msg == null || msg.isEmpty() ? "核心服务不可用" : msg;
            core = null;
            drain = new ArrayList<>(pending);
            pending.clear();
        }
        main.removeCallbacks(timeout);
        for (Runnable r : drain) post(r);
    }

    private void enqueue(Runnable r) {
        boolean runNow;
        synchronized (lock) {
            if (dead || core != null) {
                runNow = true;
            } else {
                pending.add(r);
                runNow = false;
            }
        }
        if (runNow) post(r);
    }

    private void post(Runnable r) {
        try {
            exec.execute(r);
        } catch (Throwable ignored) {
            /* 已 shutdown 时忽略 */
        }
    }

    private String errorText() {
        String d = deadMsg;
        return d != null ? d : "尚未连接 AuraASL 核心";
    }

    private static String msgOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    @Override
    public void list(final String path, final ListCallback cb) {
        final String p = path == null || path.isEmpty() ? "/root" : path;
        enqueue(() -> {
            IAuraCore c = core;
            if (c == null) {
                cb.onList(p, null, errorText());
                return;
            }
            try {
                String wire = c.listGuestDir(p);
                GuestFileProto.ListResult r = GuestFileProto.parseList(wire);
                cb.onList(p, r.entries, r.error);
            } catch (Throwable t) {
                Log.w(TAG, "listGuestDir(" + p + "): " + t);
                cb.onList(p, null, "读取目录失败：" + msgOf(t));
            }
        });
    }

    @Override
    public void read(final String path, final int maxBytes, final ReadCallback cb) {
        final String p = path == null ? "" : path;
        enqueue(() -> {
            IAuraCore c = core;
            if (c == null) {
                cb.onRead(p, null, 0, false, errorText());
                return;
            }
            try {
                String wire = c.readGuestFile(p, maxBytes);
                GuestFileProto.ReadResult r = GuestFileProto.parseRead(wire);
                cb.onRead(p, r.text, r.size, r.truncated, r.error);
            } catch (Throwable t) {
                Log.w(TAG, "readGuestFile(" + p + "): " + t);
                cb.onRead(p, null, 0, false, "读取文件失败：" + msgOf(t));
            }
        });
    }

    @Override
    public void write(final String path, final String text, final WriteCallback cb) {
        final String p = path == null ? "" : path;
        enqueue(() -> {
            IAuraCore c = core;
            if (c == null) {
                cb.onWrite(p, false, errorText());
                return;
            }
            try {
                String wire = c.writeGuestFile(p, text == null ? "" : text);
                GuestFileProto.WriteResult r = GuestFileProto.parseWrite(wire);
                cb.onWrite(p, r.ok, r.error);
            } catch (Throwable t) {
                Log.w(TAG, "writeGuestFile(" + p + "): " + t);
                cb.onWrite(p, false, "保存失败：" + msgOf(t));
            }
        });
    }

    /** 退出桌面时调用：解绑服务并停止后台线程 */
    @Override
    public void shutdown() {
        failAll("桌面已退出");
        try {
            client.unbind();
        } catch (Throwable ignored) {
        }
        main.removeCallbacks(timeout);
        exec.shutdownNow();
    }
}
