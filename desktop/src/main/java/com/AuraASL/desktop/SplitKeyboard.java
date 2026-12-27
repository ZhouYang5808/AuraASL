package com.AuraASL.desktop;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.SparseArray;
import android.view.animation.DecelerateInterpolator;

/**
 * 左右分体键盘：
 *  - 从屏幕左右两侧滑入的两块半透明面板（1.5 起补全为 64 键完整 QWERTY）
 *  - 支持双指同时按（左右手各按各的，互不干扰）
 *  - Shift / Ctrl / Alt 是点按锁存：管下一个字符（Shift 出大写与上档符号，
 *    Ctrl 发控制键如 Ctrl+C / Ctrl+L，Alt 发 Alt 组合）
 */
final class SplitKeyboard {
    interface Sink {
        void onChar(char c, boolean ctrl, boolean alt);
        void onFunction(int action);
        void invalidateView();
    }

    private static final int PANEL_BG = 0xC916161C;
    private static final int KEY_BG = 0x26FFFFFF;
    private static final int KEY_BG_PRESSED = 0xFFE95420;
    private static final int KEY_BG_LATCHED = 0xE6E95420;

    private final KeyboardLayout layout = KeyboardLayout.build();
    private final Sink sink;
    private final Ui ui;
    private final SparseArray<KeyboardLayout.Key> pressed = new SparseArray<>();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path panelPath = new Path();
    private final float[] radii = new float[8];

    private boolean open;
    private float anim; // 0 = 收起，1 = 完全展开
    private ValueAnimator animator;
    private boolean shiftLatch, ctrlLatch, altLatch;

    SplitKeyboard(Ui ui, Sink sink) {
        this.ui = ui;
        this.sink = sink;
    }

    void compute(float screenW, float screenH, float topBarH) {
        layout.compute(screenW, screenH, topBarH, ui.d);
    }

    boolean isOpen() { return open; }
    float panelTop() { return layout.panelY(); }
    boolean isShift() { return shiftLatch; }
    boolean isCtrl() { return ctrlLatch; }
    boolean isAlt() { return altLatch; }
    float anim() { return anim; }

    void toggle() { setOpen(!open); }

    void setOpen(boolean on) {
        if (open == on) return;
        open = on;
        pressed.clear();
        shiftLatch = false;
        ctrlLatch = false;
        altLatch = false;
        if (animator != null) animator.cancel();
        // 展开从 0 开始；收起从当前位置收
        float from = on ? 0f : anim;
        animator = ValueAnimator.ofFloat(from, on ? 1f : 0f);
        animator.setDuration(on ? 220 : 170);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            anim = (Float) a.getAnimatedValue();
            sink.invalidateView();
        });
        animator.start();
    }

    // ---------------- 触摸 ----------------

    /**
     * @return true 表示这个指针被键盘接管（即使没按到具体键，只要落在面板里）
     */
    boolean pointerDown(int pointerId, float x, float y) {
        if (!open || anim < 0.02f) return false;
        if (!layout.inPanel(x, y)) return false;
        if (anim < 0.995f) return true; // 还在滑动：吞掉，不触发按键
        KeyboardLayout.Key k = layout.hitTest(x, y);
        if (k != null) {
            pressed.put(pointerId, k);
            sink.invalidateView();
        }
        return true;
    }

    void pointerMove(int pointerId, float x, float y) {
        KeyboardLayout.Key k = pressed.get(pointerId);
        if (k != null && !k.contains(x, y)) {
            // 手指滑出键帽：取消这次按键
            pressed.remove(pointerId);
            sink.invalidateView();
        }
    }

    void pointerUp(int pointerId) {
        KeyboardLayout.Key k = pressed.get(pointerId);
        pressed.remove(pointerId);
        if (k != null) {
            perform(k);
        }
        sink.invalidateView();
    }

    void cancelPointers() {
        pressed.clear();
        sink.invalidateView();
    }

    private void perform(KeyboardLayout.Key k) {
        if (k.action == KeyboardLayout.ACT_SHIFT) {
            shiftLatch = !shiftLatch;
            return;
        }
        if (k.action == KeyboardLayout.ACT_CTRL) {
            ctrlLatch = !ctrlLatch;
            return;
        }
        if (k.action == KeyboardLayout.ACT_ALT) {
            altLatch = !altLatch;
            return;
        }
        boolean shift = shiftLatch, ctrl = ctrlLatch, alt = altLatch;
        shiftLatch = false;
        ctrlLatch = false;
        altLatch = false;
        if (k.action == KeyboardLayout.ACT_CHAR) {
            sink.onChar(KeyboardLayout.charFor(k.ch, shift), ctrl, alt);
        } else {
            sink.onFunction(k.action);
        }
    }

    // ---------------- 绘制 ----------------

    void draw(Canvas c) {
        if (anim <= 0.001f) return;
        float slide = 1f - anim;
        float off = (layout.panelW() + 16f * ui.d) * slide;
        drawHalf(c, true, -off);
        drawHalf(c, false, off);
    }

    private void drawHalf(Canvas c, boolean left, float tx) {
        c.save();
        c.translate(tx, 0);

        float x = left ? layout.panelLeftX() : layout.panelRightX();
        float y = layout.panelY();
        float w = layout.panelW();
        float h = layout.panelH();
        float r = 16f * ui.d;

        // 圆角：贴屏幕外侧的角是直角，朝向屏幕内侧的两个角是圆角
        if (left) {
            radii[0] = 0; radii[1] = 0; radii[2] = r; radii[3] = r;
            radii[4] = r; radii[5] = r; radii[6] = 0; radii[7] = 0;
        } else {
            radii[0] = r; radii[1] = r; radii[2] = 0; radii[3] = 0;
            radii[4] = 0; radii[5] = 0; radii[6] = r; radii[7] = r;
        }
        panelPath.reset();
        panelPath.addRoundRect(x, y, x + w, y + h, radii, Path.Direction.CW);

        // 面板阴影
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x33000000);
        c.drawRoundRect(x - 2f * ui.d, y + 4f * ui.d, x + w + (left ? -6f : 2f) * ui.d, y + h + 6f * ui.d,
                r, r, p);

        // 半透明底板
        p.setColor(PANEL_BG);
        c.drawPath(panelPath, p);

        // 上沿高光
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.2f * ui.d);
        p.setColor(0x30FFFFFF);
        c.drawPath(panelPath, p);

        // 面板顶部小把手（提示可以再点右上角按钮收起）
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x45FFFFFF);
        float hcx = x + w / 2f;
        c.drawRoundRect(hcx - 11f * ui.d, y + 4.5f * ui.d, hcx + 11f * ui.d, y + 7.5f * ui.d,
                2f * ui.d, 2f * ui.d, p);

        // 键帽
        Paint f = ui.f;
        Paint t = ui.t;
        f.setStyle(Paint.Style.FILL);
        for (KeyboardLayout.Key k : layout.keys) {
            if (k.left != left) continue;

            boolean down = isPressed(k);
            boolean latched = (k.action == KeyboardLayout.ACT_SHIFT && shiftLatch)
                    || (k.action == KeyboardLayout.ACT_CTRL && ctrlLatch)
                    || (k.action == KeyboardLayout.ACT_ALT && altLatch);
            boolean hot = down || latched;

            f.setColor(down ? KEY_BG_PRESSED : (latched ? KEY_BG_LATCHED : KEY_BG));
            c.drawRoundRect(k.x, k.y, k.x + k.w, k.y + k.h, 6f * ui.d, 6f * ui.d, f);
            if (!hot) {
                // 键帽上沿一点高光，做出玻璃质感
                p.setStyle(Paint.Style.FILL);
                p.setColor(0x14FFFFFF);
                c.drawRoundRect(k.x + 2f * ui.d, k.y + 1.5f * ui.d, k.x + k.w - 2f * ui.d,
                        k.y + k.h * 0.42f, 5f * ui.d, 5f * ui.d, p);
            }

            String label;
            boolean letter = false;
            if (k.action == KeyboardLayout.ACT_CHAR) {
                char shown = shiftLatch ? KeyboardLayout.charFor(k.ch, true) : k.ch;
                letter = shown >= 'A' && shown <= 'Z';
                label = String.valueOf(shown);
            } else {
                label = k.label;
            }

            float ts;
            if (label.length() == 1) {
                ts = Math.min(k.h * 0.52f, k.w * 0.55f);
            } else {
                ts = Math.min(k.h * 0.36f, (k.w - 8f * ui.d) / label.length() * 1.28f);
            }
            ts = Math.max(ts, 8f * ui.d);
            t.setTypeface(letter ? Ui.SANS_BOLD : Ui.SANS);
            t.setTextSize(ts);
            t.setColor(0xFFFFFFFF);
            ui.textC(c, label, k.x + k.w / 2f, k.y + k.h / 2f, t);
        }

        c.restore();
    }

    private boolean isPressed(KeyboardLayout.Key k) {
        for (int i = 0; i < pressed.size(); i++) {
            if (pressed.valueAt(i) == k) return true;
        }
        return false;
    }
}
