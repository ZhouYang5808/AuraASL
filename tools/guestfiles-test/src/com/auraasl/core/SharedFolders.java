package com.auraasl.core;
import android.content.Context;
import java.io.File;
final class SharedFolders {
    /* 宿主测试桩：用固定临时目录代替手机内部存储 */
    static File ext = new File("/tmp/auraasl_guestftest/work/ext");
    static boolean hasPermission(Context c) { return true; }
    static File shareDir() { return new File(ext, "AuraASL"); }
    static String extRootOrNull(Context c) { return ext.getAbsolutePath(); }
    static String ensureShareDir(Context c) { new File(ext, "AuraASL").mkdirs(); return new File(ext, "AuraASL").getAbsolutePath(); }
}
