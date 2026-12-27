package com.AuraASL.desktop;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/** 全部图标用 Canvas 手绘，不依赖位图资源，任意尺寸都清晰 */
final class Icons {
    private Icons() {}

    static void app(Canvas c, Ui u, int app, float cx, float cy, float size) {
        switch (app) {
            case DeskWindows.APP_FILES: folder(c, u, cx, cy, size); break;
            case DeskWindows.APP_TERMINAL: terminal(c, u, cx, cy, size); break;
            case DeskWindows.APP_EDITOR: editor(c, u, cx, cy, size); break;
            case DeskWindows.APP_SETTINGS: settings(c, u, cx, cy, size); break;
            case DeskWindows.APP_ABOUT: about(c, u, cx, cy, size); break;
            case DeskWindows.APP_BROWSER: browser(c, u, cx, cy, size); break;
            default: break;
        }
    }

    /** 浏览器图标：蓝色圆球 + 白色经纬线（地球仪样式） */
    static void browser(Canvas c, Ui u, float cx, float cy, float size) {
        float r = size * 0.46f;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFF2B6FD6);
        c.drawCircle(cx, cy, r, u.f);
        // 海洋高光
        u.f.setColor(0x33FFFFFF);
        c.drawCircle(cx - r * 0.28f, cy - r * 0.32f, r * 0.42f, u.f);
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(Math.max(1.1f, size * 0.055f));
        u.s.setColor(0xFFFFFFFF);
        // 外圈（球面轮廓）
        c.drawCircle(cx, cy, r * 0.94f, u.s);
        // 经线：椭圆
        float ew = r * 0.40f;
        u.path.reset();
        u.path.addOval(cx - ew, cy - r * 0.94f, cx + ew, cy + r * 0.94f, android.graphics.Path.Direction.CW);
        c.drawPath(u.path, u.s);
        // 纬线：上下两条弧线
        u.path.reset();
        u.path.addOval(cx - r * 0.92f, cy - r * 0.62f, cx + r * 0.92f, cy - r * 0.06f, android.graphics.Path.Direction.CW);
        c.drawPath(u.path, u.s);
        u.path.reset();
        u.path.addOval(cx - r * 0.92f, cy + r * 0.06f, cx + r * 0.92f, cy + r * 0.62f, android.graphics.Path.Direction.CW);
        c.drawPath(u.path, u.s);
    }

    static void folder(Canvas c, Ui u, float cx, float cy, float size) {
        float w = size * 1.18f, h = size * 0.86f;
        float l = cx - w / 2f, tp = cy - h / 2f + size * 0.05f;
        float r = size * 0.13f;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(Ui.ORANGE_HI);
        c.drawRoundRect(l, tp - size * 0.16f, l + w * 0.48f, tp + size * 0.2f, r, r, u.f);
        u.f.setColor(Ui.ORANGE);
        c.drawRoundRect(l, tp, l + w, tp + h, r, r, u.f);
        u.f.setColor(0x26FFFFFF);
        c.drawRoundRect(l + size * 0.07f, tp + size * 0.07f, l + w - size * 0.07f, tp + size * 0.16f,
                r * 0.55f, r * 0.55f, u.f);
    }

    /** 文件图标：浅色折角文档（带描边，白底上也清晰）+ 灰色文字线 */
    static void doc(Canvas c, Ui u, float cx, float cy, float size) {
        float w = size * 0.78f, h = size * 1.02f, r = size * 0.1f;
        float l = cx - w / 2f, tp = cy - h / 2f;
        float fold = w * 0.32f;
        Path p = u.path;
        p.reset();
        p.moveTo(l + r, tp);
        p.lineTo(l + w - fold, tp);
        p.lineTo(l + w, tp + fold);
        p.lineTo(l + w, tp + h - r);
        p.quadTo(l + w, tp + h, l + w - r, tp + h);
        p.lineTo(l + r, tp + h);
        p.quadTo(l, tp + h, l, tp + h - r);
        p.lineTo(l, tp + r);
        p.quadTo(l, tp, l + r, tp);
        p.close();
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFF1EDE4);
        c.drawPath(p, u.f);
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(Math.max(1.2f, size * 0.065f));
        u.s.setColor(0xFFB9B2A4);
        c.drawPath(p, u.s);
        // 折角
        u.f.setColor(0xFFD9D2C4);
        p.reset();
        p.moveTo(l + w - fold, tp);
        p.lineTo(l + w, tp + fold);
        p.lineTo(l + w - fold, tp + fold);
        p.close();
        c.drawPath(p, u.f);
        u.f.setColor(Ui.ORANGE);
        c.drawRoundRect(l + w * 0.20f, tp + h * 0.18f, l + w * 0.62f, tp + h * 0.27f,
                size * 0.04f, size * 0.04f, u.f);
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(Math.max(1f, size * 0.045f));
        u.s.setColor(0xFF8E8A82);
        float lx0 = l + w * 0.20f, lx1 = l + w * 0.80f;
        c.drawLine(lx0, tp + h * 0.52f, lx1, tp + h * 0.52f, u.s);
        c.drawLine(lx0, tp + h * 0.66f, lx1, tp + h * 0.66f, u.s);
        c.drawLine(lx0, tp + h * 0.80f, l + w * 0.62f, tp + h * 0.80f, u.s);
    }

    static void terminal(Canvas c, Ui u, float cx, float cy, float size) {
        float half = size * 0.5f, r = size * 0.22f;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFF300A24);
        c.drawRoundRect(cx - half, cy - half, cx + half, cy + half, r, r, u.f);
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(Math.max(1f, size * 0.045f));
        u.s.setColor(0xFF6A2C5A);
        c.drawRoundRect(cx - half, cy - half, cx + half, cy + half, r, r, u.s);

        u.s.setStrokeWidth(size * 0.085f);
        u.s.setColor(0xFFF2F2F2);
        Path p = u.path;
        p.reset();
        p.moveTo(cx - half * 0.52f, cy - half * 0.30f);
        p.lineTo(cx - half * 0.10f, cy + half * 0.02f);
        p.lineTo(cx - half * 0.52f, cy + half * 0.34f);
        c.drawPath(p, u.s);
        u.s.setColor(Ui.ORANGE);
        c.drawLine(cx + half * 0.02f, cy + half * 0.34f, cx + half * 0.52f, cy + half * 0.34f, u.s);
    }

    static void editor(Canvas c, Ui u, float cx, float cy, float size) {
        float w = size * 0.80f, h = size * 1.02f, r = size * 0.1f;
        float l = cx - w / 2f, tp = cy - h / 2f;
        float fold = w * 0.30f;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFFBFAF7);
        Path p = u.path;
        p.reset();
        p.moveTo(l + r, tp);
        p.lineTo(l + w - fold, tp);
        p.lineTo(l + w, tp + fold);
        p.lineTo(l + w, tp + h - r);
        p.quadTo(l + w, tp + h, l + w - r, tp + h);
        p.lineTo(l + r, tp + h);
        p.quadTo(l, tp + h, l, tp + h - r);
        p.lineTo(l, tp + r);
        p.quadTo(l, tp, l + r, tp);
        p.close();
        c.drawPath(p, u.f);
        // 折角
        u.f.setColor(0xFFD8D3CA);
        p.reset();
        p.moveTo(l + w - fold, tp);
        p.lineTo(l + w, tp + fold);
        p.lineTo(l + w - fold * 0.86f, tp + fold * 0.86f);
        p.close();
        c.drawPath(p, u.f);
        // 文字线条
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(size * 0.07f);
        u.s.setColor(0xFF9AA0A6);
        float lx0 = l + w * 0.2f, lx1 = l + w * 0.72f;
        c.drawLine(lx0, tp + h * 0.46f, lx1, tp + h * 0.46f, u.s);
        c.drawLine(lx0, tp + h * 0.62f, lx1, tp + h * 0.62f, u.s);
        c.drawLine(lx0, tp + h * 0.78f, l + w * 0.56f, tp + h * 0.78f, u.s);
        u.s.setColor(Ui.ORANGE);
        c.drawLine(lx0, tp + h * 0.30f, l + w * 0.56f, tp + h * 0.30f, u.s);
    }

    static void settings(Canvas c, Ui u, float cx, float cy, float size) {
        float ring = size * 0.23f, toothOuter = size * 0.47f, toothW = size * 0.14f, toothH = size * 0.26f;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFD8DADD);
        for (int i = 0; i < 8; i++) {
            c.save();
            c.rotate(i * 45f, cx, cy);
            c.drawRoundRect(cx - toothW / 2f, cy - toothOuter, cx + toothW / 2f, cy - toothOuter + toothH,
                    toothW * 0.35f, toothW * 0.35f, u.f);
            c.restore();
        }
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(size * 0.17f);
        u.s.setColor(0xFFD8DADD);
        c.drawCircle(cx, cy, ring, u.s);
    }

    static void about(Canvas c, Ui u, float cx, float cy, float size) {
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(Ui.ORANGE);
        c.drawCircle(cx, cy, size * 0.46f, u.f);
        u.f.setColor(Color.WHITE);
        c.drawCircle(cx, cy - size * 0.18f, size * 0.068f, u.f);
        c.drawRoundRect(cx - size * 0.062f, cy - size * 0.05f, cx + size * 0.062f, cy + size * 0.24f,
                size * 0.06f, size * 0.06f, u.f);
    }

    static void grid(Canvas c, Ui u, float cx, float cy, float size) {
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFEDEDED);
        float gap = size * 0.27f, rad = size * 0.078f;
        for (int r = -1; r <= 1; r++) {
            for (int col = -1; col <= 1; col++) {
                c.drawCircle(cx + col * gap, cy + r * gap, rad, u.f);
            }
        }
    }

    /** 桌面「主目录」：橙色文件夹 + 白色小屋 */
    static void home(Canvas c, Ui u, float cx, float cy, float size) {
        folder(c, u, cx, cy, size);
        float hs = size * 0.34f;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(Color.WHITE);
        Path p = u.path;
        p.reset();
        p.moveTo(cx, cy - hs * 0.15f);
        p.lineTo(cx + hs * 0.66f, cy + hs * 0.38f);
        p.lineTo(cx - hs * 0.66f, cy + hs * 0.38f);
        p.close();
        c.drawPath(p, u.f);
        c.drawRoundRect(cx - hs * 0.45f, cy + hs * 0.30f, cx + hs * 0.45f, cy + hs * 0.92f,
                hs * 0.08f, hs * 0.08f, u.f);
        u.f.setColor(Ui.ORANGE);
        c.drawRoundRect(cx - hs * 0.14f, cy + hs * 0.55f, cx + hs * 0.14f, cy + hs * 0.92f,
                hs * 0.05f, hs * 0.05f, u.f);
    }

    /** 桌面「回收站」 */
    static void trash(Canvas c, Ui u, float cx, float cy, float size) {
        float w = size * 0.64f, h = size * 0.72f;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFE4E7EB);
        // 提手
        c.drawRoundRect(cx - w * 0.22f, cy - h * 0.5f - size * 0.22f, cx + w * 0.22f, cy - h * 0.5f - size * 0.08f,
                size * 0.06f, size * 0.06f, u.f);
        // 盖子
        c.drawRoundRect(cx - w * 0.62f, cy - h * 0.5f - size * 0.09f, cx + w * 0.62f, cy - h * 0.5f + size * 0.08f,
                size * 0.06f, size * 0.06f, u.f);
        // 桶身
        Path p = u.path;
        p.reset();
        p.moveTo(cx - w * 0.46f, cy - h * 0.34f);
        p.lineTo(cx + w * 0.46f, cy - h * 0.34f);
        p.lineTo(cx + w * 0.34f, cy + h * 0.5f);
        p.lineTo(cx - w * 0.34f, cy + h * 0.5f);
        p.close();
        u.f.setColor(0xFFCBD0D6);
        c.drawPath(p, u.f);
        // 竖条
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(size * 0.05f);
        u.s.setColor(0xFF7C8794);
        c.drawLine(cx - w * 0.15f, cy - h * 0.2f, cx - w * 0.11f, cy + h * 0.3f, u.s);
        c.drawLine(cx + w * 0.15f, cy - h * 0.2f, cx + w * 0.11f, cy + h * 0.3f, u.s);
    }

    static void keyboard(Canvas c, Ui u, float cx, float cy, float size, int color) {
        float w = size, h = size * 0.74f, l = cx - w / 2f, tp = cy - h / 2f, r = size * 0.16f;
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(Math.max(1.4f, size * 0.085f));
        u.s.setColor(color);
        c.drawRoundRect(l, tp, l + w, tp + h, r, r, u.s);
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(color);
        float kw = size * 0.10f, kh = size * 0.08f, gx = size * 0.17f;
        for (int row = 0; row < 2; row++) {
            float ry = cy - size * 0.12f + row * size * 0.16f;
            for (int col = -1; col <= 1; col++) {
                c.drawRoundRect(cx + col * gx - kw / 2f, ry - kh / 2f, cx + col * gx + kw / 2f, ry + kh / 2f,
                        kw * 0.3f, kw * 0.3f, u.f);
            }
        }
        c.drawRoundRect(cx - size * 0.25f, cy + size * 0.17f, cx + size * 0.25f, cy + size * 0.24f,
                size * 0.04f, size * 0.04f, u.f);
    }

    static void wifi(Canvas c, Ui u, float cx, float cy, float size, int color) {
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(size * 0.105f);
        u.s.setColor(color);
        float cy2 = cy + size * 0.26f;
        RectF rf = u.rf;
        for (int i = 2; i >= 0; i--) {
            float r = size * (0.26f + 0.21f * i);
            rf.set(cx - r, cy2 - r, cx + r, cy2 + r);
            c.drawArc(rf, -132, 84, false, u.s);
        }
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(color);
        c.drawCircle(cx, cy2, size * 0.075f, u.f);
    }

    static void volume(Canvas c, Ui u, float cx, float cy, float size, int color) {
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(color);
        Path p = u.path;
        p.reset();
        p.moveTo(cx - size * 0.44f, cy - size * 0.16f);
        p.lineTo(cx - size * 0.20f, cy - size * 0.16f);
        p.lineTo(cx + size * 0.06f, cy - size * 0.42f);
        p.lineTo(cx + size * 0.06f, cy + size * 0.42f);
        p.lineTo(cx - size * 0.20f, cy + size * 0.16f);
        p.lineTo(cx - size * 0.44f, cy + size * 0.16f);
        p.close();
        c.drawPath(p, u.f);
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(size * 0.09f);
        u.s.setColor(color);
        RectF rf = u.rf;
        rf.set(cx - size * 0.12f, cy - size * 0.28f, cx + size * 0.40f, cy + size * 0.28f);
        c.drawArc(rf, -50, 100, false, u.s);
    }

    static void battery(Canvas c, Ui u, float cx, float cy, float size, int color, int pct) {
        float w = size * 1.35f, h = size * 0.66f, l = cx - w / 2f, tp = cy - h / 2f, r = size * 0.16f;
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(Math.max(1.2f, size * 0.09f));
        u.s.setColor(color);
        c.drawRoundRect(l, tp, l + w - size * 0.14f, tp + h, r, r, u.s);
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(color);
        c.drawRoundRect(l + w - size * 0.11f, cy - h * 0.18f, l + w, cy + h * 0.18f, r * 0.6f, r * 0.6f, u.f);
        float inner = w - size * 0.36f;
        float fill = inner * Ui.clamp(pct / 100f, 0.06f, 1f);
        c.drawRoundRect(l + size * 0.10f, tp + size * 0.115f, l + size * 0.10f + fill, tp + h - size * 0.115f,
                r * 0.55f, r * 0.55f, u.f);
    }
}
