package com.AuraASL.desktop;

import java.util.ArrayList;

/**
 * 桌面「文件」应用的数据接口：列出 AuraASL 核心 rootfs / 手机共享目录里的真实条目，
 * 读取文本文件、保存文本文件。
 *
 * 生产实现是 {@link CoreFileService}（绑定 AuraASL 核心服务，走 Binder）；
 * 宿主端预览用内存假实现（tools/desktoppreview）。
 */
public interface GuestFileService {

    final class Entry {
        public final String name;
        public final boolean dir;
        public final long size;

        public Entry(String name, boolean dir, long size) {
            this.name = name;
            this.dir = dir;
            this.size = size;
        }
    }

    public interface ListCallback {
        /** error 非 null 表示失败；成功时 entries 可为空列表 */
        void onList(String path, ArrayList<Entry> entries, String error);
    }

    public interface ReadCallback {
        /**
         * error 非 null 表示失败；text == null 且 error == null 表示二进制 / 不可预览文件。
         */
        void onRead(String path, String text, long size, boolean truncated, String error);
    }

    public interface WriteCallback {
        void onWrite(String path, boolean ok, String error);
    }

    public interface Factory {
        GuestFileService create();
    }

    /** 列出访客路径（如 /root、/root/Downloads、/mnt/phone）的目录内容 */
    void list(String path, ListCallback cb);

    /** 读取文本文件；maxBytes 为最多读取的字节数 */
    void read(String path, int maxBytes, ReadCallback cb);

    /** 覆盖保存文本文件 */
    void write(String path, String text, WriteCallback cb);

    /** 退出桌面时释放绑定 / 线程 */
    void shutdown();
}
