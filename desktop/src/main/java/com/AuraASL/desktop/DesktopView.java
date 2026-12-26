package com.AuraASL.desktop;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseBooleanArray;
import android.view.MotionEvent;
import android.view.View;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * AuraASL 桌面主视图：
 *  - 仿 Ubuntu 24.04 GNOME 横屏桌面：顶栏（活动 / 时钟 / 状态区 + 右上角「键盘」按钮）、左侧 Dock、桌面图标
 *  - 触控鼠标：单指拖动 = 移动光标，轻点 = 左键点击（点 Dock 开应用、拖标题栏移窗口、点 × 关窗口）
 *  - 右上角按钮：按下后左右两侧滑出半透明分体键盘；再按一次收起，回到常规鼠标桌面
 *  - 键盘打开时：双指可同时按左右半键盘，中间区域仍可当鼠标用
 */
public final class DesktopView extends View {
    private static final int G_NONE = 0;
    private static final int G_KB_BTN = 1;
    private static final int G_ACTIVITIES = 2;
    private static final int G_DOCK = 3;
    private static final int G_WIN_CLOSE = 4;
    private static final int G_WIN_HEADER = 5;
    private static final int G_WIN_CONTENT = 6;
    private static final int G_DESK_ICON = 7;
    private static final int G_OVERVIEW_ICON = 8;
    private static final int G_OVERVIEW_BG = 9;

    private static final int DOCK_APPS = 5;      // 前 5 个是应用
    private static final int DOCK_COUNT = 6;     // 最后一个是「显示应用程序」

    private final float d;
    private final Ui ui;
    private final SplitKeyboard kb;
    private final DeskWindows wins;

    private Bitmap wallpaper;
    private float W, H, topBarH;

    private final RectF barRect = new RectF();
    private final RectF activitiesRect = new RectF();
    private final RectF kbBtnRect = new RectF();

    private float dockX, dockY, dockW, dockH, dockPitch;
    private float deskIconX, deskIconY, deskIconStep, deskIconSize;

    private boolean overviewOpen;
    private float cursorX, cursorY;
    private boolean cursorInit;

    private int activePtr = -1;
    private final SparseBooleanArray kbPtrs = new SparseBooleanArray();
    private float downX, downY, lastX, lastY;
    private boolean moved, dragging;
    private int gType = G_NONE, gIndex = -1;
    private DeskWindows.Win gWin;
    private int hoverDock = -1;

    private String hintText;
    private long hintUntil;
    private int batteryPct = 100;
    private String clockText = "";
    private boolean attached;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final DateTimeFormatter clockFmt = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA);
    private final Path cursorPath = new Path();

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!attached) return;
            updateClock();
            readBattery();
            invalidate();
            handler.postDelayed(this, 1000);
        }
    };

    public DesktopView(Context ctx) {
        super(ctx);
        d = getResources().getDisplayMetrics().density;
        ui = new Ui(d);
        topBarH = 38f * d;

        kb = new SplitKeyboard(ui, new SplitKeyboard.Sink() {
            @Override public void onChar(char c, boolean ctrl) {
                if (ctrl) handleCtrl(c);
                else wins.typeChar(c);
                invalidate();
            }

            @Override public void onFunction(int action) {
                handleFunction(action);
                invalidate();
            }

            @Override public void invalidateView() {
                invalidate();
            }
        });

        wins = new DeskWindows(ui, new DeskWindows.Host() {
            @Override public void toggleKeyboard() { DesktopView.this.toggleKeyboard(); }
            @Override public boolean keyboardOpen() { return kb.isOpen(); }
            @Override public float keyboardTop() { return kb.panelTop(); }
            @Override public float leftInset() { return dockX + dockW; }
        });

        setFocusable(true);
        setClickable(true);
        updateClock();
        readBattery();
    }

    // ---------------- 生命周期 / 尺寸 ----------------

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        W = w;
        H = h;
        topBarH = Math.min(40f * d, Math.max(30f * d, H * 0.105f));
        if (wallpaper != null) wallpaper.recycle();
        wallpaper = Wallpaper.render(w, h, d);
        kb.compute(w, h, topBarH);
        wins.resize(w, h, topBarH);
        computeChrome();
        if (!cursorInit) {
            cursorX = w * 0.62f;
            cursorY = h * 0.52f;
            cursorInit = true;
        }
    }

    private void computeChrome() {
        barRect.set(0, 0, W, topBarH);
        activitiesRect.set(0, 0, 104f * d, topBarH);

        float btnH = Math.min(28f * d, topBarH - 8f * d);
        float btnW = 78f * d;
        kbBtnRect.set(W - 8f * d - btnW, (topBarH - btnH) / 2f, W - 8f * d, (topBarH + btnH) / 2f);

        dockX = 10f * d;
        dockW = 56f * d;
        float top = topBarH + 8f * d;
        float avail = H - top - 10f * d;
        dockPitch = Math.min(46f * d, Math.max(28f * d, (avail - 12f * d) / DOCK_COUNT));
        dockH = dockPitch * DOCK_COUNT + 12f * d;
        dockY = top;

        deskIconX = dockX + dockW + 36f * d;
        deskIconY = topBarH + 28f * d;
        deskIconSize = 44f * d;
        deskIconStep = 86f * d;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        updateClock();
        readBattery();
        handler.post(tick);
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        handler.removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    private void updateClock() {
        String s = LocalDateTime.now().format(clockFmt);
        if (!s.equals(clockText)) clockText = s;
    }

    private void readBattery() {
        try {
            Intent i = getContext().registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) {
                int lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (lvl >= 0 && sc > 0) batteryPct = Math.round(lvl * 100f / sc);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 键盘事件 ----------------

    private void handleCtrl(char c) {
        if (c == 'c') wins.interrupt();
        else if (c == 'l') wins.clearScreen();
    }

    private void handleFunction(int action) {
        switch (action) {
            case KeyboardLayout.ACT_SPACE:
                wins.typeChar(' ');
                break;
            case KeyboardLayout.ACT_BACKSPACE:
                wins.backspace();
                break;
            case KeyboardLayout.ACT_ENTER:
                wins.enter();
                break;
            case KeyboardLayout.ACT_TAB:
                wins.tab();
                break;
            case KeyboardLayout.ACT_DEL:
                wins.deleteForward();
                break;
            case KeyboardLayout.ACT_ESC:
                if (overviewOpen) overviewOpen = false;
                break;
            case KeyboardLayout.ACT_LEFT:
            case KeyboardLayout.ACT_RIGHT:
            case KeyboardLayout.ACT_UP:
            case KeyboardLayout.ACT_DOWN:
                wins.arrow(action);
                break;
            default:
                break;
        }
    }

    // ---------------- 命中测试辅助 ----------------

    private int dockIndexAt(float x, float y) {
        if (x < dockX || x > dockX + dockW) return -1;
        float rel = y - (dockY + 6f * d);
        if (rel < 0) return -1;
        int i = (int) (rel / dockPitch);
        return (i >= 0 && i < DOCK_COUNT) ? i : -1;
    }

    private int deskIconAt(float x, float y) {
        for (int i = 0; i < 2; i++) {
            float cy = deskIconY + i * deskIconStep;
            if (x >= deskIconX - 36f * d && x <= deskIconX + 36f * d
                    && y >= cy - 36f * d && y <= cy + 44f * d) return i;
        }
        return -1;
    }

    private int overviewIconAt(float x, float y) {
        if (!overviewOpen) return -1;
        float cellW = Math.min(112f * d, (W - 64f * d) / 5f);
        float icon = Math.min(60f * d, cellW * 0.62f);
        float totalW = 5 * cellW;
        float startX = (W - totalW) / 2f;
        float cy = H * 0.45f;
        int app = (int) ((x - startX) / cellW);
        if (app < 0 || app >= 5) return -1;
        if (y >= cy - icon * 0.75f && y <= cy + icon * 0.9f) return app;
        return -1;
    }

    // ---------------- 触摸：鼠标 + 双指键盘 ----------------

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int idx = e.getActionIndex();
                int id = e.getPointerId(idx);
                float x = e.getX(idx), y = e.getY(idx);
                if (kb.isOpen() && kb.pointerDown(id, x, y)) {
                    kbPtrs.put(id, true);
                    return true;
                }
                if (activePtr == -1) {
                    activePtr = id;
                    cursorX = x;
                    cursorY = y;
                    downX = lastX = x;
                    downY = lastY = y;
                    moved = false;
                    dragging = false;
                    beginGesture(x, y);
                }
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int id = e.getPointerId(i);
                    float x = e.getX(i), y = e.getY(i);
                    if (kbPtrs.get(id)) {
                        if (kb.isOpen()) kb.pointerMove(id, x, y);
                    } else if (id == activePtr) {
                        cursorX = x;
                        cursorY = y;
                        float dx = x - lastX, dy = y - lastY;
                        if (!moved) {
                            float total = (float) Math.hypot(x - downX, y - downY);
                            if (total > 9f * d) moved = true;
                        }
                        if (moved) continueGesture(dx, dy);
                        hoverDock = dockIndexAt(x, y);
                        lastX = x;
                        lastY = y;
                    }
                }
                invalidate();
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int idx = e.getActionIndex();
                int id = e.getPointerId(idx);
                float x = e.getX(idx), y = e.getY(idx);
                if (kbPtrs.get(id)) {
                    kbPtrs.delete(id);
                    if (kb.isOpen()) kb.pointerUp(id);
                    return true;
                }
                if (id == activePtr) {
                    if (!moved) endGesture(x, y);
                    activePtr = -1;
                    dragging = false;
                    gType = G_NONE;
                    gWin = null;
                    // 轻点后不显示 Dock 悬停提示（滑过才显示），避免提示一直挂着挡住桌面
                    if (dockIndexAt(x, y) < 0) hoverDock = -1;
                    invalidate();
                }
                return true;
            }

            case MotionEvent.ACTION_CANCEL: {
                kbPtrs.clear();
                kb.cancelPointers();
                activePtr = -1;
                dragging = false;
                gType = G_NONE;
                gWin = null;
                invalidate();
                return true;
            }
        }
        return true;
    }

    private void beginGesture(float x, float y) {
        gType = G_NONE;
        gIndex = -1;
        gWin = null;
        hoverDock = -1;

        if (overviewOpen) {
            int oi = overviewIconAt(x, y);
            if (oi >= 0) {
                gType = G_OVERVIEW_ICON;
                gIndex = oi;
            } else {
                gType = G_OVERVIEW_BG;
            }
            return;
        }
        // 顶栏优先（永远在最上层）
        if (kbBtnRect.contains(x, y)) {
            gType = G_KB_BTN;
            return;
        }
        if (activitiesRect.contains(x, y)) {
            gType = G_ACTIVITIES;
            return;
        }
        // Dock 在窗口之上
        int di = dockIndexAt(x, y);
        if (di >= 0) {
            gType = G_DOCK;
            gIndex = di;
            return;
        }
        // 窗口
        DeskWindows.Hit hit = wins.hitTest(x, y);
        if (hit != null) {
            gWin = hit.win;
            wins.bringToFront(hit.win);
            if (hit.type == DeskWindows.HIT_CLOSE) {
                gType = G_WIN_CLOSE;
            } else if (hit.type == DeskWindows.HIT_HEADER) {
                gType = G_WIN_HEADER;
                wins.focusIfText(hit.win);
            } else {
                gType = G_WIN_CONTENT;
                wins.focusIfText(hit.win);
            }
            return;
        }
        // 桌面图标
        int ki = deskIconAt(x, y);
        if (ki >= 0) {
            gType = G_DESK_ICON;
            gIndex = ki;
        }
    }

    private void continueGesture(float dx, float dy) {
        if (gType == G_WIN_HEADER && gWin != null) {
            dragging = true;
            gWin.x += dx;
            gWin.y += dy;
            wins.clamp(gWin);
        }
    }

    private void endGesture(float x, float y) {
        switch (gType) {
            case G_KB_BTN:
                toggleKeyboard();
                break;
            case G_ACTIVITIES:
                overviewOpen = !overviewOpen;
                break;
            case G_DOCK:
                if (gIndex >= 0 && gIndex < DOCK_APPS) launch(gIndex);
                else if (gIndex == DOCK_APPS) overviewOpen = !overviewOpen;
                break;
            case G_WIN_CLOSE:
                if (gWin != null) wins.close(gWin);
                break;
            case G_WIN_CONTENT:
                if (gWin != null) {
                    int tap = wins.tapContent(gWin, x, y);
                    if (tap == DeskWindows.TAP_SETTINGS_TOGGLE_KB) toggleKeyboard();
                }
                break;
            case G_DESK_ICON:
                if (gIndex == 0) launch(DeskWindows.APP_FILES);
                else showHint("回收站是空的");
                break;
            case G_OVERVIEW_ICON:
                if (gIndex >= 0) launch(gIndex);
                break;
            case G_OVERVIEW_BG:
                overviewOpen = false;
                break;
            default:
                break;
        }
    }

    private void toggleKeyboard() {
        kb.toggle();
        if (kb.isOpen()) wins.fitAboveKeyboard();
        else wins.restoreFitted();
        hoverDock = -1;
        invalidate();
    }

    private void launch(int app) {
        overviewOpen = false;
        wins.open(app);
        invalidate();
    }

    void showHint(String text) {
        hintText = text;
        hintUntil = SystemClock.uptimeMillis() + 1800;
        invalidate();
    }

    /** 返回键：先关概览 → 收键盘 → 关最上层窗口；都没有返回 false（交给 Activity 退出） */
    boolean handleBack() {
        if (overviewOpen) {
            overviewOpen = false;
            invalidate();
            return true;
        }
        if (kb.isOpen()) {
            kb.setOpen(false);
            wins.restoreFitted();
            invalidate();
            return true;
        }
        if (wins.closeTop()) {
            invalidate();
            return true;
        }
        return false;
    }

    // ---------------- 绘制 ----------------

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (wallpaper != null) c.drawBitmap(wallpaper, 0, 0, null);

        drawDesktopIcons(c);
        wins.draw(c);
        drawDock(c);
        drawTopBar(c);
        if (overviewOpen) drawOverview(c);
        kb.draw(c);
        drawHint(c);
        drawCursor(c);
    }

    private void drawTopBar(Canvas c) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xF20E0E12);
        c.drawRect(0, 0, W, topBarH, u.f);
        u.f.setColor(0x1FFFFFFF);
        c.drawRect(0, topBarH - 1f, W, topBarH, u.f);

        float cy = topBarH / 2f;

        // 活动
        boolean actPressed = activePtr != -1 && !moved && gType == G_ACTIVITIES;
        if (actPressed || overviewOpen) {
            u.fillRound(c, 6f * d, 4f * d, activitiesRect.right - 4f * d, topBarH - 4f * d, 8f * d, 0x26FFFFFF);
        }
        u.setText(u.t, 13.5f * d, 0xFFFFFFFF, true);
        u.textL(c, "活动", 18f * d, cy, u.t);

        // 居中日期时间
        u.setText(u.t, 13.5f * d, 0xFFFFFFFF, true);
        u.textC(c, clockText, W / 2f, cy, u.t);

        // 右上角分体键盘按钮
        drawKbButton(c, cy);

        // 右侧状态区（从右往左排在按钮左边）
        float x = kbBtnRect.left - 12f * d;
        String pct = batteryPct + "%";
        u.setText(u.t, 11.5f * d, 0xFFFFFFFF, false);
        u.textR(c, pct, x, cy, u.t);
        x -= u.t.measureText(pct) + 5f * d;
        Icons.battery(c, u, x - 10f * d, cy, 14f * d, 0xFFFFFFFF, batteryPct);
        x -= 26f * d;
        Icons.volume(c, u, x - 8f * d, cy, 15f * d, 0xFFFFFFFF);
        x -= 24f * d;
        Icons.wifi(c, u, x - 8f * d, cy, 15f * d, 0xFFFFFFFF);
    }

    private void drawKbButton(Canvas c, float cy) {
        Ui u = ui;
        boolean on = kb.isOpen();
        boolean pressed = activePtr != -1 && !moved && gType == G_KB_BTN;
        int bg;
        if (on) bg = pressed ? 0xFFF5793B : 0xFFE95420;
        else bg = pressed ? 0x55FFFFFF : 0x2EFFFFFF;
        u.fillRound(c, kbBtnRect.left, kbBtnRect.top, kbBtnRect.right, kbBtnRect.bottom, 8f * d, bg);
        if (!on) {
            u.strokeRound(c, kbBtnRect.left, kbBtnRect.top, kbBtnRect.right, kbBtnRect.bottom, 8f * d,
                    1f * d, 0x33FFFFFF);
        }

        float iconSize = 16f * d;
        float iconCx = kbBtnRect.left + 17f * d;
        Icons.keyboard(c, u, iconCx, cy, iconSize, 0xFFFFFFFF);
        u.setText(u.t, 12f * d, 0xFFFFFFFF, true);
        u.textL(c, on ? "收起" : "键盘", iconCx + iconSize * 0.5f + 6f * d, cy, u.t);
    }

    private void drawDock(Canvas c) {
        Ui u = ui;
        u.fillRound(c, dockX, dockY, dockX + dockW, dockY + dockH, 18f * d, 0xCC1C1A22);
        u.strokeRound(c, dockX, dockY, dockX + dockW, dockY + dockH, 18f * d, 1.2f * d, 0x1FFFFFFF);

        for (int i = 0; i < DOCK_COUNT; i++) {
            float cy = dockY + 6f * d + i * dockPitch + dockPitch / 2f;
            float cx = dockX + dockW / 2f;
            boolean pressed = activePtr != -1 && !moved && gType == G_DOCK && gIndex == i;
            if (pressed) {
                u.fillRound(c, dockX + 5f * d, cy - dockPitch / 2f + 2f * d,
                        dockX + dockW - 5f * d, cy + dockPitch / 2f - 2f * d, 12f * d, 0x26FFFFFF);
            }
            float isz = dockPitch * 0.76f;
            if (i < DOCK_APPS) {
                Icons.app(c, u, i, cx, cy, isz);
                if (wins.hasApp(i)) {
                    u.f.setStyle(Paint.Style.FILL);
                    u.f.setColor(Ui.ORANGE);
                    c.drawCircle(dockX + 5f * d, cy, 2f * d, u.f);
                }
            } else {
                Icons.grid(c, u, cx, cy, isz * 0.5f);
            }
        }

        // 悬停提示
        if (hoverDock >= 0 && hoverDock < DOCK_COUNT && activePtr == -1 && !overviewOpen) {
            String name = hoverDock < DOCK_APPS ? DeskWindows.NAMES[hoverDock] : "显示应用程序";
            u.setText(u.t, 12f * d, 0xFFFFFFFF, true);
            float tw = u.t.measureText(name);
            float cy = dockY + 6f * d + hoverDock * dockPitch + dockPitch / 2f;
            float l = dockX + dockW + 10f * d;
            u.fillRound(c, l, cy - 13f * d, l + tw + 20f * d, cy + 13f * d, 8f * d, 0xE61C1C22);
            u.textC(c, name, l + (tw + 20f * d) / 2f, cy, u.t);
        }
    }

    private void drawDesktopIcons(Canvas c) {
        Ui u = ui;
        for (int i = 0; i < 2; i++) {
            float cy = deskIconY + i * deskIconStep;
            boolean pressed = activePtr != -1 && !moved && gType == G_DESK_ICON && gIndex == i;
            if (pressed) {
                u.fillRound(c, deskIconX - 36f * d, cy - 34f * d, deskIconX + 36f * d, cy + 44f * d,
                        10f * d, 0x33FFFFFF);
            }
            if (i == 0) Icons.home(c, u, deskIconX, cy, deskIconSize * 0.86f);
            else Icons.trash(c, u, deskIconX, cy, deskIconSize * 0.86f);

            u.setText(u.t, 11.5f * d, 0xFFFFFFFF, false);
            u.t.setShadowLayer(3f * d, 0, 1f * d, 0xBB000000);
            u.textC(c, i == 0 ? "主目录" : "回收站", deskIconX, cy + 35f * d, u.t);
            u.t.clearShadowLayer();
        }
    }

    private void drawOverview(Canvas c) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xB0101014);
        c.drawRect(0, 0, W, H, u.f);

        // 搜索框
        float pw = Math.min(360f * d, W * 0.52f);
        float ph = 32f * d;
        float pl = W / 2f - pw / 2f;
        float pt = topBarH + 14f * d;
        u.fillRound(c, pl, pt, pl + pw, pt + ph, ph / 2f, 0x2BFFFFFF);
        u.setText(u.t, 12f * d, 0xB3FFFFFF, false);
        u.textC(c, "搜索应用  （演示）", W / 2f, pt + ph / 2f, u.t);

        float cellW = Math.min(112f * d, (W - 64f * d) / 5f);
        float icon = Math.min(60f * d, cellW * 0.62f);
        float totalW = 5 * cellW;
        float startX = (W - totalW) / 2f;
        float cy = H * 0.45f;

        for (int i = 0; i < 5; i++) {
            float cx = startX + i * cellW + cellW / 2f;
            boolean pressed = activePtr != -1 && !moved && gType == G_OVERVIEW_ICON && gIndex == i;
            if (pressed) {
                u.fillRound(c, cx - icon * 0.7f, cy - icon * 0.7f, cx + icon * 0.7f, cy + icon * 0.7f,
                        18f * d, 0x33FFFFFF);
            }
            Icons.app(c, u, i, cx, cy, icon);
            u.setText(u.t, 12.5f * d, 0xFFFFFFFF, true);
            u.textC(c, DeskWindows.NAMES[i], cx, cy + icon * 0.62f + 18f * d, u.t);
        }
        u.setText(u.t, 11f * d, 0x99FFFFFF, false);
        u.textC(c, "点击图标打开 · 点空白处返回桌面", W / 2f, H - 18f * d, u.t);
    }

    private void drawHint(Canvas c) {
        if (hintText == null) return;
        long now = SystemClock.uptimeMillis();
        if (now >= hintUntil) {
            hintText = null;
            return;
        }
        Ui u = ui;
        u.setText(u.t, 12.5f * d, 0xFFFFFFFF, true);
        float tw = u.t.measureText(hintText);
        float pw = tw + 30f * d;
        float ph = 30f * d;
        float cx = W / 2f;
        float cy = kb.isOpen() ? topBarH + 32f * d : H - 46f * d;
        u.fillRound(c, cx - pw / 2f, cy - ph / 2f, cx + pw / 2f, cy + ph / 2f, ph / 2f, 0xE61E1E22);
        u.textC(c, hintText, cx, cy, u.t);
    }

    private void drawCursor(Canvas c) {
        if (!cursorInit) return;
        float s = 20f * d;
        float x = cursorX, y = cursorY;
        Path p = cursorPath;
        p.reset();
        p.moveTo(x, y);
        p.lineTo(x, y + s);
        p.lineTo(x + s * 0.27f, y + s * 0.77f);
        p.lineTo(x + s * 0.45f, y + s * 1.12f);
        p.lineTo(x + s * 0.62f, y + s * 1.04f);
        p.lineTo(x + s * 0.44f, y + s * 0.70f);
        p.lineTo(x + s * 0.74f, y + s * 0.70f);
        p.close();

        ui.f.setStyle(Paint.Style.FILL);
        ui.f.setColor(0xFF151517);
        c.drawPath(p, ui.f);
        ui.s.setStyle(Paint.Style.STROKE);
        ui.s.setStrokeWidth(1.5f * d);
        ui.s.setColor(0xFFFFFFFF);
        c.drawPath(p, ui.s);
    }
}
