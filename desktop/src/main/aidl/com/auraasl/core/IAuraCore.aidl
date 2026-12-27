package com.auraasl.core;

import com.auraasl.core.IPrepareCallback;
import com.auraasl.core.SessionHandle;
import com.auraasl.core.IAuraDisplay;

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
    void importLegacy(IPrepareCallback cb);   /* 从旧版 WSL1（com.wsl1.core）导入旧 rootfs */
    void repairLegacy(IPrepareCallback cb);   /* 从旧版 WSL1 补全 /usr/local、npm/nvm 与用户配置（合并，不删当前环境） */
    String ensureShareFolder();   /* 确保手机「内部存储/AuraASL」共享文件夹存在，返回说明 */
    String listGuestDir(String path);   /* 列出 rootfs / 手机共享目录（行协议） */
    String readGuestFile(String path, int maxBytes);   /* 读取 rootfs 文本文件（行协议） */
    String writeGuestFile(String path, String text);   /* 覆盖写入 rootfs 文本文件（行协议） */
    /* 1.34 显示服务：桌面注册本地渲染的显示服务；客户程序经 getDisplay / displayPort 显示窗口 */
    void registerDisplay(IAuraDisplay display, int protocolVersion);
    IAuraDisplay getDisplay();
    int displayPort();   /* 本地窗口协议 TCP 端口（127.0.0.1），0 表示未启动 */
}
