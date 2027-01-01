package com.AuraASL.desktop;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 桌面终端窗口的会话状态（纯 Java，可在宿主 JVM 上单测）：
 *  - 持有 xterm 模拟器（网格 + 回滚缓冲）
 *  - 把尺寸变化转发给后端（PTY 窗口大小）
 *  - 把键盘输入转成字节写给后端
 *  - 记录连接状态给窗口标题 / 占位提示用
 *
 * 1.15 起输入不再"连上就灌"：新会话要等到 shell 第一次输出（提示符）之后
 * 才把按键 / 排队命令交给后端。原因：core 的 auraasl-init 启动时会先 fork
 * 一个 bash 探针再 exec 交互式 bash，这期间往 PTY 写字节（尤其是开头的
 * Ctrl+C）会打断探针、甚至让还没装好 SIGINT 处理的 bash 直接退出 ——
 * 表现就是"命令被回显了一下，然后会话已结束，什么都没执行"。
 */
final class TerminalSession {
    interface BackendProvider {
        TerminalBackend create();
    }

    /** 会话启动前最多攒多少按键字节（和原来一致） */
    private static final int PENDING_LIMIT = 4096;
    /** 等提示符的上限：超时仍无任何输出就不再干等（极慢设备 / 提示符被关掉） */
    private static final long PROMPT_TIMEOUT_MS = 8000;

    private final TerminalEmulator emu;
    private final BackendProvider provider;
    private final Runnable onUpdate;
    private TerminalBackend backend;
    private boolean backendStarted;
    private volatile boolean closed;
    private volatile int state = TerminalBackend.STATE_CONNECTING;
    private volatile String status = "正在连接 AuraASL 核心…";
    private volatile boolean gotOutput;
    /** shell 是否已经出过输出（提示符）：出过之前不往后端写任何字节 */
    private volatile boolean inputReady;
    private int scrollOffset;
    /** 会话代数：重开会话后，旧后端迟到的回调一律丢弃 */
    private int generation;
    /** 第一次布局开会话之前（以及等提示符期间）收到的按键先攒着，就绪后按序补发 */
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    /** 等提示符出来后再敲进去的一行命令（例如 .deb 安装的 apt install） */
    private String queuedLine;
    /** 队列命令发送前是否先发 Ctrl+C（复用已有会话时清掉残留输入 / 前台进程） */
    private boolean queuedInterrupt;
    /** 队列命令因会话中途结束而自动重开会话的重试次数 */
    private int queuedRetries;
    /** 延时发送命令的代次：每次新提交 / 关闭 / 重开都 +1，旧的延时任务自动作废 */
    private int lineSeq;

    /** 卡住自动诊断：安装命令提交后开始盯，静默够久又没回到提示符就抓一次核心现场 */
    static final long STALL_QUIET_MS = 20000;
    /**
     * 正在解包大文件（Terminal 末行是 "Unpacking code (…)"）时 dpkg 会几分钟没有新行输出，
     * 云端/手机闪存上 VS Code 这种 400MB 的包要一两分钟——这段静默不算卡住，否则 1.19/1.20
     * 会在正常解包时误报“卡住”，用户按提示 Ctrl+C 就把包截成半装（真机 nls.messages.json 缺失就是这么来的）。
     * 1.22 起放宽到 5 分钟：手机 proot 上重解包 886MB（官方 1.151.1 Installed-Size）可能超过 3 分钟。
     */
    static final long UNPACK_QUIET_MS = 300000;
    /**
     * 活会话里投递命令前先单独发一个 Ctrl+C（清残留输入 / 前台进程）。
     * 真机踩过的坑：Ctrl+C 和命令写在同一批字节里时，tty 收到 ^C 会冲刷输入队列，
     * 紧跟的字节被吃掉一截（桌面自动安装命令被截成 "pt install …" 报 command not found，
     * 第二次碰巧又正常）。^C 与命令之间必须隔开、给内核和 shell 一点时间消化。
     */
    static final long INTR_SETTLE_MS = 260;
    private volatile long lastOutputAt = System.currentTimeMillis();
    private volatile boolean stallWatch;
    private volatile boolean stallFired;
    /** 这次判定卡住时实际等了多久（写进提示里的“N 秒没有新输出”） */
    private volatile long stallQuietMs = STALL_QUIET_MS;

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
            startBackend(cols, rows);
        } else if (changed && backend != null) {
            backend.resize(cols, rows);
        }
    }

    private void startBackend(final int cols, final int rows) {
        final int myGen = generation;
        final TerminalBackend b = provider.create();
        backend = b;
        b.open(cols, rows, new TerminalBackend.Callback() {
            @Override
            public void onOutput(byte[] data, int len) {
                if (closed || myGen != generation) return;
                gotOutput = true;
                inputReady = true;
                lastOutputAt = System.currentTimeMillis();
                // 模拟器 feed 自身同步，读线程直接喂即可
                try {
                    emu.feed(data, len);
                } catch (Throwable ignored) {
                }
                drainQueued();
                fireUpdate();
            }

            @Override
            public void onState(int st, String message) {
                if (closed || myGen != generation) return;
                state = st;
                if (message != null && !message.isEmpty()) status = message;
                /*
                 * 已经有输出后再结束/出错：把结论补在终端末尾，
                 * 用户能直接看到会话为什么退出了。
                 */
                if ((st == TerminalBackend.STATE_ERROR || st == TerminalBackend.STATE_CLOSED)
                        && gotOutput && message != null && !message.isEmpty()) {
                    feedNotice("\r\n[AuraASL] " + message + "\r\n");
                }
                if (st == TerminalBackend.STATE_ERROR || st == TerminalBackend.STATE_CLOSED) {
                    /*
                     * 排队的命令还没送出去（或刚送出去）会话就结束了：
                     * 自动重开一次再送，别让用户的点击白费。
                     */
                    if (queuedLine != null && queuedRetries > 0) {
                        synchronized (TerminalSession.this) {
                            if (myGen != generation || closed) return;
                            queuedRetries--;
                            restartLocked("会话中断，正在重新打开终端…");
                        }
                        fireUpdate();
                        return;
                    }
                }
                fireUpdate();
            }
        });
    }

    /**
     * 把一行命令交给这个终端执行（.deb 安装等）：
     *  - 会话已结束 / 未连接：重开一个新会话，等 shell 打出提示符后再敲命令；
     *  - 会话正在启动：排队，等第一次输出后再敲（不灌给还在启动的 init/bash）；
     *  - 会话活着且已出过输出：立刻发送，发送前先 Ctrl+C 清掉残留输入 / 前台进程。
     */
    void submit(String line) {
        if (line == null || line.isEmpty()) return;
        synchronized (this) {
            if (closed) return;
            lineSeq++;
            // 每次投递命令都重新开始盯卡住（.deb 安装这类可能被 debconf 提问顶住）
            stallWatch = true;
            stallFired = false;
            stallQuietMs = STALL_QUIET_MS;
            lastOutputAt = System.currentTimeMillis();
            snapToBottom();
            boolean ended = state == TerminalBackend.STATE_ERROR
                    || state == TerminalBackend.STATE_CLOSED;
            if (ended || backend == null) {
                pending.reset();
                queuedLine = line;
                queuedInterrupt = false;
                queuedRetries = 1;
                restartLocked("会话已结束，正在重新打开终端…");
            } else if (!inputReady) {
                queuedLine = line;
                queuedInterrupt = false;
                queuedRetries = 1;
                armPromptTimeout(generation);
            } else {
                queuedLine = line;
                queuedInterrupt = true;
                drainQueued();          // 已就绪：立刻发
            }
        }
        fireUpdate();
    }

    /** 会话是否已经结束（出错 / 退出）—— 用来决定敲键盘时要不要先重开会话 */
    boolean isEnded() {
        return closed || state == TerminalBackend.STATE_ERROR
                || state == TerminalBackend.STATE_CLOSED;
    }

    /** 重开一个会话（同一窗口、同一尺寸；旧输出保留，新会话内容接在后面） */
    void restart(String why) {
        synchronized (this) {
            if (closed) return;
            if (!isEnded() && backend != null) return;
            if (isEnded()) {
                queuedLine = null;
                queuedInterrupt = false;
                queuedRetries = 0;
            }
            restartLocked(why == null || why.isEmpty() ? "正在重新打开终端…" : why);
        }
        fireUpdate();
    }

    /** 调用方已持有 this 锁：换代 → 关旧后端 → 建新会话 */
    private void restartLocked(String why) {
        int cols = emu.getCols(), rows = emu.getRows();
        if (cols < 10 || rows < 2) {
            cols = 80;
            rows = 24;
        }
        TerminalBackend old = backend;
        backend = null;
        generation++;
        if (old != null) {
            try {
                old.close();
            } catch (Throwable ignored) {
            }
        }
        state = TerminalBackend.STATE_CONNECTING;
        status = "正在重新连接 AuraASL 核心…";
        gotOutput = false;
        inputReady = false;
        scrollOffset = 0;
        if (why != null && !why.isEmpty()) feedNotice("\r\n[AuraASL] " + why + "\r\n");
        backendStarted = true;
        startBackend(cols, rows);
        if (queuedLine != null || pending.size() > 0) armPromptTimeout(generation);
    }

    /**
     * shell 已出过输出（提示符）：把排队的命令 / 提前敲的按键补发给它。
     * 还没就绪时什么都不发，避免打到启动中的 auraasl-init / bash。
     */
    private void drainQueued() {
        TerminalBackend b = backend;
        if (b == null || closed || !inputReady) return;
        String line = queuedLine;
        if (line != null) {
            queuedLine = null;
            boolean intr = queuedInterrupt;
            queuedInterrupt = false;
            queuedRetries = 0;
            if (intr) {
                // 先单独写 Ctrl+C，命令隔 INTR_SETTLE_MS 再写：同一批字节里 ^C 会把后面的命令冲掉一截
                final int myGen = generation;
                final int mySeq = lineSeq;
                try {
                    b.write("\u0003".getBytes(StandardCharsets.UTF_8));
                } catch (Throwable ignored) {
                }
                scheduleLine(line, myGen, mySeq, INTR_SETTLE_MS);
            } else {
                try {
                    b.write((line + "\r").getBytes(StandardCharsets.UTF_8));
                } catch (Throwable ignored) {
                }
            }
        }
        byte[] early = pending.toByteArray();
        if (early.length > 0) {
            pending.reset();
            try {
                b.write(early);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 隔一段时间再把命令写进 PTY；期间会话关闭 / 重开 / 有新提交就作废 */
    private void scheduleLine(final String line, final int myGen, final int mySeq, final long delayMs) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                return;
            }
            TerminalBackend b;
            synchronized (TerminalSession.this) {
                if (closed || myGen != generation || mySeq != lineSeq) return;
                b = backend;
                if (b == null || !inputReady) return;
            }
            try {
                b.write((line + "\r").getBytes(StandardCharsets.UTF_8));
                lastOutputAt = System.currentTimeMillis();
            } catch (Throwable ignored) {
            }
        }, "desk-term-line");
        t.setDaemon(true);
        t.start();
    }

    /** 排队后有输出就立刻发；长时间一点输出都没有（极慢设备）再兜底强发 */
    private void armPromptTimeout(final int myGen) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(PROMPT_TIMEOUT_MS);
            } catch (InterruptedException e) {
                return;
            }
            synchronized (TerminalSession.this) {
                if (closed || myGen != generation || inputReady) return;
                if (queuedLine == null && pending.size() == 0) return;
                inputReady = true;
                drainQueued();
            }
            fireUpdate();
        }, "desk-term-prompt");
        t.setDaemon(true);
        t.start();
    }

    void feedNotice(String s) {
        try {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            emu.feed(b, b.length);
        } catch (Throwable ignored) {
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
        if (backend == null || !inputReady) {
            // 会话还没就绪（未布局 / 还在启动）：先攒着，等提示符出来补发
            if (pending.size() + data.length <= PENDING_LIMIT) pending.write(data, 0, data.length);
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

    /** 末行长得像 shell 提示符吗（root@auraasl:~# / auraasl@auraasl-phone:~$）：像 = 命令跑完了 */
    static boolean looksLikePrompt(String line) {
        if (line == null) return false;
        String t = line.trim();
        if (t.isEmpty() || t.length() > 160) return false;
        char last = t.charAt(t.length() - 1);
        if (last != '#' && last != '$') return false;
        return t.indexOf('@') > 0;
    }

    /**
     * 已投递的命令是不是卡住了：静默超过 quietMs、会话还活着、末行又不是提示符。
     * 每次投递命令只会报一次（报完自动解除监视）；回到提示符也会自动解除。
     * 末行是 dpkg 的 "Unpacking …" 时放宽到 UNPACK_QUIET_MS（解包大包本来就会静默很久）。
     */
    boolean checkInstallStall(long nowMs) {
        return checkInstallStall(nowMs, STALL_QUIET_MS);
    }

    boolean checkInstallStall(long nowMs, long quietMs) {
        if (closed || !stallWatch || stallFired) return false;
        if (state == TerminalBackend.STATE_ERROR || state == TerminalBackend.STATE_CLOSED) {
            stallWatch = false;
            return false;
        }
        String last = emu.lastNonEmptyLine();
        if (looksLikePrompt(last)) {
            stallWatch = false;      // 已经回到提示符：命令早跑完了，不是卡住
            return false;
        }
        long limit = looksLikeUnpacking(last) ? Math.max(quietMs, UNPACK_QUIET_MS) : quietMs;
        if (nowMs - lastOutputAt < limit) return false;
        stallQuietMs = limit;
        stallFired = true;
        stallWatch = false;
        return true;
    }

    /** 末行是不是 dpkg 的解包进度（Unpacking code (1.151…) ... / Preparing to unpack …） */
    static boolean looksLikeUnpacking(String line) {
        if (line == null) return false;
        String t = line.trim();
        if (t.isEmpty()) return false;
        return t.startsWith("Unpacking ") || t.startsWith("Preparing to unpack ")
                || t.contains("Unpacking ");
    }

    /** 抓一次核心现场（阻塞：probe + logTail，调用方必须在后台线程） */
    String captureDiagnostic() {
        TerminalBackend b = backend;
        if (b == null) return "";
        try {
            String s = b.diagDump();
            return s == null ? "" : s;
        } catch (Throwable e) {
            return "抓取现场失败：" + e;
        }
    }

    /** 把自动诊断打到终端屏幕上（只进模拟器，不往 PTY 写字节） */
    void showDiagnostic(String dump) {
        feedNotice("\r\n" + StallDiag.format(dump, stallQuietMs / 1000) + "\r\n");
        fireUpdate();
    }

    void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            queuedLine = null;
            queuedInterrupt = false;
            queuedRetries = 0;
            generation++;
            TerminalBackend b = backend;
            backend = null;
            if (b != null) {
                try {
                    b.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
