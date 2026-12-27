package com.auraasl.core;

/* 桌面 → 核心：外部客户程序窗口的输入 / 关闭事件（窗口 id 在 createWindow 时分配） */
interface IAuraInputCallback {
    const int INPUT_POINTER_DOWN = 0;
    const int INPUT_POINTER_MOVE = 1;
    const int INPUT_POINTER_UP = 2;
    const int INPUT_KEY = 3;

    /* type 为上面 INPUT_*；x/y 为客户窗口内容坐标（像素窗口按客户像素，文本窗口按字符格），
       按键事件 text 为字符或键名（Backspace/Enter/Tab/Escape/Delete/Left/Right/Up/Down） */
    void onInput(int windowId, int type, int x, int y, String text);
    void onClosed(int windowId);
}
