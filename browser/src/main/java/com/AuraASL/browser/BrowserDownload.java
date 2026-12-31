package com.AuraASL.browser;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;

import java.io.File;

/**
 * 浏览器下载（Android 侧胶水）：决定保存目录、带 Cookie 与 UA 调用 {@link DownloadCore}，
 * 回调切回主线程。桌面内嵌浏览器与独立浏览器共用。
 *
 * 保存位置优先手机共享文件夹「内部存储/AuraASL/Download」（Linux 里即 /mnt/phone/Download，
 * 可直接在 rootfs 里安装 .deb 等）；未授权存储权限或共享目录不可写时回退到应用专属下载目录。
 */
public final class BrowserDownload {
    public interface Callback {
        /** 开始写入（文件名与总大小已确定，totalBytes 未知时为 -1） */
        void onStart(String fileName, long totalBytes);

        /** 下载完成；inSharedFolder 表示保存在手机共享文件夹（Linux /mnt/phone 可见） */
        void onDone(File file, boolean inSharedFolder);

        /** 下载失败（msg 为可读原因） */
        void onError(String message);
    }

    public static final String SHARED_APP_DIR = "AuraASL";
    public static final String SHARED_DOWNLOAD_SUBDIR = "Download";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private BrowserDownload() {
    }

    /** 手机侧共享下载目录：内部存储/AuraASL/Download（无权限时仅返回路径，不保证可写） */
    @SuppressWarnings("deprecation")
    public static File sharedDownloadDir() {
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) return null;
            return new File(new File(root, SHARED_APP_DIR), SHARED_DOWNLOAD_SUBDIR);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 是否已获得写共享文件夹的权限（targetSdk 28 走 legacy 外部存储） */
    public static boolean hasStoragePermission(Context c) {
        if (c == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 23
                    && c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            return Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState());
        } catch (Throwable t) {
            return false;
        }
    }

    /** 选保存目录：共享目录可写就优先，否则应用专属外部下载目录 / 内部目录 */
    public static File prepareDir(Context c) {
        File shared = sharedDownloadDir();
        if (shared != null && hasStoragePermission(c)) {
            try {
                if ((shared.isDirectory() || shared.mkdirs()) && shared.canWrite()) return shared;
            } catch (Throwable ignored) {
            }
        }
        File dir = null;
        try {
            dir = c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        } catch (Throwable ignored) {
        }
        if (dir == null) dir = new File(c.getFilesDir(), "Download");
        if (!dir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    /**
     * 后台线程开始下载，不阻塞调用方；回调都在主线程。
     * @param url DownloadListener 给出的下载地址（http / https / data:）
     * @param contentDisposition DownloadListener 给出的 Content-Disposition（可为 null）
     */
    public static void start(final Context context, final String url, final String userAgent,
                             final String contentDisposition, final String mimeType,
                             final long contentLength, final Callback callback) {
        final Context app = context.getApplicationContext();
        String cookie = null;
        if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
            try {
                cookie = CookieManager.getInstance().getCookie(url);
            } catch (Throwable ignored) {
            }
        }
        final String cookieHeader = cookie;
        Thread t = new Thread(() -> {
            try {
                final File dir = prepareDir(app);
                final File shared = sharedDownloadDir();
                final boolean inShared = shared != null
                        && shared.getAbsolutePath().equals(dir.getAbsolutePath());
                DownloadCore.Listener l = new DownloadCore.Listener() {
                    @Override
                    public void onStart(final String fileName, final long totalBytes) {
                        if (callback != null) {
                            MAIN.post(() -> callback.onStart(fileName, totalBytes));
                        }
                    }

                    @Override
                    public void onProgress(long done, long totalBytes) {
                        // 桌面窗口没有下载进度条，这里不逐次刷提示
                    }
                };
                final File file = DownloadCore.download(url, userAgent, cookieHeader,
                        contentDisposition, dir, l);
                if (callback != null) {
                    MAIN.post(() -> callback.onDone(file, inShared));
                }
            } catch (Throwable e) {
                final String msg = e.getMessage() == null || e.getMessage().isEmpty()
                        ? e.getClass().getSimpleName() : e.getMessage();
                if (callback != null) {
                    MAIN.post(() -> callback.onError(msg));
                }
            }
        }, "aura-download");
        t.setDaemon(true);
        t.start();
    }

    /** 把字节数格式化成 "1.2 MB" 之类，供调用方拼提示。 */
    public static String formatSize(long bytes) {
        if (bytes < 0) return "";
        if (bytes < 1024) return bytes + " B";
        double v = bytes;
        String[] units = {"KB", "MB", "GB"};
        int u = -1;
        do {
            v /= 1024.0;
            u++;
        } while (v >= 1024 && u < units.length - 1);
        return String.format(java.util.Locale.ROOT, v >= 100 ? "%.0f %s" : "%.1f %s", v, units[u]);
    }
}
