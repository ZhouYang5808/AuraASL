package com.auraasl.core;

import com.auraasl.core.IAuraInputCallback;

/*
 * AuraASL 显示服务：由桌面 App 实现（桌面渲染留在本地），核心保存 binder 并开放给客户程序：
 *  - 同签名 Android 应用可经 IAuraCore.getDisplay() 直接调用；
 *  - rootfs 内任意程序经核心的本地 TCP 窗口协议（display.port）间接调用。
 */
interface IAuraDisplay {
    const int KIND_TEXT = 0;      /* 等宽文本网格：width=列数, height=行数 */
    const int KIND_PIXELS = 1;    /* RGBA_8888 像素帧：width/height 为客户像素尺寸 */

    /* 返回窗口 id；桌面未运行时返回 0（调用方应报错） */
    int createWindow(String client, String title, int width, int height, int kind, IAuraInputCallback input);
    void setTitle(int id, String title);
    /* 文本窗口：整块 UTF-8 文本（\n 换行），超出网格的行/列裁剪 */
    void setText(int id, String text);
    /* 像素窗口：RGBA 字节序（每像素 4 字节：R,G,B,A），长度必须等于 width*height*4 */
    void setPixels(int id, int width, int height, in byte[] rgba);
    /* 像素窗口局部更新（1.35）：把 (x,y) 处 width×height 的 RGBA 块写入已有帧（须先 setPixels 建帧，
       且 x+width <= 客户宽、y+height <= 客户高）；单块原始字节建议 <= 256KB，避免 Binder 事务超限 */
    void setPixelsRect(int id, int x, int y, int width, int height, in byte[] rgba);
    void closeWindow(int id);
    void closeAll();
}
