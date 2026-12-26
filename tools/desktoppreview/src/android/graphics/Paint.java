package android.graphics;

import java.awt.Font;
import java.awt.font.FontRenderContext;
import java.awt.font.LineMetrics;

public class Paint {
    public static final int ANTI_ALIAS_FLAG = 0x01;

    public static final class Style {
        public static final int FILL = 0;
        public static final int STROKE = 1;
        public static final int FILL_AND_STROKE = 2;
    }

    public static final class Cap {
        public static final int BUTT = 0;
        public static final int ROUND = 1;
        public static final int SQUARE = 2;
    }

    public static final class Join {
        public static final int MITER = 0;
        public static final int ROUND = 1;
        public static final int BEVEL = 2;
    }

    public static final class FontMetrics {
        public float top, ascent, descent, bottom, leading;
    }

    private int color = 0xFF000000;
    private float textSize = 12f;
    private Typeface typeface = Typeface.DEFAULT;
    private int style = Style.FILL;
    private float strokeWidth = 0f;
    private int cap = Cap.BUTT;
    private int join = Join.MITER;
    private Shader shader;

    public Paint() {}
    public Paint(int flags) {}

    public void setColor(int c) { color = c; }
    public int getColor() { return color; }
    public void setTextSize(float s) { textSize = s; }
    public float getTextSize() { return textSize; }
    public void setTypeface(Typeface t) { if (t != null) typeface = t; }
    public Typeface getTypeface() { return typeface; }
    public void setStyle(int s) { style = s; }
    public int getStyle() { return style; }
    public void setStrokeWidth(float w) { strokeWidth = w; }
    public float getStrokeWidth() { return strokeWidth; }
    public void setStrokeCap(int c) { cap = c; }
    public int getStrokeCap() { return cap; }
    public void setStrokeJoin(int j) { join = j; }
    public int getStrokeJoin() { return join; }
    public void setShader(Shader s) { shader = s; }
    Shader shader() { return shader; }
    public void setShadowLayer(float r, float dx, float dy, int c) {}
    public void clearShadowLayer() {}
    public void setAntiAlias(boolean b) {}

    int style() { return style; }
    float strokeWidthPx() { return strokeWidth; }
    int capVal() { return cap; }
    int joinVal() { return join; }

    private static final FontRenderContext FRC = new FontRenderContext(null, true, true);

    public FontMetrics getFontMetrics() {
        Font f = typeface.toAwt(textSize);
        LineMetrics lm = f.getLineMetrics("Ag中", FRC);
        FontMetrics fm = new FontMetrics();
        fm.ascent = -lm.getAscent();
        fm.descent = lm.getDescent();
        fm.leading = lm.getLeading();
        fm.top = -(lm.getAscent() + lm.getLeading());
        fm.bottom = lm.getDescent() + lm.getLeading();
        return fm;
    }

    public float measureText(String s) {
        if (s == null || s.isEmpty()) return 0f;
        return (float) typeface.toAwt(textSize).getStringBounds(s, FRC).getWidth();
    }

    public float measureText(String s, int start, int end) {
        return measureText(s.substring(start, end));
    }

    public float measureText(CharSequence s, int start, int end) {
        return measureText(s.subSequence(start, end).toString());
    }
}
