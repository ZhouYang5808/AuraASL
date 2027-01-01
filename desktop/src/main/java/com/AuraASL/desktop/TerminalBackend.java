package com.AuraASL.desktop;

/**
 * 终端后端：把「读 / 写 / 缩放 PTY」和界面解耦。
 * 正式运行用 {@link CoreTerminalBackend}（绑定 AuraASL 核心拿 PTY master），
 * 宿主端预览用内存桩（不需要核心也能渲染界面）。
 */
public interface TerminalBackend {
    int STATE_CONNECTING = 0;
    int STATE_CONNECTED = 1;
    int STATE_ERROR = 2;
    int STATE_CLOSED = 3;

    interface Callback {
        /** 读到 PTY 输出（后台线程回调，长度 len 有效） */
        void onOutput(byte[] data, int len);

        /** 状态变化（可能来自任意线程） */
        void onState(int state, String message);
    }

    interface Factory {
        TerminalBackend create();
    }

    /** 异步连接并按 cols x rows 开会话；结果通过 Callback.onState 通知 */
    void open(int cols, int rows, Callback cb);

    /** 写入按键字节（连接完成前收到的会排队，连上后按序发出） */
    void write(byte[] data);

    /** 通知终端尺寸变化（调用 TIOCSWINSZ） */
    void resize(int cols, int rows);

    /**
     * 卡住自动诊断：让核心立刻转储一次「现场」（每个访客进程的 state/wchan/syscall），
     * 再把核心日志尾巴取回来。会阻塞几百毫秒，调用方必须放后台线程。
     * 拿不到（未连接 / 预览桩）返回空串。
     */
    String diagDump();

    /** 关闭会话并释放资源（可重复调用） */
    void close();
}
