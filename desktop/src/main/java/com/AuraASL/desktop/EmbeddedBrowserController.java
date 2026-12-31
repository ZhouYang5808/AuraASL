package com.AuraASL.desktop;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.AuraASL.browser.BrowserCore;
import com.AuraASL.browser.BrowserDownload;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;

/**
 * 桌面内嵌浏览器控制器：对应 DesktopBrowser 接口，负责创建 / 显示 / 隐藏 Chrome 风格窗口，
 * 把分体键盘输入、返回键、窗口尺寸与 Activity 文件选择结果转交给 BrowserWindow。
 */
final class EmbeddedBrowserController implements DesktopBrowser, BrowserWindow.Host {
    static final int REQ_PICK_EXTENSION = 0x5A11;
    static final int REQ_DOWNLOAD_STORAGE = 0x5A12;
    private static final int MAX_PACKAGE_BYTES = 32 * 1024 * 1024;

    private static final class DownloadReq {
        String url;
        String userAgent;
        String contentDisposition;
        String mimeType;
        long contentLength;
    }

    private final Activity activity;
    private final FrameLayout root;
    private final DesktopView view;
    private final float d;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BrowserCore core;
    private BrowserWindow window;
    private boolean visible;
    private int[] bounds = new int[]{0, 0, 1, 1};
    private final ArrayList<DownloadReq> pendingDownloads = new ArrayList<>();
    private boolean askingStorage;
    private String pendingUrl;

    EmbeddedBrowserController(Activity activity, FrameLayout root, DesktopView view) {
        this.activity = activity;
        this.root = root;
        this.view = view;
        this.d = Ui.scaledDensity(activity.getResources().getDisplayMetrics().density);
    }

    private int[] computeBounds() {
        int w = view.getWidth();
        int h = view.getHeight();
        if (w <= 0 || h <= 0) {
            w = activity.getResources().getDisplayMetrics().widthPixels;
            h = activity.getResources().getDisplayMetrics().heightPixels;
        }
        int l = Math.round(view.dockRightPx() + 8f * d);
        int t = Math.round(view.topBarHeightPx() + 4f * d);
        int r = w - Math.round(8f * d);
        int b = h - Math.round(8f * d);
        if (r - l < 160) l = Math.max(0, r - 160);
        if (b - t < 120) t = Math.max(0, b - 120);
        return new int[]{l, t, r, b};
    }

    @Override
    public void open() {
        bounds = computeBounds();
        visible = true;
        if (window == null) {
            if (core == null) {
                core = new BrowserCore(activity.getApplicationContext());
                core.start();
            }
            final BrowserCore c = core;
            if (c.isProxyReady()) {
                createWindow(c);
                flushPendingUrl();
            } else {
                // WebView 会锁定创建时的代理配置：必须等 setProxyOverride 生效后再建窗口与
                // WebView，否则可能沿用尚未设置 / 上一次已关闭的代理端口（页面报网络错误）。
                c.whenProxyReady(() -> {
                    if (core != c || window != null) return;
                    createWindow(c);
                    flushPendingUrl();
                    window.setVisibility(visible ? android.view.View.VISIBLE : android.view.View.GONE);
                    if (visible && view.keyboardOpen()) window.setKeyboardOpen(true, view.keyboardTopPx());
                    view.postInvalidate();
                });
                view.postInvalidate();
                return;
            }
        } else {
            window.setWindowBounds(bounds);
            if (window.getParent() == null) root.addView(window);
            root.bringChildToFront(window);
            flushPendingUrl();
        }
        window.setVisibility(android.view.View.VISIBLE);
        if (view.keyboardOpen()) window.setKeyboardOpen(true, view.keyboardTopPx());
        view.postInvalidate();
    }

    @Override
    public void openUrl(String url) {
        if (url == null || url.isEmpty()) return;
        pendingUrl = url;
        open();
    }

    /** 窗口（可能刚异步创建完）就绪后，把待打开的网址交给 BrowserWindow 导航 */
    private void flushPendingUrl() {
        if (pendingUrl == null || window == null) return;
        String u = pendingUrl;
        pendingUrl = null;
        window.openUrl(u);
    }

    private void createWindow(BrowserCore c) {
        window = new BrowserWindow(activity, c, this);
        window.setWindowBounds(bounds);
        int bw = bounds[2] - bounds[0], bh = bounds[3] - bounds[1];
        int ww = Math.min(bw, Math.max(Math.round(320f * d), Math.min(Math.round(740f * d), bw - Math.round(24f * d))));
        int wh = Math.min(bh, Math.max(Math.round(190f * d), bh - Math.round(6f * d)));
        int wx = bounds[0] + (bw - ww) / 2;
        int wy = bounds[1] + Math.max(0, (bh - wh) / 2);
        window.setRect(wx, wy, ww, wh);
        root.addView(window, new FrameLayout.LayoutParams(ww, wh));
    }

    @Override
    public void hide() {
        visible = false;
        if (window != null && window.getVisibility() != android.view.View.GONE) {
            window.setVisibility(android.view.View.GONE);
            view.postInvalidate();
        }
    }

    @Override
    public boolean isVisible() {
        return visible && window != null && window.getVisibility() == android.view.View.VISIBLE;
    }

    @Override
    public boolean isRunning() {
        return window != null;
    }

    @Override
    public void destroy() {
        if (window != null) {
            window.destroyNow();
            try {
                root.removeView(window);
            } catch (Throwable ignored) {
            }
            window = null;
        }
        visible = false;
        if (core != null) {
            core.shutdown();
            core = null;
        }
    }

    @Override
    public void fitAboveKeyboard(boolean open) {
        if (window == null) return;
        window.setKeyboardOpen(open, view.keyboardTopPx());
    }

    @Override
    public boolean handleChar(char c, boolean ctrl, boolean alt) {
        return window != null && visible && window.handleChar(c, ctrl, alt);
    }

    @Override
    public boolean handleFunction(int action) {
        return window != null && visible && window.handleFunction(action);
    }

    @Override
    public boolean handleBack() {
        return window != null && visible && window.handleBack();
    }

    @Override
    public void onDesktopResized(float w, float h, float topBarH, float dockRight) {
        if (window == null) return;
        bounds = computeBounds();
        window.onHostResize(bounds);
        if (view.keyboardOpen()) window.setKeyboardOpen(true, view.keyboardTopPx());
        view.postInvalidate();
    }

    // ---------------- BrowserWindow.Host ----------------

    @Override
    public int[] windowBounds() {
        return bounds;
    }

    @Override
    public void onRequestKeyboard(boolean open) {
        view.ensureKeyboard(open);
    }

    @Override
    public void onWindowMinimize(BrowserWindow w) {
        hide();
    }

    @Override
    public void onWindowClosed(BrowserWindow w) {
        if (window != w) return;
        window.destroyNow();
        try {
            root.removeView(window);
        } catch (Throwable ignored) {
        }
        window = null;
        visible = false;
        if (view.keyboardOpen()) view.ensureKeyboard(false);
        view.postInvalidate();
    }

    @Override
    public void onPickExtensionFile() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/zip", "application/x-zip-compressed", "application/octet-stream",
                    "application/x-chrome-extension", "application/x-xpinstall"});
            activity.startActivityForResult(i, REQ_PICK_EXTENSION);
        } catch (Throwable t) {
            onHint("无法打开文件选择器：" + t.getMessage());
        }
    }

    @Override
    public void onHint(String text) {
        try {
            Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 浏览器下载 ----------------

    @Override
    public void onDownload(String url, String userAgent, String contentDisposition,
                           String mimeType, long contentLength) {
        if (url == null || url.isEmpty()) return;
        DownloadReq req = new DownloadReq();
        req.url = url;
        req.userAgent = userAgent;
        req.contentDisposition = contentDisposition;
        req.mimeType = mimeType;
        req.contentLength = contentLength;
        if (BrowserDownload.hasStoragePermission(activity)) {
            startDownload(req);
            return;
        }
        pendingDownloads.add(req);
        if (askingStorage) return;
        askingStorage = true;
        try {
            activity.requestPermissions(
                    new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQ_DOWNLOAD_STORAGE);
        } catch (Throwable t) {
            askingStorage = false;
            ArrayList<DownloadReq> list = new ArrayList<>(pendingDownloads);
            pendingDownloads.clear();
            for (DownloadReq r : list) startDownload(r);
        }
    }

    /** DesktopActivity.onRequestPermissionsResult 转发到这里：无论授没授权都开始下载（没授权走应用目录兜底）。 */
    void onRequestPermissionsResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_DOWNLOAD_STORAGE) return;
        askingStorage = false;
        ArrayList<DownloadReq> list = new ArrayList<>(pendingDownloads);
        pendingDownloads.clear();
        for (DownloadReq r : list) startDownload(r);
    }

    private void startDownload(final DownloadReq req) {
        BrowserDownload.start(activity, req.url, req.userAgent, req.contentDisposition,
                req.mimeType, req.contentLength, new BrowserDownload.Callback() {
                    @Override
                    public void onStart(String fileName, long totalBytes) {
                        onHint("开始下载：" + fileName
                                + (totalBytes > 0 ? "（" + BrowserDownload.formatSize(totalBytes) + "）" : ""));
                    }

                    @Override
                    public void onDone(File file, boolean inSharedFolder) {
                        String msg = inSharedFolder
                                ? "下载完成：" + file.getName()
                                + " → Linux /mnt/phone/Download/（手机 AuraASL/Download/）"
                                : "下载完成：" + file.getName() + " → " + file.getAbsolutePath()
                                + "（未授权存储权限，未进共享文件夹）";
                        try {
                            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    public void onError(String message) {
                        onHint("下载失败：" + message);
                    }
                });
    }

    /** DesktopActivity.onActivityResult 转发到这里。 */
    void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_PICK_EXTENSION || resultCode != Activity.RESULT_OK || data == null) return;
        final Uri uri = data.getData();
        if (uri == null) return;
        new Thread(() -> {
            byte[] bytes = null;
            String err = null;
            try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException("无法打开所选文件");
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (bos.size() + n > MAX_PACKAGE_BYTES) throw new java.io.IOException("扩展包超过 32MB 限制");
                    bos.write(buf, 0, n);
                }
                bytes = bos.toByteArray();
            } catch (Exception e) {
                err = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
            }
            final byte[] outBytes = bytes;
            final String outErr = err;
            main.post(() -> {
                if (window != null && !activity.isFinishing()) window.onExtensionPackagePicked(outBytes, outErr);
            });
        }, "aura-ext-read").start();
    }
}
