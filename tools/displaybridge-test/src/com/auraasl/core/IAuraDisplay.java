package com.auraasl.core;

/** 宿主单测用的 IAuraDisplay 替身（AIDL 生成接口的最小等价物） */
public interface IAuraDisplay {
    int KIND_TEXT = 0;
    int KIND_PIXELS = 1;

    int createWindow(String client, String title, int width, int height, int kind, IAuraInputCallback input);

    void setTitle(int id, String title);

    void setText(int id, String text);

    void setPixels(int id, int width, int height, byte[] rgba);

    void setPixelsRect(int id, int x, int y, int width, int height, byte[] rgba);

    void closeWindow(int id);

    void closeAll();
}
