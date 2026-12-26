package com.auraasl.preview;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.MotionEvent;

import com.AuraASL.desktop.DesktopView;
import com.AuraASL.desktop.KeyboardLayout;

import java.io.File;
import javax.imageio.ImageIO;

/**
 * 宿主端“截图机”：直接驱动真实的 DesktopView（不依赖模拟器），
 * 输出各交互状态下的 PNG，用来核对布局 / 配色 / 键盘几何。
 *
 * 用法：java -Djava.awt.headless=true -cp ... com.auraasl.preview.PreviewMain <outDir>
 */
public final class PreviewMain {
    static float d = 3f;
    static int W = 2400, H = 1080;
    static float topBarH, btnCx, btnCy, dockCx;

    static void render(DesktopView v, int w, int h, File out) throws Exception {
        Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        v.shimDraw(c);
        // 再画一帧：首帧可能刚打开会话 / 状态变化，和真机上 invalidate 后的稳定画面一致
        v.shimDraw(c);
        ImageIO.write(bm.img, "png", out);
        System.out.println("wrote " + out + " (" + w + "x" + h + ")");
    }

    static void tap(DesktopView v, float x, float y) {
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_DOWN, x, y));
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_UP, x, y));
    }

    static void drag(DesktopView v, float x0, float y0, float x1, float y1) {
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_DOWN, x0, y0));
        int steps = 10;
        for (int i = 1; i <= steps; i++) {
            float t = i / (float) steps;
            v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * t, y0 + (y1 - y0) * t));
        }
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_UP, x1, y1));
    }

    static void longPressDrag(DesktopView v, float x0, float y0, float x1, float y1) throws Exception {
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_DOWN, x0, y0));
        Thread.sleep(480);
        v.shimRunPending(); // 触发长按回调：图标拿起
        int steps = 12;
        for (int i = 1; i <= steps; i++) {
            float t = i / (float) steps;
            v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * t, y0 + (y1 - y0) * t));
        }
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_UP, x1, y1));
    }

    /** 双指上下滑：x1/x2 两根手指的横向位置，yStart -> yEnd 平均纵向位移 */
    static void twoFingerScroll(DesktopView v, float x1, float x2, float yStart, float yEnd) {
        int[] ids = {0, 1};
        float[] xs = {x1, x2};
        float[] ys = {yStart, yStart};
        v.onTouchEvent(MotionEvent.obtainMulti(MotionEvent.ACTION_DOWN, 0, ids, xs, ys));
        v.onTouchEvent(MotionEvent.obtainMulti(MotionEvent.ACTION_POINTER_DOWN, 1, ids, xs, ys));
        int steps = 12;
        for (int i = 1; i <= steps; i++) {
            float y = yStart + (yEnd - yStart) * i / steps;
            float[] yy = {y, y};
            v.onTouchEvent(MotionEvent.obtainMulti(MotionEvent.ACTION_MOVE, 0, ids, xs, yy));
        }
        float[] yy = {yEnd, yEnd};
        v.onTouchEvent(MotionEvent.obtainMulti(MotionEvent.ACTION_POINTER_UP, 1, ids, xs, yy));
        v.onTouchEvent(MotionEvent.obtainMulti(MotionEvent.ACTION_UP, 0, new int[]{0}, new float[]{x1}, new float[]{yEnd}));
    }

    static KeyboardLayout.Key keyFor(KeyboardLayout kl, char ch) {
        for (KeyboardLayout.Key k : kl.keys) {
            if (k.action == KeyboardLayout.ACT_CHAR && k.ch == ch) return k;
            if (ch == '\n' && k.action == KeyboardLayout.ACT_ENTER) return k;
            if (ch == ' ' && k.action == KeyboardLayout.ACT_SPACE) return k;
        }
        throw new IllegalArgumentException("no key for [" + ch + "]");
    }

    static void type(DesktopView v, KeyboardLayout kl, String s) {
        for (char ch : s.toCharArray()) {
            KeyboardLayout.Key k = keyFor(kl, ch);
            tap(v, k.x + k.w / 2f, k.y + k.h / 2f);
        }
    }

    static void setupGeometry(float density, int w, int h) {
        d = density;
        W = w;
        H = h;
        topBarH = Math.min(40f * d, Math.max(30f * d, H * 0.105f));
        float btnH = Math.min(28f * d, topBarH - 8f * d);
        btnCx = W - 8f * d - 78f * d / 2f;
        btnCy = topBarH / 2f;
        dockCx = 10f * d + 56f * d / 2f;
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args.length > 0 ? args[0] : "/tmp/prev");
        dir.mkdirs();

        // ---------- 2400x1080 @3x（800x360dp） ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView v = new DesktopView(new Context(d), FakeTerminalBackend.factory());
        v.shimResize(W, H);
        render(v, W, H, new File(dir, "01-desktop.png"));

        // 打开终端（Dock 第 2 项）
        float dockTop = topBarH + 8f * d;
        float pitch = Math.min(46f * d, Math.max(28f * d, (H - dockTop - 10f * d - 12f * d) / 6f));
        tap(v, dockCx, dockTop + 6f * d + 1f * pitch + pitch / 2f);
        render(v, W, H, new File(dir, "02-terminal.png"));

        // 按右上角按钮：分体键盘滑出
        tap(v, btnCx, btnCy);
        render(v, W, H, new File(dir, "03-keyboard.png"));

        KeyboardLayout kl = KeyboardLayout.build();
        kl.compute(W, H, topBarH, d);

        // 用分体键盘敲命令
        type(v, kl, "uname\n");
        render(v, W, H, new File(dir, "04-typed.png"));
        type(v, kl, "ls\n");
        render(v, W, H, new File(dir, "05-more.png"));

        // 再按一次收起，回到鼠标桌面
        tap(v, btnCx, btnCy);
        render(v, W, H, new File(dir, "06-closed.png"));

        // 拖动窗口标题栏
        float wx = W / 2f, wy = topBarH + 30f * d; // 落在终端窗口标题栏中部
        drag(v, wx, wy, wx - 260f, wy + 60f);
        render(v, W, H, new File(dir, "07-dragged.png"));

        // 概览（活动）
        tap(v, 150f, topBarH / 2f);
        render(v, W, H, new File(dir, "08-overview.png"));

        // 概览里点文本编辑器
        float cellW = Math.min(112f * d, (W - 64f * d) / 5f);
        float startX = (W - 5 * cellW) / 2f;
        float cy = H * 0.45f;
        tap(v, startX + 2 * cellW + cellW / 2f, cy);
        render(v, W, H, new File(dir, "09-editor.png"));

        // 编辑器里用分体键盘打字
        tap(v, btnCx, btnCy);
        type(v, kl, "hello auraasl\n");
        render(v, W, H, new File(dir, "10-editor-typed.png"));

        // ---------- 2340x1080 @2.75x ----------
        setupGeometry(2.75f, 2340, 1080);
        DesktopView v2 = new DesktopView(new Context(d), FakeTerminalBackend.factory());
        v2.shimResize(W, H);
        tap(v2, btnCx, btnCy);
        render(v2, W, H, new File(dir, "11-2340x1080-kb.png"));

        // ---------- 新交互：长按拖动桌面图标 ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView v3 = new DesktopView(new Context(d), FakeTerminalBackend.factory());
        v3.shimResize(W, H);
        float iconCx = 10f * d + 56f * d + 36f * d;
        float iconCy = topBarH + 28f * d;
        longPressDrag(v3, iconCx, iconCy, iconCx + 360f, iconCy + 300f);
        render(v3, W, H, new File(dir, "12-icon-dragged.png"));

        // ---------- 新交互：双指滚轮（终端历史） ----------
        DesktopView v4 = new DesktopView(new Context(d), FakeTerminalBackend.factory());
        v4.shimResize(W, H);
        tap(v4, dockCx, dockTop + 6f * d + 1f * pitch + pitch / 2f); // 打开终端
        tap(v4, btnCx, btnCy);                                        // 分体键盘
        type(v4, kl, "help\n");
        type(v4, kl, "help\n");
        tap(v4, btnCx, btnCy);                                        // 收起键盘
        render(v4, W, H, new File(dir, "13-terminal-filled.png"));
        twoFingerScroll(v4, W / 2f - 70f, W / 2f + 70f, 500f, 740f);
        render(v4, W, H, new File(dir, "14-terminal-scrolled.png"));

        System.out.println("preview done");
    }
}
