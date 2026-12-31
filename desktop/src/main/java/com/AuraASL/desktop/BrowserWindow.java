package com.AuraASL.desktop;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.webkit.WebViewCompat;

import com.AuraASL.browser.BrowserCore;
import com.AuraASL.browser.BrowserWebViewClient;
import com.AuraASL.browser.ExtensionRuntime;
import com.AuraASL.browser.ExtensionStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;

/**
 * 桌面内嵌的 Chrome 风格浏览器窗口：
 * - 顶部 Canvas 自绘标签栏 / 导航工具栏 / 地址栏 / 下拉菜单（BrowserChromeView + Renderer）；
 * - 页面区叠加真实 WebView（每标签一个，切换时暂停/恢复），共用 BrowserCore 本地代理、规则与扩展；
 * - 可拖动、最大化/还原、键盘弹出时自动压缩到键盘上方；由 EmbeddedBrowserController 管理生命周期。
 */
final class BrowserWindow extends FrameLayout implements BrowserChromeView.Host {
    interface Host {
        int[] windowBounds();
        void onRequestKeyboard(boolean open);
        void onWindowMinimize(BrowserWindow w);
        void onWindowClosed(BrowserWindow w);
        void onPickExtensionFile();
        void onHint(String text);
        /** 网页触发下载（DownloadListener）：由桌面控制器负责权限、保存目录与提示 */
        void onDownload(String url, String userAgent, String contentDisposition,
                        String mimeType, long contentLength);
    }

    static final int MAX_TABS = 6;
    private static final int FOCUS_PAGE = 0;
    private static final int FOCUS_ADDRESS = 1;
    private static final int REQ_EXT_PICK = 0x5A11;

    private static final String START_BASE = "https://aura-start.invalid/";
    private static final String START_HTML =
            "<!doctype html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>*{box-sizing:border-box}body{margin:0;background:#202124;color:#e8eaed;"
            + "font-family:system-ui,-apple-system,Roboto,'Noto Sans SC',sans-serif;min-height:100vh;"
            + "display:flex;flex-direction:column;align-items:center;justify-content:center;padding:8px 16px 18px}"
            + ".logo{width:34px;height:34px;border-radius:50%;background:linear-gradient(135deg,#8ab4f8,#4285f4 60%,#1a73e8);"
            + "display:flex;align-items:center;justify-content:center;font-weight:700;font-size:17px;color:#202124;"
            + "box-shadow:0 3px 10px rgba(0,0,0,.35)}h1{font-size:17px;font-weight:600;margin:7px 0 1px}"
            + ".sub{color:#9aa0a6;font-size:10.5px;margin-bottom:9px;text-align:center}"
            + "form{width:min(500px,92%);margin:0}input{width:100%;height:33px;border-radius:17px;border:1px solid #3c4043;"
            + "background:#292a2d;color:#e8eaed;padding:0 15px;font-size:12.5px;outline:none}"
            + "input:focus{border-color:#8ab4f8;background:#303134}"
            + ".tiles{display:flex;gap:8px;flex-wrap:wrap;justify-content:center;margin-top:10px;max-width:500px}"
            + ".tile{width:84px;height:54px;background:#292a2d;border:1px solid #3c4043;border-radius:10px;color:#e8eaed;"
            + "text-decoration:none;display:flex;flex-direction:column;align-items:center;justify-content:center;"
            + "font-size:10px;gap:4px}.tile:hover{background:#35363a}"
            + ".ic{width:22px;height:22px;border-radius:6px;display:flex;align-items:center;justify-content:center;"
            + "font-weight:700;font-size:11px;background:#8ab4f8;color:#202124}"
            + ".ic.g{background:#34a853}.ic.o{background:#ea8600}.ic.r{background:#a142f4}.ic.e{background:#00acc1}"
            + ".foot{position:fixed;left:0;right:0;bottom:4px;text-align:center;color:#5f6368;font-size:9.5px}"
            + "</style></head><body>"
            + "<div class='logo'>A</div><h1>Aura 浏览器</h1>"
            + "<div class='sub'>系统 WebView · 本地代理改写 · 扩展兼容层</div>"
            + "<form onsubmit='return go(event)'><input id='q' autocomplete='off' spellcheck='false' "
            + "placeholder='搜索或输入网址'></form>"
            + "<div class='tiles'>"
            + "<a class='tile' href='https://cn.bing.com/'><div class='ic'>B</div>Bing</a>"
            + "<a class='tile' href='https://example.com/'><div class='ic g'>E</div>example.com</a>"
            + "<a class='tile' href='https://httpbin.org/html'><div class='ic o'>H</div>httpbin</a>"
            + "<a class='tile' href='https://aura.internal/extensions'><div class='ic r'>扩</div>扩展管理</a>"
            + "<a class='tile' href='https://aura.internal/rules'><div class='ic e'>规</div>规则编辑</a>"
            + "</div>"
            + "<div class='foot'>明文 HTTP 经 127.0.0.1 本地代理改写 · HTTPS GET/HEAD 由拦截层重发改写</div>"
            + "<script>function go(e){e.preventDefault();var q=document.getElementById('q').value.trim();"
            + "if(!q)return false;if(q.indexOf('http://')===0||q.indexOf('https://')===0){location.href=q;}"
            + "else{location.href='https://cn.bing.com/search?q='+encodeURIComponent(q);}return false;}</script>"
            + "</body></html>";

    private static final class Tab {
        WebView web;
        String url = "";
        String title = "新标签页";
        boolean loading;
        int progress;
        boolean isStart;
        int attachedVersion = -1;
    }

    private final Context ctx;
    private final BrowserCore core;
    private final Host host;
    private final Ui ui;
    private final float d;
    private final BrowserChromeView chromeView;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayList<Tab> tabs = new ArrayList<>();
    private WebView bgWeb;
    private int activeTab = -1;
    private int extVersion = -1;
    private int enabledExtCount;

    // 窗口几何（相对根容器像素）
    private int wx, wy, ww, wh;
    private final int[] bounds = new int[4];
    private int[] normalRect;
    private boolean maximized;
    private int[] preFitRect;
    private boolean fitted;
    private boolean compactForced;
    private boolean closed;
    private float[] dragStart;
    private boolean dragMaxWas;

    // 地址栏 / 菜单 / 焦点
    private boolean addressEditing;
    private String editText = "";
    private boolean selectAll;
    private int caret;
    private boolean menuOpen;
    private int focusTarget = FOCUS_PAGE;
    private BundleInfo pendingInstall;

    private static final class BundleInfo {
        byte[] data;
        String name;
    }

    BrowserWindow(Context ctx, BrowserCore core, Host host) {
        super(ctx);
        this.ctx = ctx;
        this.core = core;
        this.host = host;
        this.d = Ui.scaledDensity(ctx.getResources().getDisplayMetrics().density);
        this.ui = new Ui(d);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF202124);
        bg.setCornerRadius(12f * d);
        setBackground(bg);
        setClipToOutline(true);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, Math.max(1, view.getWidth()), Math.max(1, view.getHeight()),
                        Math.round(12f * d));
            }
        });
        setElevation(14f * d);
        setClickable(true);
        setFocusable(true);

        chromeView = new BrowserChromeView(ctx, ui, this);
        addView(chromeView);

        setupBackgroundHost();
        ExtensionRuntime rt = core.getExtensions();
        if (rt != null) {
            rt.setTabHost(url -> main.post(() -> {
                if (!closed && url != null && !url.isEmpty()) addTab(url, true);
            }));
            extVersion = rt.version();
            enabledExtCount = countEnabled(rt);
        }
        addTab(null, true);
    }

    // ---------------- 扩展后台页与计数 ----------------

    private void setupBackgroundHost() {
        ExtensionRuntime rt = core.getExtensions();
        if (rt == null) return;
        WebView bg = new WebView(ctx);
        WebSettings bs = bg.getSettings();
        bs.setJavaScriptEnabled(true);
        bs.setDomStorageEnabled(true);
        bs.setDatabaseEnabled(true);
        bs.setAllowFileAccess(false);
        bs.setAllowContentAccess(false);
        bs.setUserAgentString(desktopUa());
        bg.setBackgroundColor(Color.TRANSPARENT);
        bg.setFocusable(false);
        bg.setClickable(false);
        bg.setAlpha(0f);
        bg.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                try {
                    return core.serveExtensionResource(req.getUrl(), req.getMethod());
                } catch (Throwable t) {
                    return null;
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                return true;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return true;
            }
        });
        core.attachExtensions(bg, true);
        bgWeb = bg;
        addView(bg, 0, new LayoutParams(1, 1));
        bg.loadUrl(ExtensionRuntime.BG_URL);
    }

    private static int countEnabled(ExtensionRuntime rt) {
        if (rt == null) return 0;
        int n = 0;
        try {
            for (ExtensionStore.Installed inst : rt.allInstalled()) if (inst.enabled) n++;
        } catch (Throwable ignored) {
        }
        return n;
    }

    private void refreshExtensionsAfterChange() {
        ExtensionRuntime rt = core.getExtensions();
        if (rt == null) return;
        extVersion = rt.version();
        enabledExtCount = countEnabled(rt);
        for (Tab t : tabs) {
            core.attachExtensions(t.web, false);
            t.attachedVersion = extVersion;
        }
        if (bgWeb != null) {
            core.attachExtensions(bgWeb, true);
            bgWeb.loadUrl(ExtensionRuntime.BG_URL);
        }
        for (Tab t : tabs) {
            if (!t.isStart && t.url != null && !t.url.isEmpty()
                    && !(BrowserInternalPages.isInternal(Uri.parse(t.url)))) {
                t.web.reload();
            }
        }
        chromeInvalidate();
    }

    // ---------------- 窗口几何 ----------------

    void setWindowBounds(int[] b) {
        if (b == null || b.length < 4) return;
        System.arraycopy(b, 0, bounds, 0, 4);
        if (ww <= 0 || wh <= 0) {
            ww = Math.max(120, bounds[2] - bounds[0]);
            wh = Math.max(120, bounds[3] - bounds[1]);
            wx = bounds[0];
            wy = bounds[1];
        }
        normalizeRect();
        applyLayoutParams();
    }

    int[] getBoundsOut() {
        return new int[]{bounds[0], bounds[1], bounds[2], bounds[3]};
    }

    void setRect(int x, int y, int w, int h) {
        wx = x; wy = y; ww = w; wh = h;
        normalizeRect();
        applyLayoutParams();
    }

    private void normalizeRect() {
        int bw = Math.max(1, bounds[2] - bounds[0]);
        int bh = Math.max(1, bounds[3] - bounds[1]);
        int minW = Math.min(Math.round(240f * d), bw);
        int minH = Math.min(Math.round(90f * d), bh);
        ww = Math.max(minW, Math.min(ww, bw));
        wh = Math.max(minH, Math.min(wh, bh));
        wx = Math.max(bounds[0], Math.min(wx, bounds[2] - ww));
        wy = Math.max(bounds[1], Math.min(wy, bounds[3] - wh));
    }

    private void applyLayoutParams() {
        if (getParent() == null) return;
        LayoutParams lp = (LayoutParams) getLayoutParams();
        if (lp == null) lp = new LayoutParams(ww, wh);
        lp.leftMargin = wx;
        lp.topMargin = wy;
        lp.width = ww;
        lp.height = wh;
        setLayoutParams(lp);
    }

    void onHostResize(int[] b) {
        if (b == null || b.length < 4) return;
        System.arraycopy(b, 0, bounds, 0, 4);
        if (maximized) {
            wx = bounds[0]; wy = bounds[1];
            ww = bounds[2] - bounds[0]; wh = bounds[3] - bounds[1];
        } else if (normalRect != null) {
            normalRect[0] = Math.max(bounds[0], Math.min(normalRect[0], Math.max(bounds[0], bounds[2] - normalRect[2])));
            normalRect[1] = Math.max(bounds[1], Math.min(normalRect[1], Math.max(bounds[1], bounds[3] - normalRect[3])));
        }
        if (fitted && preFitRect != null && compactForced) {
            // 屏幕尺寸变化时，键盘弹起前的窗口矩形也要收进新边界
            int x = Math.max(bounds[0], Math.min(preFitRect[0], Math.max(bounds[0], bounds[2] - preFitRect[2])));
            int y = Math.max(bounds[1], Math.min(preFitRect[1], Math.max(bounds[1], bounds[3] - preFitRect[3])));
            preFitRect[0] = x; preFitRect[1] = y;
        }
        normalizeRect();
        applyLayoutParams();
    }

    private void beginWindowDrag() {
        dragStart = new float[]{wx, wy};
        dragMaxWas = maximized;
    }

    private void moveWindowBy(float totalDx, float totalDy) {
        if (dragStart == null) return;
        if (fitted && compactForced) return; // 键盘适配布局时不拖动
        if (maximized && dragMaxWas) {
            // 从最大化状态拖出：第一次真正移动时缩回普通尺寸并跟随手指
            int bw = bounds[2] - bounds[0];
            int bh = bounds[3] - bounds[1];
            int rw = normalRect != null ? normalRect[2] : Math.min(bw, Math.round(bw * 0.78f));
            int rh = normalRect != null ? normalRect[3] : Math.min(bh, Math.round(bh * 0.82f));
            maximized = false;
            ww = Math.max(Math.min(Math.round(240f * d), bw), Math.min(rw, bw));
            wh = Math.max(Math.min(Math.round(90f * d), bh), Math.min(rh, bh));
            float nx = dragStart[0] + totalDx - ww * 0.5f;
            float ny = dragStart[1] + totalDy;
            dragStart = new float[]{nx - totalDx, ny - totalDy};
            wx = Math.round(nx);
            wy = Math.round(ny);
            dragMaxWas = false;
            normalizeRect();
            applyLayoutParams();
            chromeInvalidate();
            return;
        }
        int nx = Math.round(dragStart[0] + totalDx);
        int ny = Math.round(dragStart[1] + totalDy);
        wx = nx; wy = ny;
        normalizeRect();
        applyLayoutParams();
    }

    void toggleMaximize() {
        if (fitted && compactForced) return;
        if (!maximized) {
            normalRect = new int[]{wx, wy, ww, wh};
            maximized = true;
            wx = bounds[0]; wy = bounds[1];
            ww = Math.max(1, bounds[2] - bounds[0]);
            wh = Math.max(1, bounds[3] - bounds[1]);
        } else {
            maximized = false;
            if (normalRect != null) {
                wx = normalRect[0]; wy = normalRect[1]; ww = normalRect[2]; wh = normalRect[3];
            }
        }
        normalizeRect();
        applyLayoutParams();
        chromeInvalidate();
    }

    /** 键盘展开：窗口贴合到分体键盘上方（并改为紧凑栏）；收起恢复。可重复调用以适配屏幕尺寸变化。 */
    void setKeyboardOpen(boolean open, float panelTop) {
        if (open) {
            if (!fitted) {
                preFitRect = new int[]{wx, wy, ww, wh};
                fitted = true;
                compactForced = true;
            }
            int bottom = Math.round(panelTop) - Math.round(4f * d);
            int minBottom = bounds[1] + Math.round(70f * d);
            if (bottom < minBottom) bottom = minBottom;
            wx = bounds[0];
            wy = bounds[1];
            ww = Math.max(120, bounds[2] - bounds[0]);
            wh = Math.max(70, Math.min(bounds[3], bottom) - wy);
        } else {
            if (!fitted && !compactForced) return;
            compactForced = false;
            if (fitted && preFitRect != null) {
                wx = preFitRect[0]; wy = preFitRect[1]; ww = preFitRect[2]; wh = preFitRect[3];
            }
            fitted = false;
            if (maximized) {
                wx = bounds[0]; wy = bounds[1];
                ww = bounds[2] - bounds[0]; wh = bounds[3] - bounds[1];
            }
        }
        normalizeRect();
        applyLayoutParams();
        chromeInvalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        if (w <= 0) w = ww;
        if (h <= 0) h = wh;
        int ch = chromeView.computeHeight(w);
        ch = Math.max(1, Math.min(h - 1, ch));
        chromeHeight = ch;
        measureChildExact(chromeView, w, ch);
        int bodyH = Math.max(1, h - ch);
        for (Tab t : tabs) measureChildExact(t.web, w, bodyH);
        if (bgWeb != null) measureChildExact(bgWeb, 1, 1);
        setMeasuredDimension(w, h);
    }

    private int chromeHeight = 1;

    private static void measureChildExact(View v, int w, int h) {
        v.measure(MeasureSpec.makeMeasureSpec(Math.max(1, w), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.max(1, h), MeasureSpec.EXACTLY));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = r - l, h = b - t;
        int ch = Math.max(1, Math.min(h - 1, chromeHeight));
        chromeView.layout(0, 0, w, ch);
        int bodyH = Math.max(1, h - ch);
        for (Tab tab : tabs) tab.web.layout(0, ch, w, ch + bodyH);
        if (bgWeb != null) bgWeb.layout(0, 0, 1, 1);
    }

    private void chromeInvalidate() {
        chromeView.invalidate();
    }

    // ---------------- WebView / 标签 ----------------

    private String desktopUaCache;

    /** 桌面 Chrome UA（1.8）：保留内核 Chrome 版本号，去掉 Android / Mobile 标记，站点返回电脑网页。 */
    private String desktopUa() {
        if (desktopUaCache != null) return desktopUaCache;
        String def = null;
        try {
            def = WebSettings.getDefaultUserAgent(ctx);
        } catch (Throwable ignored) {
        }
        desktopUaCache = BrowserDesktopMode.desktopUserAgent(def);
        return desktopUaCache;
    }

    private WebSettings webSettings(WebView web) {
        web.setBackgroundColor(0xFFFFFFFF);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // 电脑网页模式（1.8）：桌面 UA + 宽视口（约 980px 布局）+ 整页缩放，不再按手机网页排版
        s.setUserAgentString(desktopUa());
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSafeBrowsingEnabled(true);
        return s;
    }

    /** 外部调用（如桌面 .deb 弹窗「下载 arm64 版」）：打开指定网址；只有起始页时直接复用该标签 */
    public void openUrl(String url) {
        if (url == null || url.isEmpty() || closed) return;
        Tab t = activeTab();
        if (t != null && t.isStart && tabs.size() == 1) {
            t.web.loadUrl(url);
            chromeInvalidate();
            return;
        }
        addTab(url, true);
    }

    private Tab addTab(String url, boolean select) {
        if (closed) return null;
        if (tabs.size() >= MAX_TABS) {
            host.onHint("最多同时打开 " + MAX_TABS + " 个标签页");
            return null;
        }
        final Tab tab = new Tab();
        final WebView web = new WebView(ctx);
        tab.web = web;
        webSettings(web);
        try {
            // 文档开始前把 navigator.userAgentData.mobile / platform 也切成桌面，防止个别站点靠客户端提示判手机
            WebViewCompat.addDocumentStartJavaScript(web, BrowserDesktopMode.DESKTOP_JS,
                    Collections.singleton("*"));
        } catch (Throwable ignored) {
        }
        tab.isStart = url == null || url.isEmpty();
        tab.url = tab.isStart ? "" : url;
        tab.attachedVersion = extVersion;
        web.setVisibility(GONE);

        web.setWebViewClient(new BrowserWebViewClient(ctx, core, new BrowserWebViewClient.PageCallback() {
            @Override
            public void onPageStarted(String u) {
                if (u == null) return;
                if (u.startsWith(START_BASE)) {
                    tab.isStart = true;
                    tab.url = "";
                    if (tab.title == null || tab.title.isEmpty()) tab.title = "新标签页";
                } else {
                    tab.isStart = false;
                    if (!u.startsWith("about:")) tab.url = u;
                }
                tab.loading = true;
                tab.progress = Math.max(tab.progress, 5);
                ExtensionRuntime rt = core.getExtensions();
                if (rt != null && !tab.isStart) rt.setActiveTab(tab.url, null);
                if (tab == activeTab()) chromeInvalidate();
            }

            @Override
            public void onPageFinished(String u) {
                if (u != null && !u.startsWith(START_BASE) && !u.startsWith("about:")) {
                    tab.isStart = false;
                    tab.url = u;
                }
                tab.loading = false;
                tab.progress = 100;
                ExtensionRuntime rt = core.getExtensions();
                if (rt != null && !tab.isStart) rt.setActiveTab(tab.url, web.getTitle());
                if (tab == activeTab()) chromeInvalidate();
            }
        }) {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                try {
                    Uri uri = request.getUrl();
                    if (BrowserInternalPages.isInternal(uri)) {
                        String path = uri.getPath() == null ? "/" : uri.getPath();
                        if (path.startsWith("/confirm-install")) {
                            String msg = uri.getQueryParameter("msg");
                            BundleInfo bi = pendingInstall;
                            return BrowserInternalPages.confirmInstall(core, bi == null ? null : bi.data, msg);
                        }
                        if (!BrowserInternalPages.isAction(uri)) {
                            return BrowserInternalPages.serve(core, uri, uri.getQueryParameter("msg"),
                                    "1".equals(uri.getQueryParameter("err")));
                        }
                        return null;
                    }
                } catch (Throwable ignored) {
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrlOverride(request == null ? null : request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String u) {
                return handleUrlOverride(u == null ? null : Uri.parse(u));
            }

            private boolean handleUrlOverride(Uri uri) {
                if (uri == null) return false;
                if (BrowserInternalPages.isInternal(uri)) {
                    if (BrowserInternalPages.isAction(uri)) {
                        handleInternalAction(uri);
                        return true;
                    }
                    return false;
                }
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (scheme.equals("http") || scheme.equals("https") || scheme.equals("about")
                        || scheme.equals("data") || scheme.equals("blob") || scheme.equals("javascript")) {
                    return false;
                }
                host.onHint("不支持在桌面浏览器中打开此链接：" + scheme);
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                tab.progress = Math.max(0, Math.min(100, newProgress));
                tab.loading = newProgress < 100;
                if (tab == activeTab()) chromeInvalidate();
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                if (title == null || title.trim().isEmpty()) return;
                if (tab.isStart) {
                    tab.title = "新标签页";
                } else {
                    tab.title = title;
                }
                if (tab == activeTab()) chromeInvalidate();
            }

            @Override
            public void onReceivedIcon(WebView view, Bitmap icon) {
                // 当前标签显示首字母色块；favicon 保留给 WebView 内部使用
            }
        });
        web.setDownloadListener((dlUrl, dlUa, dlCd, dlMime, dlLen) -> {
            if (dlUrl == null || dlUrl.isEmpty()) return;
            host.onDownload(dlUrl, dlUa, dlCd, dlMime, dlLen);
        });
        web.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) onPageTouched();
            return false;
        });
        web.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) hideSystemKeyboardSoon();
        });

        core.attachExtensions(web, false);
        int idx = tabs.size();
        tabs.add(tab);
        addView(web, 0);
        if (select || activeTab < 0) {
            setActiveTab(idx);
        }
        final String target = url;
        core.whenProxyReady(() -> {
            if (closed || !tabs.contains(tab)) return;
            if (target == null || target.isEmpty()) loadStartPage(tab);
            else web.loadUrl(target);
        });
        chromeInvalidate();
        return tab;
    }

    private Tab activeTab() {
        if (activeTab < 0 || activeTab >= tabs.size()) return null;
        return tabs.get(activeTab);
    }

    private void setActiveTab(int idx) {
        if (idx < 0 || idx >= tabs.size()) return;
        if (activeTab == idx) {
            Tab t = tabs.get(idx);
            if (t.web.getVisibility() != VISIBLE) t.web.setVisibility(VISIBLE);
            chromeInvalidate();
            return;
        }
        Tab old = activeTab();
        if (old != null) {
            try {
                old.web.onPause();
            } catch (Throwable ignored) {
            }
            old.web.setVisibility(GONE);
        }
        activeTab = idx;
        Tab tab = tabs.get(idx);
        tab.web.setVisibility(VISIBLE);
        try {
            tab.web.onResume();
        } catch (Throwable ignored) {
        }
        addressEditing = false;
        selectAll = false;
        menuOpen = false;
        focusTarget = FOCUS_PAGE;
        hideSystemKeyboardSoon();
        tab.web.requestFocus();
        if (tab.attachedVersion != extVersion) {
            core.attachExtensions(tab.web, false);
            tab.attachedVersion = extVersion;
        }
        ExtensionRuntime rt = core.getExtensions();
        if (rt != null) {
            if (tab.isStart) rt.setActiveTab("", null);
            else rt.setActiveTab(tab.url, tab.web.getTitle());
        }
        chromeInvalidate();
    }

    private void closeTab(int idx) {
        if (idx < 0 || idx >= tabs.size()) return;
        Tab t = tabs.remove(idx);
        removeView(t.web);
        try {
            t.web.stopLoading();
            t.web.setWebViewClient(null);
            t.web.destroy();
        } catch (Throwable ignored) {
        }
        if (tabs.isEmpty()) {
            closeWindow();
            return;
        }
        if (activeTab == idx) {
            activeTab = -1;
            setActiveTab(Math.min(idx, tabs.size() - 1));
        } else {
            if (activeTab > idx) activeTab--;
            chromeInvalidate();
        }
    }

    private void loadStartPage(Tab tab) {
        if (tab == null) return;
        tab.isStart = true;
        tab.url = "";
        tab.title = "新标签页";
        tab.loading = true;
        tab.progress = 0;
        tab.web.loadDataWithBaseURL(START_BASE, START_HTML, "text/html", "utf-8", null);
        chromeInvalidate();
    }

    private void loadUrlInActive(String url) {
        Tab t = activeTab();
        if (t == null || url == null || url.isEmpty()) return;
        t.web.loadUrl(url);
        chromeInvalidate();
    }

    private void openInternalTab(String path) {
        addTab(BrowserInternalPages.ORIGIN + path, true);
        host.onRequestKeyboard(false);
    }

    private void hideSystemKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            Tab t = activeTab();
            if (imm != null && t != null) imm.hideSoftInputFromWindow(t.web.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
    }

    private void hideSystemKeyboardSoon() {
        main.postDelayed(this::hideSystemKeyboard, 60);
        main.postDelayed(this::hideSystemKeyboard, 180);
    }

    private void onPageTouched() {
        if (menuOpen) {
            menuOpen = false;
            chromeInvalidate();
        }
        if (addressEditing) {
            addressEditing = false;
            selectAll = false;
        }
        focusTarget = FOCUS_PAGE;
        hideSystemKeyboardSoon();
        chromeInvalidate();
    }

    // ---------------- 地址栏编辑 ----------------

    private void beginAddressEdit() {
        Tab t = activeTab();
        editText = t == null ? "" : (t.isStart ? "" : t.url);
        addressEditing = true;
        selectAll = !editText.isEmpty();
        caret = editText.length();
        focusTarget = FOCUS_ADDRESS;
        menuOpen = false;
        hideSystemKeyboard();
        host.onRequestKeyboard(true);
        chromeInvalidate();
    }

    private void cancelAddressEdit() {
        addressEditing = false;
        selectAll = false;
        chromeInvalidate();
    }

    private void submitAddress() {
        String url = BrowserUrl.normalize(editText);
        if (url == null) {
            cancelAddressEdit();
            return;
        }
        addressEditing = false;
        selectAll = false;
        focusTarget = FOCUS_PAGE;
        loadUrlInActive(url);
    }

    private void editInsert(char c) {
        if (selectAll) {
            editText = "";
            selectAll = false;
            caret = 0;
        }
        if (caret < 0) caret = 0;
        if (caret > editText.length()) caret = editText.length();
        editText = editText.substring(0, caret) + c + editText.substring(caret);
        caret++;
        chromeInvalidate();
    }

    private void editBackspace() {
        if (selectAll) {
            editText = "";
            selectAll = false;
            caret = 0;
        } else if (caret > 0) {
            int cp = caret - 1;
            if (cp > 0 && Character.isLowSurrogate(editText.charAt(cp))
                    && Character.isHighSurrogate(editText.charAt(cp - 1))) cp--;
            editText = editText.substring(0, cp) + editText.substring(caret);
            caret = cp;
        }
        chromeInvalidate();
    }

    private void editDelete() {
        if (selectAll) {
            editText = "";
            selectAll = false;
            caret = 0;
        } else if (caret < editText.length()) {
            int end = caret + 1;
            if (end < editText.length() && Character.isHighSurrogate(editText.charAt(caret))
                    && Character.isLowSurrogate(editText.charAt(end))) end++;
            editText = editText.substring(0, caret) + editText.substring(end);
        }
        chromeInvalidate();
    }

    private void editMove(int delta) {
        selectAll = false;
        caret = Math.max(0, Math.min(editText.length(), caret + delta));
        chromeInvalidate();
    }

    private void editCopy(boolean cut) {
        String text = editText;
        if (!selectAll) {
            if (caret >= editText.length()) return;
            text = editText.substring(0, caret + 1);
        }
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("地址栏", text));
        } catch (Throwable ignored) {
        }
        if (cut) {
            if (selectAll) {
                editText = "";
                caret = 0;
                selectAll = false;
            } else if (caret < editText.length()) {
                editText = editText.substring(0, caret) + editText.substring(caret + 1);
            }
            chromeInvalidate();
        }
    }

    private void editPaste() {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) return;
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(ctx);
            if (cs == null) return;
            String add = cs.toString().replace('\n', ' ').replace('\r', ' ').trim();
            if (add.isEmpty()) return;
            if (selectAll) {
                editText = "";
                selectAll = false;
                caret = 0;
            }
            editText = editText.substring(0, caret) + add + editText.substring(caret);
            caret += add.length();
            chromeInvalidate();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 键盘输入（来自桌面分体键盘） ----------------

    boolean handleChar(char c, boolean ctrl, boolean alt) {
        if (closed) return false;
        if (menuOpen) {
            menuOpen = false;
            chromeInvalidate();
        }
        if (ctrl) {
            char lc = Character.toLowerCase(c);
            if (addressEditing) {
                if (lc == 'a') { selectAll = true; chromeInvalidate(); return true; }
                if (lc == 'c') { editCopy(false); return true; }
                if (lc == 'x') { editCopy(true); return true; }
                if (lc == 'v') { editPaste(); return true; }
                return true;
            }
            if (lc == 'l') { beginAddressEdit(); return true; }
            if (lc == 'r') { doReloadOrStop(); return true; }
            if (lc == 't') { addTab(null, true); return true; }
            if (lc == 'w') { closeTab(activeTab); return true; }
            return true;
        }
        if (alt) return true;
        if (addressEditing && focusTarget == FOCUS_ADDRESS) {
            editInsert(c);
        } else {
            focusTarget = FOCUS_PAGE;
            sendPageChar(String.valueOf(c));
        }
        return true;
    }

    boolean handleFunction(int action) {
        if (closed) return false;
        if (action == KeyboardLayout.ACT_ESC && menuOpen) {
            menuOpen = false;
            chromeInvalidate();
            return true;
        }
        if (addressEditing && focusTarget == FOCUS_ADDRESS) {
            switch (action) {
                case KeyboardLayout.ACT_SPACE: editInsert(' '); break;
                case KeyboardLayout.ACT_BACKSPACE: editBackspace(); break;
                case KeyboardLayout.ACT_DEL: editDelete(); break;
                case KeyboardLayout.ACT_ENTER:
                    submitAddress();
                    break;
                case KeyboardLayout.ACT_ESC:
                    cancelAddressEdit();
                    break;
                case KeyboardLayout.ACT_TAB:
                    break;
                case KeyboardLayout.ACT_LEFT: editMove(-1); break;
                case KeyboardLayout.ACT_RIGHT: editMove(1); break;
                case KeyboardLayout.ACT_HOME: selectAll = false; caret = 0; chromeInvalidate(); break;
                case KeyboardLayout.ACT_END: selectAll = false; caret = editText.length(); chromeInvalidate(); break;
                default:
                    break;
            }
            return true;
        }
        focusTarget = FOCUS_PAGE;
        if (action == KeyboardLayout.ACT_SPACE) {
            sendPageChar(" ");
        } else {
            sendPageKey(action);
        }
        return true;
    }

    private static String jsStr(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '"': b.append("\\\""); break;
                case '\'': b.append("\\'"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '<': b.append("\\u003c"); break;
                case '>': b.append("\\u003e"); break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                        b.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }

    private void sendPageChar(String ch) {
        Tab t = activeTab();
        if (t == null) return;
        String js = "(function(){var el=document.activeElement;if(!el)return;var ch=" + jsStr(ch) + ";"
                + "try{var kd=new KeyboardEvent('keydown',{key:ch,code:ch,bubbles:true,cancelable:true});"
                + "if(!el.dispatchEvent(kd))return;}catch(e){}"
                + "if(el.tagName==='INPUT'||el.tagName==='TEXTAREA'){"
                + "var v=el.value||'';var s=(el.selectionStart==null?v.length:el.selectionStart);"
                + "var e2=(el.selectionEnd==null?s:el.selectionEnd);"
                + "var nv=v.substring(0,s)+ch+v.substring(e2);"
                + "var p=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
                + "try{var d=Object.getOwnPropertyDescriptor(p,'value');if(d&&d.set)d.set.call(el,nv);else el.value=nv;}"
                + "catch(err){el.value=nv;}"
                + "var pos=s+ch.length;try{el.setSelectionRange(pos,pos);}catch(err){}"
                + "try{el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:ch}));}"
                + "catch(err){el.dispatchEvent(new Event('input',{bubbles:true}));}"
                + "try{el.dispatchEvent(new KeyboardEvent('keyup',{key:ch,bubbles:true}));}catch(err){}"
                + "}else if(el.isContentEditable){try{document.execCommand('insertText',false,ch);}catch(err){}}"
                + "})();";
        t.web.evaluateJavascript(js, null);
    }

    private void sendPageKey(int action) {
        Tab t = activeTab();
        if (t == null) return;
        String key, code;
        int kc;
        switch (action) {
            case KeyboardLayout.ACT_BACKSPACE: key = "Backspace"; code = "Backspace"; kc = 8; break;
            case KeyboardLayout.ACT_DEL: key = "Delete"; code = "Delete"; kc = 46; break;
            case KeyboardLayout.ACT_ENTER: key = "Enter"; code = "Enter"; kc = 13; break;
            case KeyboardLayout.ACT_TAB: key = "Tab"; code = "Tab"; kc = 9; break;
            case KeyboardLayout.ACT_ESC: key = "Escape"; code = "Escape"; kc = 27; break;
            case KeyboardLayout.ACT_LEFT: key = "ArrowLeft"; code = "ArrowLeft"; kc = 37; break;
            case KeyboardLayout.ACT_UP: key = "ArrowUp"; code = "ArrowUp"; kc = 38; break;
            case KeyboardLayout.ACT_RIGHT: key = "ArrowRight"; code = "ArrowRight"; kc = 39; break;
            case KeyboardLayout.ACT_DOWN: key = "ArrowDown"; code = "ArrowDown"; kc = 40; break;
            case KeyboardLayout.ACT_HOME: key = "Home"; code = "Home"; kc = 36; break;
            case KeyboardLayout.ACT_END: key = "End"; code = "End"; kc = 35; break;
            case KeyboardLayout.ACT_PGUP: key = "PageUp"; code = "PageUp"; kc = 33; break;
            case KeyboardLayout.ACT_PGDN: key = "PageDown"; code = "PageDown"; kc = 34; break;
            default: return;
        }
        String editLogic;
        if (action == KeyboardLayout.ACT_BACKSPACE || action == KeyboardLayout.ACT_DEL) {
            editLogic = "if(ed){var s=el.selectionStart,e2=el.selectionEnd;if(s!=null){"
                    + "if(s===e2){" + (action == KeyboardLayout.ACT_BACKSPACE ? "if(s>0){s--;}" : "if(e2<(el.value||'').length){e2++;}else{s=e2;}")
                    + "}else if(" + (action == KeyboardLayout.ACT_BACKSPACE ? "false" : "true") + " && s!==e2){"
                    + (action == KeyboardLayout.ACT_BACKSPACE ? "" : "")
                    + "}"
                    + "var v=el.value||'';var nv=v.substring(0,s)+v.substring(e2);"
                    + "var p=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
                    + "try{var d=Object.getOwnPropertyDescriptor(p,'value');if(d&&d.set)d.set.call(el,nv);else el.value=nv;}catch(err){el.value=nv;}"
                    + "try{el.setSelectionRange(s,s);}catch(err){}"
                    + "try{el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:key==='Backspace'?'deleteContentBackward':'deleteContentForward'}));}"
                    + "catch(err){el.dispatchEvent(new Event('input',{bubbles:true}));}}"
                    + "}else if(el.isContentEditable){try{document.execCommand(key==='Backspace'?'delete':'forwardDelete');}catch(err){}}";
        } else if (action == KeyboardLayout.ACT_ENTER) {
            editLogic = "if(ed){if(el.tagName==='TEXTAREA'){"
                    + "var v=el.value||'';var s=el.selectionStart==null?v.length:el.selectionStart;var e2=el.selectionEnd==null?s:el.selectionEnd;"
                    + "var nv=v.substring(0,s)+'\\n'+v.substring(e2);"
                    + "var p=HTMLTextAreaElement.prototype;try{var d=Object.getOwnPropertyDescriptor(p,'value');if(d&&d.set)d.set.call(el,nv);else el.value=nv;}catch(err){el.value=nv;}"
                    + "try{el.setSelectionRange(s+1,s+1);}catch(err){}"
                    + "try{el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertLineBreak',data:'\\n'}));}catch(err){el.dispatchEvent(new Event('input',{bubbles:true}));}"
                    + "}else if(el.tagName==='INPUT'&&el.form){try{if(el.form.requestSubmit)el.form.requestSubmit();else el.form.submit();}catch(err){}}"
                    + "else if(el.isContentEditable){try{document.execCommand('insertLineBreak');}catch(err){}}}"
                    + "else{try{document.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true}));}catch(err){}}";
        } else if (action == KeyboardLayout.ACT_LEFT || action == KeyboardLayout.ACT_RIGHT) {
            String d2 = action == KeyboardLayout.ACT_LEFT ? "-1" : "1";
            editLogic = "if(ed&&el.selectionStart!=null){var s=el.selectionStart,e2=el.selectionEnd;var tgt=(" + d2 + "<0?s:e2)+(" + d2 + ");"
                    + "if(!(window.getSelection&&el.isContentEditable)){tgt=Math.max(0,Math.min((el.value||'').length,tgt));"
                    + "try{el.setSelectionRange(tgt,tgt);}catch(err){}}}"
                    + "else if(el&&el.isContentEditable){try{window.getSelection().modify('move','" + (action == KeyboardLayout.ACT_LEFT ? "backward" : "forward") + "','character');}catch(err){}}"
                    + "else{window.scrollBy(" + (action == KeyboardLayout.ACT_LEFT ? "-46" : "46") + ",0);}";
        } else if (action == KeyboardLayout.ACT_HOME || action == KeyboardLayout.ACT_END) {
            boolean home = action == KeyboardLayout.ACT_HOME;
            editLogic = "if(ed&&el.selectionStart!=null){var tgt=" + (home ? "0" : "(el.value||'').length") + ";try{el.setSelectionRange(tgt,tgt);}catch(err){}}"
                    + "else{window.scrollTo(0," + (home ? "0" : "document.body.scrollHeight") + ");}";
        } else if (action == KeyboardLayout.ACT_UP || action == KeyboardLayout.ACT_DOWN) {
            int dy = action == KeyboardLayout.ACT_UP ? -56 : 56;
            editLogic = "window.scrollBy(0," + dy + ");";
        } else if (action == KeyboardLayout.ACT_PGUP || action == KeyboardLayout.ACT_PGDN) {
            editLogic = "window.scrollBy(0," + (action == KeyboardLayout.ACT_PGUP ? "-" : "") + "Math.round(window.innerHeight*0.82));";
        } else if (action == KeyboardLayout.ACT_TAB) {
            editLogic = "if(ed){var f=el.form;if(f){var els=Array.prototype.filter.call(f.elements,function(x){return !x.disabled&&!x.hidden&&(x.tabIndex||0)>=0;});var i=els.indexOf(el);if(i>=0&&els.length>1){els[(i+1)%els.length].focus();}}}";
        } else if (action == KeyboardLayout.ACT_ESC) {
            editLogic = "if(ed&&el.blur){el.blur();}";
        } else {
            editLogic = "";
        }
        String js = "(function(){var el=document.activeElement;var key=" + jsStr(key) + ",code=" + jsStr(code)
                + ",kc=" + kc + ";var ed=!!el&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA'||el.isContentEditable);"
                + "try{if(el){var ev=new KeyboardEvent('keydown',{key:key,code:code,keyCode:kc,which:kc,bubbles:true,cancelable:true});"
                + "if(!el.dispatchEvent(ev))return;}}catch(e){}"
                + editLogic
                + "try{if(el)el.dispatchEvent(new KeyboardEvent('keyup',{key:key,code:code,keyCode:kc,which:kc,bubbles:true}));}catch(e){}"
                + "})();";
        t.web.evaluateJavascript(js, null);
    }

    // ---------------- 内置页面动作 ----------------

    private void loadInternalInActive(String path, String msg, boolean err) {
        Tab t = activeTab();
        if (t == null) return;
        String base = BrowserInternalPages.ORIGIN + path;
        if (msg != null && !msg.isEmpty()) {
            base += "?msg=" + Uri.encode(msg) + (err ? "&err=1" : "");
        }
        t.web.loadUrl(base);
        chromeInvalidate();
    }

    private void handleInternalAction(Uri uri) {
        String op = uri.getQueryParameter("op");
        ExtensionRuntime rt = core.getExtensions();
        if (op == null) op = "";
        if (op.equals("install")) {
            host.onPickExtensionFile();
            return;
        }
        if (op.equals("sample")) {
            try {
                if (rt == null) throw new IllegalStateException("扩展运行时未就绪");
                rt.installSample();
                refreshExtensionsAfterChange();
                loadInternalInActive("/extensions", "已安装示例扩展。访问 example.com 查看注入徽标与响应头。", false);
            } catch (Exception e) {
                loadInternalInActive("/extensions", "安装失败：" + e.getMessage(), true);
            }
            return;
        }
        if (op.equals("toggle")) {
            String id = uri.getQueryParameter("id");
            String msg = "扩展不存在";
            boolean err = true;
            try {
                if (rt != null && id != null) {
                    ExtensionStore.Installed inst = rt.getStore().find(id);
                    if (inst != null) {
                        rt.setEnabled(id, !inst.enabled);
                        refreshExtensionsAfterChange();
                        msg = (inst.enabled ? "已停用：" : "已启用：") + inst.manifest.name;
                        err = false;
                    }
                }
            } catch (Exception e) {
                msg = "操作失败：" + e.getMessage();
            }
            loadInternalInActive("/extensions", msg, err);
            return;
        }
        if (op.equals("remove")) {
            String id = uri.getQueryParameter("id");
            String msg = "扩展不存在";
            boolean err = true;
            try {
                if (rt != null && id != null) {
                    ExtensionStore.Installed inst = rt.getStore().find(id);
                    if (inst != null) {
                        rt.uninstall(id);
                        refreshExtensionsAfterChange();
                        msg = "已卸载：" + inst.manifest.name;
                        err = false;
                    }
                }
            } catch (Exception e) {
                msg = "卸载失败：" + e.getMessage();
            }
            loadInternalInActive("/extensions", msg, err);
            return;
        }
        if (op.equals("confirmInstall")) {
            BundleInfo bi = pendingInstall;
            pendingInstall = null;
            if (bi == null || bi.data == null || rt == null) {
                loadInternalInActive("/extensions", "没有待安装的扩展包", true);
                return;
            }
            try {
                ExtensionStore.Installed inst = rt.installPackage(bi.data);
                refreshExtensionsAfterChange();
                loadInternalInActive("/extensions", "已安装：" + inst.manifest.name + "（" + inst.manifest.version + "）", false);
            } catch (Exception e) {
                loadInternalInActive("/extensions", "安装失败：" + e.getMessage(), true);
            }
            return;
        }
        if (op.equals("saveRules")) {
            String text = uri.getQueryParameter("text");
            String msg;
            boolean err = false;
            try {
                core.saveRules(text == null ? "" : text);
                msg = "已保存，规则立即生效";
            } catch (IllegalArgumentException e) {
                msg = "规则语法错误：" + e.getMessage();
                err = true;
            }
            loadInternalInActive("/rules", msg, err);
            return;
        }
        if (op.equals("resetRules")) {
            core.resetRules();
            loadInternalInActive("/rules", "已恢复默认规则", false);
            return;
        }
        loadInternalInActive("/extensions", null, false);
    }

    /** 文件选择器返回扩展包字节：显示确认页（不直接安装）。 */
    void onExtensionPackagePicked(byte[] data, String error) {
        if (closed) return;
        if (error != null) {
            pendingInstall = null;
            loadInternalInActive("/extensions", "读取扩展包失败：" + error, true);
            return;
        }
        if (data == null) return;
        BundleInfo bi = new BundleInfo();
        bi.data = data;
        pendingInstall = bi;
        Tab t = activeTab();
        if (t == null) return;
        t.web.loadUrl(BrowserInternalPages.ORIGIN + "/confirm-install");
        chromeInvalidate();
    }

    // ---------------- 导航 / 窗口控制 ----------------

    private void doBack() {
        Tab t = activeTab();
        if (t != null && t.web.canGoBack()) t.web.goBack();
    }

    private void doForward() {
        Tab t = activeTab();
        if (t != null && t.web.canGoForward()) t.web.goForward();
    }

    private void doReloadOrStop() {
        Tab t = activeTab();
        if (t == null) return;
        if (t.loading) {
            t.web.stopLoading();
            t.loading = false;
            chromeInvalidate();
        } else if (t.isStart) {
            loadStartPage(t);
        } else {
            t.web.reload();
        }
    }

    /** 由 DesktopView 返回键调用：先取消地址编辑 / 关菜单 / 网页后退。true 表示已处理。 */
    boolean handleBack() {
        if (menuOpen) {
            menuOpen = false;
            chromeInvalidate();
            return true;
        }
        if (addressEditing) {
            cancelAddressEdit();
            return true;
        }
        Tab t = activeTab();
        if (t != null && t.web.canGoBack()) {
            t.web.goBack();
            return true;
        }
        return false;
    }

    private void closeWindow() {
        if (closed) return;
        closed = true;
        for (Tab t : tabs) {
            try {
                removeView(t.web);
                t.web.stopLoading();
                t.web.setWebViewClient(null);
                t.web.destroy();
            } catch (Throwable ignored) {
            }
        }
        tabs.clear();
        if (bgWeb != null) {
            try {
                removeView(bgWeb);
                bgWeb.setWebViewClient(null);
                bgWeb.destroy();
            } catch (Throwable ignored) {
            }
            bgWeb = null;
        }
        host.onWindowClosed(this);
    }

    void destroyNow() {
        if (!closed) {
            closed = true;
            for (Tab t : tabs) {
                try {
                    removeView(t.web);
                    t.web.setWebViewClient(null);
                    t.web.destroy();
                } catch (Throwable ignored) {
                }
            }
            tabs.clear();
            if (bgWeb != null) {
                try {
                    removeView(bgWeb);
                    bgWeb.setWebViewClient(null);
                    bgWeb.destroy();
                } catch (Throwable ignored) {
                }
                bgWeb = null;
            }
        }
    }

    int activeTabIndex() {
        return activeTab;
    }

    // ---------------- BrowserChromeView.Host ----------------

    @Override
    public int tabCount() {
        return tabs.size();
    }

    @Override
    public boolean compactMode() {
        return compactForced || wh < 230f * d || ww < 360f * d;
    }

    @Override
    public boolean menuOpen() {
        return menuOpen;
    }

    @Override
    public BrowserChromeRenderer.State fillState(BrowserChromeRenderer.State st) {
        st.tabCount = tabs.size();
        st.activeTab = activeTab;
        if (st.titles == null || st.titles.length != tabs.size()) st.titles = new String[tabs.size()];
        for (int i = 0; i < tabs.size(); i++) st.titles[i] = tabs.get(i).title;
        Tab t = activeTab();
        st.url = t == null ? "" : (t.isStart ? "" : t.url);
        st.canGoBack = t != null && t.web.canGoBack();
        st.canGoForward = t != null && t.web.canGoForward();
        st.loading = t != null && t.loading;
        st.progress = t == null ? 0 : t.progress;
        st.editing = addressEditing;
        st.editText = editText;
        st.selectAll = selectAll;
        st.caret = caret;
        st.menuOpen = menuOpen;
        st.maximized = maximized;
        st.extensionCount = enabledExtCount;
        return st;
    }

    @Override public void onBack() { doBack(); }
    @Override public void onForward() { doForward(); }
    @Override public void onReloadOrStop() { doReloadOrStop(); }

    @Override
    public void onAddressTap() {
        beginAddressEdit();
    }

    @Override
    public void onExtensions() {
        openInternalTab("/extensions");
    }

    @Override
    public void onMenuToggle() {
        if (!menuOpen) {
            addressEditing = false;
            selectAll = false;
            // 紧凑窗口（键盘展开）放不下下拉菜单：先收起键盘恢复完整窗口高度，再展开菜单
            if (compactForced) host.onRequestKeyboard(false);
            menuOpen = true;
        } else {
            menuOpen = false;
        }
        chromeInvalidate();
    }

    @Override public void onMenuClose() { menuOpen = false; chromeInvalidate(); }

    @Override
    public void onMenuAction(int index) {
        menuOpen = false;
        switch (index) {
            case 0:
                addTab(null, true);
                break;
            case 1: {
                Tab t = activeTab();
                if (t != null) loadStartPage(t);
                break;
            }
            case 2:
                openInternalTab("/extensions");
                break;
            case 3:
                openInternalTab("/rules");
                break;
            case 4:
                closeWindow();
                return;
            default:
                break;
        }
        chromeInvalidate();
    }

    @Override public void onTabSelect(int index) { setActiveTab(index); }
    @Override public void onTabClose(int index) { closeTab(index); }
    @Override public void onNewTab() { addTab(null, true); }

    @Override
    public void onMinimize() {
        host.onWindowMinimize(this);
    }

    @Override
    public void onToggleMaximize() {
        toggleMaximize();
    }

    @Override public void onCloseWindow() { closeWindow(); }

    @Override
    public void onChromeDragStart() {
        beginWindowDrag();
    }

    @Override
    public void onChromeDragBy(float totalDx, float totalDy) {
        // ChromeView 传的是从按下点起算的总位移
        moveWindowBy(totalDx, totalDy);
    }
}
