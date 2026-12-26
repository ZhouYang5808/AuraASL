package com.AuraASL.desktop;

/** PTY 控制（native 只提供 ioctl 改窗口大小） */
final class Pty {
    static {
        System.loadLibrary("auraasldesktop");
    }

    private Pty() {}

    static native int nativeResize(int fd, int cols, int rows);
}
