package com.AuraASL.browser;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URLEncoder;

/** 浏览器主界面：地址栏 + WebView，启动时等待本地代理挂载完成后再加载首页。 */
public class BrowserActivity extends Activity {
    private static final int BG = 0xFF0F1319;
    private static final int BAR_BG = 0xFF1A202B;
    private static final int TEXT = 0xFFE6EDF3;
    private static final int ACCENT = 0xFF7FB6FF;

    private static final String START_HTML =
            "<!doctype html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<style>body{margin:0;background:#0f1319;color:#e6edf3;font-family:sans-serif;padding:36px 28px}"
                    + "h1{font-size:26px;margin:0 0 6px;color:#7fb6ff}p{color:#9aa7b8;line-height:1.7;font-size:15px}"
                    + ".card{background:#161c26;border:1px solid #232c3a;border-radius:14px;padding:18px 22px;margin-top:18px}"
                    + "a{color:#7fb6ff;text-decoration:none;display:block;padding:9px 0;font-size:16px}"
                    + "code{color:#ffd479;background:#1e2633;padding:1px 5px;border-radius:5px}</style></head><body>"
                    + "<h1>AuraASL 浏览器</h1>"
                    + "<p>系统 WebView + 进程内本地代理：明文 HTTP 的请求与响应由代理改写；"
                    + "HTTPS GET/HEAD 由 WebView 拦截重发后改写。启动时自动把 WebView 指向 127.0.0.1 随机端口。</p>"
                    + "<div class='card'><a href='https://cn.bing.com/'>打开 Bing</a>"
                    + "<a href='https://example.com/'>example.com</a>"
                    + "<a href='https://httpbin.org/html'>httpbin.org/html（改写演示）</a></div>"
                    + "<div class='card'><p style='margin:0'>点右上角「规则」可编辑规则，例如加请求头、改响应正文、"
                    + "拦截广告域名。默认示例会给 <code>*://httpbin.org/*</code> 加上 <code>X-Aura-Client</code> 请求头。</p></div>"
                    + "</body></html>";

    private WebView webView;
    private EditText address;
    private ProgressBar progress;
    private boolean showingHome;
    private boolean initialLoaded;
    private WebView backgroundWebView;
    private int attachedExtensionVersion = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(0);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);
        setContentView(root);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(BAR_BG);
        bar.setPadding(dp(6), dp(6), dp(6), dp(6));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView back = navButton("◀", 38);
        back.setOnClickListener(v -> {
            if (webView != null && webView.canGoBack()) webView.goBack();
        });
        bar.addView(back);

        TextView forward = navButton("▶", 38);
        forward.setOnClickListener(v -> {
            if (webView != null && webView.canGoForward()) webView.goForward();
        });
        bar.addView(forward);

        TextView reload = navButton("⟳", 38);
        reload.setOnClickListener(v -> {
            if (webView == null) return;
            if (showingHome) loadHome();
            else webView.reload();
        });
        bar.addView(reload);

        address = new EditText(this);
        address.setSingleLine(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setHint("搜索或输入网址");
        address.setHintTextColor(0xFF6B7788);
        address.setTextColor(0xFFEDF3FA);
        address.setTextSize(15);
        address.setSelectAllOnFocus(true);
        address.setPadding(dp(10), dp(6), dp(10), dp(6));
        GradientDrawable field = new GradientDrawable();
        field.setColor(0xFF252E3C);
        field.setCornerRadius(dp(19));
        address.setBackground(field);
        address.setOnEditorActionListener((v, actionId, event) -> {
            loadAddress(address.getText().toString());
            return true;
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        bar.addView(address, lp);

        TextView rules = navButton("规则", 0);
        rules.setTextSize(13);
        rules.setPadding(dp(10), 0, dp(10), 0);
        rules.setOnClickListener(v -> startActivity(new Intent(this, RulesActivity.class)));
        bar.addView(rules);

        TextView exts = navButton("扩展", 0);
        exts.setTextSize(13);
        exts.setPadding(dp(8), 0, dp(8), 0);
        exts.setOnClickListener(v -> startActivity(new Intent(this, ExtensionsActivity.class)));
        bar.addView(exts);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        progress.setProgressTintList(ColorStateList.valueOf(0xFF4C9FFE));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF1E2836));
        root.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        webView = new WebView(this);
        webView.setBackgroundColor(BG);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSafeBrowsingEnabled(true);
        webView.setWebViewClient(new BrowserWebViewClient(this, BrowserApp.core(), new BrowserWebViewClient.PageCallback() {
            @Override
            public void onPageStarted(String url) {
                if (url != null && !url.startsWith("about:")) {
                    showingHome = false;
                    address.setText(url);
                    ExtensionRuntime rt = BrowserApp.core().getExtensions();
                    if (rt != null) rt.setActiveTab(url, null);
                }
                progress.setVisibility(View.VISIBLE);
                progress.setProgress(Math.max(progress.getProgress(), 5));
            }

            @Override
            public void onPageFinished(String url) {
                if (url != null && !url.startsWith("about:")) {
                    showingHome = false;
                    address.setText(url);
                    ExtensionRuntime rt = BrowserApp.core().getExtensions();
                    if (rt != null && webView != null) rt.setActiveTab(url, webView.getTitle());
                }
                progress.setVisibility(View.GONE);
            }
        }));
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }
        });
        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        attachExtensions();
        setupBackgroundHost(root);
        ExtensionRuntime runtime = BrowserApp.core().getExtensions();
        if (runtime != null) {
            runtime.setTabHost(url -> runOnUiThread(() -> {
                if (isFinishing() || webView == null) return;
                showingHome = false;
                address.setText(url);
                webView.loadUrl(url);
            }));
        }

        BrowserApp.core().whenProxyReady(() -> {
            if (isFinishing()) return;
            if (!initialLoaded) {
                initialLoaded = true;
                String start = getIntent() != null ? getIntent().getDataString() : null;
                if (start != null && (start.startsWith("http://") || start.startsWith("https://"))) {
                    webView.loadUrl(start);
                } else {
                    loadHome();
                }
            }
        });
    }

    /** 把扩展隔离世界桥挂到主 WebView（每次扩展配置变化后需重新挂）。 */
    private void attachExtensions() {
        ExtensionRuntime rt = BrowserApp.core().getExtensions();
        if (rt == null || webView == null) return;
        ExtensionBridge.attach(webView, rt, false);
        attachedExtensionVersion = rt.version();
    }

    /** 隐藏后台 WebView：承载所有扩展的 background service worker / 后台脚本与消息通道。 */
    private void setupBackgroundHost(LinearLayout root) {
        final ExtensionRuntime rt = BrowserApp.core().getExtensions();
        if (rt == null) return;
        WebView bg = new WebView(this);
        WebSettings bs = bg.getSettings();
        bs.setJavaScriptEnabled(true);
        bs.setDomStorageEnabled(true);
        bs.setDatabaseEnabled(true);
        bs.setAllowFileAccess(false);
        bs.setAllowContentAccess(false);
        bg.setBackgroundColor(Color.TRANSPARENT);
        bg.setFocusable(false);
        bg.setClickable(false);
        bg.setAlpha(0f);
        bg.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                try {
                    return ExtensionResourceHandler.serve(rt, req.getUrl(), req.getMethod());
                } catch (Throwable t) {
                    return null;
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                return true;
            }
        });
        ExtensionBridge.attach(bg, rt, true);
        backgroundWebView = bg;
        bg.loadUrl(ExtensionRuntime.BG_URL);
        root.addView(bg, new LinearLayout.LayoutParams(1, 1));
    }

    @Override
    protected void onResume() {
        super.onResume();
        ExtensionRuntime rt = BrowserApp.core().getExtensions();
        if (rt == null || webView == null) return;
        if (attachedExtensionVersion != -1 && rt.version() != attachedExtensionVersion) {
            ExtensionBridge.attach(webView, rt, false);
            attachedExtensionVersion = rt.version();
            if (backgroundWebView != null) {
                ExtensionBridge.attach(backgroundWebView, rt, true);
                backgroundWebView.loadUrl(ExtensionRuntime.BG_URL);
            }
            Toast.makeText(this, "扩展配置已更新，刷新当前页后生效", Toast.LENGTH_SHORT).show();
        }
    }

    private TextView navButton(String text, int widthDp) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(0xFFDCE6F2);
        v.setTextSize(16);
        v.setGravity(Gravity.CENTER);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        if (widthDp > 0) {
            v.setLayoutParams(new LinearLayout.LayoutParams(dp(widthDp), dp(38)));
        } else {
            v.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));
        }
        return v;
    }

    private void loadHome() {
        showingHome = true;
        address.setText("");
        address.setHint("搜索或输入网址");
        progress.setVisibility(View.GONE);
        webView.loadDataWithBaseURL(null, START_HTML, "text/html", "utf-8", null);
    }

    private void loadAddress(String raw) {
        String input = raw == null ? "" : raw.trim();
        if (input.isEmpty()) return;
        String url;
        if (input.startsWith("http://") || input.startsWith("https://")) {
            url = input;
        } else if (input.startsWith("about:")) {
            loadHome();
            return;
        } else if (input.contains(" ") || !input.contains(".")) {
            try {
                url = "https://cn.bing.com/search?q=" + URLEncoder.encode(input, "UTF-8");
            } catch (Exception e) {
                url = "https://cn.bing.com/search?q=" + input.replace(" ", "+");
            }
        } else {
            url = "https://" + input;
        }
        address.clearFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(address.getWindowToken(), 0);
        webView.loadUrl(url);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String url = intent != null ? intent.getDataString() : null;
        if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
            BrowserApp.core().whenProxyReady(() -> {
                if (!isFinishing() && webView != null) webView.loadUrl(url);
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        ExtensionRuntime rt = BrowserApp.core().getExtensions();
        if (rt != null) rt.setTabHost(null);
        if (webView != null) {
            webView.setWebViewClient(null);
            if (isFinishing()) {
                webView.destroy();
                webView = null;
            }
        }
        if (backgroundWebView != null) {
            backgroundWebView.setWebViewClient(null);
            if (isFinishing()) {
                backgroundWebView.destroy();
                backgroundWebView = null;
            }
        }
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
