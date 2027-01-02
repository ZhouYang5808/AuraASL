package com.auraasl.core;

import android.app.ActivityManager;
import android.content.Context;
import android.content.res.AssetManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Ubuntu 24.04 (arm64) rootfs 的下载、解包、修补与环境同步。
 */
public final class RootfsManager {

    public static final String DISTRO = "Ubuntu 24.04 LTS (arm64)";
    private static final String RELEASE = "24.04.5";

    /** 依次尝试：国内镜像优先，官方源兜底 */
    private static final String[] MIRRORS = {
            "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/",
            "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/",
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/",
    };

    private final Context ctx;
    public final File filesDir;
    public final File rootfsDir;
    public final File fakeDir;
    private final File archive;

    private volatile boolean busy;

    public RootfsManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.filesDir = this.ctx.getFilesDir();
        this.rootfsDir = new File(filesDir, "rootfs");
        this.fakeDir = new File(rootfsDir, ".auraasl");
        this.archive = new File(filesDir, "ubuntu-base-arm64.tar.gz");
    }

    public boolean isReady() {
        return new File(fakeDir, ".installed").exists()
                && new File(rootfsDir, "bin/bash").exists();
    }

    /**
     * 老版本装的 rootfs 没有体积缓存。这里在后台补算一次，算完写盘。
     *
     * 只跑一次、只在缓存缺失时跑、低优先级、不跟随符号链接（/bin -> usr/bin
     * 这种会把整棵树再走一遍），并且绝不和安装任务并发。
     *
     * 关键在于它是后台的：界面上体积先显示「—」，几秒后自动变成真实数字。
     * 这个遍历以前被放在 statusJson() 里同步跑，正是界面卡死、系统报
     * 「应用无响应」的根因。
     */
    public void warmSizeCacheAsync() {
        if (busy) return;
        if (cachedSizeBytes() > 0) return;
        if (!rootfsDir.isDirectory()) return;
        Thread t = new Thread(() -> {
            try {
                /* 先让界面那几次 Binder 调用跑完，别跟它们抢 IO */
                Thread.sleep(1500);
                android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_BACKGROUND);
                long n = dirSizeQuiet(rootfsDir, 0);
                if (n > 0 && !busy) writeSizeCache(n);
            } catch (Throwable ignored) {
            }
        }, "auraasl-rootsize");
        t.setDaemon(true);
        t.start();
    }

    /** 后台算体积：不跟随符号链接、限深、任何异常都当 0 */
    private static long dirSizeQuiet(File f, int depth) {
        if (depth > 64) return 0;
        try {
            android.system.StructStat st = android.system.Os.lstat(f.getAbsolutePath());
            if ((st.st_mode & android.system.OsConstants.S_IFMT)
                    == android.system.OsConstants.S_IFLNK) {
                return 0;          /* 符号链接本身不占空间，目标也别跟 */
            }
            if ((st.st_mode & android.system.OsConstants.S_IFMT)
                    != android.system.OsConstants.S_IFDIR) {
                return st.st_size;
            }
            File[] list = f.listFiles();
            if (list == null) return st.st_size;
            long s = st.st_size;   /* 目录自身也算 4K，和 du 口径一致 */
            for (File c : list) s += dirSizeQuiet(c, depth + 1);
            return s;
        } catch (Throwable t) {
            return 0;
        }
    }

    public File etc(String name) {
        return new File(new File(rootfsDir, "etc"), name);
    }

    // ------------------------------------------------------------------
    // 安装
    // ------------------------------------------------------------------

    public void prepare(IPrepareCallback cb) {
        if (busy) {
            done(cb, false, "已有安装任务在进行");
            return;
        }
        busy = true;
        try {
            if (isReady()) {
                writeRuntimeFiles();
                done(cb, true, "已经安装：" + DISTRO);
                return;
            }
            rootfsDir.mkdirs();
            fakeDir.mkdirs();

            if (!archive.exists() || archive.length() < 8 * 1024 * 1024) {
                download(cb);
            } else {
                progress(cb, 55, "复用已下载的 rootfs 包");
            }

            progress(cb, 58, "解包 rootfs（约 20000 个文件）…");
            final long estimate = 320L * 1024 * 1024;   // 解包后大致体积，用于进度估算
            final int[] lastPct = {58};
            final long[] extracted = {0};
            TarExtractor.extract(archive, rootfsDir, done -> {
                extracted[0] = done;
                int p = 58 + (int) Math.min(33, done * 33 / estimate);
                if (p > lastPct[0]) {
                    lastPct[0] = p;
                    progress(cb, p, "解包中 " + (done / 1048576) + " MB");
                }
            });
            /* 顺手把体积记下来，statusJson 就不用去递归遍历了 */
            writeSizeCache(extracted[0]);

            progress(cb, 94, "修补 rootfs（符号链接 / /proc / DNS）…");
            postProcess();

            new File(fakeDir, ".installed").createNewFile();
            writeVersionFile();
            progress(cb, 100, "完成");
            done(cb, true, "Ubuntu 24.04 ARM64 安装完成");
        } catch (Exception e) {
            done(cb, false, "安装失败：" + e.getMessage());
        } finally {
            busy = false;
        }
    }

    public void importFromUri(Uri uri, IPrepareCallback cb) {
        if (busy) {
            done(cb, false, "已有安装任务在进行");
            return;
        }
        busy = true;
        try {
            progress(cb, 1, "读取本地 tar.gz…");
            InputStream in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) throw new IOException("无法打开文件");
            try (InputStream src = in) {
                importFrom(src, cb, "本地 rootfs 导入完成");
            }
        } catch (Exception e) {
            done(cb, false, "导入失败：" + e.getMessage());
        } finally {
            busy = false;
        }
    }

    /**
     * 从本地文件导入 rootfs。
     *
     * 目前用于「从旧版 WSL1 导入旧环境」：新核心先通过同签名的旧核心服务
     * 把旧 rootfs 打包传过来落到缓存目录，再交给这里解包、修补、标记就绪。
     */
    public void importFromFile(File src, IPrepareCallback cb, String okMessage) {
        if (busy) {
            done(cb, false, "已有安装任务在进行");
            return;
        }
        busy = true;
        try {
            progress(cb, 2, "读取打包好的旧环境…");
            try (InputStream in = new FileInputStream(src)) {
                importFrom(in, cb, okMessage);
            }
        } catch (Exception e) {
            done(cb, false, "导入失败：" + e.getMessage());
        } finally {
            busy = false;
        }
    }

    /**
     * 流式导入（旧版 WSL1 导入专用）：tar.gz 直接从输入流解压到 rootfs，
     * 不落中间文件。
     *
     * 为什么不用 importFromFile：旧环境包 478 MB，手机当时剩余空间只有 1 GB
     * 左右。以前先写 cache/legacy…tar.gz，再在 importFrom 里复制一份到
     * files/ubuntu-base-arm64.tar.gz，两份就 956 MB，缓存文件还可能被系统
     * 按「缓存可随时清理」清掉（1.27 里就出现了传完瞬间文件消失、报 ENOENT）。
     * 现在由 LegacyImporter 从 PTY 解码后直接喂进这里解压，磁盘上只多出解出来
     * 的 rootfs 一份。
     *
     * 返回 null 表示成功，否则返回给用户看的错误文本。onDone 不在这里发，
     * 由调用方合并 LegacyImporter 的传输结果后统一发一次。
     */
    public String importFromStream(InputStream rawIn, IPrepareCallback cb) {
        if (busy) return "已有安装任务在进行";
        busy = true;
        try {
            progress(cb, 2, "读取打包好的旧环境…");
            BufferedInputStream in = new BufferedInputStream(rawIn, 1 << 16);
            in.mark(1);
            int first = in.read();
            if (first < 0) return "没有收到旧环境数据";
            in.reset();

            // 清空旧 rootfs（确认真的开始收到数据后再动，避免无数据也把现有环境删了）
            deleteTree(rootfsDir);
            rootfsDir.mkdirs();
            fakeDir.mkdirs();

            progress(cb, 20, "解包旧环境…（流式解压，不占额外存储）");
            final long[] extracted = {0};
            final int[] lastPct = {20};
            TarExtractor.extract(in, rootfsDir, bytes -> {
                extracted[0] = bytes;
                int p = 20 + (int) Math.min(70L, bytes * 70L / (1200L * 1024 * 1024));
                if (p > lastPct[0]) {
                    lastPct[0] = p;
                    progress(cb, p, "解包旧环境… 已解出 " + (bytes / 1048576) + " MB");
                }
            });
            writeSizeCache(extracted[0]);
            progress(cb, 93, "修补 rootfs（符号链接 / hostname / CPU 信息）…");
            postProcess();
            new File(fakeDir, ".installed").createNewFile();
            writeVersionFile();
            progress(cb, 100, "完成");
            return null;
        } catch (Exception e) {
            String msg = e.getMessage();
            return "解包旧环境失败：" + (msg == null ? e.toString() : msg) + spaceHint(e);
        } finally {
            busy = false;
        }
    }

    /**
     * 从旧版 WSL1 补全模式：流式解包并**合并**到现有 rootfs，不删除当前环境。
     * 用于修复迁移时漏掉的 npm 全局包 / 用户配置（只覆盖同名文件）。
     */
    public String mergeFromStream(InputStream rawIn, IPrepareCallback cb) {
        if (busy) return "已有安装任务在进行";
        if (!isReady()) {
            return "当前 AuraASL 环境还没装好，无法补全；请先完成安装或导入旧环境。";
        }
        busy = true;
        try {
            progress(cb, 2, "读取旧版 WSL1 补全数据…");
            BufferedInputStream in = new BufferedInputStream(rawIn, 1 << 16);
            in.mark(1);
            int first = in.read();
            if (first < 0) return "没有收到旧环境数据";
            in.reset();

            progress(cb, 15, "补全旧环境文件…（只覆盖同名文件，不会删除当前环境中的其他文件）");
            final long[] extracted = {0};
            final int[] lastPct = {15};
            TarExtractor.extract(in, rootfsDir, bytes -> {
                extracted[0] = bytes;
                int p = 15 + (int) Math.min(70L, bytes * 70L / (400L * 1024 * 1024));
                if (p > lastPct[0]) {
                    lastPct[0] = p;
                    progress(cb, p, "补全旧环境… 已补回 " + (bytes / 1048576) + " MB");
                }
            }, true);

            progress(cb, 90, "修补 rootfs（符号链接 / 配置）…");
            postProcess();
            writeSizeCache(dirSizeQuiet(rootfsDir, 0));
            new File(fakeDir, ".installed").createNewFile();
            writeVersionFile();
            progress(cb, 100, "完成");
            return null;
        } catch (Exception e) {
            String msg = e.getMessage();
            return "补全旧环境失败：" + (msg == null ? e.toString() : msg) + spaceHint(e);
        } finally {
            busy = false;
        }
    }

    /** 空间不足时把剩余空间和该腾多少说清楚，别只甩一个 ENOSPC */
    private String spaceHint(Throwable e) {
        String m = e == null ? null : String.valueOf(e.getMessage());
        boolean noSpace = m != null && (m.contains("ENOSPC") || m.contains("No space left")
                || m.contains("space"));
        long free = 0;
        try {
            free = rootfsDir.getUsableSpace();
        } catch (Throwable ignored) {
        }
        if (noSpace || free < 128L * 1024 * 1024) {
            return "\n\n手机存储空间不足：当前剩余 " + (free / 1048576) + " MB。\n"
                    + "导入旧环境解包后大约需要 1~1.5 GB，请先清理照片/视频或其他应用，\n"
                    + "至少腾出 1.5 GB 再重试（先不要卸载旧版 WSL1，导入还要靠它）。";
        }
        return "";
    }

    /** 把 tar.gz 流保存到 archive，然后解包 + 修补，复用 prepare 的那套流程 */
    private void importFrom(InputStream in, IPrepareCallback cb, String okMessage) throws IOException {
        try (OutputStream out = new FileOutputStream(archive)) {
            byte[] b = new byte[1 << 16];
            long total = 0;
            int n;
            while ((n = in.read(b)) > 0) {
                out.write(b, 0, n);
                total += n;
            }
            if (total < 1024 * 1024) throw new IOException("文件太小，不像 rootfs");
        }

        // 清空旧 rootfs
        deleteTree(rootfsDir);
        rootfsDir.mkdirs();
        fakeDir.mkdirs();

        progress(cb, 20, "解包本地 rootfs…");
        final long[] extracted = {0};
        TarExtractor.extract(archive, rootfsDir, done -> extracted[0] = done);
        writeSizeCache(extracted[0]);
        progress(cb, 90, "修补 rootfs…");
        postProcess();
        new File(fakeDir, ".installed").createNewFile();
        writeVersionFile();
        progress(cb, 100, "完成");
        done(cb, true, okMessage);
    }

    private void download(IPrepareCallback cb) throws IOException {
        String file = "ubuntu-base-" + RELEASE + "-base-arm64.tar.gz";
        Exception last = null;
        for (String base : MIRRORS) {
            String url = base + file;
            try {
                progress(cb, 2, "下载 " + url);
                httpDownload(url, archive, cb);
                if (archive.length() > 8 * 1024 * 1024) return;
                throw new IOException("文件不完整");
            } catch (Exception e) {
                last = e;
                progress(cb, 2, "镜像失败：" + e.getMessage() + "，换下一个");
            }
        }
        throw new IOException("所有镜像都失败：" + (last == null ? "?" : last.getMessage()));
    }

    private void httpDownload(String urlStr, File dst, IPrepareCallback cb) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "AuraASL/1.25");
            conn.connect();
            int code = conn.getResponseCode();
            if (code / 100 != 2) throw new IOException("HTTP " + code);

            long len = conn.getContentLengthLong();
            long done = 0;
            long lastReport = 0;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) {
                    out.write(b, 0, n);
                    done += n;
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastReport > 400) {
                        lastReport = now;
                        int pct = len > 0 ? (int) (done * 52 / len) + 2 : 30;
                        progress(cb, Math.min(54, pct),
                                "下载中 " + (done / 1048576) + " / "
                                        + (len > 0 ? (len / 1048576) + " MB" : "? MB"));
                    }
                }
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------------------
    // 解包后的修补
    // ------------------------------------------------------------------

    private void postProcess() throws IOException {
        String r = rootfsDir.getAbsolutePath();

        String[] dirs = {"dev", "dev/shm", "dev/pts", "proc", "sys", "tmp", "run",
                "run/lock", "var/tmp", "root", "home", "etc/apt/apt.conf.d",
                "etc/profile.d", "var/lib/dpkg/updates", "usr/local/bin",
                "mnt/phone", "sdcard", ".auraasl"};
        for (String d : dirs) {
            File f = new File(rootfsDir, d);
            f.mkdirs();
            try {
                android.system.Os.chmod(f.getAbsolutePath(),
                        d.equals("tmp") || d.equals("dev/shm") || d.equals("var/tmp") ? 01777 : 0755);
            } catch (Exception ignored) {
            }
        }

        if (!new File(rootfsDir, "bin/bash").exists()) {
            throw new IOException("rootfs 里没有 /bin/bash，包可能不是 Ubuntu base arm64");
        }

        // 头部的绝对符号链接（如果有）改成相对，避免内核按真实根解析
        fixAbsoluteSymlinks(rootfsDir, 0);

        writeText(new File(rootfsDir, "etc/hostname"), "auraasl\n");
        writeText(new File(rootfsDir, "etc/hosts"),
                "127.0.0.1\tlocalhost\n127.0.1.1\tauraasl\n::1\tlocalhost ip6-localhost\n");

        // dpkg 在无 root 环境会抱怨 drop privileges
        writeText(new File(rootfsDir, "etc/apt/apt.conf.d/99auraasl"),
                "APT::Sandbox::User \"root\";\n"
                        + "Acquire::AllowInsecureRepositories \"false\";\n"
                        + "Dpkg::Options { \"--force-confdef\"; \"--force-confold\"; };\n");

        writeText(new File(rootfsDir, "etc/profile.d/00-auraasl.sh"),
                "# generated by AuraASL\n"
                        + "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n"
                        + "export LANG=${LANG:-C.UTF-8}\n"
                        + "export TERM=${TERM:-xterm-256color}\n"
                        + "[ -n \"$PS1\" ] && PS1='\\[\\e[38;5;114m\\]\\u@auraasl\\[\\e[0m\\]:\\[\\e[38;5;75m\\]\\w\\[\\e[0m\\]\\$ '\n");

        ensureRootBashrc();

        writeRuntimeFiles();
        ensureSharedFolder();
        new File(fakeDir, "proc_version").getParentFile().mkdirs();
    }

    /**
     * /root/.bashrc：导入旧环境时**不能直接覆盖**。
     *
     * 旧环境里用户可能往 .bashrc 加过 nvm / npm-global 的 PATH，迁移脚本
     * 原来在 postProcess() 里无条件重写这个文件，结果包还在但 `codebuddy`
     * 等全局命令直接 command not found。现在：只有文件不存在时才写默认内容；
     * 已有文件保留原样，只把旧默认提示符 @wsl1 改成 @auraasl，并在缺少
     * /usr/local/bin 时补一条 PATH。
     */
    private void ensureRootBashrc() throws IOException {
        File rc = new File(rootfsDir, "root/.bashrc");
        if (rc.isFile() && rc.length() > 0) {
            String cur = readSmallText(rc);
            if (cur != null) {
                String migrated = cur.replace("\\u@wsl1\\", "\\u@auraasl\\");
                if (migrated.contains("\\u@wsl1\\")) {
                    migrated = migrated.replace("\\u@wsl1", "\\u@auraasl");
                }
                if (!migrated.equals(cur)) writeIfChanged(rc, migrated);
                if (!migrated.contains("/usr/local/bin")) {
                    appendText(rc, "\n# AuraASL: 确保标准 PATH\n"
                            + "case \":$PATH:\" in *:/usr/local/bin:*) ;; *) "
                            + "export PATH=\"$PATH:/usr/local/bin:/usr/bin:/bin\" ;; esac\n");
                }
                return;
            }
        }
        writeText(rc,
                "[ -f /etc/bash.bashrc ] && . /etc/bash.bashrc\n"
                        + "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n"
                        + "export PS1='\\[\\e[38;5;114m\\]\\u@auraasl\\[\\e[0m\\]:\\[\\e[38;5;75m\\]\\w\\[\\e[0m\\]\\$ '\n"
                        + "alias ls='ls --color=auto'\n");
    }

    private static String readSmallText(File f) {
        try {
            long len = f.length();
            if (len <= 0 || len > 1024 * 1024) return null;
            byte[] b = new byte[(int) len];
            int n = 0, r;
            try (FileInputStream in = new FileInputStream(f)) {
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            }
            return new String(b, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 递归把绝对符号链接改写为相对链接 */
    private void fixAbsoluteSymlinks(File dir, int depth) {
        if (depth > 24) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            String abs = f.getAbsolutePath();
            if (abs.startsWith(rootfsDir.getAbsolutePath() + "/proc")
                    || abs.startsWith(rootfsDir.getAbsolutePath() + "/sys")
                    || abs.startsWith(rootfsDir.getAbsolutePath() + "/.auraasl")) {
                continue;
            }
            try {
                android.system.StructStat st = android.system.Os.lstat(abs);
                boolean isLink = (st.st_mode & android.system.OsConstants.S_IFMT)
                        == android.system.OsConstants.S_IFLNK;
                if (isLink) {
                    String target = android.system.Os.readlink(abs);
                    if (target.startsWith("/")) {
                        String rel = relativize(abs.substring(rootfsDir.getAbsolutePath().length()), target);
                        f.delete();
                        android.system.Os.symlink(rel, abs);
                    }
                } else if (f.isDirectory()) {
                    fixAbsoluteSymlinks(f, depth + 1);
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static String relativize(String linkPath, String target) {
        String dir = linkPath;
        int slash = dir.lastIndexOf('/');
        dir = slash >= 0 ? dir.substring(0, slash) : "";
        String[] from = dir.isEmpty() ? new String[0] : dir.substring(1).split("/");
        String[] to = target.substring(1).isEmpty() ? new String[0] : target.substring(1).split("/");
        int i = 0;
        while (i < from.length && i < to.length && from[i].equals(to[i])) i++;
        StringBuilder sb = new StringBuilder();
        for (int k = i; k < from.length; k++) sb.append("../");
        for (int k = i; k < to.length; k++) {
            sb.append(to[k]);
            if (k != to.length - 1) sb.append('/');
        }
        return sb.length() == 0 ? "." : sb.toString();
    }

    // ------------------------------------------------------------------
    // 运行期需要动态刷新的文件（每次开会话前调用）
    // ------------------------------------------------------------------

    public synchronized void writeRuntimeFiles() {
        if (!rootfsDir.exists()) return;
        fakeDir.mkdirs();

        String ver = "6.8.0-auraasl-android";
        writeText(new File(fakeDir, "proc_version"),
                "Linux version " + ver + " (auraasl@android) (aarch64-linux-gnu-gcc-13) "
                        + "#1 SMP PREEMPT_DYNAMIC Ubuntu 24.04 LTS\n");
        writeText(new File(fakeDir, "sys_ostype"), "Linux\n");
        writeText(new File(fakeDir, "sys_osrelease"), ver + "\n");
        writeText(new File(fakeDir, "proc_cpuinfo"), cpuinfo());
        writeText(new File(fakeDir, "proc_meminfo"), meminfo());
        writeText(new File(fakeDir, "proc_filesystems"),
                "nodev\tsysfs\nnodev\ttmpfs\nnodev\tdevtmpfs\nnodev\tproc\n"
                        + "nodev\tcgroup\nnodev\tdevpts\n\text4\n\text3\n\text2\nnodev\tfuse\n");
        writeText(new File(fakeDir, "proc_mounts"), mounts(false));
        writeText(new File(fakeDir, "proc_mountinfo"), mounts(true));
        writeSysctlTree();
        writeResolvConf();
        ensureGuestTweaks();
        ensureGuestShareMountpoints();
    }

    /**
     * 共享文件夹（手机 ↔ Linux 直接变成一个本地文件夹）。
     *
     * native 的 path.c 会把 guest 的 /mnt/phone 直通到宿主真实目录
     * 内部存储/AuraASL（/sdcard 直通整个内部存储），不复制文件、不占双份空间。
     * 这里只做 Java 侧准备：确保手机文件夹存在 + guest 侧挂载点目录存在。
     */
    private void ensureGuestShareMountpoints() {
        if (!rootfsDir.isDirectory()) return;
        try {
            new File(rootfsDir, "mnt/phone").mkdirs();
            new File(rootfsDir, "sdcard").mkdirs();
        } catch (Throwable ignored) {
        }
        ensureGuestHomeSkeleton();
    }

    /**
     * 给 rootfs 的 /root 准备标准桌面目录（桌面「文件」应用打开主目录时能直接看到）：
     * Desktop / Documents / Downloads / Music / Pictures / Videos 和回收站目录。
     * 手机共享文件夹（内部存储/AuraASL）由桌面文件的 GuestFiles 以虚拟条目
     * 「共享文件夹」提供（guest 内核不会二次翻译符号链接，所以不往 rootfs 放链接）。
     * 已存在的东西一律不动；失败静默忽略，不影响会话启动。
     */
    private void ensureGuestHomeSkeleton() {
        File home = new File(rootfsDir, "root");
        if (!home.isDirectory()) return;
        String[] dirs = {
                "Desktop", "Documents", "Downloads", "Music", "Pictures", "Videos",
                ".local/share/Trash/files"
        };
        for (String d : dirs) {
            try {
                File f = new File(home, d);
                if (!f.isDirectory()) f.mkdirs();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 桌面「文件」应用每次列目录前调用：老 rootfs 也补上标准家目录与共享文件夹链接 */
    public synchronized void ensureGuestHomeDirs() {
        if (!rootfsDir.isDirectory()) return;
        try {
            SharedFolders.ensureShareDir(ctx);
        } catch (Throwable ignored) {
        }
        ensureGuestShareMountpoints();
    }

    /** 每次开会话前调用：有权限就顺手把手机侧 AuraASL 文件夹建好 */
    public void ensureSharedFolder() {
        try {
            SharedFolders.ensureShareDir(ctx);
        } catch (Throwable ignored) {
        }
        ensureGuestShareMountpoints();
    }

    /**
     * 核心界面「授权手机共享文件夹」调用：创建手机文件夹并返回可读状态。
     */
    public synchronized String ensureShareFolder() {
        if (!SharedFolders.hasPermission(ctx)) {
            return "未授权存储权限：共享文件夹未启用（Linux 里的 /mnt/phone 暂为空目录）。\n"
                    + "请点「授权手机共享文件夹」并在系统弹窗里允许。";
        }
        String dir = SharedFolders.ensureShareDir(ctx);
        if (dir == null) {
            return "无法创建共享文件夹：" + SharedFolders.shareDir()
                    + "（外部存储不可用或空间不足）";
        }
        ensureGuestShareMountpoints();
        return "共享文件夹已就绪：" + dir + "  ↔  Linux /mnt/phone\n"
                + "Linux 里的 /sdcard 就是整个手机内部存储（/storage/emulated/0），可直接读写。";
    }

    /**
     * 访客系统里"必须对"的几个文件。writeRuntimeFiles() 每次开会话前都会走一遍，
     * 所以这里必须幂等：内容没变就一个字节都不写。
     */
    private void ensureGuestTweaks() {
        if (!rootfsDir.exists()) return;

        /*
         * apt 源。ubuntu-base 默认写的是 http://ports.ubuntu.com/ubuntu-ports，
         * 国内直连经常表现为：TCP 连上了、Content-Length 也报出来了
         * （终端上就是 `Get:1 ... [256 kB]`），然后再也不回数据，一卡几分钟。
         * 换成清华的 ubuntu-ports（arm64 走 ports 而不是 ubuntu）。
         * 用 http 不用 https：base 镜像不保证带 ca-certificates。
         */
        String deb822 =
                "# generated by AuraASL\n"
                        + "Types: deb\n"
                        + "URIs: http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/\n"
                        + "Suites: noble noble-updates noble-backports noble-security\n"
                        + "Components: main restricted universe multiverse\n"
                        + "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n";
        writeIfChanged(new File(rootfsDir, "etc/apt/sources.list.d/ubuntu.sources"), deb822);

        // 老格式的 sources.list 如果还留着官方源，会和上面的源并存，
        // 每次 update 都要去官方源超时一遍，必须清空
        writeIfChanged(new File(rootfsDir, "etc/apt/sources.list"),
                "# generated by AuraASL：软件源统一在 sources.list.d/ubuntu.sources\n");

        /*
         * 超时与重试。apt 默认 http 超时 120 秒，线路不通时用户看到的就是
         * "卡住不动、Ctrl+C 才有反应"；压到 15 秒、只重试一次，失败会立刻报错。
         * ForceIPv4：国内到镜像站的 IPv6 常常黑洞，连上也拿不到数据。
         */
        /*
         * 除了超时，还要关掉 HTTP 流水线（pipelining）。
         *
         * apt 默认 Pipeline-Depth=10：一次把好几个 InRelease 请求塞进同一条
         * 连接。响应头会立刻回来（终端上能看到 4 条 "Get:N ... [256 kB]"），
         * 但很多国内镜像 / 中间盒在流水线模式下只回头发不回正文，于是 apt
         * 停在 "0% [Working]" 一动不动 —— 这就是"下载到一半卡住"最常见的成因。
         *
         * 串行请求（Depth 0）会慢一点点，但每一次都是"请求-响应"完整闭环，
         * 卡住只会卡在单个文件上，15 秒超时后自动重试下一个。
         * Languages "none" 顺便省掉翻译索引（中文环境下能少下 3 个文件）。
         */
        writeIfChanged(new File(rootfsDir, "etc/apt/apt.conf.d/99auraasl-network"),
                "Acquire::http::Timeout \"10\";\n"
                        + "Acquire::https::Timeout \"10\";\n"
                        + "Acquire::Retries \"2\";\n"
                        + "Acquire::ForceIPv4 \"true\";\n"
                        + "Acquire::http::Pipeline-Depth \"0\";\n"
                        + "Acquire::Languages \"none\";\n");

        /*
         * apt 的二进制缓存被 Ctrl+C 打断后会留下半截文件，之后每次 apt 都报
         * "The package cache file is corrupted" 且任何命令都失败。
         * 正常的 pkgcache.bin 是几十 MB，小于 64KB 的一定是坏的，删掉让它重建
         * （重建只要一两秒，比让用户自己 rm 强）。
         */
        for (String n : new String[]{"var/cache/apt/pkgcache.bin", "var/cache/apt/srcpkgcache.bin"}) {
            File f = new File(rootfsDir, n);
            if (f.isFile() && f.length() < 64 * 1024) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }

        syncAndroidIds();
        migrateBrand();
        cleanupLegacyNames();
        ensureBashNoJobControl();
        ensureBootScript();
        ensureDebconfPreseed();
        ensureInitBinary();
        ensureDisplayClient();
        ensureGuiBridge();
    }

    /**
     * 把 1.24 及以前写入旧 rootfs 的品牌名换成 AuraASL。
     *
     * 只改写「内容仍等于我们当初生成的默认值」的文件；用户自己改过的
     * 主机名、提示符一律不动。新装的 rootfs 在 postProcess() 里直接
     * 写的就是新名字，这里只为已安装的 rootfs 平滑过渡。
     */
    private void migrateBrand() {
        replaceSub(new File(rootfsDir, "etc/hostname"),
                "wsl1-android\n", "auraasl\n");

        File hosts = new File(rootfsDir, "etc/hosts");
        try {
            if (hosts.isFile() && hosts.length() < 64 * 1024) {
                byte[] b = new byte[(int) hosts.length()];
                int n = 0, r;
                try (FileInputStream in = new FileInputStream(hosts)) {
                    while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                }
                String cur = new String(b, 0, n, StandardCharsets.UTF_8);
                String nw = cur.replace("127.0.1.1\twsl1-android", "127.0.1.1\tauraasl");
                if (!nw.equals(cur)) writeIfChanged(hosts, nw);
            }
        } catch (Throwable ignored) {
        }

        /* 提示符：只替换我们写的默认用户名片段（@wsl1），自定义 PS1 不受影响 */
        replaceSub(new File(rootfsDir, "etc/profile.d/00-auraasl.sh"),
                "\\u@wsl1\\", "\\u@auraasl\\");
        replaceSub(new File(rootfsDir, "root/.bashrc"),
                "\\u@wsl1\\", "\\u@auraasl\\");

        /* .auraasl/sys 下的合成 sysctl 默认值 */
        replaceSub(new File(fakeDir, "sys/kernel/hostname"),
                "wsl1-android\n", "auraasl\n");
        replaceSub(new File(fakeDir, "sys/kernel/osrelease"),
                "6.8.0-wsl1-android\n", "6.8.0-auraasl-android\n");
        replaceSub(new File(fakeDir, "sys/kernel/version"),
                "#1 SMP Ubuntu 24.04 LTS (WSL1-on-Android)\n",
                "#1 SMP Ubuntu 24.04 LTS (AuraASL)\n");
    }

    /**
     * 清掉旧版 WSL1 遗留在 rootfs 里的文件名 / 用户名。
     *
     * 从旧版 WSL1 导入旧环境时，旧 rootfs 里还会有旧名字的文件
     * （wsl1-init、wsl1-boot.sh、99wsl1、00-wsl1-android.sh、.wsl1、…）和
     * 旧版给 Android 侧 uid/gid 加的用户名（wsl1_<uid> / wsl1_g<gid>）。
     * 这些东西新核心不再使用，留着还会因为 profile.d 的排序把 PS1
     * 改回旧提示符，所以发现就清掉/改名。
     */
    private void cleanupLegacyNames() {
        String[] legacy = {
                "usr/local/bin/wsl1-init",
                "usr/local/bin/wsl1-boot.sh",
                "usr/local/bin/.wsl1-init.ver",
                "etc/apt/apt.conf.d/99wsl1",
                "etc/apt/apt.conf.d/99wsl1-network",
                "etc/profile.d/00-wsl1-android.sh",
                "etc/wsl1.bashrc",
        };
        for (String n : legacy) {
            File f = new File(rootfsDir, n);
            if (f.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        File oldFake = new File(rootfsDir, ".wsl1");
        if (oldFake.isDirectory()) deleteTree(oldFake);

        replaceSub(new File(rootfsDir, "etc/passwd"), "wsl1_", "auraasl_");
        replaceSub(new File(rootfsDir, "etc/passwd"), ":WSL1 user:", ":AuraASL user:");
        replaceSub(new File(rootfsDir, "etc/group"), "wsl1_g", "auraasl_g");
    }

    /** 文件里出现过 oldText 才写回（把 oldText 换成 newText），不碰其余内容 */
    private static void replaceSub(File f, String oldText, String newText) {
        try {
            if (!f.isFile() || f.length() > 1024 * 1024) return;
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            try (FileInputStream in = new FileInputStream(f)) {
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            }
            String cur = new String(b, 0, n, StandardCharsets.UTF_8);
            if (!cur.contains(oldText)) return;
            writeIfChanged(f, cur.replace(oldText, newText));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 清掉 1.20 往 /root/.bashrc 里追加过的 "set +m" 块。
     *
     * 那个方案不可能生效：bash 的 run_startup_files() 在读启动文件之前
     * 先 set_job_control(0)，读完再按旧值恢复，所以写在 .bashrc /
     * --rcfile 里的 set +m 一定会被覆盖（真实 Linux 上亦然）。
     * 现在改成由探针在 exec bash 前设置 PROMPT_COMMAND="set +m; ..."：
     * bash 在显示第一个提示符之前执行它，此后命令与 shell 同进程组，
     * bash 会等命令结束才出提示符。
     *
     * 这里只负责把旧版留下的痕迹清干净，保持 .bashrc 是用户的原样。
     */
    private void ensureBashNoJobControl() {
        final String mark = "# wsl1: disable job control (no tcsetpgrp)";
        File rc = new File(rootfsDir, "root/.bashrc");
        try {
            if (rc.isFile() && rc.length() < 1024 * 1024) {
                byte[] b = new byte[(int) rc.length()];
                int n = 0, r;
                try (FileInputStream in = new FileInputStream(rc)) {
                    while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                }
                String cur = new String(b, 0, n, StandardCharsets.UTF_8);
                String block = "\n" + mark + "\nset +m\n";
                if (cur.endsWith(block)) {
                    writeText(rc, cur.substring(0, cur.length() - block.length()) + "\n");
                } else if (cur.contains(mark)) {
                    /* 形状不完全一样（多次追加过）：逐行过滤 */
                    StringBuilder sb = new StringBuilder();
                    for (String ln : cur.split("\n", -1)) {
                        if (ln.equals(mark) || ln.trim().equals("set +m")) continue;
                        sb.append(ln).append('\n');
                    }
                    writeIfChanged(rc, sb.toString());
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("AuraRootfs", "ensureBashNoJobControl: " + t);
        }
        /* 1.19 用过的临时 rc 文件，一并删掉 */
        File old = new File(rootfsDir, "etc/wsl1.bashrc");
        if (old.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            old.delete();
        }
    }

    /** assets 里那个静态探针的版本号：换二进制时必须一起改，否则老文件不会被覆盖 */
    private static final String INIT_BIN = "auraasl-init";
    private static final String INIT_VER = "13";

    /**
     * 把 APK 里的静态探针（aarch64、bionic、静态链接）放进 rootfs。
     *
     * 它是会话的第一进程：不进 ld-linux、不读 /etc、不需要 guest 的 libc，
     * 所以"glibc 起不来 / bash 不进交互模式"这一整类问题都碰不到它。
     * 它自己当最小 shell，每行交给 /bin/sh -c 执行。
     *
     * 693 KB，只在版本号或文件缺失时重写，不会每次开会话都拷一遍。
     */
    private void ensureInitBinary() {
        File f = new File(rootfsDir, "usr/local/bin/" + INIT_BIN);
        File ver = new File(rootfsDir, "usr/local/bin/.auraasl-init.ver");
        String want = INIT_VER + "-" + Build.VERSION.SDK_INT;
        try {
            String have = "";
            if (ver.isFile() && ver.length() < 64) {
                byte[] b = new byte[(int) ver.length()];
                try (FileInputStream in = new FileInputStream(ver)) {
                    int n = in.read(b);
                    if (n > 0) have = new String(b, 0, n, StandardCharsets.UTF_8);
                }
            }
            if (f.isFile() && f.length() > 100 * 1024 && want.equals(have)) return;

            File tmp = new File(f.getPath() + ".tmp");
            try (InputStream in = ctx.getAssets().open(INIT_BIN);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(f);
            android.system.Os.chmod(f.getAbsolutePath(), 0755);
            writeText(ver, want);
        } catch (Throwable t) {
            android.util.Log.w("AuraRootfs", "安装静态探针失败: " + t);
        }
    }

    /**
     * 显示服务示例客户端（1.34）：静态二进制 /usr/local/bin/aura-display。
     * rootfs 里的程序（或 shell 里手动跑）用它验证窗口协议：text / pixels / listen。
     */
    private void ensureDisplayClient() {
        File f = new File(rootfsDir, "usr/local/bin/aura-display");
        File ver = new File(rootfsDir, "usr/local/bin/.aura-display.ver");
        String want = "1-" + Build.VERSION.SDK_INT;
        try {
            String have = "";
            if (ver.isFile() && ver.length() < 64) {
                byte[] b = new byte[(int) ver.length()];
                try (FileInputStream in = new FileInputStream(ver)) {
                    int n = in.read(b);
                    if (n > 0) have = new String(b, 0, n, StandardCharsets.UTF_8);
                }
            }
            if (f.isFile() && f.length() > 100 * 1024 && want.equals(have)) return;

            File tmp = new File(f.getPath() + ".tmp");
            try (InputStream in = ctx.getAssets().open("aura-display");
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(f);
            android.system.Os.chmod(f.getAbsolutePath(), 0755);
            writeText(ver, want);
        } catch (Throwable t) {
            android.util.Log.w("AuraRootfs", "安装 aura-display 失败: " + t);
        }
    }

    /**
     * 图形应用支持（1.35）：静态桥 /usr/local/bin/aura-x11 + 启动脚本 /usr/local/bin/aura-gui。
     * aura-gui 在 Xvfb 虚拟显示里跑图形程序（如 VS Code），aura-x11 把 x11vnc 的 RFB 画面
     * 分块推给桌面显示服务并回传指针 / 键盘事件。rootfs 里的 Xvfb / x11vnc 由用户在首次运行时
     * 按 aura-gui 提示用 apt 安装。
     */
    private void ensureGuiBridge() {
        ensureAssetFile("aura-x11", "usr/local/bin/aura-x11", "usr/local/bin/.aura-x11.ver", "1", 100 * 1024);
        ensureAssetFile("aura-gui", "usr/local/bin/aura-gui", "usr/local/bin/.aura-gui.ver", "2", 200);
        /* 1.40：code 图形启动包装（无 DISPLAY 时自动转 aura-gui；--help/--version 直通 CLI） */
        ensureAssetFile("aura-code", "usr/local/bin/code", "usr/local/bin/.aura-code.ver", "1", 200);
    }

    /** 把 APK 里的 asset 安装到 rootfs（带版本标记，内容变了才覆盖，并设为可执行） */
    private void ensureAssetFile(String asset, String rel, String verRel, String ver, long minSize) {
        File f = new File(rootfsDir, rel);
        File verFile = new File(rootfsDir, verRel);
        String want = ver + "-" + Build.VERSION.SDK_INT;
        try {
            String have = "";
            if (verFile.isFile() && verFile.length() < 64) {
                byte[] b = new byte[(int) verFile.length()];
                try (FileInputStream in = new FileInputStream(verFile)) {
                    int n = in.read(b);
                    if (n > 0) have = new String(b, 0, n, StandardCharsets.UTF_8);
                }
            }
            if (f.isFile() && f.length() > minSize && want.equals(have)) return;
            File tmp = new File(f.getPath() + ".tmp");
            try (InputStream in = ctx.getAssets().open(asset);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(f);
            android.system.Os.chmod(f.getAbsolutePath(), 0755);
            writeText(verFile, want);
        } catch (Throwable t) {
            android.util.Log.w("AuraRootfs", "安装 " + asset + " 失败: " + t);
        }
    }

    /**
     * 预置 VS Code 安装包（code postinst）里的 debconf 提问答案：
     * 「Add Microsoft apt repository for Visual Studio Code? [yes/no]」→ false。
     *
     * 为什么要预置：apt 装本地 .deb 时会把终端切成 raw，再由 dpkg 拉起的
     * debconf Teletype 前端向用户要 yes/no。这条交互在部分设备上「输入 yes
     * 回车后停住」（终端在 raw 模式下收不到/转不出那一行），而这个问题对
     * 普通用户本来也没有价值——不加微软 apt 源照样能把 VS Code 装好。
     *
     * 做法：给 rootfs 放一个只跑一次的静默脚本，并在 bash 的两个启动文件里
     * 挂一行检查（有标记文件就只做一次 stat）：
     *   - /etc/bash.bashrc      —— bash -i（桌面终端经 auraasl-init）
     *   - /etc/profile.d/00-auraasl.sh —— bash -l（终端 App 默认登录 shell）
     * 首次进 shell 就跑 debconf-set-selections 写入 false 并打标记；之后
     * 无论用户手动 apt install 还是点 .deb 安装，都不会再停在 [yes/no]。
     *
     * 只在有基础 debconf 数据库（config.dat）的 rootfs 上生效；失败不写标记，
     * 下次进 shell 会再试，屏幕上一个字都不会多出来。
     */
    private void ensureDebconfPreseed() {
        File script = new File(rootfsDir, "usr/local/bin/auraasl-debconf-preseed");
        String sh = "#!/bin/sh\n"
                + "# generated by AuraASL（每次开会话都会重写，别改）\n"
                + "# 预置 code postinst 的 debconf 提问「Add Microsoft apt repository…?」为 false，\n"
                + "# 让它不再在终端里问 [yes/no]（不问就不会卡在输入上）。\n"
                + "MARK=/var/lib/auraasl/debconf-preseed.done\n"
                + "[ -e \"$MARK\" ] && exit 0\n"
                + "command -v debconf-set-selections >/dev/null 2>&1 || exit 0\n"
                + "printf 'code code/add-microsoft-repo boolean false\\n' | debconf-set-selections >/dev/null 2>&1 || exit 0\n"
                + "mkdir -p /var/lib/auraasl 2>/dev/null\n"
                + ": > \"$MARK\" 2>/dev/null\n"
                + "exit 0\n";
        writeIfChanged(script, sh);
        try {
            android.system.Os.chmod(script.getAbsolutePath(), 0755);
        } catch (Exception ignored) {
        }

        final String mark = "# AuraASL: debconf-preseed（VS Code 安装不再问 [yes/no]）";
        final String hook = "[ -x /usr/local/bin/auraasl-debconf-preseed ]"
                + " && [ ! -e /var/lib/auraasl/debconf-preseed.done ]"
                + " && /usr/local/bin/auraasl-debconf-preseed\n";
        appendOnce(new File(rootfsDir, "etc/bash.bashrc"), mark, hook);
        appendOnce(new File(rootfsDir, "etc/profile.d/00-auraasl.sh"), mark, hook);
    }

    /** 文件里没有这段标记才追加；已有就一个字节都不动 */
    private static void appendOnce(File f, String mark, String block) {
        try {
            String cur = (f.isFile() && f.length() <= 1024 * 1024) ? readSmallText(f) : "";
            if (cur == null) cur = "";
            if (cur.contains(mark)) return;
            StringBuilder sb = new StringBuilder(cur);
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
            sb.append('\n').append(mark).append('\n').append(block);
            writeIfChanged(f, sb.toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 会话启动引导脚本。
     *
     * 为什么不直接把 /bin/bash 当会话命令：bash 起来之后"到底有没有进交互模式"
     * 在终端上完全看不出来 —— 没有提示符时，屏幕上只剩内核回显，
     * 分不清是 bash 没执行、stdout 接错了 pts、还是它在某个 read 上等。
     *
     * 这个脚本先把几条硬事实用**纯 ASCII**打到屏幕上（fd0 指向哪个 pts、
     * guest 眼里的 isatty(0) 是什么、termios 现状），再 exec bash。
     * 只要这几行出现，就说明 exec / 动态链接 / stdout / 渲染全通，
     * 问题一定在 bash 内部；一行都不出现，则是更底层的通路断了。
     */
    private void ensureBootScript() {
        File f = new File(rootfsDir, "usr/local/bin/auraasl-boot.sh");
        String sh =
                "#!/bin/sh\n"
                        + "# generated by AuraASL（每次开会话都会重写，别改）\n"
                        + "printf '\\033[0m'\n"
                        + "if [ -t 0 ]; then _tty=yes; else _tty=no; fi\n"
                        + "printf '[AuraASL] boot: fd0=%s tty=%s isatty=%s term=%s\\n' \\\n"
                        + "    \"$(readlink /proc/self/fd/0 2>/dev/null)\" \\\n"
                        + "    \"$(tty 2>/dev/null)\" \"$_tty\" \"${TERM:-unset}\"\n"
                        + "printf '[AuraASL] stty: %s\\n' \\\n"
                        + "    \"$(stty -a 2>&1 | tr '\\n' ' ' | cut -c1-140)\"\n"
                        + "printf '[AuraASL] 若下面没有提示符，点底栏的 SH 键换成 /bin/sh\\n'\n"
                        + "exec /bin/bash --norc --noprofile -i\n";
        writeIfChanged(f, sh);
        try {
            android.system.Os.chmod(f.getAbsolutePath(), 0755);
        } catch (Exception ignored) {
        }
    }

    /**
     * 把 Android 侧真实的 uid/gid 补进 /etc/passwd、/etc/group。
     *
     * 不补的话每次登录都会刷四行
     * `/usr/bin/groups: cannot find name for group ID 3003`（app 的补充组），
     * 看着像报错，其实无害 —— 但很干扰阅读，而且 `id` 的输出也是数字。
     */
    private void syncAndroidIds() {
        try {
            int uid = android.system.Os.getuid();
            int gid = android.system.Os.getgid();

            File passwd = new File(rootfsDir, "etc/passwd");
            if (!fileHasId(passwd, uid)) {
                appendText(passwd, "auraasl_" + uid + ":x:" + uid + ":" + uid
                        + ":AuraASL user:/root:/bin/bash\n");
            }

            StringBuilder add = new StringBuilder();
            if (!fileHasId(new File(rootfsDir, "etc/group"), gid)) {
                add.append("auraasl_g").append(gid).append(":x:").append(gid).append(":\n");
            }
            int[] extra = processGroups();
            for (int g : extra) {
                if (g == gid) continue;
                if (!fileHasId(new File(rootfsDir, "etc/group"), g)) {
                    add.append("auraasl_g").append(g).append(":x:").append(g).append(":\n");
                }
            }
            if (add.length() > 0) appendText(new File(rootfsDir, "etc/group"), add.toString());
        } catch (Exception ignored) {
        }
    }

    /**
     * 进程的补充组。用 /proc/self/status 而不是 Os.getgroups()：
     * 后者在部分 SDK stub 里不可见，编译期就报 cannot find symbol。
     */
    private static int[] processGroups() {
        List<Integer> out = new ArrayList<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.FileReader("/proc/self/status"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.startsWith("Groups:")) continue;
                for (String s : line.substring("Groups:".length()).trim().split("\\s+")) {
                    if (s.isEmpty()) continue;
                    try {
                        out.add(Integer.parseInt(s));
                    } catch (NumberFormatException ignored) {
                    }
                }
                break;
            }
        } catch (Exception ignored) {
        }
        int[] a = new int[out.size()];
        for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        return a;
    }

    /** 第三列（passwd/group 的 id 字段）是否已经有这个数字 */
    private static boolean fileHasId(File f, int id) {
        if (!f.isFile()) return false;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split(":");
                if (p.length < 3) continue;
                try {
                    /* 只看第三列：passwd 的 uid / group 的 gid。
                     * 用 contains 会把同值的 gid 当成已有 uid，误判。 */
                    if (Integer.parseInt(p[2].trim()) == id) return true;
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static void appendText(File f, String s) {
        try {
            File p = f.getParentFile();
            if (p != null) p.mkdirs();
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(s.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    /** 内容相同就不写，避免每次开会话都把 rootfs 里的文件重写一遍 */
    private static void writeIfChanged(File f, String content) {
        byte[] want = content.getBytes(StandardCharsets.UTF_8);
        try {
            if (f.isFile() && f.length() == want.length) {
                byte[] have = new byte[want.length];
                int off = 0;
                try (FileInputStream in = new FileInputStream(f)) {
                    while (off < have.length) {
                        int n = in.read(have, off, have.length - off);
                        if (n <= 0) break;
                        off += n;
                    }
                }
                if (off == have.length && java.util.Arrays.equals(have, want)) return;
            }
        } catch (Exception ignored) {
        }
        writeText(f, content);
    }

    /**
     * /proc/sys 在 Android 上是只读的，sysctl -w 必然 EACCES，
     * 连 `sysctl -a` 都读不全。这里在 rootfs 里造一份同名文件树，
     * 由 path.c 把 /proc/sys/* 重定向过来：读写都成功，值不真生效。
     */
    private void writeSysctlTree() {
        File base = new File(fakeDir, "sys");
        String[][] kv = {
                {"kernel/hostname", "auraasl\n"},
                {"kernel/domainname", "(none)\n"},
                {"kernel/ostype", "Linux\n"},
                {"kernel/osrelease", "6.8.0-auraasl-android\n"},
                {"kernel/version", "#1 SMP Ubuntu 24.04 LTS (AuraASL)\n"},
                {"kernel/pid_max", "4194304\n"},
                {"kernel/threads-max", "6291456\n"},
                {"kernel/shmmax", "18014398509481984\n"},
                {"kernel/shmall", "18446744073692774399\n"},
                {"kernel/random/boot_id", "3f7a1c2e-9d4b-5a61-8e2f-0c1d2b3a4f50\n"},
                {"kernel/random/uuid", "3f7a1c2e-9d4b-5a61-8e2f-0c1d2b3a4f50\n"},
                {"fs/file-max", "9223372036854775807\n"},
                {"fs/nr_open", "1048576\n"},
                {"fs/inotify/max_user_watches", "65536\n"},
                {"fs/inotify/max_queued_events", "16384\n"},
                {"vm/swappiness", "60\n"},
                {"vm/overcommit_memory", "0\n"},
                {"vm/max_map_count", "65530\n"},
                {"vm/dirty_ratio", "20\n"},
                {"vm/dirty_background_ratio", "10\n"},
                {"vm/min_free_kbytes", "4096\n"},
                {"net/core/somaxconn", "4096\n"},
                {"net/ipv4/ip_forward", "0\n"},
                {"net/ipv4/ip_local_port_range", "32768\t60999\n"},
                {"net/ipv4/tcp_fin_timeout", "60\n"},
                {"net/ipv4/tcp_tw_reuse", "2\n"},
                {"net/ipv6/conf/all/disable_ipv6", "0\n"},
                {"net/ipv6/conf/default/disable_ipv6", "0\n"},
        };
        for (String[] r : kv) {
            File f = new File(base, r[0]);
            if (f.exists()) continue;      // 不要覆盖用户 sysctl -w 过的值
            writeText(f, r[1]);
        }
    }

    private String mounts(boolean mountinfo) {
        String[][] m = {
                {"/", "ext4", "rw,relatime"},
                {"/proc", "proc", "rw,nosuid,nodev,noexec,relatime"},
                {"/sys", "sysfs", "rw,nosuid,nodev,noexec,relatime"},
                {"/dev", "devtmpfs", "rw,nosuid,relatime,size=1024k"},
                {"/dev/pts", "devpts", "rw,nosuid,noexec,relatime,mode=600"},
                {"/dev/shm", "tmpfs", "rw,nosuid,nodev,relatime"},
                {"/tmp", "tmpfs", "rw,nosuid,nodev,relatime"},
                {"/mnt/phone", "fuse", "rw,nosuid,nodev,noexec,relatime"},
                {"/sdcard", "fuse", "rw,nosuid,nodev,noexec,relatime"},
        };
        StringBuilder sb = new StringBuilder();
        if (mountinfo) {
            int id = 20;
            for (String[] r : m) {
                sb.append(id).append(" ").append(id - 20 + 1).append(" 0:0 ")
                        .append(r[0]).append(" ").append(r[0]).append(" ")
                        .append(r[1]).append(" ").append(r[2]).append(" - ")
                        .append(r[1]).append(" none ").append(r[2]).append('\n');
                id++;
            }
        } else {
            sb.append("/dev/block/auraasl / ext4 rw,relatime 0 0\n");
            for (int i = 1; i < m.length; i++) {
                sb.append("none ").append(m[i][0]).append(' ').append(m[i][1]).append(' ')
                        .append(m[i][2]).append(" 0 0\n");
            }
        }
        return sb.toString();
    }

    private String cpuinfo() {
        int cores = Math.max(4, Runtime.getRuntime().availableProcessors());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cores; i++) {
            sb.append("processor\t: ").append(i).append('\n')
                    .append("BogoMIPS\t: 38.40\n")
                    .append("Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp\n")
                    .append("CPU implementer\t: 0x41\n")
                    .append("CPU architecture: 8\n")
                    .append("CPU variant\t: 0x0\n")
                    .append("CPU part\t: 0xd0c\n")
                    .append("CPU revision\t: 0\n\n");
        }
        return sb.toString();
    }

    private String meminfo() {
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        long totalKb = 4L * 1024 * 1024;
        long availKb = 2L * 1024 * 1024;
        if (am != null) {
            am.getMemoryInfo(mi);
            if (mi.totalMem > 0) totalKb = mi.totalMem / 1024;
            availKb = Math.max(262144, mi.availMem / 1024);
        }
        return "MemTotal:       " + totalKb + " kB\n"
                + "MemFree:        " + (availKb / 2) + " kB\n"
                + "MemAvailable:   " + availKb + " kB\n"
                + "Buffers:             0 kB\n"
                + "Cached:         " + (availKb / 3) + " kB\n"
                + "SwapCached:          0 kB\n"
                + "SwapTotal:           0 kB\n"
                + "SwapFree:            0 kB\n";
    }

    private void writeResolvConf() {
        List<String> dns = new ArrayList<>();
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            LinkProperties lp = cm == null ? null : cm.getLinkProperties(cm.getActiveNetwork());
            if (lp != null) {
                for (InetAddress a : lp.getDnsServers()) {
                    String h = a.getHostAddress();
                    if (h == null || h.isEmpty() || isLoopback(h) || dns.contains(h)) continue;
                    /*
                     * 开了「私人 DNS / DoT」的 ROM，getDnsServers() 返回的是
                     * 127.0.0.1 或者一个只在 Android 侧可达的地址。这种地址
                     * 写进 rootfs 后，访客里的 glibc 一个包都解析不了 ——
                     * apt 就会卡在 connect 上，看起来和网络不通一样。
                     */
                    if (h.contains(":") && h.startsWith("fe80")) continue;  // 链路本地 IPv6 不可用
                    dns.add(h);
                }
            }
        } catch (Exception ignored) {
        }
        if (dns.isEmpty()) {
            // 国内可达性优先，8.8.8.8 在部分网络下是黑洞
            dns.add("223.5.5.5");
            dns.add("119.29.29.29");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(3, dns.size()); i++) {
            sb.append("nameserver ").append(dns.get(i)).append('\n');
        }
        sb.append("options timeout:2 attempts:2\n");
        writeText(new File(rootfsDir, "etc/resolv.conf"), sb.toString());
    }

    private static boolean isLoopback(String h) {
        if (h.startsWith("127.")) return true;
        return "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h) || "::".equals(h);
    }

    // ------------------------------------------------------------------
    // 其它
    // ------------------------------------------------------------------

    /**
     * 状态快照。
     *
     * 【重要】这里必须 O(1)，一个目录都不能递归。
     *
     * 这个方法是通过 Binder 从界面进程调进来的：调用方（MainActivity）在主线程上
     * 同步等返回值。早期版本在这里递归遍历整个 rootfs 算体积，2 万多个文件
     * （装过 apt 之后五万个）在 /data 上 stat 一遍要十几秒，主线程就这么被
     * 吊在 binder 上，5 秒后系统直接弹「应用无响应」——界面永远停在「检查中…」。
     *
     * 现在的做法：体积在解包时由 TarExtractor 的字节计数顺手记下来（写进
     * .auraasl/size），这里只读一个数字；空闲空间走 statvfs，一次系统调用。
     */
    public String statusJson() {
        long size;
        try {
            size = cachedSizeBytes();
        } catch (Exception e) {
            size = -1;
        }
        long[] fs;
        try {
            fs = spaceInfo();
        } catch (Exception e) {
            fs = new long[]{0, 0};
        }
        boolean ready;
        try {
            ready = isReady();
        } catch (Exception e) {
            ready = false;
        }
        StringBuilder sb = new StringBuilder();
        sb.append('{')
                .append("\"ready\":").append(ready).append(',')
                .append("\"distro\":\"").append(DISTRO).append("\",")
                .append("\"rootfs\":\"").append(rootfsDir.getAbsolutePath()).append("\",")
                /* -1 表示还没记录过（老版本装的 rootfs），界面显示「—」而不是 0 */
                .append("\"sizeMB\":").append(size < 0 ? -1 : size / 1048576).append(',')
                .append("\"freeMB\":").append(fs[1] / 1048576).append(',')
                .append("\"totalMB\":").append(fs[0] / 1048576).append(',')
                .append("\"abi\":\"").append(abi()).append("\",")
                .append("\"device\":\"").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append("\",")
                .append("\"android\":\"").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\",")
                .append("\"share\":\"").append(SharedFolders.stateText(ctx).replace("\"", "'"))
                .append("\"")
                .append('}');
        return sb.toString();
    }

    /** 解包时记下的字节数；没记过返回 -1（绝不在这里去遍历） */
    private long cachedSizeBytes() {
        File f = new File(fakeDir, "size");
        if (!f.isFile() || f.length() > 32) return -1;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line = r.readLine();
            if (line == null) return -1;
            long v = Long.parseLong(line.trim());
            return v > 0 ? v : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private void writeSizeCache(long bytes) {
        if (bytes <= 0) return;
        writeText(new File(fakeDir, "size"), Long.toString(bytes));
    }

    /** { 总字节, 可用字节 }，一次 statvfs */
    private long[] spaceInfo() {
        try {
            android.system.StructStatVfs st =
                    android.system.Os.statvfs(filesDir.getAbsolutePath());
            long unit = st.f_frsize > 0 ? st.f_frsize : st.f_bsize;
            return new long[]{st.f_blocks * unit, st.f_bavail * unit};
        } catch (Exception e) {
            return new long[]{0, 0};
        }
    }

    private static String abi() {
        String[] abis = Build.SUPPORTED_ABIS;
        return abis.length > 0 ? abis[0] : "?";
    }

    private void writeVersionFile() {
        writeText(new File(fakeDir, "version"), DISTRO + "\n" + RELEASE + "\n");
    }

    public static void writeText(File f, String content) {
        try {
            File p = f.getParentFile();
            if (p != null) p.mkdirs();
            try (OutputStream os = new FileOutputStream(f)) {
                os.write(content.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
        }
    }

    public static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) {
            for (File c : list) deleteTree(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void progress(IPrepareCallback cb, int pct, String msg) {
        if (cb == null) return;
        try {
            cb.onProgress(pct, msg);
        } catch (Exception ignored) {
        }
    }

    private static void done(IPrepareCallback cb, boolean ok, String msg) {
        if (cb == null) return;
        try {
            cb.onDone(ok, msg);
        } catch (Exception ignored) {
        }
    }
}
