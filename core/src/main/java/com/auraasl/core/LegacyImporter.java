package com.auraasl.core;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 从旧版 WSL1（com.wsl1.core，1.25 及以前）导入旧环境。
 *
 * 新包名（com.auraasl.core）是一个独立的 App，Android 沙箱不允许它直接读
 * 旧 App 的私有目录（/data/user/0/com.wsl1.core/files/rootfs）。
 *
 * 但旧版 WSL1 核心服务定义了 signature 级权限 com.wsl1.core.permission.BIND_CORE，
 * 而 AuraASL 与旧版用同一证书签名：新核心只要声明这个 uses-permission，就
 * 可以绑定旧 CoreService 并调用它的 AIDL：
 *
 *   1. isReady()     确认旧 rootfs 已经装好；
 *   2. openSession("/bin/bash --norc --noprofile -c …") 在旧环境里直接执行
 *      一条打包命令（不再依赖交互式 bash 等输入）；
 *   3. 命令把旧 rootfs 打成 tar（排除 /proc /sys /dev /tmp /run /mnt /media
 *      和内部目录），gzip -1 压缩，再 base64 成纯文本行；
 *   4. 从 PTY 主端读回、解码、落到自己的 cache/legacy-wsl1-import.tar.gz；
 *   5. 交给 RootfsManager.importFromFile() 解包成新 App 的 rootfs。
 *
 * 走 base64 是因为 PTY 是终端，二进制流会被行规程转义/破坏；base64 只有
 * 可见字符，且旧环境里一定自带 tar/gzip/base64，不需要旧版 WSL1 升级配合。
 * 旧的 /proc /sys /dev 等由新核心导入后的 postProcess 重新生成。
 *
 * 所有对旧服务的跨进程调用都带超时（withTimeout）：旧 :core 进程如果因为
 * 上一次会话残留而卡住，Binder 调用会永远不返回，界面就会一直停在
 * 「正在打开旧环境会话…」。超时后会把旧核心的 logTail 带出来，并尝试杀掉
 * 旧核心后台进程、重连后自动再试一次。
 */
public final class LegacyImporter {

    private static final String TAG = "AuraLegacy";
    public static final String LEGACY_PKG = "com.wsl1.core";
    private static final String LEGACY_SVC = "com.wsl1.core.CoreService";

    private static final String BEGIN = "__AURA_BEGIN__";
    private static final String END = "__AURA_END__";

    /** 绑定旧服务 / isReady / openSession 各自的超时 */
    private static final long CONNECT_TIMEOUT_MS = 15_000L;
    private static final long READY_TIMEOUT_MS = 10_000L;
    private static final long OPEN_TIMEOUT_MS = 25_000L;
    private static final long CLOSE_TIMEOUT_MS = 2_000L;

    /** 会话打开后，等打包命令吐出第一行的超时 */
    private static final long START_TIMEOUT_MS = 60_000L;
    /** 开始输出后，允许多久没有任何数据（tar 打包大文件时压缩器会先攒一块） */
    private static final long IDLE_TIMEOUT_MS = 180_000L;
    /** 单行上限：base64 是 76 列，tar 的告警也不会超过这个数 */
    private static final int MAX_LINE = 8192;

    public interface Cb {
        void progress(int percent, String message);
        void done(boolean ok, String message);
    }

    private interface Call<T> {
        T run() throws Exception;
    }

    private LegacyImporter() {
    }

    private static boolean legacyInstalled(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(LEGACY_PKG, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 泵线程 + 主线程之间的结果。
     * 以前 pull() 把旧环境落成 cache/…tar.gz 再交给 RootfsManager 读：两份磁盘
     * 拷贝不说，1.27 实机上传完 478 MB 后 cache 文件被系统清掉，导入直接
     * ENOENT。现在把 PTY 解码后的 tar.gz 字节直接写进输出流（接到解压器）。
     */
    public static final class Result {
        public volatile boolean ok;
        public volatile String error;
    }

    /**
     * 绑定旧版 WSL1 核心服务 -> 开旧环境会话 -> 把旧 rootfs 打包解码后写入 out。
     * 不调用 cb.done；结果放在返回的 Result 里（成功 ok=true，失败 error=原因）。
     */
    public static Result pump(Context ctx, OutputStream out, Cb cb) {
        return pump(ctx, out, cb, false);
    }

    /**
     * repair=false：整包导出旧 rootfs（覆盖导入，先清空当前 rootfs）；
     * repair=true ：只导出 /usr/local、/root 下的用户配置和 npm/nvm 目录等，
     *              由 RootfsManager.mergeFromStream() 合并进当前环境，不删现有文件。
     */
    public static Result pump(Context ctx, OutputStream out, Cb cb, boolean repair) {
        Result res = new Result();
        if (!legacyInstalled(ctx)) {
            res.error = "没有找到旧版 WSL1 核心（" + LEGACY_PKG + "）。\n"
                    + "请先装回旧版 WSL1 核心并确认旧环境能正常打开，再回来导入。";
            return res;
        }

        PowerManager.WakeLock wl = acquireWake(ctx);
        Link link = null;
        try {
            link = connect(ctx);
            if (link == null) {
                res.error = "无法绑定旧版 WSL1 核心服务（绑定失败或 15 秒无响应）。\n"
                        + "请确认旧版 WSL1 核心还在（没有被停用/卸载），且与本应用签名一致；\n"
                        + "也可以先在系统设置里强行停止旧版「WSL1 核心」后再试一次。";
                return res;
            }

            boolean ready;
            try {
                final Link l = link;
                ready = withTimeout(l.core::isReady, READY_TIMEOUT_MS, "isReady");
            } catch (Exception e) {
                res.error = "查询旧版 WSL1 环境状态失败：" + e + diagBlock(diag(link));
                return res;
            }
            if (!ready) {
                res.error = "旧版 WSL1 里还没有装好 Ubuntu 环境。\n"
                        + "请先打开旧版「WSL1 核心」完成安装，再回来导入。";
                return res;
            }

            cb.progress(4, "已连接旧版 WSL1 核心，正在打开旧环境会话…");

            com.wsl1.core.SessionHandle h;
            Exception openErr = null;
            try {
                h = openLegacy(link.core, repair);
            } catch (Exception e) {
                h = null;
                openErr = e;
            }

            int sessionId = h != null ? h.id : -1;
            try {
                if (h == null || h.fd == null) {
                    String dg = diag(link);
                    boolean timedOut = openErr instanceof TimeoutException;
                    link.close(ctx);
                    link = null;

                    if (!timedOut) {
                        res.error = "旧版 WSL1 无法打开会话："
                                + (openErr == null ? "返回了空会话" : openErr)
                                + "\n可以先用旧版终端确认旧环境能正常打开。"
                                + diagBlock(dg);
                        return res;
                    }

                    /*
                     * openSession 超时：最常见的原因是旧 :core 进程里还挂着上一次
                     * 卡住的会话，监管线程卡死导致新的 spawn 永远排不上队。
                     * 试着杀掉旧核心的后台进程（如果系统允许），重新绑定一个干净
                     * 的 :core 进程再开一次；杀不掉就只能请用户手动强行停止。
                     */
                    cb.progress(4, "旧版核心没有响应，正在重启旧版核心进程后自动重试…");
                    nudgeLegacy(ctx);
                    sleepQuiet(1500);

                    link = connect(ctx);
                    if (link == null) {
                        res.error = "旧版 WSL1 核心没有响应，且重启后无法重新连接。\n"
                                + "请到系统设置里强行停止旧版「WSL1 核心」（或打开旧版核心点"
                                + "「停止核心服务」），再回来重试。"
                                + diagBlock(dg);
                        return res;
                    }
                    try {
                        h = openLegacy(link.core, repair);
                    } catch (Exception e2) {
                        openErr = e2;
                        h = null;
                    }
                    if (h == null || h.fd == null) {
                        res.error = "旧版 WSL1 核心仍然无法打开旧环境会话。\n"
                                + "请到系统设置里强行停止旧版「WSL1 核心」（或打开旧版核心点"
                                + "「停止核心服务」），等几秒后再回来重试。"
                                + diagBlock(diag(link));
                        return res;
                    }
                    sessionId = h.id;
                }

                final Link fl = link;
                try {
                    return transfer(ctx, fl, h, cb, out, res);
                } finally {
                    closeLegacy(fl.core, sessionId);
                }
            } finally {
                if (link != null) link.close(ctx);
            }
        } finally {
            releaseWake(wl);
        }
    }

    private static com.wsl1.core.SessionHandle openLegacy(com.wsl1.core.IWslCore core,
                                                         boolean repair)
            throws Exception {
        final String cmd = buildSessionCommand(repair);
        return withTimeout(() -> core.openSession(cmd,
                new String[]{"TERM=linux", "LANG=C", "LC_ALL=C"}, 200, 50),
                OPEN_TIMEOUT_MS, "打开旧环境会话");
    }

    private static void closeLegacy(com.wsl1.core.IWslCore core, int id) {
        if (core == null || id < 0) return;
        try {
            withTimeout(() -> {
                core.closeSession(id);
                return null;
            }, CLOSE_TIMEOUT_MS, "closeSession");
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 旧服务连接管理
    // ------------------------------------------------------------------

    private static final class Link {
        com.wsl1.core.IWslCore core;
        ServiceConnection sc;
        Context ctx;

        void close(Context c) {
            if (sc != null) {
                try {
                    c.unbindService(sc);
                } catch (Throwable ignored) {
                }
            }
            sc = null;
            core = null;
            ctx = null;
        }
    }

    private static Link connect(final Context ctx) {
        final CountDownLatch latch = new CountDownLatch(1);
        final com.wsl1.core.IWslCore[] ref = new com.wsl1.core.IWslCore[1];
        final ServiceConnection sc = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                try {
                    ref[0] = com.wsl1.core.IWslCore.Stub.asInterface(service);
                } catch (Throwable t) {
                    Log.w(TAG, "asInterface: " + t);
                }
                latch.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };

        Intent it = new Intent();
        it.setComponent(new ComponentName(LEGACY_PKG, LEGACY_SVC));
        it.setAction(LEGACY_PKG + ".SERVICE");
        boolean bound;
        try {
            bound = ctx.bindService(it, sc, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.w(TAG, "bind legacy: " + t);
            bound = false;
        }
        if (!bound) return null;

        boolean connected;
        try {
            connected = latch.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            connected = false;
        }
        if (!connected || ref[0] == null) {
            try {
                ctx.unbindService(sc);
            } catch (Throwable ignored) {
            }
            return null;
        }
        Link l = new Link();
        l.core = ref[0];
        l.sc = sc;
        l.ctx = ctx;
        return l;
    }

    private static void nudgeLegacy(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) am.killBackgroundProcesses(LEGACY_PKG);
        } catch (Throwable t) {
            Log.w(TAG, "nudgeLegacy: " + t);
        }
    }

    /** 取旧核心的最近日志（先让它在监管线程里转储一次现场），用于超时诊断 */
    private static String diag(Link link) {
        if (link == null || link.core == null) return "";
        final com.wsl1.core.IWslCore core = link.core;
        try {
            withTimeout(() -> {
                core.probe();
                return null;
            }, 800L, "probe");
        } catch (Throwable ignored) {
        }
        sleepQuiet(300);
        try {
            String t = withTimeout(core::logTail, 1500L, "logTail");
            if (t == null) return "";
            t = t.trim();
            if (t.length() > 1400) t = t.substring(t.length() - 1400);
            return t;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String diagBlock(String dg) {
        if (dg == null || dg.isEmpty()) return "";
        return "\n\n—— 旧核心最后的日志 ——\n" + dg;
    }

    // ------------------------------------------------------------------
    // 打包命令 + 接收
    // ------------------------------------------------------------------

    /**
     * 交给旧版 openSession 的完整命令行。
     *
     * 以前是开一个交互式 bash，再把命令写进 PTY；那样在「会话已打开、bash 还没
     * 起来/没读输入」时界面和 openSession 卡住长得一模一样。现在直接把命令
     * 作为 bash 的 -c 参数传进去，PTY 输出从第一行起就是数据（或明确的空输出）：
     *   - /bin/bash 是旧终端默认命令，旧 rootfs 里一定存在（避免 doOpen 的兜底检查
     *     因为符号链接判断失败把命令替换成交互式 bash）；
     *   - -c 执行完即退出，不会有提示符、命令回显混进 base64 流；
     *   - 排除 /proc /sys /dev /tmp /run /mnt /media：这些在翻译层是穿透到宿主
     *     （或本来就是空的挂载点），打进 tar 要么卡死要么带入宿主文件；
     *   - 排除 .auraasl / .wsl1：翻译层自己的合成文件目录，新环境会重建；
     *   - gzip -1：压缩率够用、速度比默认 -6 快很多（手机 CPU 是瓶颈）；
     *   - base64：每行 76 列可见字符，经 PTY 不会被行规程破坏。
     */
    private static String buildSessionCommand(boolean repair) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("/bin/bash --norc --noprofile -c \"");
        sb.append("echo ").append(BEGIN).append("; ");
        if (repair) {
            /*
             * 补全模式：只拉回最可能承载用户安装的 npm / node 全局包和 shell 配置。
             * 不存在某个路径时 tar 只会打一条告警（已丢弃）并继续，归档本身仍是完整 tar。
             * 用 tar 的 ./ 相对落点（-C / 之后再拼路径），避免被旧版翻译层的 cwd 影响。
             */
            String[] paths = {
                    "./usr/local", "./usr/lib/node_modules", "./usr/bin",
                    "./etc/profile.d", "./etc/bash.bashrc",
                    "./root/.bashrc", "./root/.profile", "./root/.npmrc", "./root/.npm-global",
                    "./root/.nvm", "./root/.local", "./opt", "./home"
            };
            sb.append("tar -cf - -C / ");
            for (String p : paths) sb.append("'").append(p).append("' ");
            sb.append("2>/dev/null");
        } else {
            sb.append("tar -cf - -C / ");
            String[] ex = {"proc", "sys", "dev", "tmp", "run", "mnt", "media", "lost+found",
                    ".auraasl", ".wsl1"};
            for (String e : ex) {
                sb.append("'--exclude=./").append(e).append("' ");
                sb.append("'--exclude=./").append(e).append("/*' ");
            }
            sb.append(". 2>/dev/null");
        }
        /* 把 tar 的告警（socket ignored 等）静音，免得和 base64 行交错 */
        sb.append(" | gzip -1 2>/dev/null | base64 2>/dev/null; ");
        sb.append("echo ").append(END);
        sb.append("\"");
        return sb.toString();
    }

    private static Result transfer(Context ctx, final Link link,
                                   com.wsl1.core.SessionHandle h, Cb cb,
                                   OutputStream out, Result res) {
        cb.progress(5, "旧环境会话已打开，正在启动打包（tar + gzip + base64）…");

        ParcelFileDescriptor pfd = h.fd;
        ParcelFileDescriptor rfd = null;
        InputStream fromPty = null;
        try {
            rfd = pfd.dup();
            fromPty = new ParcelFileDescriptor.AutoCloseInputStream(rfd);
            receive(fromPty, out, cb, link, res);
        } catch (Throwable t) {
            Log.w(TAG, "transfer: " + t);
            if (res.error == null) res.error = "从旧版 WSL1 读取旧环境失败：" + t;
        } finally {
            try {
                if (fromPty != null) fromPty.close();
                else if (rfd != null) rfd.close();
            } catch (Throwable ignored) {
            }
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
        }
        return res;
    }

    private static boolean receive(InputStream raw, OutputStream out, Cb cb,
                                   Link link, Result res) {
        final byte[] buf = new byte[8192];
        int pos = 0, len = 0;

        try {
            boolean started = false, ended = false, sawData = false;
            StringBuilder b64 = new StringBuilder(8192);
            ByteArrayOutputStream line = new ByteArrayOutputStream(128);
            long bytes = 0, lastReport = 0;
            long lastData = System.currentTimeMillis();

            while (true) {
                if (pos >= len) {
                    int avail;
                    try {
                        avail = raw.available();
                    } catch (IOException e) {
                        break;
                    }
                    if (avail <= 0) {
                        long idle = System.currentTimeMillis() - lastData;
                        long limit = started ? IDLE_TIMEOUT_MS : START_TIMEOUT_MS;
                        if (idle > limit) {
                            String dg = diag(link);
                            if (!started) {
                                res.error = "旧环境会话已打开，但旧版 WSL1 在 "
                                        + (limit / 1000) + " 秒内没有输出任何环境数据。\n"
                                        + "旧版核心的监管线程可能卡住了；请强行停止旧版「WSL1 核心」"
                                        + "后再重试。" + diagBlock(dg);
                            } else {
                                res.error = "旧版 WSL1 超过 3 分钟没有数据，已中止。\n"
                                        + "（旧环境可能太大、手机发热降频，或旧版终端正在忙；可重试一次）"
                                        + diagBlock(dg);
                            }
                            return false;
                        }
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            res.error = "导入被取消。";
                            return false;
                        }
                        continue;
                    }
                    int n;
                    try {
                        n = raw.read(buf, 0, Math.min(buf.length, avail));
                    } catch (IOException e) {
                        break;
                    }
                    if (n < 0) break;           /* EOF：旧会话关闭了 */
                    if (n == 0) {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            break;
                        }
                        continue;
                    }
                    pos = 0;
                    len = n;
                }

                int b = buf[pos++] & 0xff;
                lastData = System.currentTimeMillis();
                if (b == '\n') {
                    String ln = new String(line.toByteArray(), StandardCharsets.US_ASCII);
                    line.reset();

                    if (!started) {
                        if (ln.equals(BEGIN)) {
                            started = true;
                            lastData = System.currentTimeMillis();
                            cb.progress(8, "旧环境已开始打包，正在压缩传输（可能要几分钟）…");
                        }
                        continue;
                    }
                    if (ln.equals(END)) {
                        ended = true;
                        break;
                    }
                    /* 只收纯 base64 行：shell 提示符 / 告警等带空格冒号会被丢掉 */
                    if (!isBase64Line(ln)) continue;

                    b64.append(ln);
                    if (b64.length() >= 4096) {
                        int take = (b64.length() / 4) * 4;
                        byte[] chunk = Base64.decode(b64.substring(0, take), Base64.DEFAULT);
                        out.write(chunk);
                        bytes += chunk.length;
                        sawData = true;
                        b64.delete(0, take);
                        if (bytes - lastReport >= 2 * 1024 * 1024) {
                            lastReport = bytes;
                            cb.progress(10, "正在从旧版 WSL1 导入旧环境… 已接收 "
                                    + (bytes / (1024 * 1024)) + " MB");
                        }
                    }
                } else if (b != '\r' && line.size() < MAX_LINE) {
                    line.write(b);
                }
            }

            if (started && b64.length() >= 4) {
                int take = (b64.length() / 4) * 4;
                if (take > 0) {
                    byte[] chunk = Base64.decode(b64.substring(0, take), Base64.DEFAULT);
                    out.write(chunk);
                    bytes += chunk.length;
                    sawData = true;
                }
            }
            out.flush();

            if (!ended) {
                String dg = diag(link);
                res.error = started
                        ? "从旧版 WSL1 传输中断（旧会话被关闭或旧环境崩溃），已中止。"
                        + diagBlock(dg)
                        : "旧版 WSL1 没有返回环境数据（旧 bash 没起来，或旧环境里有东西阻塞）。"
                        + diagBlock(dg);
                return false;
            }
            if (!sawData || bytes < 1024 * 1024) {
                res.error = "从旧版 WSL1 收到的数据不完整（" + bytes + " 字节）。";
                return false;
            }
            res.ok = true;
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "receive: " + t);
            if (res.error == null) res.error = "接收旧环境数据失败：" + t;
            return false;
        }
    }

    private static boolean isBase64Line(String s) {
        int n = s.length();
        if (n == 0) return false;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '=';
            if (!ok) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 超时执行 / 电源
    // ------------------------------------------------------------------

    private static <T> T withTimeout(Call<T> c, long ms, final String what) throws Exception {
        ExecutorService ex = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "auraasl-legacy-call");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<T> f = ex.submit(c::run);
            try {
                return f.get(ms, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                f.cancel(true);
                throw new TimeoutException(what + " 超过 " + (ms / 1000) + " 秒无响应");
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof Exception) throw (Exception) cause;
                throw new RuntimeException(cause == null ? ee : cause);
            }
        } finally {
            ex.shutdownNow();
        }
    }

    private static PowerManager.WakeLock acquireWake(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return null;
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "AuraASL:legacy-import");
            wl.setReferenceCounted(false);
            wl.acquire(15 * 60 * 1000L);
            return wl;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void releaseWake(PowerManager.WakeLock wl) {
        if (wl == null) return;
        try {
            if (wl.isHeld()) wl.release();
        } catch (Throwable ignored) {
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
