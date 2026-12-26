package com.auraasl.core;

import com.auraasl.core.IPrepareCallback;
import com.auraasl.core.SessionHandle;

interface IAuraCore {
    boolean isReady();
    String statusJson();
    String coreVersion();
    void prepare(IPrepareCallback cb);
    void prepareFromUri(String uri, IPrepareCallback cb);
    SessionHandle openSession(String command, in String[] env, int cols, int rows);
    void closeSession(int id);

    /* 新增接口一律加在末尾，保持已有方法的 transaction id 不变 */
    String logTail();
    void probe();   /* 立刻转储一次现场到日志 */
    String selftest(int id);   /* 自检：PTY 模式 + 从 master 直接写一行命令 */
}
