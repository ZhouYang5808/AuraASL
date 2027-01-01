package com.auraasl.preview;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.MotionEvent;

import com.AuraASL.desktop.DesktopView;
import com.AuraASL.desktop.KeyboardLayout;
import com.AuraASL.desktop.ExternalInput;

import java.util.ArrayList;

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
    static float rawD = 3f; // 传给 Context 的系统密度；DesktopView 内部再乘全局缩放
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

    /** 分体键盘：点 Ctrl 锁存，再点 V = Ctrl+V（粘贴手机剪贴板） */
    static void tapCtrlV(DesktopView v, KeyboardLayout kl) {
        KeyboardLayout.Key ctrl = null, vk = null;
        for (KeyboardLayout.Key k : kl.keys) {
            if (k.action == KeyboardLayout.ACT_CTRL) ctrl = k;
            if (k.action == KeyboardLayout.ACT_CHAR && k.ch == 'v') vk = k;
        }
        if (ctrl == null || vk == null) throw new IllegalStateException("键盘缺少 Ctrl 或 V");
        tap(v, ctrl.x + ctrl.w / 2f, ctrl.y + ctrl.h / 2f);
        tap(v, vk.x + vk.w / 2f, vk.y + vk.h / 2f);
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
        rawD = density;
        d = density * DesktopView.uiScale(); // 与 DesktopView 内部一致的“界面密度”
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
        DesktopView v = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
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
        float cellW = Math.min(112f * d, (W - 64f * d) / 6f);
        float startX = (W - 6 * cellW) / 2f;   // 概览 6 个应用居中（旧版按 5 个居中会点偏到设置）
        float cy = H * 0.45f;
        tap(v, startX + 2 * cellW + cellW / 2f, cy);
        render(v, W, H, new File(dir, "09-editor.png"));

        // 编辑器里用分体键盘打字
        tap(v, btnCx, btnCy);
        type(v, kl, "hello auraasl\n");
        render(v, W, H, new File(dir, "10-editor-typed.png"));

        // ---------- 2340x1080 @2.75x ----------
        setupGeometry(2.75f, 2340, 1080);
        DesktopView v2 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v2.shimResize(W, H);
        tap(v2, btnCx, btnCy);
        render(v2, W, H, new File(dir, "11-2340x1080-kb.png"));

        // ---------- 新交互：长按拖动桌面图标 ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView v3 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v3.shimResize(W, H);
        float iconCx = 10f * d + 56f * d + 36f * d;
        float iconCy = topBarH + 28f * d;
        longPressDrag(v3, iconCx, iconCy, iconCx + 360f, iconCy + 300f);
        render(v3, W, H, new File(dir, "12-icon-dragged.png"));

        // ---------- 新交互：双指滚轮（终端历史） ----------
        DesktopView v4 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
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
        Context ctx5 = new Context(rawD);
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
        DesktopView v6 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), () -> fs6);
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
        DesktopView v7 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v7.shimResize(W, H);
        tap(v7, dockCx, dockTop + 6f * d + 0f * pitch + pitch / 2f);
        tap(v7, fwx + fpad + 3f * fcw + fcw / 2f, fgridTop + fch + fch / 2f);
        render(v7, W, H, new File(dir, "24-files-share.png"));

        // 主目录 → 上一级 → 根文件系统 /
        DesktopView v8 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v8.shimResize(W, H);
        tap(v8, dockCx, dockTop + 6f * d + 0f * pitch + pitch / 2f);
        tap(v8, fwx + fpad + fcw / 2f, fgridTop + fch / 2f); // 「上一级」第 0 项
        render(v8, W, H, new File(dir, "25-files-rootfs.png"));

        // ---------- 1.4 显示服务：外部客户程序窗口（像素帧 / 文本网格 / 输入回传 / 关闭） ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView v9 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v9.shimResize(W, H);
        final ArrayList<String> events = new ArrayList<>();
        ExternalInput sink = new ExternalInput() {
            @Override public void onInput(int windowId, int type, int x, int y, String text) {
                events.add("in#" + windowId + " t" + type + " (" + x + "," + y + ")" + (text.isEmpty() ? "" : " [" + text + "]"));
            }
            @Override public void onClosed(int windowId) { events.add("closed#" + windowId); }
        };
        // 模拟 VS Code 风格的一帧 800x520 像素画面（真实客户端会推自己的 RGBA 帧）
        int cw9 = 800, ch9 = 520;
        int id9 = v9.extCreateWindow("code", "Visual Studio Code — 外部窗口演示", cw9, ch9, 1, sink);
        v9.extSetPixels(id9, cw9, ch9, fakeCodeFrame(cw9, ch9));
        render(v9, W, H, new File(dir, "26-external-pixels.png"));

        // 窗口几何（与 DeskWindows.createClientWindow 的像素窗口算法一致），点内容中心 = 指针按下 + 抬起
        float[] g9 = pixelWindowGeom(cw9, ch9);
        float wl9 = g9[0], wt9 = g9[1], ww9 = g9[2], wh9 = g9[3];
        float hh9 = 36f * d;
        float c9x = wl9 + ww9 / 2f, c9y = wt9 + hh9 + (wh9 - hh9) / 2f;
        tap(v9, c9x, c9y);
        System.out.println("external pixel tap -> " + events);
        // 拖动标题栏移动外部窗口
        drag(v9, wl9 + ww9 / 2f, wt9 + 18f * d, wl9 + ww9 / 2f - 180f, wt9 + 18f * d + 46f);
        render(v9, W, H, new File(dir, "27-external-pixels-dragged.png"));
        System.out.println("external pixel drag -> " + events);

        // 文本网格窗口（62x13），外部程序推送整块文本
        DesktopView v10 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v10.shimResize(W, H);
        final ArrayList<String> events10 = new ArrayList<>();
        ExternalInput sink10 = new ExternalInput() {
            @Override public void onInput(int windowId, int type, int x, int y, String text) {
                events10.add("in#" + windowId + " t" + type + " (" + x + "," + y + ")" + (text.isEmpty() ? "" : " [" + text + "]"));
            }
            @Override public void onClosed(int windowId) { events10.add("closed#" + windowId); }
        };
        int id10 = v10.extCreateWindow("demo-text", "AuraASL 显示协议演示（文本窗口）", 62, 13, 0, sink10);
        v10.extSetText(id10, fakeServiceText());
        render(v10, W, H, new File(dir, "28-external-text.png"));
        float[] g10 = textWindowGeom(62, 13);
        tap(v10, g10[0] + g10[2] / 2f, g10[1] + 36f * d + (g10[3] - 36f * d) / 2f);
        System.out.println("external text tap -> " + events10);
        // 点窗口关闭按钮 → 桌面清掉窗口并回调 onClosed
        float closeX = g10[0] + g10[2] - 10f * d - 11f * d;
        float closeY = g10[1] + 18f * d;
        tap(v10, closeX, closeY);
        render(v10, W, H, new File(dir, "29-external-closed.png"));
        System.out.println("external text close -> " + events10);

        // ---------- 1.7 桌面内嵌浏览器（Chrome 风格窗口，真实 WebView 由 BrowserWindow 提供） ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView b1 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        b1.shimResize(W, H);
        renderBrowser(b1, 0, new File(dir, "30-browser-start.png"));
        renderBrowser(b1, 1, new File(dir, "31-browser-example.png"));
        renderBrowser(b1, 2, new File(dir, "32-browser-extensions.png"));
        renderBrowser(b1, 3, new File(dir, "33-browser-rules.png"));
        renderBrowser(b1, 4, new File(dir, "34-browser-address.png"));

        // 键盘展开：窗口压缩到分体键盘上方（紧凑顶栏，标签栏 + 工具栏缩小）
        DesktopView b2 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        b2.shimResize(W, H);
        tap(b2, btnCx, btnCy);
        KeyboardLayout kl2 = KeyboardLayout.build();
        kl2.compute(W, H, topBarH, d);
        renderBrowserKeyboard(b2, kl2.panelY(), new File(dir, "35-browser-keyboard.png"));

        // ---------- 1.14 .deb 打开方式（自绘弹窗 + 架构检测 / arm64 引导） ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView v11 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v11.shimResize(W, H);
        tap(v11, dockCx, dockTop + 6f * d + 0f * pitch + pitch / 2f);         // 打开「文件」
        tap(v11, fwx + fpad + 3f * fcw + fcw / 2f, fgridTop + fch + fch / 2f); // 共享文件夹
        tap(v11, fwx + fpad + 1f * fcw + fcw / 2f, fgridTop + fch / 2f);       // Download 目录
        render(v11, W, H, new File(dir, "36-shared-download.png"));

        // 架构一致（amd64 预览机）：普通「打开方式」→ 终端安装 / 文本编辑器 / 取消
        com.AuraASL.desktop.DebPackage.overrideHostArchForPreview("amd64");
        tap(v11, fwx + fpad + 2f * fcw + fcw / 2f, fgridTop + fch / 2f);       // code_..._amd64.deb
        pump(v11);
        render(v11, W, H, new File(dir, "37-deb-open-compatible.png"));
        tap(v11, W * 0.06f, H * 0.5f);                                         // 点弹窗外遮罩关闭
        render(v11, W, H, new File(dir, "38-deb-dialog-dismissed.png"));

        // 手机真实架构（arm64）：amd64 包判为不兼容 → 引导下载 arm64 版本
        com.AuraASL.desktop.DebPackage.overrideHostArchForPreview("arm64");
        tap(v11, fwx + fpad + 2f * fcw + fcw / 2f, fgridTop + fch / 2f);
        pump(v11);
        render(v11, W, H, new File(dir, "39-deb-open-foreign.png"));
        com.AuraASL.desktop.DebPackage.overrideHostArchForPreview(null);

        // ---------- 1.16 终端单指上下滑：查看更早的输出（不必再用双指） ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView v12 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v12.shimResize(W, H);
        tap(v12, dockCx, dockTop + 6f * d + 1f * pitch + pitch / 2f); // 打开终端
        tap(v12, btnCx, btnCy);
        type(v12, kl, "help\n");
        tap(v12, btnCx, btnCy);                                       // 收起键盘
        render(v12, W, H, new File(dir, "40-terminal-bottom.png"));
        // 单指在终端内容区向下滑 → 往前翻看历史输出（上一行）
        drag(v12, W / 2f, 620f, W / 2f, 890f);
        render(v12, W, H, new File(dir, "41-terminal-swipe-up-history.png"));
        // 再单指向上滑 → 回到最新输出（底部）
        drag(v12, W / 2f, 890f, W / 2f, 300f);
        render(v12, W, H, new File(dir, "42-terminal-swipe-back-bottom.png"));

        // ---------- 1.17 手机剪贴板 Ctrl+V 粘贴（终端 / 编辑器） ----------
        setupGeometry(3f, 2400, 1080);
        Context ctx13 = new Context(rawD);
        DesktopView v13 = new DesktopView(ctx13, FakeTerminalBackend.factory(), FakeFileService.factory());
        v13.shimResize(W, H);
        tap(v13, dockCx, dockTop + 6f * d + 1f * pitch + pitch / 2f); // 打开终端
        tap(v13, btnCx, btnCy);                                      // 分体键盘
        kl.compute(W, H, topBarH, d);
        ctx13.shimClipboard().shimSetText("echo 粘贴自手机剪贴板 OK");
        tapCtrlV(v13, kl);
        render(v13, W, H, new File(dir, "43-terminal-paste.png"));

        // 编辑器窗口：Ctrl+V 插入剪贴板文本（含换行）
        DesktopView v14 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v14.shimResize(W, H);
        tap(v14, 150f, topBarH / 2f);                                 // 活动（概览）
        tap(v14, startX + 2 * cellW + cellW / 2f, cy);               // 概览里点文本编辑器
        tap(v14, btnCx, btnCy);                                      // 分体键盘
        kl.compute(W, H, topBarH, d);
        ((android.content.ClipboardManager) v14.getContext()
                .getSystemService(android.content.Context.CLIPBOARD_SERVICE))
                .shimSetText("第一行 from clipboard\n第二行 Ctrl+V");
        tapCtrlV(v14, kl);
        render(v14, W, H, new File(dir, "44-editor-paste.png"));

        // ---------- 1.19 卡住自动诊断：安装命令静默 20 秒 → 核心现场直接打在终端上 ----------
        setupGeometry(3f, 2400, 1080);
        DesktopView v15 = new DesktopView(new Context(rawD), FakeTerminalBackend.factory(), FakeFileService.factory());
        v15.shimResize(W, H);
        tap(v15, dockCx, dockTop + 6f * d + 1f * pitch + pitch / 2f); // 打开终端
        pump(v15);                                                   // 先画一帧让会话建起来
        v15.shimStallDiag();
        render(v15, W, H, new File(dir, "45-terminal-stall-diag.png"));

        System.out.println("preview done");
    }

    static void renderBrowser(DesktopView v, int variant, File out) throws Exception {
        Bitmap bm = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        v.shimDraw(c);
        v.shimDraw(c);
        float left = (10f + 56f + 8f) * d;
        float availW = W - left - 8f * d;
        float top = topBarH + 4f * d;
        float availH = H - top - 8f * d;
        float ww = Math.min(availW, Math.max(320f * d, Math.min(740f * d, availW - 24f * d)));
        float wh = Math.min(availH, Math.max(190f * d, availH - 6f * d));
        float wx = left + (availW - ww) / 2f;
        float wy = top + Math.max(0, (availH - wh) / 2f);
        com.AuraASL.desktop.BrowserPreview.draw(c, wx, wy, ww, wh, d, variant);
        ImageIO.write(bm.img, "png", out);
        System.out.println("wrote " + out);
    }

    static void renderBrowserKeyboard(DesktopView v, float panelTop, File out) throws Exception {
        Bitmap bm = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        v.shimDraw(c);
        v.shimDraw(c);
        float left = (10f + 56f + 8f) * d;
        float wx = left;
        float wy = topBarH + 4f * d;
        float ww = W - left - 8f * d;
        float wh = Math.max(70f * d, panelTop - 4f * d - wy);
        com.AuraASL.desktop.BrowserPreview.draw(c, wx, wy, ww, wh, d, 1);
        ImageIO.write(bm.img, "png", out);
        System.out.println("wrote " + out);
    }

    /** 与 DeskWindows.createClientWindow(PIXELS) 相同几何：{x, y, w, h} */
    static float[] pixelWindowGeom(int cw, int ch) {
        float maxW = W * 0.80f;
        float maxH = Math.max(120f * d, (H - topBarH - 44f * d) * 0.80f);
        float sc = Math.min(maxW / cw, maxH / ch);
        if (sc <= 0f) sc = 0.1f;
        float ww = Math.max(180f * d, cw * sc);
        float wh = 36f * d + Math.max(90f * d, ch * sc);
        float cx = W / 2f, cy = topBarH + (H - topBarH) / 2f;
        return new float[]{cx - ww / 2f, cy - wh / 2f, ww, wh};
    }

    static float[] textWindowGeom(int cols, int rows) {
        float cellW = 12f * d * 0.61f, cellH = 16f * d, pad = 12f * d;
        float ww = Math.max(240f * d, Math.min(W * 0.86f, cols * cellW + 2f * pad));
        float wh = 36f * d + Math.max(90f * d, Math.min(H * 0.66f, rows * cellH + 2f * pad));
        float cx = W / 2f, cy = topBarH + (H - topBarH) / 2f;
        return new float[]{cx - ww / 2f, cy - wh / 2f, ww, wh};
    }

    /** 画一帧假的「VS Code 风格」像素画面，转成 RGBA_8888 字节序（R,G,B,A） */
    static byte[] fakeCodeFrame(int w, int h) {
        java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = bi.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        java.awt.Color bg = new java.awt.Color(0x1e1e1e);
        g.setColor(bg); g.fillRect(0, 0, w, h);
        // 标题栏
        g.setColor(new java.awt.Color(0x323233)); g.fillRect(0, 0, w, 30);
        g.setColor(new java.awt.Color(0xe95420));
        g.fillOval(12, 9, 12, 12);
        g.setColor(new java.awt.Color(0x3c3c3c));
        g.fillRoundRect(38, 6, 260, 18, 9, 9);
        g.setColor(new java.awt.Color(0xcccccc));
        g.setFont(new java.awt.Font("Noto Sans CJK SC", java.awt.Font.PLAIN, 11));
        g.drawString("Visual Studio Code  ·  auraasl-phone  ·  窗口协议 v1", 46, 19);
        // 菜单
        g.setColor(new java.awt.Color(0xcccccc));
        g.drawString("文件  编辑  选择  查看  转到  运行  终端  帮助", 330, 19);
        // 活动栏
        g.setColor(new java.awt.Color(0x333333)); g.fillRect(0, 30, 44, h - 30 - 24);
        g.setColor(new java.awt.Color(0x858585));
        for (int i = 0; i < 4; i++) g.fillRoundRect(13, 46 + i * 42, 18, 18, 4, 4);
        g.setColor(new java.awt.Color(0xe95420)); g.fillRect(0, 46, 2, 18);
        // 侧边栏
        g.setColor(new java.awt.Color(0x252526)); g.fillRect(44, 30, 186, h - 30 - 24);
        g.setColor(new java.awt.Color(0xbbbbbb));
        g.setFont(new java.awt.Font("Noto Sans CJK SC", java.awt.Font.BOLD, 11));
        g.drawString("资源管理器", 56, 48);
        g.setColor(new java.awt.Color(0x8a8a8a));
        g.setFont(new java.awt.Font("Noto Sans CJK SC", java.awt.Font.PLAIN, 11));
        g.drawString("AURAASL", 56, 72);
        String[] tree = {"v Desktop", "  v aura-display", "      main.py", "      protocol.md", "v Documents", "      notes.md", "> Downloads", "> 共享文件夹"};
        for (int i = 0; i < tree.length; i++) {
            if (i == 2) { g.setColor(new java.awt.Color(0x37373d)); g.fillRect(44, 84 + i * 24, 186, 22); }
            g.setColor(i == 2 ? new java.awt.Color(0xffffff) : new java.awt.Color(0xcccccc));
            g.drawString(tree[i], 58, 99 + i * 24);
        }
        // 标签栏 / 编辑区
        int ex = 230, ew = w - ex - 58;
        g.setColor(new java.awt.Color(0x2d2d2d)); g.fillRect(ex, 30, ew, 30);
        g.setColor(new java.awt.Color(0x1e1e1e)); g.fillRect(ex, 30, 150, 30);
        g.setColor(new java.awt.Color(0x007acc)); g.fillRect(ex, 58, 150, 2);
        g.setColor(new java.awt.Color(0xffffff));
        g.drawString("main.py", ex + 14, 49);
        g.setColor(new java.awt.Color(0x3c3c3c)); g.fillRect(ex + 150, 30, 1, 30);
        g.setColor(new java.awt.Color(0x858585));
        g.drawString("aura-display  ›  main.py  ›  ...", ex + 12, 78);
        String[] code = {
                "from aura_display import AuraDisplay",
                "",
                "d = AuraDisplay.connect()",
                "win = d.create_pixels('AuraASL Demo', 960, 600)",
                "fb = Framebuffer(960, 600)",
                "fb.fill('#1e1e1e')",
                "fb.text(24, 48, 'Hello from the guest', '#e95420')",
                "d.set_pixels(win, fb)",
                "",
                "for ev in d.events():",
                "    if ev.type == 'key' and ev.key == 'Ctrl+Q':",
                "        d.close(win)",
        };
        int[] kw = null;
        g.setFont(new java.awt.Font("Noto Sans Mono CJK SC", java.awt.Font.PLAIN, 12));
        for (int i = 0; i < code.length; i++) {
            int y = 108 + i * 22;
            g.setColor(new java.awt.Color(0x858585));
            g.drawString(String.format("%2d", i + 1), ex + 10, y);
            String line = code[i];
            int x = ex + 38;
            // 简单着色：关键字橙 / 字符串绿 / 标识符浅蓝 / 其余灰白
            String[] parts = line.split("(?<=\\b)|(?=\\b)");
            for (String p : parts) {
                int col = 0xd4d4d4;
                if (p.matches("\\b(import|from|for|if|in|and|def|return)\\b")) col = 0xc586c0;
                else if (p.startsWith("'")) col = 0xce9178;
                else if (p.matches("\\b(s|x|y|fb|d|ev|type|key)\\b")) col = 0x9cdcfe;
                else if (p.matches("\\b(true|True|False)\\b")) col = 0x569cd6;
                g.setColor(new java.awt.Color(col));
                g.drawString(p, x, y);
                x += g.getFontMetrics().stringWidth(p);
            }
        }
        // 右侧 minimap 细条
        g.setColor(new java.awt.Color(0x1e1e1e)); g.fillRect(w - 58, 62, 58, h - 62 - 24);
        g.setColor(new java.awt.Color(0x33373d));
        for (int i = 0; i < 9; i++) {
            g.fillRect(w - 50, 74 + i * 14, 24 + (i * 7 % 18), 4);
        }
        // 状态栏
        g.setColor(new java.awt.Color(0x007acc)); g.fillRect(0, h - 24, w, 24);
        g.setColor(java.awt.Color.WHITE);
        g.setFont(new java.awt.Font("Noto Sans CJK SC", java.awt.Font.PLAIN, 11));
        g.drawString("main  UTF-8  Python 3.11     auraasl-phone", 12, h - 8);
        g.drawString("Ln 7, Col 1   Spaces: 4", w - 150, h - 8);
        g.dispose();
        int[] argb = bi.getRGB(0, 0, w, h, null, 0, w);
        byte[] out = new byte[w * h * 4];
        for (int i = 0, j = 0; i < argb.length; i++, j += 4) {
            int c = argb[i];
            out[j] = (byte) ((c >> 16) & 0xFF);
            out[j + 1] = (byte) ((c >> 8) & 0xFF);
            out[j + 2] = (byte) (c & 0xFF);
            out[j + 3] = (byte) ((c >>> 24) & 0xFF);
        }
        return out;
    }

    static String fakeServiceText() {
        return "AuraASL Display Service 1.34  ·  本地窗口协议（文本网格模式）\n"
                + "client=demo-text   window=62x13   desktop=com.AuraASL.desktop\n"
                + "+------------------------------------------------------------+\n"
                + "|  rootfs 里的程序 -> 核心 127.0.0.1:端口 -> 桌面本地渲染      |\n"
                + "|  协议: HELLO / CREATE TEXT|PIXELS / TEXT / PIXELS / TITLE    |\n"
                + "+------------------------------------------------------------+\n"
                + "  [OK] 显示服务已注册，核心已开放窗口接口\n"
                + "  [OK] 该窗口由外部程序创建，桌面只负责渲染与输入回传\n"
                + "  [OK] 点按本窗口会向客户程序回传指针坐标（字符格）\n"
                + "  提示: python3 /usr/local/bin/aura_display.py --demo\n";
    }
}
