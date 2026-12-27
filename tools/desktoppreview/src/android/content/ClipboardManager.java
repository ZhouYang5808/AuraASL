package android.content;

public class ClipboardManager {
    private String text = "";

    public void setPrimaryClip(ClipData clip) {
        if (clip != null) {
            CharSequence cs = clip.coerceToText(null);
            text = cs == null ? "" : cs.toString();
        }
    }

    /** 预览机用：读出最后一次复制的内容 */
    public String shimText() { return text; }
}
