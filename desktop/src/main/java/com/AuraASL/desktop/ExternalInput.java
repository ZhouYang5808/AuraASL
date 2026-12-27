package com.AuraASL.desktop;

/**
 * 外部客户程序窗口的输入 / 关闭事件出口（与 Android 无关，宿主预览也能直接接）。
 * 桌面实现里把事件转成 Binder 回调（IAuraInputCallback → 核心 → 客户程序）。
 */
public interface ExternalInput {
    int POINTER_DOWN = 0;
    int POINTER_MOVE = 1;
    int POINTER_UP = 2;
    int KEY = 3;     // text 为字符或键名：Backspace/Delete/Tab/Enter/Escape/Left/Right/Up/Down/Ctrl+X

    void onInput(int windowId, int type, int x, int y, String text);

    void onClosed(int windowId);
}
