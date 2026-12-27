package com.auraasl.core;

/** 宿主单测用的 IAuraInputCallback 替身（AIDL 生成接口的最小等价物） */
public interface IAuraInputCallback {
    int INPUT_POINTER_DOWN = 0;
    int INPUT_POINTER_MOVE = 1;
    int INPUT_POINTER_UP = 2;
    int INPUT_KEY = 3;

    void onInput(int windowId, int type, int x, int y, String text);

    void onClosed(int windowId);

    abstract class Stub implements IAuraInputCallback {
    }
}
