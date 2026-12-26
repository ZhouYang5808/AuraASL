package com.AuraASL.desktop;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;

import java.util.ArrayList;

/**
 * 桌面窗口管理 + 内置应用（文件 / 终端 / 文本编辑器 / 设置 / 关于）。
 * 全部在同一个 Canvas 上绘制，窗口可拖动、可聚焦、可关闭。
 */
final class DeskWindows {
    static final int APP_FILES = 0;
    static final int APP_TERMINAL = 1;
    static final int APP_EDITOR = 2;
    static final int APP_SETTINGS = 3;
    static final int APP_ABOUT = 4;
    static final String[] NAMES = {"文件", "终端", "文本编辑器", "设置", "关于"};

    static final int TAP_NONE = 0;
    static final int TAP_SETTINGS_TOGGLE_KB = 1;
    static final int TAP_FILES = 2;

    static final int HIT_NONE = 0;
    static final int HIT_CLOSE = 1;
    static final int HIT_HEADER = 2;
    static final int HIT_CONTENT = 3;

    interface Host {
        void toggleKeyboard();
        boolean keyboardOpen();
        /** 分体键盘面板顶部 y，用来把当前窗口顶到键盘上方 */
        float keyboardTop();
        /** 左侧 Dock 的右边界 x，窗口贴合时从它右边开始，避免文字被 Dock 挡住 */
        float leftInset();
    }

    static final class Win {
        final int app;
        float x, y, w, h;

        // 终端
        MiniShell shell;
        StringBuilder input;
        final ArrayList<String> hist = new ArrayList<>();
        int histIdx;

        // 文本编辑器
        TextBuffer buf;

        // 文件
        int filesSel = -1;

        // 双指滚轮：内容纵向滚动（像素）
        float scrollY;
        float maxScrollPx;
        boolean followBottom = true;   // 终端：新输出时贴底
        boolean followCaret = true;    // 编辑器：输入时跟随光标

        // 键盘弹出时的“可见条带”适配
        boolean fitted;
        float preX, preY, preW, preH;

        Win(int app) {
            this.app = app;
            if (app == APP_TERMINAL) {
                shell = new MiniShell();
                input = new StringBuilder();
            } else if (app == APP_EDITOR) {
                buf = new TextBuffer();
            }
        }

        boolean isText() { return app == APP_TERMINAL || app == APP_EDITOR; }
    }

    static final class Hit {
        int type;
        Win win;
    }

    static final String[] FILE_ITEMS = {"桌面", "文档", "下载", "音乐", "图片", "视频", "回收站"};

    private final Ui ui;
    private final Host host;
    private final float d;
    private final ArrayList<Win> wins = new ArrayList<>();
    private Win textFocus;
    private int cascade;

    private float W, H, topBar;

    DeskWindows(Ui ui, Host host) {
        this.ui = ui;
        this.host = host;
        this.d = ui.d;
    }

    float headerH() { return 36f * d; }

    void resize(float w, float h, float topBarH) {
        W = w;
        H = h;
        topBar = topBarH;
        for (Win win : wins) clamp(win);
    }

    void clamp(Win w) {
        float minX = 8f * d, maxX = Math.max(minX, W - w.w - 8f * d);
        float minY = topBar + 3f * d, maxY = Math.max(minY, H - 64f * d);
        w.x = Ui.clamp(w.x, minX, maxX);
        w.y = Ui.clamp(w.y, minY, maxY);
    }

    boolean hasApp(int app) {
        return find(app) != null;
    }

    Win find(int app) {
        for (Win w : wins) if (w.app == app) return w;
        return null;
    }

    Win open(int app) {
        Win w = find(app);
        if (w == null) {
            w = new Win(app);
            float ww = Math.min(W * 0.58f, 600f * d);
            float wh = Math.min(H * 0.72f, 430f * d);
            float areaL = 84f * d, areaT = topBar + 8f * d, areaR = W - 12f * d, areaB = H - 12f * d;
            float cx = (areaL + areaR) / 2f, cy = (areaT + areaB) / 2f;
            int n = (cascade++ % 4) - 1;
            w.x = cx - ww / 2f + n * 18f * d;
            w.y = cy - wh / 2f + n * 14f * d;
            w.w = ww;
            w.h = wh;
            wins.add(w);
            clamp(w);
        } else {
            wins.remove(w);
            wins.add(w);
        }
        if (w.isText()) textFocus = w;
        if (host.keyboardOpen()) fitOne(w, host.keyboardTop());
        return w;
    }

    /** 键盘展开：把当前文本窗口顶到键盘上方可见条带里（记下原几何，收起时还原） */
    void fitAboveKeyboard() {
        if (!host.keyboardOpen()) return;
        float panelTop = host.keyboardTop();
        Win w = focusedText();
        if (w == null && !wins.isEmpty()) w = wins.get(wins.size() - 1);
        if (w == null) return;
        fitOne(w, panelTop);
    }

    private void fitOne(Win w, float panelTop) {
        if (!w.fitted) {
            w.preX = w.x; w.preY = w.y; w.preW = w.w; w.preH = w.h;
            w.fitted = true;
        }
        float y = topBar + 4f * d;
        float lx = host.leftInset() + 6f * d;
        w.x = lx;
        w.w = W - lx - 8f * d;
        w.y = y;
        w.h = Math.max(72f * d, panelTop - 8f * d - y);
    }

    void restoreFitted() {
        for (Win w : wins) {
            if (!w.fitted) continue;
            w.x = w.preX; w.y = w.preY; w.w = w.preW; w.h = w.preH;
            w.fitted = false;
        }
    }

    void bringToFront(Win w) {
        if (wins.remove(w)) wins.add(w);
    }

    void focusIfText(Win w) {
        if (w != null && w.isText()) textFocus = w;
    }

    void close(Win w) {
        wins.remove(w);
        if (textFocus == w) textFocus = null;
    }

    /** 关闭最顶层窗口；没有窗口返回 false */
    boolean closeTop() {
        if (wins.isEmpty()) return false;
        close(wins.get(wins.size() - 1));
        return true;
    }

    Hit hitTest(float px, float py) {
        for (int i = wins.size() - 1; i >= 0; i--) {
            Win w = wins.get(i);
            if (px < w.x || px > w.x + w.w || py < w.y || py > w.y + w.h) continue;
            Hit h = new Hit();
            h.win = w;
            float hh = headerH();
            if (py <= w.y + hh) {
                float bs = 22f * d;
                float bx = w.x + w.w - 10f * d - bs;
                float by = w.y + (hh - bs) / 2f;
                if (px >= bx - 3f * d && px <= bx + bs + 3f * d
                        && py >= by - 3f * d && py <= by + bs + 3f * d) {
                    h.type = HIT_CLOSE;
                } else {
                    h.type = HIT_HEADER;
                }
            } else {
                h.type = HIT_CONTENT;
            }
            return h;
        }
        return null;
    }

    // ---------------- 双指滚轮 ----------------

    /** 双指上下滑：dyPx > 0 表示手指向下滑（往前翻，看更早的内容） */
    boolean scroll(float dyPx) {
        Win w = wins.isEmpty() ? null : wins.get(wins.size() - 1);
        if (w == null) return false;
        if (w.app != APP_TERMINAL && w.app != APP_EDITOR && w.app != APP_FILES) return false;
        float before = w.scrollY;
        w.scrollY = Ui.clamp(w.scrollY - dyPx, 0f, Math.max(0f, w.maxScrollPx));
        if (w.app == APP_TERMINAL) {
            w.followBottom = w.scrollY >= w.maxScrollPx - 0.5f;
        } else if (w.app == APP_EDITOR) {
            w.followCaret = false;
        }
        return w.scrollY != before;
    }

    // ---------------- 文本输入路由 ----------------

    private Win focusedText() {
        if (textFocus != null && wins.contains(textFocus)) return textFocus;
        for (int i = wins.size() - 1; i >= 0; i--) {
            Win w = wins.get(i);
            if (w.isText()) return w;
        }
        return null;
    }

    private Win targetOrOpen() {
        Win w = focusedText();
        if (w == null) w = open(APP_EDITOR);
        textFocus = w;
        return w;
    }

    void typeChar(char c) {
        Win w = targetOrOpen();
        if (w.app == APP_EDITOR) {
            w.buf.insert(c);
            w.followCaret = true;
        } else {
            if (w.input.length() > 400) w.input.setLength(400);
            w.input.append(c);
            w.followBottom = true;
        }
    }

    void backspace() {
        Win w = focusedText();
        if (w == null) return;
        if (w.app == APP_EDITOR) {
            w.buf.backspace();
            w.followCaret = true;
        } else {
            if (w.input.length() > 0) w.input.setLength(w.input.length() - 1);
            w.followBottom = true;
        }
    }

    void deleteForward() {
        Win w = focusedText();
        if (w != null && w.app == APP_EDITOR) {
            w.buf.deleteForward();
            w.followCaret = true;
        }
    }

    void tab() {
        Win w = focusedText();
        if (w == null) return;
        if (w.app == APP_EDITOR) {
            w.buf.insert("  ");
            w.followCaret = true;
        } else {
            w.input.append("  ");
            w.followBottom = true;
        }
    }

    void enter() {
        Win w = focusedText();
        if (w == null) return;
        if (w.app == APP_EDITOR) {
            w.buf.insert('\n');
            w.followCaret = true;
            return;
        }
        String line = w.input.toString();
        if (!line.trim().isEmpty()) {
            w.hist.add(line);
            if (w.hist.size() > 60) w.hist.remove(0);
        }
        w.histIdx = w.hist.size();
        w.shell.run(line);
        w.followBottom = true;
        w.input.setLength(0);
        while (w.shell.screen().size() > 300) w.shell.screen().remove(0);
    }

    void arrow(int dir) {
        Win w = focusedText();
        if (w == null) return;
        if (w.app == APP_EDITOR) {
            if (dir == KeyboardLayout.ACT_LEFT) w.buf.moveLeft();
            else if (dir == KeyboardLayout.ACT_RIGHT) w.buf.moveRight();
            w.followCaret = true;
            return;
        }
        // 终端：↑ / ↓ 翻命令历史
        if (w.app == APP_TERMINAL) {
            if (w.hist.isEmpty()) return;
            if (dir == KeyboardLayout.ACT_UP) {
                if (w.histIdx > 0) w.histIdx--;
            } else if (dir == KeyboardLayout.ACT_DOWN) {
                if (w.histIdx < w.hist.size() - 1) w.histIdx++;
                else {
                    w.histIdx = w.hist.size();
                    w.input.setLength(0);
                    return;
                }
            } else {
                return;
            }
            w.input.setLength(0);
            if (w.histIdx >= 0 && w.histIdx < w.hist.size()) w.input.append(w.hist.get(w.histIdx));
            w.followBottom = true;
        }
    }

    /** Ctrl+C：终端里取消当前行 */
    void interrupt() {
        Win w = focusedText();
        if (w != null && w.app == APP_TERMINAL) {
            w.shell.screen().add(w.shell.prompt() + w.input + "^C");
            w.input.setLength(0);
            w.followBottom = true;
        }
    }

    /** Ctrl+L：清屏 */
    void clearScreen() {
        Win w = focusedText();
        if (w != null && w.app == APP_TERMINAL) {
            w.shell.clear();
            w.input.setLength(0);
            w.followBottom = true;
        }
    }

    // ---------------- 内容点击 ----------------

    int tapContent(Win w, float px, float py) {
        float contentTop = w.y + headerH();
        if (w.app == APP_FILES) {
            float padX = 14f * d;
            float cellW = (w.w - 2f * padX) / 4f;
            float cellH = 80f * d;
            float gx = px - (w.x + padX);
            float gy = py - (contentTop + 36f * d + 8f * d) + w.scrollY;
            if (gx >= 0 && gy >= 0) {
                int col = (int) (gx / cellW);
                int row = (int) (gy / cellH);
                int idx = row * 4 + col;
                if (col >= 0 && col < 4 && idx >= 0 && idx < FILE_ITEMS.length) {
                    w.filesSel = (w.filesSel == idx) ? -1 : idx;
                    return TAP_FILES;
                }
            }
            return TAP_NONE;
        }
        if (w.app == APP_SETTINGS) {
            float hh = w.h - headerH();
            float rowH = (hh - 8f * d) / 4f;
            int row = (int) ((py - (contentTop + 4f * d)) / rowH);
            if (row == 2) {
                host.toggleKeyboard();
                return TAP_SETTINGS_TOGGLE_KB;
            }
            return TAP_NONE;
        }
        if (w.isText()) textFocus = w;
        return TAP_NONE;
    }

    // ---------------- 绘制入口 ----------------

    void draw(Canvas c) {
        for (Win w : wins) drawWin(c, w);
    }

    private String titleFor(Win w) {
        switch (w.app) {
            case APP_TERMINAL: return "终端 — 演示";
            case APP_EDITOR: return "文本编辑器 — 未命名";
            case APP_FILES: return "文件 — 主目录";
            case APP_SETTINGS: return "设置";
            default: return "关于 AuraASL 桌面";
        }
    }

    private float radius() { return 12f * d; }

    private void drawWin(Canvas c, Win w) {
        Ui u = ui;
        float r = radius();

        // 阴影（多层叠加，避免依赖软件层）
        u.f.setStyle(Paint.Style.FILL);
        for (int i = 4; i >= 1; i--) {
            float e = i * 2.4f * d;
            u.f.setColor(0x12000000);
            c.drawRoundRect(w.x - e, w.y - e + 5f * d, w.x + w.w + e, w.y + w.h + e + 5f * d,
                    r + e, r + e, u.f);
        }

        Path clip = u.path;
        clip.reset();
        clip.addRoundRect(w.x, w.y, w.x + w.w, w.y + w.h, r, r, Path.Direction.CW);

        c.save();
        c.clipPath(clip);

        float hh = headerH();

        // 顶栏（Yaru 风深色头）
        u.f.setColor(0xFF2E2F33);
        c.drawRect(w.x, w.y, w.x + w.w, w.y + hh, u.f);
        u.f.setColor(0x66000000);
        c.drawRect(w.x, w.y + hh - 1f * d, w.x + w.w, w.y + hh, u.f);

        // 标题
        u.setText(u.t, 13.5f * d, 0xFFF4F2EE, true);
        u.textC(c, titleFor(w), w.x + w.w / 2f, w.y + hh / 2f, u.t);

        // 关闭按钮
        float bs = 22f * d;
        float bx = w.x + w.w - 10f * d - bs;
        float by = w.y + (hh - bs) / 2f;
        u.f.setColor(0x26FFFFFF);
        u.f.setStyle(Paint.Style.FILL);
        c.drawRoundRect(bx, by, bx + bs, by + bs, bs / 2f, bs / 2f, u.f);
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(1.8f * d);
        u.s.setColor(0xFFF2F2F2);
        c.drawLine(bx + bs * 0.33f, by + bs * 0.33f, bx + bs * 0.67f, by + bs * 0.67f, u.s);
        c.drawLine(bx + bs * 0.67f, by + bs * 0.33f, bx + bs * 0.33f, by + bs * 0.67f, u.s);

        // 内容区
        c.save();
        c.clipRect(w.x, w.y + hh, w.x + w.w, w.y + w.h);
        try {
            switch (w.app) {
                case APP_TERMINAL: drawTerminal(c, w, w.x, w.y + hh, w.w, w.h - hh); break;
                case APP_EDITOR: drawEditor(c, w, w.x, w.y + hh, w.w, w.h - hh); break;
                case APP_FILES: drawFiles(c, w, w.x, w.y + hh, w.w, w.h - hh); break;
                case APP_SETTINGS: drawSettings(c, w, w.x, w.y + hh, w.w, w.h - hh); break;
                default: drawAbout(c, w, w.x, w.y + hh, w.w, w.h - hh); break;
            }
        } finally {
            c.restore();
        }

        // 滚动条（可滚动时显示，橙色半透明小条）
        if (w.maxScrollPx > 0.5f) {
            float viewH = w.h - hh;
            float trackH = viewH - 12f * d;
            if (trackH > 12f * d) {
                float ratio = viewH / (viewH + w.maxScrollPx);
                float barH = Math.max(24f * d, trackH * ratio);
                float t = w.scrollY / w.maxScrollPx;
                float sby = w.y + hh + 6f * d + t * (trackH - barH);
                u.f.setStyle(Paint.Style.FILL);
                u.f.setColor(0x66E95420);
                c.drawRoundRect(w.x + w.w - 5.5f * d, sby, w.x + w.w - 2.5f * d, sby + barH,
                        2f * d, 2f * d, u.f);
            }
        }
        c.restore();

        // 外框
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(1.2f * d);
        u.s.setColor(0x59000000);
        c.drawRoundRect(w.x, w.y, w.x + w.w, w.y + w.h, r, r, u.s);
    }

    // ---------------- 终端 ----------------

    /** 按像素宽度折行（中英文混排也不会溢出） */
    private static void wrap(Paint p, String s, float maxW, ArrayList<String> out) {
        if (s.isEmpty()) {
            out.add("");
            return;
        }
        int start = 0;
        float w = 0;
        for (int i = 0; i < s.length(); i++) {
            float cw = p.measureText(s, i, i + 1);
            if (w + cw > maxW && i > start) {
                out.add(s.substring(start, i));
                start = i;
                w = 0;
            }
            w += cw;
        }
        out.add(s.substring(start));
    }

    private void drawTerminal(Canvas c, Win w, float x, float y, float ww, float hh) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFF300A24);
        c.drawRect(x, y, x + ww, y + hh, u.f);

        boolean compact = hh < 140f * d;   // 键盘弹出时的矮条带：压紧行距与边距
        float padX = 12f * d, padY = (compact ? 5f : 9f) * d;
        Paint mp = u.m;
        mp.setTypeface(Typeface.MONOSPACE);
        mp.setTextSize((compact ? 11.5f : 12.5f) * d);
        float lineH = (compact ? 14f : 17f) * d;
        float maxW = ww - 2f * padX;

        ArrayList<String> lines = new ArrayList<>();
        ArrayList<Integer> kinds = new ArrayList<>(); // 0 输出 1 历史命令行 2 当前输入行
        for (String s : w.shell.screen()) {
            int kind = s.startsWith(MiniShell.USER_HOST) ? 1 : 0;
            ArrayList<String> tmp = new ArrayList<>();
            wrap(mp, s, maxW, tmp);
            for (String t : tmp) {
                lines.add(t);
                kinds.add(kind);
            }
        }

        String prompt = w.shell.prompt();
        String in = w.input.toString();
        String comb = prompt + in;
        int firstInput = lines.size();
        ArrayList<String> tmp = new ArrayList<>();
        wrap(mp, comb, maxW, tmp);
        for (String t : tmp) {
            lines.add(t);
            kinds.add(2);
        }

        int total = lines.size();
        float viewH = hh - 2f * padY;
        w.maxScrollPx = Math.max(0f, total * lineH - viewH);
        if (w.followBottom) w.scrollY = w.maxScrollPx;
        w.scrollY = Ui.clamp(w.scrollY, 0f, w.maxScrollPx);

        Paint.FontMetrics fm = mp.getFontMetrics();
        float fh = fm.descent - fm.ascent;
        float topY = y + padY;
        float baseX = x + padX;
        int first = Math.max(0, (int) (w.scrollY / lineH));
        for (int i = first; i < total; i++) {
            float lineTop = topY + i * lineH - w.scrollY;
            if (lineTop >= y + hh) break;
            if (lineTop + lineH <= y) continue;
            float baseline = lineTop + (lineH - fh) / 2f - fm.ascent;
            String line = lines.get(i);
            int kind = kinds.get(i);
            if (kind == 2 && i == firstInput && line.length() > 0) {
                // 第一段输入行：提示符绿色、输入白色；二者以真实像素宽度拼接
                int pp = Math.min(prompt.length(), line.length());
                String pstr = line.substring(0, pp);
                mp.setColor(0xFF9FE37F);
                c.drawText(pstr, baseX, baseline, mp);
                if (pp < line.length()) {
                    float pw = mp.measureText(pstr);
                    mp.setColor(0xFFFFFFFF);
                    c.drawText(line.substring(pp), baseX + pw, baseline, mp);
                }
            } else if (kind == 2) {
                mp.setColor(0xFFFFFFFF);
                c.drawText(line, baseX, baseline, mp);
            } else if (kind == 1) {
                mp.setColor(0xFF9FE37F);
                c.drawText(line, baseX, baseline, mp);
            } else {
                mp.setColor(0xFFEEEEEC);
                c.drawText(line, baseX, baseline, mp);
            }
        }

        // 输入光标（当前输入行可见时才画）
        if (!lines.isEmpty()) {
            int li = total - 1;
            float lineTop = topY + li * lineH - w.scrollY;
            if (lineTop + lineH > y && lineTop < y + hh) {
                float lastBase = lineTop + (lineH - fh) / 2f - fm.ascent;
                float cx = baseX + mp.measureText(lines.get(li)) + 1f * d;
                float cw = Math.max(2f * d, mp.measureText("M"));
                if (cx + cw > x + ww - padX) cx = x + ww - padX - cw;
                u.f.setStyle(Paint.Style.FILL);
                u.f.setColor(0xE6E95420);
                c.drawRect(cx, lastBase + fm.ascent, cx + cw, lastBase + fm.descent, u.f);
            }
        }
    }

    // ---------------- 文本编辑器 ----------------

    private void drawEditor(Canvas c, Win w, float x, float y, float ww, float hh) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFFCFBF8);
        c.drawRect(x, y, x + ww, y + hh, u.f);

        boolean compact = hh < 130f * d;
        float padX = 16f * d, padTop = (compact ? 5f : 12f) * d;
        u.setText(u.t, (compact ? 12.5f : 14f) * d, 0xFF2E3436, false);
        float lineH = (compact ? 16f : 21f) * d;
        float maxW = ww - 2f * padX;

        String text = w.buf.text();
        ArrayList<String> lines = new ArrayList<>();
        ArrayList<Integer> starts = new ArrayList<>();
        int start = 0;
        float curW = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n') {
                lines.add(text.substring(start, i));
                starts.add(start);
                start = i + 1;
                curW = 0;
                continue;
            }
            float cw = u.t.measureText(text, i, i + 1);
            if (curW + cw > maxW && i > start) {
                lines.add(text.substring(start, i));
                starts.add(start);
                start = i;
                curW = 0;
            }
            curW += cw;
        }
        lines.add(text.substring(start));
        starts.add(start);

        int caret = w.buf.caret();
        int caretLine = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (starts.get(i) <= caret) caretLine = i;
        }
        int caretCol = caret - starts.get(caretLine);
        String caretLineText = lines.get(caretLine);
        if (caretCol > caretLineText.length()) caretCol = caretLineText.length();

        float viewH = hh - 2f * padTop;
        w.maxScrollPx = Math.max(0f, lines.size() * lineH - viewH);
        if (w.followCaret) {
            // 光标所在行保持在视口底部
            w.scrollY = Ui.clamp(caretLine * lineH - viewH + lineH, 0f, w.maxScrollPx);
        } else {
            w.scrollY = Ui.clamp(w.scrollY, 0f, w.maxScrollPx);
        }

        Paint.FontMetrics fm = u.t.getFontMetrics();
        float fh = fm.descent - fm.ascent;
        int first = Math.max(0, (int) (w.scrollY / lineH));
        for (int i = first; i < lines.size(); i++) {
            float lineTop = y + padTop + i * lineH - w.scrollY;
            if (lineTop >= y + hh) break;
            float baseline = lineTop + (lineH - fh) / 2f - fm.ascent;
            c.drawText(lines.get(i), x + padX, baseline, u.t);
        }

        if (text.isEmpty()) {
            u.t.setColor(0xFF9AA0A6);
            float baseline = y + padTop + (lineH - fh) / 2f - fm.ascent;
            c.drawText("在这里输入…", x + padX, baseline, u.t);
        }

        // 光标
        float caretTop = y + padTop + caretLine * lineH - w.scrollY;
        if (caretTop + lineH > y && caretTop < y + hh) {
            float baseline = caretTop + (lineH - fh) / 2f - fm.ascent;
            float cx = x + padX + u.t.measureText(caretLineText.substring(0, caretCol));
            u.f.setStyle(Paint.Style.FILL);
            u.f.setColor(0xFFE95420);
            c.drawRect(cx, baseline + fm.ascent, cx + 1.8f * d, baseline + fm.descent, u.f);
        }
    }

    // ---------------- 文件 ----------------

    private void drawFiles(Canvas c, Win w, float x, float y, float ww, float hh) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFFAFAF9);
        c.drawRect(x, y, x + ww, y + hh, u.f);

        // 路径条
        float barH = 36f * d;
        u.f.setColor(0xFFF1F0ED);
        c.drawRect(x, y, x + ww, y + barH, u.f);
        u.f.setColor(0xFFE2E0DC);
        c.drawRect(x, y + barH - 1f * d, x + ww, y + barH, u.f);
        u.setText(u.t, 13f * d, 0xFF2E3436, true);
        u.textL(c, "主目录", x + 16f * d, y + barH / 2f, u.t);
        u.setText(u.t, 11f * d, 0xFF8A8F94, false);
        u.textR(c, "7 个项目", x + ww - 16f * d, y + barH / 2f, u.t);

        // 网格
        float padX = 14f * d;
        float cellW = (ww - 2f * padX) / 4f;
        float cellH = 80f * d;
        int rows = (FILE_ITEMS.length + 3) / 4;
        float contentH = 8f * d + rows * cellH;
        w.maxScrollPx = Math.max(0f, contentH - (hh - barH));
        w.scrollY = Ui.clamp(w.scrollY, 0f, w.maxScrollPx);
        float gy0 = y + barH + 8f * d - w.scrollY;

        c.save();
        c.clipRect(x, y + barH, x + ww, y + hh);
        for (int i = 0; i < FILE_ITEMS.length; i++) {
            int col = i % 4, row = i / 4;
            float cx = x + padX + col * cellW + cellW / 2f;
            float cy = gy0 + row * cellH + cellH / 2f;
            float top = gy0 + row * cellH;
            if (w.filesSel == i) {
                u.fillRound(c, x + padX + col * cellW + 3f * d, top + 2f * d,
                        x + padX + (col + 1) * cellW - 3f * d, top + cellH - 2f * d, 10f * d, 0x22E95420);
                u.strokeRound(c, x + padX + col * cellW + 3f * d, top + 2f * d,
                        x + padX + (col + 1) * cellW - 3f * d, top + cellH - 2f * d, 10f * d, 1.5f * d, 0x99E95420);
            }
            Icons.folder(c, u, cx, cy - 10f * d, 32f * d);
            u.setText(u.t, 11.5f * d, 0xFF33383D, false);
            u.textC(c, FILE_ITEMS[i], cx, cy + 22f * d, u.t);
        }
        c.restore();
    }

    // ---------------- 设置 ----------------

    // ---------------- 设置 ----------------

    private static final String[][] SETTINGS_ROWS = {
            {"外观", "Ubuntu 风格 · 横屏 · 全屏沉浸"},
            {"输入", "直接点按 · 长按拖图标 · 双指滚动"},
            {"分体键盘", "点右侧开关，或右上角「键盘」按钮"},
            {"关于", "AuraASL 桌面 1.0 · com.AuraASL.desktop"},
    };

    private void drawSettings(Canvas c, Win w, float x, float y, float ww, float hh) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFFAFAF9);
        c.drawRect(x, y, x + ww, y + hh, u.f);

        float rowH = (hh - 8f * d) / 4f;
        float padX = 16f * d;
        boolean kbOn = host.keyboardOpen();
        for (int i = 0; i < 4; i++) {
            float top = y + 4f * d + i * rowH;
            float cy = top + rowH / 2f;
            u.setText(u.t, 13.5f * d, 0xFF2E3436, true);
            u.textL(c, SETTINGS_ROWS[i][0], x + padX, cy - 9f * d, u.t);
            u.setText(u.t, 11f * d, 0xFF7A8085, false);
            u.textL(c, SETTINGS_ROWS[i][1], x + padX, cy + 10f * d, u.t);

            if (i == 2) {
                // 拨动开关
                float sw = 40f * d, sh = 22f * d;
                float sl = x + ww - padX - sw, st = cy - sh / 2f;
                u.fillRound(c, sl, st, sl + sw, st + sh, sh / 2f, kbOn ? 0xFFE95420 : 0xFFC6C8CB);
                float kr = sh * 0.40f;
                float kx = kbOn ? sl + sw - sh / 2f : sl + sh / 2f;
                u.f.setStyle(Paint.Style.FILL);
                u.f.setColor(0xFFFFFFFF);
                c.drawCircle(kx, cy, kr, u.f);
            }
            if (i < 3) {
                u.f.setColor(0xFFECEAE6);
                c.drawRect(x + padX, top + rowH - 0.5f * d, x + ww - padX, top + rowH + 0.5f * d, u.f);
            }
        }
    }

    // ---------------- 关于 ----------------

    private void drawAbout(Canvas c, Win w, float x, float y, float ww, float hh) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFFAFAF9);
        c.drawRect(x, y, x + ww, y + hh, u.f);

        float cx = x + ww / 2f;
        Icons.about(c, u, cx, y + 38f * d, 46f * d);

        u.setText(u.t, 18f * d, 0xFF2E3436, true);
        u.textC(c, "AuraASL 桌面", cx, y + 78f * d, u.t);
        u.setText(u.t, 11.5f * d, 0xFF6E7478, false);
        u.textC(c, "版本 1.0 · Ubuntu 风格图形桌面（横屏）", cx, y + 98f * d, u.t);

        String[] info = {
                "包名　com.AuraASL.desktop",
                "输入　直接触控 + 双指滚轮 + 分体键盘",
                "参考　Ubuntu 24.04 GNOME · Yaru 配色",
                "实现　纯 Canvas 自绘，零 UI 三方库",
        };
        u.setText(u.t, 11.5f * d, 0xFF4F555A, false);
        for (int i = 0; i < info.length; i++) {
            u.textC(c, info[i], cx, y + 122f * d + i * 18f * d, u.t);
        }
        u.setText(u.t, 10f * d, 0xFF9AA0A6, false);
        u.textC(c, "AuraASL 项目 · 2026", cx, y + hh - 14f * d, u.t);
    }
}
