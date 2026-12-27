package android.graphics;

import java.awt.geom.Path2D;

public class Path {
    public enum Direction { CW, CCW }

    public final Path2D.Float p = new Path2D.Float();

    public void reset() { p.reset(); }
    public void moveTo(float x, float y) { p.moveTo(x, y); }
    public void lineTo(float x, float y) { p.lineTo(x, y); }
    public void quadTo(float x1, float y1, float x2, float y2) { p.quadTo(x1, y1, x2, y2); }
    public void close() { p.closePath(); }

    public void addOval(float l, float t, float r, float b, Direction d) {
        p.append(new java.awt.geom.Ellipse2D.Float(l, t, r - l, b - t), false);
    }

    public void addRoundRect(float l, float t, float r, float b, float rx, float ry, Direction d) {
        addRoundRect(l, t, r, b, new float[]{rx, ry, rx, ry, rx, ry, rx, ry}, d);
    }

    public void addRoundRect(float l, float t, float r, float b, float[] rad, Direction d) {
        float tlx = rad[0], tly = rad[1], trx = rad[2], try_ = rad[3];
        float brx = rad[4], bry = rad[5], blx = rad[6], bly = rad[7];
        Path2D.Float q = new Path2D.Float();
        q.moveTo(l + tlx, t);
        q.lineTo(r - trx, t);
        if (trx > 0 || try_ > 0) q.quadTo(r, t, r, t + try_);
        q.lineTo(r, b - bry);
        if (brx > 0 || bry > 0) q.quadTo(r, b, r - brx, b);
        q.lineTo(l + blx, b);
        if (blx > 0 || bly > 0) q.quadTo(l, b, l, b - bly);
        q.lineTo(l, t + tly);
        if (tlx > 0 || tly > 0) q.quadTo(l, t, l + tlx, t);
        q.closePath();
        p.append(q, false);
    }
}
