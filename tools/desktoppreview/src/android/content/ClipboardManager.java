package android.content;

public class ClipboardManager {
    private ClipData clip;
    private String text = "";

    public void setPrimaryClip(ClipData clip) {
        this.clip = clip;
        if (clip != null) {
            CharSequence cs = clip.coerceToText(null);
            text = cs == null ? "" : cs.toString();
        } else {
            text = "";
        }
    }

    public boolean hasPrimaryClip() { return clip != null; }

    public ClipData getPrimaryClip() { return clip; }

    /** 预览机用：模拟手机剪贴板里已有文本（Ctrl+V 粘贴用） */
    public void shimSetText(String t) {
        text = t == null ? "" : t;
        clip = ClipData.newPlainText("clip", text);
    }

    /** 预览机用：读出最后一次复制的内容 */
    public String shimText() { return text; }
}
