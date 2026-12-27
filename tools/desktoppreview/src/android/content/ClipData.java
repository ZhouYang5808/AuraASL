package android.content;

public class ClipData {
    private final String text;

    private ClipData(String t) { text = t; }

    public static ClipData newPlainText(CharSequence label, CharSequence text) {
        return new ClipData(text == null ? "" : text.toString());
    }

    public CharSequence coerceToText(Context context) { return text; }
}
