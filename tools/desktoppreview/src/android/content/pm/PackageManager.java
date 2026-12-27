package android.content.pm;

import android.content.Intent;

/** 预览机桩：默认“已安装浏览器”，供截图展示 Dock 上的浏览器图标与状态点。 */
public class PackageManager {
    public static class ResolveInfo {}

    public boolean browserPresent = true;

    public ResolveInfo resolveActivity(Intent intent, int flags) {
        String cls = intent == null ? null : intent.getClassName();
        if (cls == null || cls.startsWith("com.AuraASL.browser.")) {
            return browserPresent ? new ResolveInfo() : null;
        }
        return new ResolveInfo();
    }
}
