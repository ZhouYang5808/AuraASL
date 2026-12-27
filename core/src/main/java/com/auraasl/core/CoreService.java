package com.auraasl.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * AuraASL 核心服务。
 *
 * 这个进程（:core）里跑的就是"把 Linux 系统调用翻译成 Android 可用语义"的那一层：
 *  - PTY 分配与 shell 会话管理
 *  - ptrace 监管线程（见 cpp/super.c）
 *  - rootfs 命名空间
 *
 * 它对外只暴露 IAuraCore，签名级权限保护；shell APK 通过 Binder 拿到 PTY fd。
 */
public class CoreService extends Service {

    private static final String TAG = "auraasl-core";
    private static final String CHANNEL = "auraasl";
    private static final int NOTIF_ID = 0x57A1;

    private RootfsManager rootfs;
    private GuestFiles guestFiles;
    private DisplayBridge displayBridge;
    private final java.util.Map<Integer, ParcelFileDescriptor> owners =
            new java.util.HashMap<>();

    private final IAuraCore.Stub binder = new IAuraCore.Stub() {
        /*
         * 这几个方法都跑在 Binder 线程上，客户端（界面主线程）同步等它们。
         * 任何 Throwable 都不能漏出去：RuntimeException 会在客户端变成
         * RemoteException 还好，Error（比如递归爆栈）会直接把这个进程干掉，
         * 客户端那边看到的是"服务无故断开"。
         */
        @Override
        public boolean isReady() {
            try {
                return rootfs != null && rootfs.isReady();
            } catch (Throwable e) {
                return false;
            }
        }

        @Override
        public String statusJson() {
            try {
                return rootfs == null ? "{}" : rootfs.statusJson();
            } catch (Throwable e) {
                Log.w(TAG, "statusJson: " + e);
                return "{\"error\":\"" + e.getClass().getSimpleName() + "\"}";
            }
        }

        @Override
        public String coreVersion() {
            try {
                return Native.version();
            } catch (Throwable e) {
                return "native 未加载: " + e.getClass().getSimpleName();
            }
        }

        @Override
        public String logTail() {
            try {
                return Native.logTail();
            } catch (Throwable e) {
                return "";
            }
        }

        @Override
        public void probe() {
            try {
                Native.coreProbe();
            } catch (Throwable ignored) {
            }
        }

        @Override
        public String selftest(int id) {
            try {
                return Native.coreSelftest(id);
            } catch (Throwable e) {
                return "自检失败：" + e;
            }
        }

        @Override
        public void prepare(IPrepareCallback cb) {
            new Thread(() -> rootfs.prepare(cb), "auraasl-prepare").start();
        }

        @Override
        public void prepareFromUri(String uri, IPrepareCallback cb) {
            new Thread(() -> rootfs.importFromUri(Uri.parse(uri), cb), "auraasl-import").start();
        }

        /**
         * 从旧版 WSL1（com.wsl1.core）导入旧环境。
         *
         * 新包名是老包名之外的另一个应用，读不到旧 App 私有目录；这里通过
         * 同签名可绑定的旧 CoreService 在旧环境里开个会话，把旧 rootfs
         * 打成 tar.gz 经 PTY 传回来。
         *
         * 传回来的数据经管道直接喂给 RootfsManager.importFromStream() 流式解压，
         * 不再落 cache 临时文件：
         *   - 1.27 实测旧环境 478 MB；如果先写 cache/legacy…tar.gz，再复制到
         *     files/ubuntu-base-arm64.tar.gz，两份就是 956 MB，而手机当时只剩
         *     约 1 GB；而且 cache 文件被系统清掉过一次，导完直接 ENOENT。
         *   - 流式解压磁盘上只多出解包后的 rootfs 一份，同时省掉复制的时间。
         */
        @Override
        public void importLegacy(IPrepareCallback cb) {
            startLegacy(cb, false);
        }

        /**
         * 补全模式：从旧版 WSL1 只拉回 /usr/local、/root 配置、npm/nvm 全局目录，
         * 合并到当前 rootfs（不删除当前环境已有文件）。用于修复 1.28 迁移后
         * npm 全局命令丢失的问题，无需再传 478 MB 整包。
         */
        @Override
        public void repairLegacy(IPrepareCallback cb) {
            startLegacy(cb, true);
        }

        private void startLegacy(final IPrepareCallback cb, final boolean repair) {
            new Thread(() -> {
                final IPrepareCallback c = cb;
                /* 解压主线程和传输泵线程都会发进度，串行化回调，避免两个 Parcel 并发写 */
                final Object lock = new Object();
                final IPrepareCallback scb = new IPrepareCallback.Stub() {
                    @Override
                    public void onProgress(int percent, String message) {
                        synchronized (lock) {
                            try {
                                c.onProgress(percent, message);
                            } catch (Throwable ignored) {
                            }
                        }
                    }

                    @Override
                    public void onDone(boolean ok, String message) {
                        synchronized (lock) {
                            try {
                                c.onDone(ok, message);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                };
                final LegacyImporter.Cb lc = new LegacyImporter.Cb() {
                    @Override
                    public void progress(int percent, String message) {
                        try {
                            scb.onProgress(percent, message);
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    public void done(boolean ok, String message) {
                        /* 泵线程不直接发 onDone，由本方法合并两边结果后统一发一次 */
                    }
                };
                try {
                    /* 清掉 1.26/1.27 失败尝试可能留在 cache 里的大包（几百 MB） */
                    try {
                        //noinspection ResultOfMethodCallIgnored
                        new File(getCacheDir(), "legacy-wsl1-import.tar.gz").delete();
                    } catch (Throwable ignored) {
                    }
                    /* 旧环境整包 tar.gz 478 MB，解包后通常要 1.2 GB 以上；补全模式不用整包空间 */
                    if (!repair) {
                        try {
                            long freeMb = getFilesDir().getUsableSpace() / 1048576L;
                            if (freeMb < 1536) {
                                scb.onProgress(2, "提示：当前剩余空间约 " + freeMb
                                        + " MB，旧环境解包后通常需要 1.2 GB 以上；\n"
                                        + "空间不足会在解包中途失败（会明确提示还差多少）。\n"
                                        + "建议先清理照片/视频/聊天缓存，腾到 2 GB 左右再导入。");
                            }
                        } catch (Throwable ignored) {
                        }
                    }

                    final LegacyImporter.Result[] rr = new LegacyImporter.Result[1];
                    PipedOutputStream pos = new PipedOutputStream();
                    PipedInputStream pis = new PipedInputStream(pos, 256 * 1024);
                    final PipedOutputStream fpos = pos;
                    Thread pump = new Thread(() -> {
                        try {
                            rr[0] = LegacyImporter.pump(CoreService.this, fpos, lc, repair);
                        } catch (Throwable t) {
                            LegacyImporter.Result r = new LegacyImporter.Result();
                            r.error = "从旧版 WSL1 读取旧环境失败：" + t;
                            rr[0] = r;
                        } finally {
                            try {
                                fpos.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }, "auraasl-legacy-pump");
                    pump.start();

                    String err = repair
                            ? rootfs.mergeFromStream(pis, scb)
                            : rootfs.importFromStream(pis, scb);
                    LegacyImporter.Result r = rr[0];
                    if (err == null) {
                        /*
                         * 解压正常读到 tar 结尾。泵线程还要把尾声（END 哨兵后的
                         * 收尾/flush/关管道）跑完；确认它没有报错再算成功。
                         */
                        try {
                            pump.join(60000);
                        } catch (InterruptedException ignored) {
                        }
                        r = rr[0];
                        try {
                            pis.close();
                        } catch (Throwable ignored) {
                        }
                        if (r != null && r.ok) {
                            try {
                                scb.onDone(true, repair
                                        ? "旧环境补全完成（已从旧版 WSL1 补回 /usr/local、npm 全局包和用户配置）"
                                        : "旧环境导入完成（来自旧版 WSL1，已装软件都保留）");
                            } catch (Throwable ignored) {
                            }
                        } else {
                            String m = (r != null && r.error != null) ? r.error : "旧环境数据不完整";
                            try {
                                scb.onDone(false, (repair ? "补全失败：" : "导入失败：") + m);
                            } catch (Throwable ignored) {
                            }
                        }
                    } else {
                        /* 先关读端让泵线程的 write 立刻退出，再等它收尾 */
                        try {
                            pis.close();
                        } catch (Throwable ignored) {
                        }
                        try {
                            pump.join(5000);
                        } catch (InterruptedException ignored) {
                        }
                        r = rr[0];
                        String m = err;
                        String pe = r != null ? r.error : null;
                        /*
                         * 泵线程的「Pipe closed」只是解压先失败后的连带错误，
                         * 不能用它盖掉真正的解包错误（例如空间不足）。
                         */
                        if (pe != null && !pe.contains("Pipe closed")
                                && !pe.contains("Broken pipe") && !pe.contains("Write end dead")) {
                            m = pe;
                        }
                        try {
                            scb.onDone(false, (repair ? "补全失败：" : "导入失败：") + m);
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable t) {
                    try {
                        scb.onDone(false, (repair ? "从旧版 WSL1 补全失败：" : "从旧版 WSL1 导入失败：") + t);
                    } catch (Throwable ignored) {
                    }
                }
            }, repair ? "auraasl-legacy-repair" : "auraasl-legacy").start();
        }

        @Override
        public String ensureShareFolder() {
            try {
                return rootfs.ensureShareFolder();
            } catch (Throwable e) {
                return "共享文件夹初始化失败：" + e;
            }
        }

        @Override
        public String listGuestDir(String path) {
            try {
                if (rootfs == null || !rootfs.isReady()) {
                    return "ERR\t核心尚未安装 Ubuntu 24.04 rootfs，请先打开「AuraASL 核心」安装";
                }
                if (guestFiles == null) guestFiles = new GuestFiles(CoreService.this, rootfs.rootfsDir);
                rootfs.ensureGuestHomeDirs();
                return guestFiles.list(path);
            } catch (Throwable e) {
                Log.w(TAG, "listGuestDir: " + e);
                return "ERR\t列出目录失败：" + msgOf(e);
            }
        }

        @Override
        public String readGuestFile(String path, int maxBytes) {
            try {
                if (rootfs == null || !rootfs.isReady()) {
                    return "ERR\t核心尚未安装 Ubuntu 24.04 rootfs，请先打开「AuraASL 核心」安装";
                }
                if (guestFiles == null) guestFiles = new GuestFiles(CoreService.this, rootfs.rootfsDir);
                return guestFiles.read(path, maxBytes);
            } catch (Throwable e) {
                Log.w(TAG, "readGuestFile: " + e);
                return "ERR\t读取文件失败：" + msgOf(e);
            }
        }

        @Override
        public String writeGuestFile(String path, String text) {
            try {
                if (rootfs == null || !rootfs.isReady()) {
                    return "ERR\t核心尚未安装 Ubuntu 24.04 rootfs，请先打开「AuraASL 核心」安装";
                }
                if (guestFiles == null) guestFiles = new GuestFiles(CoreService.this, rootfs.rootfsDir);
                return guestFiles.write(path, text);
            } catch (Throwable e) {
                Log.w(TAG, "writeGuestFile: " + e);
                return "ERR\t写入文件失败：" + msgOf(e);
            }
        }

        @Override
        public void registerDisplay(IAuraDisplay display, int protocolVersion) {
            try {
                if (displayBridge == null) return;
                displayBridge.registerDisplay(display);
                writeDisplayPort();
            } catch (Throwable e) {
                Log.w(TAG, "registerDisplay: " + e);
            }
        }

        @Override
        public IAuraDisplay getDisplay() {
            try {
                return displayBridge == null ? null : displayBridge.getDisplay();
            } catch (Throwable e) {
                return null;
            }
        }

        @Override
        public int displayPort() {
            try {
                writeDisplayPort();
                return displayBridge == null ? 0 : displayBridge.port();
            } catch (Throwable e) {
                return 0;
            }
        }

        @Override
        public SessionHandle openSession(String command, String[] env, int cols, int rows) {
            try {
                return doOpen(command, env, cols, rows);
            } catch (Throwable e) {
                /* 返回 null 让客户端给出提示，比让 Error 带走整个 :core 进程好 */
                Log.e(TAG, "openSession: " + e);
                return null;
            }
        }

        @Override
        public void closeSession(int id) {
            try {
                Native.closeSession(id);
            } catch (Throwable e) {
                Log.w(TAG, "closeSession(" + id + "): " + e);
            }
            ParcelFileDescriptor p;
            synchronized (owners) {
                p = owners.remove(id);
            }
            if (p != null) {
                try { p.close(); } catch (Exception ignored) { }   /* 关闭 master -> slave 端 EIO */
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        rootfs = new RootfsManager(this);
        guestFiles = new GuestFiles(this, rootfs.rootfsDir);
        /* 1.34 显示服务：本地窗口协议服务端（桌面注册 IAuraDisplay 后，rootfs 内程序即可开窗） */
        try {
            displayBridge = new DisplayBridge();
            displayBridge.start();
            writeDisplayPort();
        } catch (Throwable e) {
            Log.w(TAG, "display bridge start: " + e);
        }
        startAsForeground();
        /*
         * 预热：native 库要 dlopen、重定位、建翻译表、起监管线程。低端机上
         * 首次加载几十到几百毫秒，如果等第一次 Binder 调用（coreVersion）
         * 才付这笔钱，那个调用就会卡住客户端主线程。先在后台线程加载掉。
         */
        Thread warm = new Thread(() -> {
            try {
                Native.version();
            } catch (Throwable ignored) {
            }
        }, "auraasl-prewarm");
        warm.setDaemon(true);
        warm.start();
        /* 老 rootfs 没有体积缓存，后台补算，别拖到 statusJson 里 */
        rootfs.warmSizeCacheAsync();
        Log.i(TAG, "core service created, rootfs=" + rootfs.rootfsDir);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        if (displayBridge != null) {
            try {
                displayBridge.shutdown();
            } catch (Throwable ignored) {
            }
            displayBridge = null;
        }
        synchronized (owners) {
            for (Integer id : new ArrayList<>(owners.keySet())) {
                Native.closeSession(id);
                ParcelFileDescriptor p = owners.get(id);
                if (p != null) {
                    try { p.close(); } catch (Exception ignored) { }   /* master 关掉 -> slave 端 EIO */
                }
            }
            owners.clear();
        }
        super.onDestroy();
    }

    /**
     * 把本地窗口协议端口写进 rootfs，rootfs 里的程序读 <rootfs>/run/aura/display.port
     * （或 /tmp/.aura-display-port）就能连上桌面显示服务。rootfs 未安装时跳过。
     */
    private void writeDisplayPort() {
        try {
            if (displayBridge == null || rootfs == null) return;
            int port = displayBridge.port();
            if (port <= 0 || !rootfs.isReady()) return;
            DisplayBridge.writePortFile(new File(rootfs.rootfsDir, "run/aura/display.port"), port);
            DisplayBridge.writePortFile(new File(rootfs.rootfsDir, "tmp/.aura-display-port"), port);
            DisplayBridge.writePortFile(new File(rootfs.rootfsDir, "tmp/aura-display.port"), port);
        } catch (Throwable ignored) {
        }
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    getString(R.string.svc_channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(R.string.svc_title))
                .setContentText(getString(R.string.svc_text))
                .setSmallIcon(R.drawable.ic_core)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        try {
            startForeground(NOTIF_ID, n);
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed: " + e);
        }
    }

    // ------------------------------------------------------------------

    private SessionHandle doOpen(String command, String[] extraEnv, int cols, int rows) {
        if (!rootfs.isReady()) {
            Log.w(TAG, "openSession: rootfs 未就绪");
            return null;
        }
        rootfs.writeRuntimeFiles();

        String[] argv = splitCommand(command == null || command.trim().isEmpty()
                ? "/bin/bash -l" : command);
        /*
         * 兜底：会话命令指向的程序不在 rootfs 里（比如静态探针没装上），
         * 直接 exec 会 ENOENT，屏幕上一片空白、什么线索都没有。
         * 这里先检查一次，缺了就退回 bash —— 至少用户能看到东西。
         *
         * /system /vendor /apex 这些是宿主分区（path.c 里是只读穿透），
         * 不在 rootfs 里，不能按 rootfs 的路径去判断存在性，否则默认的
         * /system/bin/sh 会被误判成"不存在"然后退回 bash，白绕一圈。
         */
        if (argv.length > 0 && isHostPath(argv[0])) {
            /* /system/bin/sh 理论上一定在；某些精简 ROM 上没有就退回 bash */
            File hostSh = new File(argv[0]);
            if (!hostSh.isFile() || !hostSh.canExecute()) {
                Log.w(TAG, "宿主 shell 不可用: " + argv[0] + "，退回 /bin/bash");
                argv = splitCommand("/bin/bash --norc --noprofile -i");
            }
        }
        if (argv.length > 0 && argv[0].startsWith("/") && !isHostPath(argv[0])) {
            File f = new File(rootfs.rootfsDir, argv[0].substring(1));
            if (f.isFile()) {
                /* 文件在但执行位丢了（例如 rootfs 被整体拷贝/恢复过）：补回 0755 */
                try {
                    if (!f.canExecute()) {
                        android.system.Os.chmod(f.getAbsolutePath(), 0755);
                        Native.log("openSession: 补回执行权限 " + argv[0]);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!f.isFile() || !f.canExecute()) {
                String why = "命令不可用 " + argv[0] + " exists=" + f.isFile()
                        + " exec=" + f.canExecute() + "，退回 /bin/bash";
                Log.w(TAG, "会话" + why);
                Native.log("openSession: " + why);
                argv = splitCommand("/bin/bash --norc --noprofile -i");
            }
        }
        String[] envp = buildEnv(extraEnv);

        /*
         * 手机共享文件夹：内部存储/AuraASL 直通 guest /mnt/phone，
         * 内部存储直通 /sdcard。未授权存储权限时两个都传 null，翻译层不启用映射。
         */
        String shareDir = SharedFolders.ensureShareDir(this);
        String extRoot = shareDir != null ? SharedFolders.extRootOrNull(this) : null;
        try {
            Native.log("openSession: " + argv[0] + " rootfs=" + rootfs.rootfsDir.getAbsolutePath()
                    + " share=" + shareDir + " ext=" + (extRoot == null ? "未授权" : "已授权"));
        } catch (Throwable ignored) {
        }
        int[] out = new int[2];
        int fd = Native.startSession(rootfs.rootfsDir.getAbsolutePath(),
                rootfs.fakeDir.getAbsolutePath(),
                shareDir, extRoot,
                argv, envp, cols, rows, 1, 0, out);
        if (fd < 0) {
            Log.e(TAG, "startSession 失败");
            return null;
        }
        ParcelFileDescriptor owner = ParcelFileDescriptor.adoptFd(fd);
        ParcelFileDescriptor dup;
        try {
            dup = owner.dup();
        } catch (Exception e) {
            Log.e(TAG, "dup 失败: " + e);
            Native.closeSession(out[0]);
            try { owner.close(); } catch (Exception ignored) { }
            return null;
        }
        synchronized (owners) {
            owners.put(out[0], owner);
        }
        return new SessionHandle(out[0], dup);
    }

    /** 宿主分区（只读穿透），存在性要在真实根上判断 */
    private static boolean isHostPath(String p) {
        return p.startsWith("/system/") || p.startsWith("/vendor/")
                || p.startsWith("/apex/") || p.startsWith("/odm/")
                || p.startsWith("/product/");
    }

    private String[] buildEnv(String[] extra) {
        List<String> env = new ArrayList<>();
        env.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        env.add("HOME=/root");
        env.add("USER=root");
        env.add("LOGNAME=root");
        env.add("SHELL=/bin/bash");
        /* mksh 和 bash 都会直接采用环境里的 PS1（我们都不用 rc 文件） */
        env.add("PS1=root@auraasl:/# ");
        env.add("TERM=xterm-256color");
        env.add("LANG=C.UTF-8");
        env.add("LC_ALL=C.UTF-8");
        env.add("TMPDIR=/tmp");
        env.add("HOSTNAME=auraasl");
        env.add("WSL_DISTRO_NAME=Ubuntu-24.04");
        env.add("WSL_INTEROP=/run/WSL/1_interop");
        if (extra != null) {
            for (String e : extra) {
                if (e != null && e.contains("=")) env.add(e);
            }
        }
        return env.toArray(new String[0]);
    }

    /** 极简命令行切分：支持空格分隔与单/双引号 */
    static String[] splitCommand(String cmd) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < cmd.length(); i++) {
            char c = cmd.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else if (c == '\\' && i + 1 < cmd.length()) cur.append(cmd.charAt(++i));
                else cur.append(c);
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == ' ' || c == '\t') {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        if (out.isEmpty()) out.add("/bin/bash");
        return out.toArray(new String[0]);
    }

    private static String msgOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }
}
