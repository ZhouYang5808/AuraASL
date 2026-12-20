package com.auraasl.core;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import java.io.File;

/**
 * 手机共享文件夹（像本地文件夹一样直接互传文件）。
 *
 * Android 没有 root 就不能真正 bind mount 一个目录到别的路径，但共享存储
 * 本身是所有 App 和 USB 都能看见的普通文件夹：
 *   - 手机侧：内部存储/AuraASL（真实目录）
 *   - Linux 侧：/mnt/phone 就是它（native 路径翻译直通，不复制）
 *   - Linux 侧：/sdcard、/storage/emulated/0 是全部内部存储（同样读写真实目录）
 *
 * 这样在系统文件管理器、相册、微信、MTP 里把文件放进「AuraASL」文件夹，
 * AuraASL 里立刻可见；Linux 里写到 /mnt/phone 的文件也会出现在手机上。
 * 需要 READ/WRITE_EXTERNAL_STORAGE 运行时权限（本应用 targetSdk 28，走
 * legacy external storage），未授权时返回 null，翻译层不启用映射。
 */
public final class SharedFolders {

    /** 手机内部存储根目录下给 AuraASL 的共享文件夹名 */
    public static final String DIR_NAME = "AuraASL";

    private SharedFolders() {
    }

    /** 是否已获得存储权限且外部存储可用 */
    public static boolean hasPermission(Context c) {
        if (c == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 23
                    && c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            String st = Environment.getExternalStorageState();
            return Environment.MEDIA_MOUNTED.equals(st);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 手机内部存储根路径（/storage/emulated/0）；无权限/不可用返回 null */
    public static String extRootOrNull(Context c) {
        if (!hasPermission(c)) return null;
        try {
            File f = Environment.getExternalStorageDirectory();
            if (f == null) return null;
            String p = f.getAbsolutePath();
            while (p.length() > 1 && p.endsWith("/")) {
                p = p.substring(0, p.length() - 1);
            }
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 手机侧的 AuraASL 共享文件夹（不考虑权限） */
    public static File shareDir() {
        try {
            File f = Environment.getExternalStorageDirectory();
            return f == null ? null : new File(f, DIR_NAME);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 确保「内部存储/AuraASL」存在，返回其绝对路径；未授权或创建失败返回 null。
     */
    public static String ensureShareDir(Context c) {
        String root = extRootOrNull(c);
        if (root == null) return null;
        try {
            File d = new File(root, DIR_NAME);
            if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) return null;
            return d.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 给核心界面状态显示用的一句话 */
    public static String stateText(Context c) {
        if (extRootOrNull(c) == null) {
            return "未授权存储权限（点「授权手机共享文件夹」）";
        }
        String dir = ensureShareDir(c);
        return dir != null ? dir : "外部存储不可用，无法创建共享文件夹";
    }
}
