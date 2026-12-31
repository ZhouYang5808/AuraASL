package com.AuraASL.desktop;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * AuraASL 桌面入口：横屏、全屏沉浸（隐藏状态栏与导航栏，划入会临时出现并自动隐藏）。
 * 所有界面都在 DesktopView 里用 Canvas 自绘，没有引入任何 UI 依赖库。
 */
public class DesktopActivity extends Activity {
    private DesktopView view;
    private DesktopDisplay display;
    private CoreDisplayService displayService;
    private EmbeddedBrowserController browser;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        view = new DesktopView(this, new CoreTerminalBackend.Factory(getApplicationContext()),
                new CoreFileService.Factory(getApplicationContext()));
        // 根容器：底层是 Canvas 自绘桌面，上层按需叠加内嵌 Chrome 风格浏览器窗口（真实 WebView）
        FrameLayout root = new FrameLayout(this);
        root.addView(view, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        browser = new EmbeddedBrowserController(this, root, view);
        view.setBrowser(browser);
        // 显示服务：把桌面的 IAuraDisplay 注册给核心，rootfs 里的客户程序即可让桌面开窗（1.4）
        display = new DesktopDisplay(view);
        displayService = new CoreDisplayService(getApplicationContext(), display);
        displayService.start();
        applyImmersive();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersive();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }

    @SuppressWarnings("deprecation")
    private void applyImmersive() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    protected void onDestroy() {
        if (displayService != null) displayService.stop();
        if (view != null) view.shutdown();
        if (browser != null) browser.destroy();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (browser != null) browser.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (browser != null) browser.onRequestPermissionsResult(requestCode, grantResults);
    }

    @Override
    public void onBackPressed() {
        // 返回键逐层退出：概览 → 键盘 → 最上层窗口 → 才退出桌面
        if (view != null && view.handleBack()) return;
        super.onBackPressed();
    }
}
