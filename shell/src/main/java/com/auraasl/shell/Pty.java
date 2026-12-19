package com.auraasl.shell;

/** PTY 控制（native 只有 ioctl 一个能力） */
public final class Pty {
    static {
        System.loadLibrary("auraaslshell");
    }

    private Pty() {}

    public static native int nativeResize(int fd, int cols, int rows);
}
