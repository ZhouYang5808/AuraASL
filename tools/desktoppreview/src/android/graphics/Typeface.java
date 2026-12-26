package android.graphics;

import java.awt.Font;

public class Typeface {
    public static final int NORMAL = 0;
    public static final int BOLD = 1;

    public static final Typeface DEFAULT = new Typeface("Noto Sans CJK SC", Font.PLAIN);
    public static final Typeface DEFAULT_BOLD = new Typeface("Noto Sans CJK SC", Font.BOLD);
    public static final Typeface MONOSPACE = new Typeface("Noto Sans Mono CJK SC", Font.PLAIN);

    final String family;
    final int style;

    Typeface(String family, int style) {
        this.family = family;
        this.style = style;
    }

    public static Typeface create(String family, int style) {
        int s = style == BOLD ? Font.BOLD : Font.PLAIN;
        if ("monospace".equals(family)) return new Typeface("Noto Sans Mono CJK SC", s);
        return new Typeface("Noto Sans CJK SC", s);
    }

    Font toAwt(float size) {
        return new Font(family, style, 1).deriveFont(size);
    }
}
