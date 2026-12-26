package com.AuraASL.desktop;

import java.nio.charset.StandardCharsets;

/**
 * 桌面终端窗口的会话状态（纯 Java，可在宿主 JVM 上单测）：
 *  - 持有 xterm 模拟器（网格 + 回滚缓冲）
 *  - 把尺寸变化转发给后端（PTY 窗口大小）
 *  - 把键盘输入转成字节写给后端
 *  - 记录连接状态给窗口标题 / 占位提示用
 */
final class TerminalSession {
    interface BackendProvider {
        TerminalBackend create();
    }

    private final TerminalEmulator emu;
    private final BackendProvider provider;
    private final Runnable onUpdate;
    private TerminalBackend backend;
    private boolean backendStarted;
    private volatile boolean closed;
    private volatile int state = TerminalBackend.STATE_CONNECTING;
    private volatile String status = "正在连接 AuraASL 核心…";
    private volatile boolean gotOutput;
    private int scrollOffset;
    /** 第一次布局开会话之前收到的按键先攒着，开好后按序补发 */
    private final java.io.ByteArrayOutputStream pending = new java.io.ByteArrayOutputStream();

    TerminalSession(BackendProvider provider, Runnable onUpdate) {
        this.emu = new TerminalEmulator(80, 24);
        this.provider = provider;
        this.onUpdate = onUpdate;
    }

    /** 第一次布局完成后调用：按窗口算出的列行数开会话；之后尺寸变化只发 resize */
    void ensureLayout(int cols, int rows) {
        if (cols < 10 || rows < 2) return;
        boolean changed = cols != emu.getCols() || rows != emu.getRows();
        if (changed) emu.resize(cols, rows);
        if (closed) return;
        if (!backendStarted) {
            backendStarted = true;
            backend = provider.create();
            backend.open(cols, rows, new TerminalBackend.Callback() {
                @Override
                public void onOutput(byte[] data, int len) {
                    if (closed) return;
                    gotOutput = true;
                    // 模拟器 feed 自身同步，读线程直接喂即可
                    try {
                        emu.feed(data, len);
                    } catch (Throwable ignored) {
                    }
                    fireUpdate();
                }

                @Override
                public void onState(int st, String message) {
                    if (closed) return;
                    state = st;
                    if (message != null && !message.isEmpty()) status = message;
                    /*
                     * 已经有输出后再结束/出错：把结论补在终端末尾，
                     * 用户能直接看到会话为什么退出了。
                     */
                    if ((st == TerminalBackend.STATE_ERROR || st == TerminalBackend.STATE_CLOSED)
                            && gotOutput && message != null && !message.isEmpty()) {
                        String notice = "\r\n[AuraASL] " + message + "\r\n";
                        try {
                            byte[] b = notice.getBytes(StandardCharsets.UTF_8);
                            emu.feed(b, b.length);
                        } catch (Throwable ignored) {
                        }
                    }
                    fireUpdate();
                }
            });
            byte[] early = pending.toByteArray();
            pending.reset();
            if (early.length > 0) backend.write(early);
        } else if (changed && backend != null) {
            backend.resize(cols, rows);
        }
    }

    private void fireUpdate() {
        if (onUpdate != null) {
            try {
                onUpdate.run();
            } catch (Throwable ignored) {
            }
        }
    }

    void write(byte[] data) {
        if (data == null || data.length == 0) return;
        snapToBottom();
        if (closed) return;
        if (state == TerminalBackend.STATE_ERROR || state == TerminalBackend.STATE_CLOSED) return;
        if (backend == null) {
            // 会话还没第一次布局：先排队
            if (pending.size() + data.length <= 4096) pending.write(data, 0, data.length);
            return;
        }
        try {
            backend.write(data);
        } catch (Throwable ignored) {
        }
    }

    void write(String s) {
        if (s != null && !s.isEmpty()) write(s.getBytes(StandardCharsets.UTF_8));
    }

    /** dir: 0=↑ 1=↓ 2=← 3=→ */
    void arrow(int dir) {
        switch (dir) {
            case 0: write("\u001b[A"); break;
            case 1: write("\u001b[B"); break;
            case 2: write("\u001b[D"); break;
            case 3: write("\u001b[C"); break;
            default: break;
        }
    }

    /** 双指滚轮：lines > 0 往更早的历史翻（手指下滑） */
    boolean scrollByLines(int lines) {
        int hist = emu.historySize();
        int next = scrollOffset + lines;
        if (next < 0) next = 0;
        if (next > hist) next = hist;
        if (next == scrollOffset) return false;
        scrollOffset = next;
        return true;
    }

    void snapToBottom() {
        scrollOffset = 0;
    }

    int scrollOffset() { return scrollOffset; }

    int historySize() { return emu.historySize(); }

    TerminalEmulator emulator() { return emu; }

    int state() { return state; }

    boolean gotOutput() { return gotOutput; }

    String statusMessage() { return status; }

    /** 给窗口标题栏用 */
    String title() {
        switch (state) {
            case TerminalBackend.STATE_CONNECTED: return "终端 — AuraASL 核心";
            case TerminalBackend.STATE_ERROR: return "终端 — 未连接";
            case TerminalBackend.STATE_CLOSED: return "终端 — 会话已结束";
            default: return "终端 — 连接中…";
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        if (backend != null) {
            try {
                backend.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
