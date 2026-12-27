package com.auraasl.preview;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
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

    /** 只重绘不落盘：让视图按最新几何算一遍布局（长按选择前刷新命中所用的格子坐标） */
    static void pump(DesktopView v) {
        Bitmap bm = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        v.shimDraw(c);
        v.shimDraw(c);
    }

    static void longPress(DesktopView v, float x, float y) throws Exception {
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_DOWN, x, y));
        Thread.sleep(480);
        v.shimRunPending(); // 触发长按回调：选中终端词
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_UP, x, y));
    }

    static void longPressSelect(DesktopView v, float x0, float y0, float x1, float y1) throws Exception {
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_DOWN, x0, y0));
        Thread.sleep(480);
        v.shimRunPending(); // 长按选中词
        int steps = 12;
        for (int i = 1; i <= steps; i++) {
            float t = i / (float) steps;
            v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_MOVE,
                    x0 + (x1 - x0) * t, y0 + (y1 - y0) * t));
        }
        v.onTouchEvent(MotionEvent.obtain(MotionEvent.ACTION_UP, x1, y1));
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
        DesktopView v = new DesktopView(new Context(d), FakeTerminalBackend.factory(), FakeFileService.factory());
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
        DesktopView v2 = new DesktopView(new Context(d), FakeTerminalBackend.factory(), FakeFileService.factory());
        v2.shimResize(W, H);
        tap(v2, btnCx, btnCy);
        render(v2, W, H, new File(dir, "11-2340x1080-kb.png"));

        // ---------- 新交互：长按拖动桌面图标 ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView v3 = new DesktopView(new Context(d), FakeTerminalBackend.factory(), FakeFileService.factory());
        v3.shimResize(W, H);
        float iconCx = 10f * d + 56f * d + 36f * d;
        float iconCy = topBarH + 28f * d;
        longPressDrag(v3, iconCx, iconCy, iconCx + 360f, iconCy + 300f);
        render(v3, W, H, new File(dir, "12-icon-dragged.png"));

        // ---------- 新交互：双指滚轮（终端历史） ----------
        DesktopView v4 = new DesktopView(new Context(d), FakeTerminalBackend.factory(), FakeFileService.factory());
        v4.shimResize(W, H);
        tap(v4, dockCx, dockTop + 6f * d + 1f * pitch + pitch / 2f); // 打开终端
        tap(v4, btnCx, btnCy);                                        // 分体键盘
        type(v4, kl, "help\n");
        type(v4, kl, "help\n");
        tap(v4, btnCx, btnCy);                                        // 收起键盘
        render(v4, W, H, new File(dir, "13-terminal-filled.png"));
        twoFingerScroll(v4, W / 2f - 70f, W / 2f + 70f, 500f, 740f);
        render(v4, W, H, new File(dir, "14-terminal-scrolled.png"));

        // ---------- 新交互：长按选择终端文本 → 拖动扩展 → 复制 ----------
        setupGeometry(3f, 2400, 1080);
        Context ctx5 = new Context(d);
        DesktopView v5 = new DesktopView(ctx5, FakeTerminalBackend.factory(), FakeFileService.factory());
        v5.shimResize(W, H);
        tap(v5, dockCx, dockTop + 6f * d + 1f * pitch + pitch / 2f); // 打开终端
        tap(v5, btnCx, btnCy);                                         // 分体键盘
        type(v5, kl, "echo hello auraasl\n");
        tap(v5, btnCx, btnCy);                                         // 收起，恢复窗口几何
        pump(v5);

        // 复算终端窗口几何（第一个窗口，与 DeskWindows.open 一致）
        float ww5 = Math.min(W * 0.58f, 600f * d);
        float wh5 = Math.min(H * 0.72f, 430f * d);
        float areaL5 = 84f * d, areaT5 = topBarH + 8f * d, areaR5 = W - 12f * d, areaB5 = H - 12f * d;
        float cx5 = (areaL5 + areaR5) / 2f, cy5 = (areaT5 + areaB5) / 2f;
        float twx = cx5 - ww5 / 2f - 18f * d;
        float twy = cy5 - wh5 / 2f - 14f * d;
        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        tp.setTypeface(Typeface.MONOSPACE);
        tp.setTextSize(12.5f * d);
        Paint.FontMetrics tfm = tp.getFontMetrics();
        float cw5 = tp.measureText("M");
        float ch5 = (float) Math.ceil(tfm.descent - tfm.ascent + tfm.leading);
        float l5 = twx + 10f * d;
        float t5 = twy + 36f * d + 7f * d;

        // 长按第 1 行 "hello auraasl" 里的 "hello" → 选中整个词
        float hx = l5 + 2.5f * cw5, hy = t5 + 1.5f * ch5;
        longPress(v5, hx, hy);
        render(v5, W, H, new File(dir, "15-select-word.png"));

        // 再长按后拖到第 2 行提示符中段：选区跨行扩展
        float dx1 = l5 + 16.5f * cw5, dy1 = t5 + 2.5f * ch5;
        longPressSelect(v5, hx, hy, dx1, dy1);
        render(v5, W, H, new File(dir, "16-select-drag.png"));

        // 点操作条上的「复制」：选区整体复制到剪贴板，底部弹出提示
        Paint sp = new Paint(Paint.ANTI_ALIAS_FLAG);
        sp.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        sp.setTextSize(12.5f * d);
        String[] labels = {"复制", "全选", "取消"};
        float[] bw = new float[3];
        float total = 8f * d;
        for (int i = 0; i < 3; i++) {
            bw[i] = sp.measureText(labels[i]) + 26f * d;
            total += bw[i];
        }
        int cols5 = Math.max(10, (int) ((ww5 - 10f * d - 10f * d) / cw5));
        float anchorCx = l5 + (0 + (cols5 - 1) + 1) / 2f * cw5;
        float padX = 8f * d;
        float minX = twx + padX, maxX = twx + ww5 - padX - total;
        float bx = maxX >= minX ? Math.max(minX, Math.min(maxX, anchorCx - total / 2f)) : minX;
        float by = t5 + 3f * ch5 + 8f * d;
        float copyCx = bx + 4f * d + bw[0] / 2f;
        float copyCy = by + 17f * d;
        tap(v5, copyCx, copyCy);
        render(v5, W, H, new File(dir, "17-copied.png"));
        System.out.println("clipboard=[" + ctx5.shimClipboard().shimText() + "]");

        // 点「全选」→ 浮条移到选区上方；再点「复制」应拿到整段内容
        float allCx = bx + 4f * d + bw[0] + bw[1] / 2f;
        tap(v5, allCx, copyCy);
        render(v5, W, H, new File(dir, "18-select-all.png"));
        float bxAll = Math.max(minX, Math.min(maxX, l5 + cols5 / 2f * cw5 - total / 2f));
        float byAll = twy + 42f * d;
        float copyCx2 = bxAll + 4f * d + bw[0] / 2f;
        float cancelCx = bxAll + 4f * d + bw[0] + bw[1] + bw[2] / 2f;
        tap(v5, copyCx2, byAll + 17f * d);
        System.out.println("clipboard-all-len=" + ctx5.shimClipboard().shimText().length()
                + " text=[" + ctx5.shimClipboard().shimText() + "]");
        tap(v5, cancelCx, byAll + 17f * d);
        render(v5, W, H, new File(dir, "19-selection-cancelled.png"));

        // ---------- 新版「文件」：真实核心 rootfs 主目录 / 浏览 / 打开文本 / 保存 ----------
        setupGeometry(3f, 2400, 1080);
        FakeFileService fs6 = new FakeFileService();
        DesktopView v6 = new DesktopView(new Context(d), FakeTerminalBackend.factory(), () -> fs6);
        v6.shimResize(W, H);
        tap(v6, dockCx, dockTop + 6f * d + 0f * pitch + pitch / 2f); // 打开文件（Dock 第 1 项）
        render(v6, W, H, new File(dir, "20-files-home.png"));

        // 文件窗口（第一个窗口，cascade = -1）网格坐标
        float fww = Math.min(W * 0.58f, 600f * d);
        float fwh = Math.min(H * 0.72f, 430f * d);
        float fcx = ((84f * d) + (W - 12f * d)) / 2f;
        float fcy = ((topBarH + 8f * d) + (H - 12f * d)) / 2f;
        float fwx = fcx - fww / 2f - 18f * d;
        float fwy = fcy - fwh / 2f - 14f * d;
        float fpad = 14f * d;
        float fcw = (fww - 2f * fpad) / 4f;
        float fch = 84f * d;
        float fgridTop = fwy + 36f * d + 36f * d + 8f * d;
        // 主目录：第 0 项是「上一级」，Downloads 是第 4 项（第 0 行第 3 列）
        tap(v6, fwx + fpad + 3f * fcw + fcw / 2f, fgridTop + fch / 2f);
        render(v6, W, H, new File(dir, "21-files-downloads.png"));

        // Downloads 第 0 项是「上一级」，notes.txt 是第 2 项（第 0 行第 1 列）→ 文本编辑器打开
        tap(v6, fwx + fpad + 1f * fcw + fcw / 2f, fgridTop + fch / 2f);
        render(v6, W, H, new File(dir, "22-file-opened.png"));

        // 编辑器窗口（第二个窗口，cascade = 0）顶部的「保存」按钮
        float ewx = fcx - fww / 2f;
        float ewy = fcy - fwh / 2f;
        float saveCx = ewx + fww - 16f * d - 26f * d;
        float saveCy = ewy + 36f * d + 8f * d + 12f * d;
        tap(v6, saveCx, saveCy);
        render(v6, W, H, new File(dir, "23-file-saved.png"));
        System.out.println("saved path=[" + fs6.lastWritePath() + "] len=" + fs6.lastWriteText().length());

        // 共享文件夹（主目录第 8 项：第 1 行第 3 列）
        DesktopView v7 = new DesktopView(new Context(d), FakeTerminalBackend.factory(), FakeFileService.factory());
        v7.shimResize(W, H);
        tap(v7, dockCx, dockTop + 6f * d + 0f * pitch + pitch / 2f);
        tap(v7, fwx + fpad + 3f * fcw + fcw / 2f, fgridTop + fch + fch / 2f);
        render(v7, W, H, new File(dir, "24-files-share.png"));

        // 主目录 → 上一级 → 根文件系统 /
        DesktopView v8 = new DesktopView(new Context(d), FakeTerminalBackend.factory(), FakeFileService.factory());
        v8.shimResize(W, H);
        tap(v8, dockCx, dockTop + 6f * d + 0f * pitch + pitch / 2f);
        tap(v8, fwx + fpad + fcw / 2f, fgridTop + fch / 2f); // 「上一级」第 0 项
        render(v8, W, H, new File(dir, "25-files-rootfs.png"));

        System.out.println("preview done");
    }
}
