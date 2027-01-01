package android.content;

public class ClipData {
    private final String text;

    private ClipData(String t) { text = t; }

    public static class Item {
        private final String text;
        Item(String t) { text = t; }
        public CharSequence coerceToText(Context context) { return text; }
    }

    public static ClipData newPlainText(CharSequence label, CharSequence text) {
        return new ClipData(text == null ? "" : text.toString());
    }

    public int getItemCount() { return 1; }

    public Item getItemAt(int index) { return new Item(text); }

    public CharSequence coerceToText(Context context) { return text; }
}
