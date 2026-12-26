package com.AuraASL.desktop;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;

/**
 * Ubuntu 风格的茄子紫壁纸（每次尺寸变化渲染一次到 Bitmap）：
 * 斜向深紫渐变 + 右下橙色光晕 + 右侧同心圆环（Circle of Friends 的意象）。
 */
final class Wallpaper {
    private Wallpaper() {}

    static Bitmap render(int w, int h, float d) {
        Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        // 底色：茄子紫斜向渐变
        p.setShader(new LinearGradient(0, 0, w, h,
                new int[]{0xFF4E1238, 0xFF35102A, 0xFF230B1C, 0xFF160612},
                new float[]{0f, 0.42f, 0.78f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);

        // 左上冷紫柔光
        p.setShader(new RadialGradient(w * 0.12f, h * 0.05f, Math.max(w, h) * 0.62f,
                new int[]{0x66B0407A, 0x22913A72, 0x00000000}, new float[]{0f, 0.5f, 1f},
                Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);

        // 右下橙色光晕
        p.setShader(new RadialGradient(w * 0.80f, h * 0.96f, Math.max(w, h) * 0.58f,
                new int[]{0x73E95420, 0x40C43C1E, 0x00000000}, new float[]{0f, 0.45f, 1f},
                Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);

        // 同心圆环（右侧偏上）
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        float cx = w * 0.79f, cy = h * 0.40f;
        float[] radii = {h * 0.22f, h * 0.37f, h * 0.52f, h * 0.68f};
        float[] width = {3.2f * d, 2.4f * d, 1.8f * d, 1.2f * d};
        int[] alpha = {38, 30, 22, 14};
        for (int i = 0; i < radii.length; i++) {
            p.setStrokeWidth(width[i]);
            p.setColor((alpha[i] << 24) | 0xFFFFFF);
            c.drawCircle(cx, cy, radii[i], p);
        }

        // 左上角淡淡的斜向高光带
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x0AFFFFFF);
        android.graphics.Path band = new android.graphics.Path();
        band.moveTo(-w * 0.1f, h * 0.62f);
        band.lineTo(w * 0.55f, -h * 0.1f);
        band.lineTo(w * 0.72f, -h * 0.1f);
        band.lineTo(-w * 0.1f, h * 0.86f);
        band.close();
        c.drawPath(band, p);
        return bm;
    }
}
