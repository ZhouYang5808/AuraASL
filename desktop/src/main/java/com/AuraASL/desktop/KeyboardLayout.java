package com.AuraASL.desktop;

import java.util.ArrayList;
import java.util.List;

/**
 * 分体键盘的纯几何模型（不依赖 Android，可在宿主 JVM 上单测）。
 *
 * 左半：Esc / Tab / Ctrl 行、QWERT、ASDFG、Shift + ZXCVB、空格
 * 右半：Del + 方向键 行、YUIOP、HJK L;、NM,./、退格 + 回车
 *
 * 两半面板等宽，贴着屏幕左右两侧、底部对齐；每半 5 行等高。
 */
public final class KeyboardLayout {
    public static final int ACT_CHAR = 0;
    public static final int ACT_SHIFT = 1;
    public static final int ACT_CTRL = 2;
    public static final int ACT_BACKSPACE = 3;
    public static final int ACT_ENTER = 4;
    public static final int ACT_SPACE = 5;
    public static final int ACT_ESC = 6;
    public static final int ACT_TAB = 7;
    public static final int ACT_DEL = 8;
    public static final int ACT_LEFT = 9;
    public static final int ACT_RIGHT = 10;
    public static final int ACT_UP = 11;
    public static final int ACT_DOWN = 12;

    public static final class Key {
        public final boolean left;
        public final String label;
        /** ACT_CHAR 时为基准小写字符，其余动作无意义 */
        public final char ch;
        public final int action;
        public final float weight;
        public float x, y, w, h;

        Key(boolean left, String label, char ch, int action, float weight) {
            this.left = left;
            this.label = label;
            this.ch = ch;
            this.action = action;
            this.weight = weight;
        }

        public boolean contains(float px, float py) {
            return px >= x && px <= x + w && py >= y && py <= y + h;
        }

        public boolean isModifier() {
            return action == ACT_SHIFT || action == ACT_CTRL;
        }
    }

    public final List<Key> keys = new ArrayList<>();
    private final List<List<Key>> leftRows = new ArrayList<>();
    private final List<List<Key>> rightRows = new ArrayList<>();

    private float panelLeftX, panelRightX, panelY, panelW, panelH;

    private KeyboardLayout() {}

    private static Key mk(boolean left, String label, int action, float weight) {
        return new Key(left, label, '\0', action, weight);
    }

    private static Key chr(boolean left, char c) {
        return new Key(left, String.valueOf(c), c, ACT_CHAR, 1f);
    }

    private void addRow(boolean left, Key... ks) {
        List<Key> row = new ArrayList<>();
        for (Key k : ks) {
            row.add(k);
            keys.add(k);
        }
        (left ? leftRows : rightRows).add(row);
    }

    public static KeyboardLayout build() {
        KeyboardLayout l = new KeyboardLayout();

        // 左半
        l.addRow(true,
                mk(true, "Esc", ACT_ESC, 1f),
                mk(true, "Tab", ACT_TAB, 1f),
                mk(true, "Ctrl", ACT_CTRL, 1f));
        l.addRow(true, chr(true, 'q'), chr(true, 'w'), chr(true, 'e'), chr(true, 'r'), chr(true, 't'));
        l.addRow(true, chr(true, 'a'), chr(true, 's'), chr(true, 'd'), chr(true, 'f'), chr(true, 'g'));
        l.addRow(true,
                mk(true, "Shift", ACT_SHIFT, 1.35f),
                chr(true, 'z'), chr(true, 'x'), chr(true, 'c'), chr(true, 'v'), chr(true, 'b'));
        l.addRow(true, mk(true, "空格", ACT_SPACE, 1f));

        // 右半
        l.addRow(false,
                mk(false, "Del", ACT_DEL, 1f),
                mk(false, "←", ACT_LEFT, 1f),
                mk(false, "↑", ACT_UP, 1f),
                mk(false, "↓", ACT_DOWN, 1f),
                mk(false, "→", ACT_RIGHT, 1f));
        l.addRow(false, chr(false, 'y'), chr(false, 'u'), chr(false, 'i'), chr(false, 'o'), chr(false, 'p'));
        l.addRow(false, chr(false, 'h'), chr(false, 'j'), chr(false, 'k'), chr(false, 'l'), chr(false, ';'));
        l.addRow(false, chr(false, 'n'), chr(false, 'm'), chr(false, ','), chr(false, '.'), chr(false, '/'));
        l.addRow(false,
                mk(false, "退格", ACT_BACKSPACE, 1f),
                mk(false, "回车", ACT_ENTER, 1f));
        return l;
    }

    /**
     * 按屏幕尺寸计算两半面板与每个键的像素矩形。
     * 每次 onSizeChanged 调一次即可，结果被 hitTest 直接复用。
     */
    public void compute(float screenW, float screenH, float topBarH, float density) {
        float margin = 10f * density;
        float availH = screenH - topBarH - 6f * density;
        float ph = Math.min(screenH * 0.57f, availH);
        float pw = Math.min(screenW * 0.44f, 400f * density);
        float maxPw = screenW * 0.5f - 1.5f * margin;
        if (pw > maxPw) pw = maxPw;
        if (ph < 80f * density) ph = Math.min(availH, 80f * density);

        panelW = pw;
        panelH = ph;
        panelY = screenH - margin - ph;
        panelLeftX = margin;
        panelRightX = screenW - margin - pw;

        float pad = 7f * density;
        float gap = 4f * density;
        float rowH = (ph - 2f * pad - 4f * gap) / 5f;

        layoutSide(leftRows, panelLeftX, pad, gap, rowH);
        layoutSide(rightRows, panelRightX, pad, gap, rowH);
    }

    private void layoutSide(List<List<Key>> rows, float originX, float pad, float gap, float rowH) {
        float usable = panelW - 2f * pad;
        for (int r = 0; r < rows.size(); r++) {
            List<Key> row = rows.get(r);
            float total = 0f;
            for (Key k : row) total += k.weight;
            float gaps = gap * (row.size() - 1);
            float unit = (usable - gaps) / total;
            float x = originX + pad;
            float y = panelY + pad + r * (rowH + gap);
            for (Key k : row) {
                k.x = x;
                k.y = y;
                k.w = unit * k.weight;
                k.h = rowH;
                x += k.w + gap;
            }
        }
    }

    public float panelLeftX() { return panelLeftX; }
    public float panelRightX() { return panelRightX; }
    public float panelY() { return panelY; }
    public float panelW() { return panelW; }
    public float panelH() { return panelH; }

    public boolean inPanel(float x, float y) {
        if (y < panelY || y > panelY + panelH) return false;
        boolean l = x >= panelLeftX && x <= panelLeftX + panelW;
        boolean r = x >= panelRightX && x <= panelRightX + panelW;
        return l || r;
    }

    public Key hitTest(float x, float y) {
        for (Key k : keys) {
            if (k.contains(x, y)) return k;
        }
        return null;
    }

    /** Shift 组合：字母变大写，分号/逗号/句点/斜杠出对应上档符号 */
    public static char charFor(char base, boolean shift) {
        if (!shift) return base;
        if (base >= 'a' && base <= 'z') return (char) (base - 32);
        switch (base) {
            case ';': return ':';
            case ',': return '<';
            case '.': return '>';
            case '/': return '?';
            default: return base;
        }
    }
}
