package com.AuraASL.desktop;

/**
 * 桌面内嵌浏览器接口：由 Android 侧的 EmbeddedBrowserController（真实 WebView + Chrome 风格窗口）实现，
 * DesktopView 只通过它开窗、隐藏、转交分体键盘输入与窗口几何；宿主预览机未注入时保持 null。
 */
interface DesktopBrowser {
    void open();
    /** 打开（必要时先创建）浏览器窗口并导航到指定网址 */
    void openUrl(String url);
    void hide();
    boolean isVisible();
    boolean isRunning();
    void destroy();
    void fitAboveKeyboard(boolean open);
    boolean handleChar(char c, boolean ctrl, boolean alt);
    boolean handleFunction(int action);
    boolean handleBack();
    void onDesktopResized(float w, float h, float topBarH, float dockRight);
}
