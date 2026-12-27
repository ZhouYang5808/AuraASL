package com.AuraASL.desktop;

import java.util.ArrayList;
import java.util.List;

/**
 * 分体键盘的纯几何模型（不依赖 Android，可在宿主 JVM 上单测）。
 *
 * 1.5 起补全为完整 QWERTY（每半 7 列 × 5 行，共 64 键）：
 *   左半：Esc 1 2 3 4 5 - / Tab QWERT[ / Ctrl ASDFG] / Shift ZXCVB\ / Alt ` 空格
 *   右半：6 7 8 9 0 = Del / YUIOP;' / HJKL,./ / NM ←↑↓→ / Home End PgUp PgDn 退格 回车
 * 数字与符号按 Shift 给出上档（!@#$%^&*()_+{}|:"<>?~），另支持 Ctrl / Alt 锁存。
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
    public static final int ACT_ALT = 13;
    public static final int ACT_HOME = 14;
    public static final int ACT_END = 15;
    public static final int ACT_PGUP = 16;
    public static final int ACT_PGDN = 17;

    public static final int ROWS = 5;

    public static final class Key {
        public final boolean left;
        public final String label;
        /** ACT_CHAR 时为基准小写 / 未上档字符，其余动作无意义 */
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
            return action == ACT_SHIFT || action == ACT_CTRL || action == ACT_ALT;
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

    private static Key mk(boolean left, String label, int action) {
        return new Key(left, label, '\0', action, 1f);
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

        // -------- 左半：数字行 / QWERT / ASDFG / ZXCVB / 修饰键 + 空格 --------
        l.addRow(true,
                mk(true, "Esc", ACT_ESC, 1.15f),
                chr(true, '1'), chr(true, '2'), chr(true, '3'), chr(true, '4'), chr(true, '5'),
                chr(true, '-'));
        l.addRow(true,
                mk(true, "Tab", ACT_TAB, 1.15f),
                chr(true, 'q'), chr(true, 'w'), chr(true, 'e'), chr(true, 'r'), chr(true, 't'),
                chr(true, '['));
        l.addRow(true,
                mk(true, "Ctrl", ACT_CTRL, 1.15f),
                chr(true, 'a'), chr(true, 's'), chr(true, 'd'), chr(true, 'f'), chr(true, 'g'),
                chr(true, ']'));
        l.addRow(true,
                mk(true, "Shift", ACT_SHIFT, 1.3f),
                chr(true, 'z'), chr(true, 'x'), chr(true, 'c'), chr(true, 'v'), chr(true, 'b'),
                chr(true, '\\'));
        l.addRow(true,
                mk(true, "Alt", ACT_ALT, 1.1f),
                chr(true, '`'),
                mk(true, "空格", ACT_SPACE, 3.6f));

        // -------- 右半：数字行 / YUIOP / HJKL / NM + 方向键 / 导航 + 退格回车 --------
        l.addRow(false,
                chr(false, '6'), chr(false, '7'), chr(false, '8'), chr(false, '9'), chr(false, '0'),
                chr(false, '='),
                mk(false, "Del", ACT_DEL, 1.15f));
        l.addRow(false,
                chr(false, 'y'), chr(false, 'u'), chr(false, 'i'), chr(false, 'o'), chr(false, 'p'),
                chr(false, ';'), chr(false, '\''));
        l.addRow(false,
                chr(false, 'h'), chr(false, 'j'), chr(false, 'k'), chr(false, 'l'),
                chr(false, ','), chr(false, '.'), chr(false, '/'));
        l.addRow(false,
                chr(false, 'n'), chr(false, 'm'),
                mk(false, "←", ACT_LEFT), mk(false, "↑", ACT_UP),
                mk(false, "↓", ACT_DOWN), mk(false, "→", ACT_RIGHT));
        l.addRow(false,
                mk(false, "Home", ACT_HOME, 1.15f),
                mk(false, "End", ACT_END, 1.15f),
                mk(false, "PgUp", ACT_PGUP, 1.35f),
                mk(false, "PgDn", ACT_PGDN, 1.35f),
                mk(false, "退格", ACT_BACKSPACE, 1.45f),
                mk(false, "回车", ACT_ENTER, 1.55f));
        return l;
    }

    /**
     * 按屏幕尺寸计算两半面板与每个键的像素矩形。
     * 每次 onSizeChanged 调一次即可，结果被 hitTest 直接复用。
     */
    public void compute(float screenW, float screenH, float topBarH, float density) {
        float margin = 8f * density;
        float availH = screenH - topBarH - 6f * density;
        // 1.5：面板更矮（键帽更小），给终端留出更多可见条带
        float ph = Math.min(screenH * 0.47f, availH);
        float minPh = 5f * 25f * density + 2f * 6f * density + 4f * 3.5f * density;
        if (ph < minPh) ph = Math.min(availH, minPh);
        float pw = Math.min(screenW * 0.44f, 400f * density);
        float maxPw = screenW * 0.5f - 1.5f * margin;
        if (pw > maxPw) pw = maxPw;

        panelW = pw;
        panelH = ph;
        panelY = screenH - margin - ph;
        panelLeftX = margin;
        panelRightX = screenW - margin - pw;

        float pad = 6f * density;
        float gap = 3.5f * density;
        float rowH = (ph - 2f * pad - (ROWS - 1) * gap) / ROWS;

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

    /** Shift 组合：字母大写、数字与符号出上档（!@#$%^&*()_+{}|:"<>?~） */
    public static char charFor(char base, boolean shift) {
        if (!shift) return base;
        if (base >= 'a' && base <= 'z') return (char) (base - 32);
        if (base >= '1' && base <= '9') return "!@#$%^&*(".charAt(base - '1');
        if (base == '0') return ')';
        switch (base) {
            case '-': return '_';
            case '=': return '+';
            case '[': return '{';
            case ']': return '}';
            case '\\': return '|';
            case ';': return ':';
            case '\'': return '"';
            case ',': return '<';
            case '.': return '>';
            case '/': return '?';
            case '`': return '~';
            default: return base;
        }
    }
}
