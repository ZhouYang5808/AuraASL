package com.AuraASL.desktop;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

/** 绘制基础：密度、画笔与文字辅助（单线程 UI 复用画笔） */
final class Ui {
    static final int ORANGE = 0xFFE95420;
    static final int ORANGE_HI = 0xFFF5793B;

    /**
     * 桌面全局界面缩放（1.9 起）：顶栏 / Dock / 图标 / 窗口 / 文字 / 分体键盘 / 内嵌浏览器顶栏
     * 全部以「系统 density × 本系数」为基准，整体比原来小一档（真机屏幕按 3x 密度算时 1dp 偏大）。
     */
    static final float UI_SCALE = 0.80f;

    static float scaledDensity(float rawDensity) {
        return rawDensity * UI_SCALE;
    }

    static final Typeface SANS = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface SANS_BOLD = Typeface.create("sans-serif", Typeface.BOLD);
    static final Typeface MONO = Typeface.create("monospace", Typeface.NORMAL);
    static final Typeface MONO_BOLD = Typeface.create("monospace", Typeface.BOLD);

    final float d;
    final Paint f = new Paint(Paint.ANTI_ALIAS_FLAG); // 填充
    final Paint s = new Paint(Paint.ANTI_ALIAS_FLAG); // 描边
    final Paint t = new Paint(Paint.ANTI_ALIAS_FLAG); // 普通文字
    final Paint m = new Paint(Paint.ANTI_ALIAS_FLAG); // 等宽文字
    final RectF rf = new RectF();
    final Path path = new Path();

    Ui(float density) {
        d = density;
        s.setStyle(Paint.Style.STROKE);
        s.setStrokeCap(Paint.Cap.ROUND);
        s.setStrokeJoin(Paint.Join.ROUND);
        m.setTypeface(MONO);
    }

    void fillRound(Canvas c, float l, float top, float r, float b, float rad, int color) {
        f.setStyle(Paint.Style.FILL);
        f.setColor(color);
        c.drawRoundRect(l, top, r, b, rad, rad, f);
    }

    void strokeRound(Canvas c, float l, float top, float r, float b, float rad, float w, int color) {
        s.setColor(color);
        s.setStrokeWidth(w);
        c.drawRoundRect(l, top, r, b, rad, rad, s);
    }

    void setText(Paint p, float size, int color, boolean bold) {
        if (p == m) p.setTypeface(bold ? MONO_BOLD : MONO);
        else p.setTypeface(bold ? SANS_BOLD : SANS);
        p.setTextSize(size);
        p.setColor(color);
    }

    void text(Canvas c, String str, float x, float baseline, Paint p) {
        c.drawText(str, x, baseline, p);
    }

    /** 水平、垂直都居中 */
    void textC(Canvas c, String str, float cx, float cy, Paint p) {
        Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(str, cx - p.measureText(str) / 2f, cy - (fm.ascent + fm.descent) / 2f, p);
    }

    /** 左对齐、垂直居中 */
    void textL(Canvas c, String str, float x, float cy, Paint p) {
        Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(str, x, cy - (fm.ascent + fm.descent) / 2f, p);
    }

    /** 右对齐、垂直居中 */
    void textR(Canvas c, String str, float rightX, float cy, Paint p) {
        Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(str, rightX - p.measureText(str), cy - (fm.ascent + fm.descent) / 2f, p);
    }

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
