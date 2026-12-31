package android.text.format;

import android.content.Context;

/** 预览机最小桩：文件大小格式化 */
public final class Formatter {
    public static String formatShortFileSize(Context context, long sizeBytes) {
        if (sizeBytes < 1024) return sizeBytes + " B";
        if (sizeBytes < 1024L * 1024) return (sizeBytes / 1024) + " KB";
        return String.format(java.util.Locale.ROOT, "%.1f MB", sizeBytes / 1048576.0);
    }
}
