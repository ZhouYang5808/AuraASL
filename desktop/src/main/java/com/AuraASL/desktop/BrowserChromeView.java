package com.AuraASL.desktop;

import android.content.Context;
import android.graphics.Canvas;
import android.view.MotionEvent;
import android.view.View;

/** Chrome 风格顶栏视图：负责绘制、点击命中与拖动窗口。 */
final class BrowserChromeView extends View {
    interface Host {
        int tabCount();
        boolean compactMode();
        boolean menuOpen();
        BrowserChromeRenderer.State fillState(BrowserChromeRenderer.State st);
        void onBack();
        void onForward();
        void onReloadOrStop();
        void onAddressTap();
        void onExtensions();
        void onMenuToggle();
        void onMenuClose();
        void onMenuAction(int index);
        void onTabSelect(int index);
        void onTabClose(int index);
        void onNewTab();
        void onMinimize();
        void onToggleMaximize();
        void onCloseWindow();
        void onChromeDragStart();
        void onChromeDragBy(float totalDx, float totalDy);
    }

    private final Ui ui;
    private final Host host;
    private final BrowserChromeLayout layout = new BrowserChromeLayout();
    private final BrowserChromeRenderer renderer = new BrowserChromeRenderer();
    private final BrowserChromeRenderer.State state = new BrowserChromeRenderer.State();

    private int pressed = BrowserChromeRenderer.PRESS_NONE;
    private int pressedTabClose = -1;
    private int pressedTab = -1;
    private boolean menuPress;
    private boolean dragging;
    private boolean moved;
    private float lastRawX, lastRawY;
    private float downRawX, downRawY;

    BrowserChromeView(Context ctx, Ui ui, Host host) {
        super(ctx);
        this.ui = ui;
        this.host = host;
        setClickable(true);
        setFocusable(false);
    }

    int computeHeight(int width) {
        layout.compute(width, ui.d, host.tabCount(), host.compactMode(), host.menuOpen());
        return Math.round(layout.totalH);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth();
        if (w <= 0f) return;
        layout.compute(w, ui.d, host.tabCount(), host.compactMode(), host.menuOpen());
        host.fillState(state);
        state.pressed = pressed;
        state.pressedTabClose = pressedTabClose;
        renderer.draw(c, ui, layout, state);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float w = getWidth();
        if (w <= 0f) return true;
        layout.compute(w, ui.d, host.tabCount(), host.compactMode(), host.menuOpen());
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                pressed = BrowserChromeRenderer.PRESS_NONE;
                pressedTabClose = -1;
                pressedTab = -1;
                menuPress = false;
                dragging = false;
                moved = false;
                downRawX = lastRawX = e.getRawX();
                downRawY = lastRawY = e.getRawY();

                if (layout.menuOpen) {
                    int mi = layout.menuAt(x, y);
                    if (mi >= 0) {
                        pressed = BrowserChromeRenderer.PRESS_MENU + 1 + mi;
                        menuPress = true;
                    } else {
                        host.onMenuClose();
                    }
                    invalidate();
                    return true;
                }
                int tc = layout.tabCloseAt(x, y);
                if (tc >= 0) {
                    pressedTabClose = tc;
                    invalidate();
                    return true;
                }
                int ti = layout.tabAt(x, y);
                if (ti >= 0) {
                    pressedTab = ti;
                    pressed = BrowserChromeRenderer.PRESS_TAB_BASE + ti;
                    invalidate();
                    return true;
                }
                if (layout.addTab.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_ADD;
                    invalidate();
                    return true;
                }
                if (layout.minBtn.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_MIN;
                    invalidate();
                    return true;
                }
                if (layout.maxBtn.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_MAX;
                    invalidate();
                    return true;
                }
                if (layout.closeBtn.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_CLOSE;
                    invalidate();
                    return true;
                }
                if (layout.backBtn.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_BACK;
                    invalidate();
                    return true;
                }
                if (layout.fwdBtn.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_FWD;
                    invalidate();
                    return true;
                }
                if (layout.reloadBtn.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_RELOAD;
                    invalidate();
                    return true;
                }
                if (layout.extBtn.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_EXT;
                    invalidate();
                    return true;
                }
                if (layout.menuBtn.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_MENU;
                    invalidate();
                    return true;
                }
                if (layout.address.has(x, y)) {
                    pressed = BrowserChromeRenderer.PRESS_ADDRESS;
                    invalidate();
                    return true;
                }
                // 空白处：拖动窗口
                dragging = true;
                host.onChromeDragStart();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float rx = e.getRawX(), ry = e.getRawY();
                float dist = (float) Math.hypot(rx - downRawX, ry - downRawY);
                if (!dragging && pressedTab >= 0 && dist > 10f * ui.d) {
                    // 按住标签拖动：标签多到铺满标签栏时也能拖动窗口
                    dragging = true;
                    pressedTab = -1;
                    pressedTabClose = -1;
                    pressed = BrowserChromeRenderer.PRESS_NONE;
                    moved = false;
                    host.onChromeDragStart();
                }
                if (dragging) {
                    if (!moved && (Math.abs(rx - downRawX) > 5f * ui.d || Math.abs(ry - downRawY) > 5f * ui.d)) {
                        moved = true;
                    }
                    if (moved) host.onChromeDragBy(rx - downRawX, ry - downRawY);
                    lastRawX = rx;
                    lastRawY = ry;
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (dragging) {
                    dragging = false;
                    return true;
                }
                if (menuPress) {
                    int mi = layout.menuAt(x, y);
                    menuPress = false;
                    if (mi >= 0) host.onMenuAction(mi);
                    else host.onMenuClose();
                } else if (pressedTabClose >= 0) {
                    int idx = pressedTabClose;
                    pressedTabClose = -1;
                    int now = layout.tabCloseAt(x, y);
                    if (now == idx) host.onTabClose(idx);
                } else if (pressed == BrowserChromeRenderer.PRESS_ADD && layout.addTab.has(x, y)) {
                    host.onNewTab();
                } else if (pressedTab >= 0) {
                    int idx = pressedTab;
                    pressedTab = -1;
                    if (layout.tabAt(x, y) == idx) host.onTabSelect(idx);
                } else if (pressed == BrowserChromeRenderer.PRESS_MIN && layout.minBtn.has(x, y)) {
                    host.onMinimize();
                } else if (pressed == BrowserChromeRenderer.PRESS_MAX && layout.maxBtn.has(x, y)) {
                    host.onToggleMaximize();
                } else if (pressed == BrowserChromeRenderer.PRESS_CLOSE && layout.closeBtn.has(x, y)) {
                    host.onCloseWindow();
                } else if (pressed == BrowserChromeRenderer.PRESS_BACK && layout.backBtn.has(x, y)) {
                    host.onBack();
                } else if (pressed == BrowserChromeRenderer.PRESS_FWD && layout.fwdBtn.has(x, y)) {
                    host.onForward();
                } else if (pressed == BrowserChromeRenderer.PRESS_RELOAD && layout.reloadBtn.has(x, y)) {
                    host.onReloadOrStop();
                } else if (pressed == BrowserChromeRenderer.PRESS_EXT && layout.extBtn.has(x, y)) {
                    host.onExtensions();
                } else if (pressed == BrowserChromeRenderer.PRESS_MENU && layout.menuBtn.has(x, y)) {
                    host.onMenuToggle();
                } else if (pressed == BrowserChromeRenderer.PRESS_ADDRESS && layout.address.has(x, y)) {
                    host.onAddressTap();
                }
                pressed = BrowserChromeRenderer.PRESS_NONE;
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                pressed = BrowserChromeRenderer.PRESS_NONE;
                pressedTabClose = -1;
                pressedTab = -1;
                menuPress = false;
                dragging = false;
                invalidate();
                return true;
            }
        }
        return true;
    }
}
