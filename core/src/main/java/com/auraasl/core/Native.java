package com.auraasl.core;

/** native 层（libauraaslcore.so）入口 */
public final class Native {
    static {
        System.loadLibrary("auraaslcore");
    }

    private Native() {}

    /**
     * 创建一个 PTY 会话。
     *
     * @param out 长度 >= 2 的数组，out[0] 返回 session id（native 侧用）
     * @return PTY master fd，失败返回 -1
     */
    public static native int startSession(String rootfs, String fakedir,
                                          String shared, String extstorage,
                                          String[] argv, String[] envp,
                                          int cols, int rows,
                                          int fakeRoot, int verbose,
                                          int[] out);

    public static native void closeSession(int id);

    public static native String version();

    /** 最近的核心日志（环形缓冲区），终端静默时用来直接在屏幕上定位问题 */
    public static native String logTail();

    /** 往核心环形日志里写一行（开会话的命令、兜底原因等，截图可见） */
    public static native void log(String msg);

    /** 让监管线程立刻转储一次现场（每个访客进程的 state/wchan/syscall） */
    public static native int coreProbe();

    /**
     * 终端自检：报告 PTY 模式（raw / canonical），并从 master 直接写一行
     * 命令进去试试。用来区分「app 写不出去」和「guest 收到但不执行」。
     */
    public static native String coreSelftest(int sessionId);
}
