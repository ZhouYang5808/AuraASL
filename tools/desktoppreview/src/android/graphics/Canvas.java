package android.graphics;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.LinearGradientPaint;
import java.awt.RadialGradientPaint;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;
import java.util.ArrayDeque;

public class Canvas {
    private final Bitmap bitmap;
    private Graphics2D g;
    private final ArrayDeque<Graphics2D> stack = new ArrayDeque<>();

    public Canvas(Bitmap bm) {
        this.bitmap = bm;
        g = bm.img.createGraphics();
        setup(g);
    }

    private static void setup(Graphics2D gg) {
        gg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        gg.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        gg.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        gg.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        gg.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
    }

    public int save() {
        stack.push(g);
        g = (Graphics2D) g.create();
        return stack.size();
    }

    public void restore() {
        g.dispose();
        g = stack.pop();
    }

    public void translate(float x, float y) { g.translate(x, y); }
    public void rotate(float deg, float px, float py) { g.rotate(Math.toRadians(deg), px, py); }
    public void clipRect(float l, float t, float r, float b) { g.clip(new Rectangle2D.Float(l, t, r - l, b - t)); }
    public void clipPath(Path p) { g.clip(p.p); }

    private static Color col(int c) {
        return new Color((c >> 16) & 0xFF, (c >> 8) & 0xFF, c & 0xFF, (c >>> 24) & 0xFF);
    }

    private float[] fracs(Paint pt, int n) {
        float[] pos = null;
        if (pt.shader() instanceof LinearGradient) pos = ((LinearGradient) pt.shader()).pos;
        if (pt.shader() instanceof RadialGradient) pos = ((RadialGradient) pt.shader()).pos;
        if (pos != null && pos.length == n) return pos.clone();
        float[] f = new float[n];
        for (int i = 0; i < n; i++) f[i] = i / (float) (n - 1);
        return f;
    }

    private Color[] toColors(int[] cs) {
        Color[] out = new Color[cs.length];
        for (int i = 0; i < cs.length; i++) out[i] = col(cs[i]);
        return out;
    }

    private void stroke(Paint pt) {
        int cap = pt.capVal() == Paint.Cap.ROUND ? BasicStroke.CAP_ROUND
                : (pt.capVal() == Paint.Cap.SQUARE ? BasicStroke.CAP_SQUARE : BasicStroke.CAP_BUTT);
        int join = pt.joinVal() == Paint.Join.ROUND ? BasicStroke.JOIN_ROUND
                : (pt.joinVal() == Paint.Join.BEVEL ? BasicStroke.JOIN_BEVEL : BasicStroke.JOIN_MITER);
        g.setStroke(new BasicStroke(Math.max(0.01f, pt.strokeWidthPx()), cap, join));
    }

    private void draw(Shape sh, Paint pt) {
        if (pt.style() == Paint.Style.STROKE) {
            g.setColor(col(pt.getColor()));
            stroke(pt);
            g.draw(sh);
        } else {
            g.setColor(col(pt.getColor()));
            g.fill(sh);
        }
    }

    public void drawRect(float l, float t, float r, float b, Paint pt) {
        Rectangle2D.Float sh = new Rectangle2D.Float(l, t, r - l, b - t);
        if (pt.shader() instanceof LinearGradient) {
            LinearGradient lg = (LinearGradient) pt.shader();
            g.setPaint(new LinearGradientPaint(lg.x0, lg.y0, lg.x1, lg.y1, fracs(pt, lg.colors.length), toColors(lg.colors)));
            g.fill(sh);
            return;
        }
        if (pt.shader() instanceof RadialGradient) {
            RadialGradient rg = (RadialGradient) pt.shader();
            g.setPaint(new RadialGradientPaint(rg.cx, rg.cy, rg.radius, fracs(pt, rg.colors.length), toColors(rg.colors)));
            g.fill(sh);
            return;
        }
        draw(sh, pt);
    }

    public void drawRoundRect(float l, float t, float r, float b, float rx, float ry, Paint pt) {
        draw(new RoundRectangle2D.Float(l, t, r - l, b - t, rx * 2f, ry * 2f), pt);
    }

    public void drawCircle(float cx, float cy, float rad, Paint pt) {
        draw(new Ellipse2D.Float(cx - rad, cy - rad, rad * 2f, rad * 2f), pt);
    }

    public void drawLine(float x0, float y0, float x1, float y1, Paint pt) {
        g.setColor(col(pt.getColor()));
        stroke(pt);
        g.draw(new Line2D.Float(x0, y0, x1, y1));
    }

    public void drawArc(RectF oval, float startAngle, float sweepAngle, boolean useCenter, Paint pt) {
        Shape sh = new Arc2D.Float(oval.left, oval.top, oval.width(), oval.height(),
                startAngle, -sweepAngle, useCenter ? Arc2D.PIE : Arc2D.OPEN);
        draw(sh, pt);
    }

    public void drawPath(Path pth, Paint pt) {
        draw(pth.p, pt);
    }

    public void drawBitmap(Bitmap bm, float x, float y, Paint pt) {
        g.drawImage(bm.img, (int) x, (int) y, null);
    }

    /** Android: Canvas.drawBitmap(Bitmap, Rect src, Rect dst, Paint)（缩放绘制） */
    public void drawBitmap(Bitmap bm, Rect src, Rect dst, Paint pt) {
        int sl = src == null ? 0 : src.left, st = src == null ? 0 : src.top;
        int sr = src == null ? bm.getWidth() : src.right, sb = src == null ? bm.getHeight() : src.bottom;
        Object old = g.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(bm.img, dst.left, dst.top, dst.right, dst.bottom, sl, st, sr, sb, null);
        if (old != null) g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, old);
    }

    public void drawText(String s, float x, float y, Paint pt) {
        g.setColor(col(pt.getColor()));
        Font f = pt.getTypeface().toAwt(pt.getTextSize());
        g.setFont(f);
        g.drawString(s, x, y);
    }

    public void drawText(char[] text, int index, int count, float x, float y, Paint pt) {
        if (text == null || count <= 0) return;
        drawText(new String(text, index, count), x, y, pt);
    }
}
