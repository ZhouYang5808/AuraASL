package com.AuraASL.desktop;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import com.auraasl.core.IAuraCore;
import com.auraasl.core.SessionHandle;

import java.io.FileDescriptor;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 桌面终端的正式后端：绑定 AuraASL 核心服务，拿到 PTY master fd 直接读写。
 * 和「AuraASL 终端」同一套协议：openSession（/usr/local/bin/auraasl-init）→ 读/写 / resize。
 */
final class CoreTerminalBackend implements TerminalBackend {
    private static final String TAG = "auraasl-desktop";

    /** 与终端 APK 一致：探针先试跑 bash，通就直接 exec 成 bash */
    private static final String INIT_CMD = "/usr/local/bin/auraasl-init";

    private static final String[] ENV = {
            "COLORTERM=truecolor",
            "TERM=xterm-256color",
            "PS1=\\u@auraasl:\\w\\# "
    };

    /** 绑定核心并创建后端（Activity 启动时建一份工厂即可） */
    static final class Factory implements TerminalBackend.Factory {
        private final Context appCtx;

        Factory(Context ctx) {
            this.appCtx = ctx.getApplicationContext();
        }

        @Override
        public TerminalBackend create() {
            return new CoreTerminalBackend(appCtx);
        }
    }

    private final Context ctx;
    private volatile boolean alive;
    private volatile boolean closed;
    private volatile CoreClient client;
    private volatile IAuraCore core;
    private volatile int sessionId = -1;
    private volatile ParcelFileDescriptor pfd;
    private volatile FileDescriptor fdObj;
    private volatile int masterFd = -1;
    private final LinkedBlockingQueue<byte[]> writeQ = new LinkedBlockingQueue<>();
    private volatile int wantCols = 80;
    private volatile int wantRows = 24;
    private Thread reader;
    private Thread writer;
    private Callback cb;

    private CoreTerminalBackend(Context ctx) {
        this.ctx = ctx;
    }

    @Override
    public void open(int cols, int rows, Callback callback) {
        if (cols > 0) wantCols = cols;
        if (rows > 0) wantRows = rows;
        this.cb = callback;
        alive = true;
        final CoreClient c = new CoreClient(ctx);
        client = c;
        boolean ok = c.bind(new CoreClient.Listener() {
            @Override
            public void onConnected(IAuraCore service) {
                core = service;
                if (closed) return;
                Thread t = new Thread(CoreTerminalBackend.this::openSession, "desk-pty-open");
                t.setDaemon(true);
                t.start();
            }

            @Override
            public void onDisconnected(String reason) {
                core = null;
                if (!closed) {
                    notifyState(STATE_ERROR, reason == null
                            ? "无法连接 AuraASL 核心服务" : reason);
                }
            }
        });
        if (!ok) notifyState(STATE_ERROR, "无法绑定核心服务，请确认已安装「AuraASL 核心」");
    }

    /** 后台线程：isReady/openSession 都是跨进程操作，冷启动可能要 1~3 秒 */
    private void openSession() {
        final IAuraCore c = core;
        if (c == null || closed) return;
        notifyState(STATE_CONNECTING, "正在连接 AuraASL 核心…");
        SessionHandle h = null;
        String err = null;
        try {
            if (!c.isReady()) {
                err = "核心尚未安装 Ubuntu 24.04 rootfs，请先打开「AuraASL 核心」安装";
            } else {
                h = c.openSession(INIT_CMD, ENV, wantCols, wantRows);
                if (h == null) err = "创建 PTY 会话失败（见核心日志）";
            }
        } catch (Throwable e) {
            err = "打开会话异常：" + e;
            Log.e(TAG, "openSession", e);
        }
        if (closed) {
            if (h != null) {
                try {
                    if (h.fd != null) h.fd.close();
                } catch (Throwable ignored) {
                }
                closeRemote(h.id);
            }
            return;
        }
        if (h == null) {
            notifyState(STATE_ERROR, err == null ? "创建会话失败" : err);
            unbind();
            return;
        }
        sessionId = h.id;
        pfd = h.fd;
        masterFd = h.fd != null ? h.fd.getFd() : -1;
        fdObj = h.fd != null ? h.fd.getFileDescriptor() : null;
        if (fdObj == null || masterFd < 0) {
            notifyState(STATE_ERROR, "会话句柄无效");
            return;
        }
        // 打开后窗口可能已经缩放过：把最新尺寸补发给 PTY
        resizePty(wantCols, wantRows);
        notifyState(STATE_CONNECTED, "已连接核心会话 " + h.id);
        startReader();
        startWriter();
    }

    private void startReader() {
        reader = new Thread(() -> {
            boost();
            final FileDescriptor myFd = fdObj;
            byte[] buf = new byte[32768];
            String why = null;
            while (alive && !closed && myFd == fdObj) {
                int n;
                try {
                    n = Os.read(myFd, buf, 0, buf.length);
                } catch (ErrnoException e) {
                    why = "read errno=" + e.errno;
                    break;
                } catch (Throwable t) {
                    why = "read 异常: " + t;
                    break;
                }
                if (n <= 0) {
                    if (n == 0) continue;
                    why = "read 返回 " + n;
                    break;
                }
                Callback c = cb;
                if (c != null) {
                    try {
                        c.onOutput(buf, n);
                    } catch (Throwable t) {
                        Log.w(TAG, "emulator feed", t);
                    }
                }
            }
            alive = false;
            if (!closed) {
                Log.i(TAG, "pty reader 结束: " + why);
                notifyState(STATE_CLOSED, "会话已结束");
            }
        }, "desk-pty-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void startWriter() {
        writer = new Thread(() -> {
            boost();
            final FileDescriptor myFd = fdObj;
            while (alive && !closed && myFd == fdObj) {
                byte[] d;
                try {
                    d = writeQ.poll(200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                if (d == null || d.length == 0) continue;
                try {
                    Os.write(myFd, d, 0, d.length);
                } catch (ErrnoException e) {
                    Log.w(TAG, "pty write: " + e.getMessage());
                } catch (Throwable e) {
                    Log.w(TAG, "pty write: " + e.getMessage());
                }
            }
        }, "desk-pty-writer");
        writer.setDaemon(true);
        writer.start();
    }

    private static void boost() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void write(byte[] data) {
        if (data == null || data.length == 0) return;
        if (!alive || closed) return;
        /*
         * 连接完成前的按键也照样入队：writer 线程在会话建立后才启动，
         * 它会按顺序把排队字节发出去（不会丢开头的输入）。
         */
        writeQ.offer(data);
    }

    @Override
    public void resize(int cols, int rows) {
        if (cols <= 0 || rows <= 0) return;
        wantCols = cols;
        wantRows = rows;
        resizePty(cols, rows);
    }

    private void resizePty(int cols, int rows) {
        final int raw = masterFd;
        if (raw < 0) return;
        try {
            /*
             * android.system.Os 不导出 ioctl：用 JNI 对同一个 PTY master fd
             * （ParcelFileDescriptor.getFd() 拿到的原始编号）调 TIOCSWINSZ。
             */
            Pty.nativeResize(raw, cols, rows);
        } catch (Throwable t) {
            Log.w(TAG, "resize: " + t.getMessage());
        }
    }

    private void notifyState(int state, String message) {
        Callback c = cb;
        if (c == null) return;
        try {
            c.onState(state, message);
        } catch (Throwable ignored) {
        }
    }

    private void unbind() {
        CoreClient c = client;
        client = null;
        core = null;
        if (c != null) {
            try {
                c.unbind();
            } catch (Throwable ignored) {
            }
        }
    }

    private void closeRemote(int sid) {
        final IAuraCore c = core;
        if (c == null || sid < 0) return;
        try {
            c.closeSession(sid);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        alive = false;
        writeQ.clear();
        final int sid = sessionId;
        sessionId = -1;
        masterFd = -1;
        fdObj = null;
        final ParcelFileDescriptor p = pfd;
        pfd = null;
        /*
         * 先关本地 master fd：guest 侧立刻 EIO 退出，不依赖跨进程 closeSession；
         * closeSession 会杀被跟踪的进程树，放后台线程免得卡 UI。
         */
        if (p != null) {
            try {
                p.close();
            } catch (Throwable ignored) {
            }
        }
        final IAuraCore c = core;
        final CoreClient cl = client;
        core = null;
        client = null;
        Thread r = reader, w = writer;
        reader = null;
        writer = null;
        if (r != null) r.interrupt();
        if (w != null) w.interrupt();
        if (c != null && sid >= 0) {
            // 先通知核心关会话（杀进程树 + 关它的 master），再解绑，避免漏掉会话
            Thread t = new Thread(() -> {
                closeRemoteOn(c, sid);
                unbindQuietly(cl);
            }, "desk-pty-close");
            t.setDaemon(true);
            t.start();
        } else {
            unbindQuietly(cl);
        }
    }

    /**
     * 卡住自动诊断：核心的 probe() 只置标志 + 捅一下唤醒管道，监管线程下一轮
     * （通常几毫秒，最坏一次 ppoll 超时 100ms）把现场打进环形日志；等 450ms
     * 再取 logTail() 就稳了。
     */
    @Override
    public String diagDump() {
        IAuraCore c = core;
        if (c == null) return "";
        try {
            c.probe();
            try {
                Thread.sleep(450);
            } catch (InterruptedException ignored) {
            }
            String t = c.logTail();
            return t == null ? "" : t;
        } catch (Throwable e) {
            return "抓取现场失败：" + e;
        }
    }

    private static void closeRemoteOn(IAuraCore c, int sid) {
        try {
            c.closeSession(sid);
        } catch (Throwable ignored) {
        }
    }

    private static void unbindQuietly(CoreClient c) {
        if (c == null) return;
        try {
            c.unbind();
        } catch (Throwable ignored) {
        }
    }
}
