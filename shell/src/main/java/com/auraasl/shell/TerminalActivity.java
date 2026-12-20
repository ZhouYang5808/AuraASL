package com.auraasl.shell;

import android.app.Activity;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import java.io.FileDescriptor;
import android.system.Os;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.auraasl.core.IAuraCore;
import com.auraasl.core.SessionHandle;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** 终端界面：拿 PTY master fd，直接读写 */
public class TerminalActivity extends Activity implements TerminalView.Listener {

    private static final String TAG = "auraasl-shell";

    private TerminalView view;
    private TextView statusBar;
    private TextView banner;
    private LinearLayout keybar;

    private CoreClient client;
    private IAuraCore core;
    private int sessionId = -1;
    private ParcelFileDescriptor pfd;
    private int fd = -1;
    private FileDescriptor fdObj;
    private volatile boolean alive;
    private Thread reader;
    private Thread writer;
    private TerminalEmulator emu;
    private final LinkedBlockingQueue<byte[]> writeQ = new LinkedBlockingQueue<>();

    private boolean ctrlLatch, altLatch;
    private boolean gotFirstByte;
    /** 从 PTY 累计读到的字节数：区分"bash 没写"和"写了但没显示" */
    private volatile long bytesRead;
    /** 向 PTY master 累计写入的字节数：区分"没发出去"和"发了 guest 不收" */
    private volatile long bytesSent;
    /** 最近一次写 master 的错误（null = 一直正常） */
    private volatile String writeErr;
    /**
     * 从 PTY 收到的头几十个字节（十六进制）。
     *
     * "收 19 B 却一个字形都没有"这种情况，不看到原始字节就没法判断：
     * 可能是只含转义序列的提示符、可能是被 \r 覆盖掉了、也可能是编码问题。
     */
    private final StringBuilder hexHead = new StringBuilder();
    private final Handler ui = new Handler(Looper.getMainLooper());
    /*
     * 会话命令：静态探针 /usr/local/bin/auraasl-init。
     *
     * 它先安静地试跑一次 bash：通了就 exec 过去，屏幕上第一眼就是 bash 提示符
     * （和直接启动 bash 毫无区别）；不通才把它自己看到的现场（fd0 指向哪个
     * pts、termios、winsize）打到屏幕上，再留一个能用的内置 shell。
     * 探针是静态链接的（不进 ld.so、不读 /etc），所以"白屏"这个状态不存在。
     *
     * 1.11 起界面只留一个「诊断」键：SHELL 三档切换是排障期的工具，
     * 现在 bash 链路已经验证过，留着反而像"要手动选一下才能用"。
     */
    private static final String INIT_CMD = "/usr/local/bin/auraasl-init";
    private String command = INIT_CMD;

    /* 只有点「诊断」时才用：读日志、等核心转储，都放到后台线程 */
    private final java.util.concurrent.ExecutorService diagExec =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "auraasl-diag");
                t.setDaemon(true);
                return t;
            });

    /**
     * 从核心日志里抽出看门狗写的「卡住：…」那几行。
     * 只在用户点「诊断」时用，把看门狗转储的现场整理成几行。
     */
    private static String stallSummary(String tail) {
        if (tail == null) return null;
        /*
         * 两种来源：看门狗自动转储用「卡住：」，手动诊断（probe）用「现场：」。
         * 都按行收集，从后往前最多 18 行，避免把上次的旧现场也贴上来。
         */
        String[] lines = tail.split("\n");
        java.util.ArrayList<String> keep = new java.util.ArrayList<>();
        for (int i = lines.length - 1; i >= 0 && keep.size() < 24; i--) {
            String line = lines[i];
            int k = line.indexOf("现场：");
            if (k < 0) k = line.indexOf("卡住：");
            if (k < 0) continue;
            keep.add(0, line.substring(k));
        }
        if (keep.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String t : keep) {
            if (sb.length() + t.length() > 2600) break;
            if (sb.length() > 0) sb.append("\r\n");
            sb.append("[AuraASL] ").append(t);
        }
        return sb.toString();
    }

    /**
     * 从核心日志里抽最近一行性能数字，压成一行适合状态栏的文本。
     * 形如：18342 停点/秒，11020 次路径改写/秒，9.4 us/停点，模式=seccomp-bpf
     */
    private static String perfSummary(String tail) {
        if (tail == null) return null;
        int i = tail.lastIndexOf("性能：");
        if (i < 0) return null;
        int e = tail.indexOf('\n', i);
        String line = e > 0 ? tail.substring(i + 3, e) : tail.substring(i + 3);
        String[] p = line.split("，");
        if (p.length < 3) return null;
        String mode = p.length > 3 && p[3].startsWith("模式=") ? p[3].substring(3) : "";
        return p[0].trim() + " · " + p[2].trim() + (mode.isEmpty() ? "" : " · " + mode);
    }

    /*
     * 明确允许截屏 / 录屏。
     * FLAG_SECURE 一旦被设上，系统会把这一页当成"私密页"：
     * 截图全黑、录屏黑屏、最近任务里也看不到内容。
     * 终端里没有任何需要防截屏的东西，所以这里主动清掉，
     * 并且显式打开"最近任务快照"（Android 13+ 有名开关）。
     */
    private void allowScreenshot() {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(true);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 有些 ROM 会在页面回到前台时重新套用窗口策略，这里再清一次（幂等、零成本）
        allowScreenshot();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) allowScreenshot();
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        allowScreenshot();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        setContentView(R.layout.activity_terminal);

        if (getIntent() != null && getIntent().getStringExtra("cmd") != null) {
            command = getIntent().getStringExtra("cmd");
        }

        view = findViewById(R.id.term);
        keybar = findViewById(R.id.keybar);
        statusBar = findViewById(R.id.term_status);
        /*
         * 状态栏只是显示"现在是第几个会话"，不再挂点击。
         * 上一版整行可点是为了"卡住时不用找按钮"，但代价是滑动选词、
         * 长按都会掉出一屏诊断 —— 现在只有一个调试键，不该有第二个入口。
         */
        buildKeybar();

        client = new CoreClient(this);
        client.bind(new CoreClient.Listener() {
            @Override
            public void onConnected(IAuraCore c) {
                core = c;
                runOnUiThread(TerminalActivity.this::openSession);
            }

            @Override
            public void onDisconnected(String reason) {
                runOnUiThread(() -> Toast.makeText(TerminalActivity.this, reason,
                        Toast.LENGTH_LONG).show());
            }
        });
    }

    /**
     * 开会话。
     *
     * 【必须在后台线程】openSession 是跨进程 Binder 调用，服务端那条路上要做
     * writeRuntimeFiles()（几十个小文件）、必要时拷 700KB 的静态探针、fork 出
     * 第一个进程、分配 PTY —— 冷启动时 1~3 秒很正常。以前直接在主线程调，
     * 主线程被吊住，超过 5 秒就是「应用无响应」，界面停在"连接中"。
     */
    private void openSession() {
        if (core == null) {
            Toast.makeText(this, "核心服务未连接", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        setStatus("连接中…");
        /*
         * 列数必须和视图算出来的完全一致。
         * 以前这里写 Math.max(40, view.getCols())：视图只有 28 列时，
         * PTY 却告诉程序"你有 40 列"，apt 按 40 列排版，终端按 28 列折行，
         * 于是每一行都被截断错位。视图读尺寸只能在主线程做，所以先取好。
         */
        final int cols = view.getCols();
        final int rows = view.getRows();
        final String cmd = command;
        final String[] env = {
                "COLORTERM=truecolor",
                "TERM=xterm-256color",
                /*
                 * PS1 直接从环境带进去：--norc 之后没有任何 rc 会设它，
                 * 而"PS1 是空串"本身就会表现为"有回显、没提示符"，
                 * 那样会和我们正在查的故障混淆。环境里的 PS1 交互式
                 * bash 会照用。
                 */
                "PS1=\\u@auraasl:\\w\\# "
        };
        Thread t = new Thread(() -> {
            SessionHandle h = null;
            String err = null;
            try {
                if (!core.isReady()) {
                    err = "核心尚未安装 Ubuntu rootfs";
                } else {
                    h = core.openSession(cmd, env, cols, rows);
                    if (h == null) err = "创建会话失败（见 logcat: AuraASL）";
                }
            } catch (Throwable e) {
                err = "打开会话异常：" + e;
                Log.e(TAG, "openSession", e);
            }
            final SessionHandle fh = h;
            final String fe = err;
            ui.post(() -> attachSession(fh, fe));
        }, "pty-open");
        t.setDaemon(true);
        t.start();
    }

    /** 会话拿到之后的主线程部分：接上视图、起读写线程 */
    private void attachSession(SessionHandle h, String err) {
        if (isFinishing()) return;
        if (h == null) {
            setStatus("打开会话失败");
            Toast.makeText(this, err == null ? "创建会话失败" : err,
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        sessionId = h.id;
        pfd = h.fd;
        fd = pfd.getFd();
        fdObj = pfd.getFileDescriptor();
        alive = true;
        gotFirstByte = false;
        bytesRead = 0;
        bytesSent = 0;
        writeErr = null;
        hexHead.setLength(0);
        emu = new TerminalEmulator(view.getCols(), view.getRows());
        emu.setResponder(this::write);
        view.setEmulator(emu);
        view.setListener(this);
        /*
         * 不打任何启动横幅。上一版开屏会写三行 [AuraASL]（版本、会话号、
         * 拦截模式），这些在"一切正常"时纯属噪声 —— 正常的样子就该是
         * 干干净净一个提示符。真要这些信息，点「诊断」。
         */
        setStatus("会话 " + sessionId);
        startReader();
        startWriter();
        view.requestFocus();
        view.postDelayed(view::showKeyboard, 350);
    }

    /*
     * 写操作放到独立线程：Os.write 在 PTY 缓冲区满时会阻塞，
     * 留在 UI 线程会直接卡住输入法（表现是"打字没反应"）。
     */
    private void startWriter() {
        writer = new Thread(() -> {
            boostPriority();
            final FileDescriptor myFd = fdObj;
            while (alive && myFd == fdObj) {
                byte[] d;
                try {
                    d = writeQ.poll(200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                if (d == null || d.length == 0) continue;
                FileDescriptor f = fdObj;
                if (f == null || f != myFd) break;
                try {
                    int n = Os.write(f, d, 0, d.length);
                    if (n > 0) {
                        bytesSent += n;
                        writeErr = null;
                    } else {
                        writeErr = "write 返回 " + n;
                    }
                } catch (ErrnoException e) {
                    /* 写 master 失败必须显式记下来：这一侧失败和 guest 不收长得一模一样 */
                    writeErr = "errno " + e.errno + " (" + e.getMessage() + ")";
                    Log.w(TAG, "write: " + e.getMessage());
                } catch (Exception e) {
                    writeErr = String.valueOf(e.getMessage());
                    Log.w(TAG, "write: " + e.getMessage());
                }
            }
        }, "pty-writer");
        writer.start();
    }

    /** 把「AuraASL 核心」进程的最近日志贴到终端里（终端没输出时唯一的线索） */
    private void dumpCoreLog(String headline) {
        String tail = "";
        try {
            if (core != null) tail = core.logTail();
        } catch (Exception ignored) {
        }
        dumpCoreLog(headline, tail == null ? "" : tail, null);
    }

    private void dumpCoreLog(String headline, String rawTail) {
        dumpCoreLog(headline, rawTail, null);
    }

    private String hexHeadSnapshot() {
        synchronized (hexHead) {
            return hexHead.toString();
        }
    }

    private void dumpCoreLog(String headline, String rawTail, String selftest) {
        if (emu == null) return;
        String tail = rawTail == null ? "" : rawTail;
        if (tail.length() > 6000) tail = tail.substring(tail.length() - 6000);

        StringBuilder sb = new StringBuilder();
        sb.append("\r\n[AuraASL] ").append(headline).append("\r\n");
        /*
         * 第一行就把三个数字摆出来：
         *   收 = 客人往 PTY 写了多少字节（0 = 它一个字都没写）
         *   发 = 我们往 PTY 写了多少字节（0 = 用户没打字、也没触发应答）
         *   首字节 = 收到的头几十个字节的十六进制 —— 这是唯一能分辨
         *           "收到的是提示符"还是"收到的是纯转义序列"的证据。
         */
        sb.append("[AuraASL] 收 ").append(bytesRead).append(" B / 发 ").append(bytesSent)
          .append(" B").append(writeErr == null ? "" : " / 写错 " + writeErr);
        String hex = hexHeadSnapshot();
        if (hex == null) hex = "";
        hex = hex.trim();
        if (hex.length() > 96) hex = hex.substring(0, 96) + " …";
        sb.append(hex.isEmpty() ? " / 没收到任何字节" : "\r\n[AuraASL] 首字节: " + hex).append("\r\n");
        if (selftest != null && !selftest.isEmpty()) {
            sb.append("[AuraASL] --- 自检 ---\r\n[AuraASL] ")
              .append(selftest.replace("\r\n", "\r\n[AuraASL] ")).append("\r\n");
        }
        /* 核心日志只留最后 12 行：整段贴出来会把有用的那几行顶出屏幕 */
        if (!tail.isEmpty()) {
            String[] lines = tail.split("\n");
            int from = Math.max(0, lines.length - 12);
            sb.append("[AuraASL] --- 核心日志（末 12 行）---\r\n");
            for (int i = from; i < lines.length; i++) {
                if (lines[i].trim().isEmpty()) continue;
                sb.append("[AuraASL] ").append(lines[i]).append("\r\n");
            }
        }
        sb.append("[AuraASL] 再取一次现场：点底栏「诊断」。\r\n");
        sb.append("[AuraASL] 想知道这台机器允许哪些操作：在终端里敲 auraasl-init --check\r\n");
        feedLocal(sb.toString());
    }

    /** 往终端里写一段本地文本（不经过 PTY） */
    private void feedLocal(String text) {
        if (emu == null) return;
        byte[] b = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        emu.feed(b, b.length);
        view.requestRedraw();
    }

    private void setStatus(String s) {
        if (statusBar == null) return;
        statusBar.setText(s);
    }

    private void startReader() {
        reader = new Thread(() -> {
            boostPriority();
            /* 32KB：Android 的 PTY 一次通常只吐 4KB，缓冲区大一点少几次 read */
            byte[] buf = new byte[32768];
            /*
             * fd 在这一刻定死。
             * 换会话时先关旧 fd 再建新会话，如果循环里
             * 每次都去读字段 fdObj，旧线程会在下一次迭代悄悄读到**新**会话的
             * PTY —— 两个读线程抢同一个 master，输出会一半一半地丢。
             */
            final FileDescriptor myFd = fdObj;
            String why = null;
            while (alive && myFd == fdObj) {
                int n;
                /*
                 * 1.31：把「读 PTY」和「喂模拟器」彻底分开。
                 * 之前两者在同一个 try 里，模拟器解析输出一旦抛异常（典型是
                 * 软键盘弹出把终端从几十行缩到十来行后，程序还会恢复到旧行号），
                 * catch 直接 break，界面就误报「会话已结束」，但会话其实还活得好好的。
                 * 现在只有真正的 read 失败/EOF 才结束会话。
                 */
                try {
                    n = Os.read(myFd, buf, 0, buf.length);
                } catch (ErrnoException e) {
                    if (alive) {
                        why = "read errno=" + e.errno + " (" + e.getMessage() + ")";
                        Log.i(TAG, "read 结束: " + why);
                    }
                    break;
                } catch (Throwable t) {
                    if (alive) {
                        why = "read 异常: " + t;
                        Log.w(TAG, "read 异常", t);
                    }
                    break;
                }
                if (n <= 0) {
                    if (n == 0) continue;
                    why = "read 返回 " + n;
                    break;
                }
                bytesRead += n;
                /* 头 128 个十六进制字符，足够看清提示符/转义序列的原貌 */
                if (hexHead.length() < 128) {
                    synchronized (hexHead) {
                        for (int i = 0; i < n && hexHead.length() < 128; i++)
                            hexHead.append(String.format("%02x ", buf[i]));
                    }
                }
                if (!gotFirstByte) {
                    gotFirstByte = true;
                    ui.post(() -> setStatus("会话 " + sessionId));
                }
                try {
                    emu.feed(buf, n);
                } catch (Throwable t) {
                    /* 解析异常不是会话结束：记录并修复光标/滚动区，接着读 */
                    Log.e(TAG, "终端模拟器处理输出异常（会话继续）", t);
                    try {
                        emu.repair();
                    } catch (Throwable ignored) {
                    }
                }
                view.requestRedraw();
            }
            final String fwhy = why;
            ui.post(() -> {
                if (!isFinishing() && alive) {
                    setStatus("会话已结束");
                    Toast.makeText(this, "会话已结束", Toast.LENGTH_SHORT).show();
                    if (fwhy != null) Log.i(TAG, "会话结束原因: " + fwhy);
                    /*
                     * 一个字节都没收到就结束 = guest 还没跑起来就死了
                     * （典型是 seccomp 拦下的 syscall 直接 SIGSYS）。
                     * 这时候把核心日志贴出来，用户截个屏就能定位。
                     */
                    if (!gotFirstByte) {
                        dumpCoreLog("shell 在输出任何内容之前就结束了 —— 首进程 exec 失败或被杀（见下方日志）。");
                    }
                }
            });
        }, "pty-reader");
        reader.start();
    }

    /**
     * PTY 读写线程提到 display 优先级。
     * 默认 nice 下，UI 线程一忙（比如正在重绘一大屏），读 PTY 的线程
     * 就会被挤到后面，表现为"输出一顿一顿"、"打字回显慢半拍"。
     * 这两个线程每次只干几十微秒的活，提优先级不会饿死界面。
     */
    private static void boostPriority() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {
        }
    }

    private void write(byte[] data) {
        if (data == null || data.length == 0) return;
        writeQ.offer(data);
    }

    // ------------------------------------------------------------------
    // 输入
    // ------------------------------------------------------------------

    @Override
    public void onTerminalInput(byte[] data) {
        if (data.length == 1) {
            int c = data[0] & 0xFF;
            if (ctrlLatch && c > 0x20 && c < 0x7F) {
                int up = Character.toUpperCase((char) c);
                data = new byte[]{(byte) (up & 0x1F)};
                ctrlLatch = false;
                updateLatches();
            } else if (altLatch) {
                byte[] n = new byte[data.length + 1];
                n[0] = 0x1B;
                System.arraycopy(data, 0, n, 1, data.length);
                data = n;
                altLatch = false;
                updateLatches();
            }
        }
        write(data);
    }

    @Override
    public void onTerminalResize(int cols, int rows) {
        if (emu != null) {
            try {
                emu.resize(cols, rows);
            } catch (Throwable t) {
                Log.w(TAG, "emu.resize", t);
            }
        }
        if (fd >= 0) {
            try {
                Pty.nativeResize(fd, cols, rows);
            } catch (Throwable t) {
                Log.w(TAG, "nativeResize", t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 底部功能键
    // ------------------------------------------------------------------

    private void buildKeybar() {
        addKey("ESC", () -> view.sendString("\u001b"));
        addKey("TAB", () -> view.sendString("\t"));
        // 「诊断」放第 3 位：以前挂在最后面，1080 宽的手机上要左滑才看得见，
        // 等于藏起来了。放前面任何屏都直接可见。
        addDiagKey();
        addToggle("CTRL", 0);
        addToggle("ALT", 1);
        addKey("↑", () -> view.sendString("\u001b[A"));
        addKey("↓", () -> view.sendString("\u001b[B"));
        addKey("←", () -> view.sendString("\u001b[D"));
        addKey("→", () -> view.sendString("\u001b[C"));
        addKey("HOME", () -> view.sendString("\u001b[H"));
        addKey("END", () -> view.sendString("\u001b[F"));
        addKey("^C", () -> view.send(new byte[]{0x03}));
        addKey("^D", () -> view.send(new byte[]{0x04}));
        addKey("^Z", () -> view.send(new byte[]{0x1A}));
        addKey("^L", () -> view.send(new byte[]{0x0C}));
        addKey("/", () -> view.sendString("/"));
        addKey("|", () -> view.sendString("|"));
        addKey("-", () -> view.sendString("-"));
        addKey("~", () -> view.sendString("~"));
    }

    /** 绿色高亮的「诊断」键，第一屏就看得见。 */
    private void addDiagKey() {
        Button b = makeButton("诊断");
        b.setTextColor(0xFF8FE08F);
        b.setBackgroundColor(0xFF23402A);
        b.setOnClickListener(v -> {
            dumpDiag();
            view.requestFocus();
        });
        keybar.addView(b);
    }

    /**
     * 唯一的调试入口：点一下，把核心现场（版本、自检、看门狗转储、最近日志）
     * 贴到终端里。
     *
     * 1.11 起不再有任何"等几秒自动打出来"的行为：正常用一个终端不该被
     * 诊断信息打断，需要证据的时候自己点。
     */
    private void dumpDiag() {
        diagExec.execute(() -> {
            /*
             * 先让核心强制转储一次现场，再取日志。核心那边不是立刻同步写的：
             * 只置标志 + 捅唤醒管道，由监管线程下一轮自己读 /proc（避免跨线程
             * 摸线程表），所以这里等一小会儿再看日志。
             */
            try {
                if (core != null) core.probe();
                Thread.sleep(300);
            } catch (Exception ignored) {
            }

            String tail = null;
            try {
                tail = core != null ? core.logTail() : null;
            } catch (Exception ignored) {
            }
            String stall = stallSummary(tail);
            String perf = perfSummary(tail);

            StringBuilder sb = new StringBuilder();
            String ver = "?";
            try {
                if (core != null) ver = core.coreVersion();
            } catch (Exception ignored) {
            }
            sb.append("\r\n[AuraASL] ===== 诊断 =====\r\n");
            sb.append("[AuraASL] 会话 ").append(sessionId).append(" · 核心版本 ").append(ver).append("\r\n");
            sb.append("[AuraASL] 收 ").append(bytesRead).append(" B / 发 ").append(bytesSent)
              .append(" B").append(writeErr == null ? "" : " / 写错 " + writeErr).append("\r\n");
            if (hexHead.length() > 0) {
                sb.append("[AuraASL] 首字节: ").append(hexHeadSnapshot()).append("\r\n");
            }
            /*
             * 自检放在最前面：它直接告诉我们 PTY 现在是 raw 还是 canonical，
             * 并且完全绕过 Java 从 master 写一行命令进去。这两条比任何日志都
             * 快地分开"我们没发出去"和"guest 收到却不执行"。
             */
            try {
                String st = core != null ? core.selftest(sessionId) : null;
                if (st != null && !st.isEmpty()) {
                    sb.append("[AuraASL] --- 自检 ---\r\n[AuraASL] ")
                      .append(st.replace("\r\n", "\r\n[AuraASL] ")).append("\r\n");
                }
            } catch (Exception ignored) {
            }
            sb.append("[AuraASL] ").append(perf == null ? "核心无性能统计" : perf).append("\r\n");
            if (stall != null) {
                sb.append(stall).append("\r\n");
            } else {
                sb.append("[AuraASL] 核心没有转储到访客进程（还没开会话，或核心版本过旧）。\r\n");
            }
            if (tail != null && !tail.isEmpty()) {
                String[] lines = tail.split("\n");
                int from = Math.max(0, lines.length - 14);
                sb.append("[AuraASL] --- 最近日志 ---\r\n");
                for (int i = from; i < lines.length; i++) {
                    if (lines[i].trim().isEmpty()) continue;
                    sb.append("[AuraASL] ").append(lines[i]).append("\r\n");
                }
            }
            sb.append("[AuraASL] =================\r\n");
            ui.post(() -> feedLocal(sb.toString()));
        });
    }

    private final List<Button> latchButtons = new ArrayList<>();

    private void addKey(String label, Runnable action) {
        Button b = makeButton(label);
        b.setOnClickListener(v -> {
            action.run();
            view.requestFocus();
        });
        keybar.addView(b);
    }

    private void addToggle(String label, int which) {
        Button b = makeButton(label);
        b.setOnClickListener(v -> {
            if (which == 0) ctrlLatch = !ctrlLatch;
            else altLatch = !altLatch;
            updateLatches();
        });
        latchButtons.add(b);
        keybar.addView(b);
    }

    private void updateLatches() {
        if (latchButtons.size() < 2) return;
        latchButtons.get(0).setTextColor(ctrlLatch ? Color.BLACK : Color.WHITE);
        latchButtons.get(0).setBackgroundColor(ctrlLatch ? 0xFF7FBF5F : 0xFF26262E);
        latchButtons.get(1).setTextColor(altLatch ? Color.BLACK : Color.WHITE);
        latchButtons.get(1).setBackgroundColor(altLatch ? 0xFF7FBF5F : 0xFF26262E);
    }

    private Button makeButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12f);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(0xFF26262E);
        b.setPadding(18, 0, 18, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(38));
        lp.rightMargin = dp(4);
        b.setLayoutParams(lp);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v);
    }

    // ------------------------------------------------------------------

    @Override
    protected void onDestroy() {
        alive = false;
        diagExec.shutdownNow();
        writeQ.offer(new byte[0]);
        /*
         * 关会话也走后台：这是跨进程调用，服务端要杀被跟踪的进程树。
         * 万一核心正忙，留在主线程就是"退出终端时卡一下再 ANR"。
         * 本地马上关 master fd，guest 侧立刻 EIO 退出，不依赖这个调用。
         */
        final IAuraCore c = core;
        final int sid = sessionId;
        if (c != null && sid >= 0) {
            Thread t = new Thread(() -> {
                try {
                    c.closeSession(sid);
                } catch (Throwable ignored) {
                }
            }, "pty-close");
            t.setDaemon(true);
            t.start();
            sessionId = -1;
        }
        if (pfd != null) {
            try {
                pfd.close();
            } catch (Exception ignored) {
            }
        }
        fd = -1;
        fdObj = null;
        client.unbind();
        super.onDestroy();
    }
}
