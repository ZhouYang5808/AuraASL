package com.AuraASL.browser;

import android.app.Application;

/** 独立浏览器 APK 的进程入口：把内核初始化委托给共享的 BrowserCore。 */
public class BrowserApp extends Application {
    private static BrowserCore core;

    public static BrowserCore core() {
        return core;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        core = new BrowserCore(this);
        core.start();
    }
}
