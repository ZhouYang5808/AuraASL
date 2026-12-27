package com.AuraASL.desktop;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * Chrome 深色风格顶栏的绘制器：标签栏 + 导航工具栏 + 地址栏 + 下拉菜单。
 * 只依赖 android.graphics，宿主预览机用同一套代码出效果图。
 */
final class BrowserChromeRenderer {
    static final int TAB_STRIP_BG = 0xFF1F2023;
    static final int TOOLBAR_BG = 0xFF35363A;
    static final int ACTIVE_TAB_BG = 0xFF35363A;
    static final int ADDRESS_BG = 0xFF202124;
    static final int TEXT = 0xFFE8EAED;
    static final int MUTED = 0xFF9AA0A6;
    static final int DISABLED = 0xFF5F6368;
    static final int ACCENT = 0xFF8AB4F8;
    static final int DIVIDER = 0xFF292A2D;
    static final int MENU_BG = 0xFF292A2D;

    static final int PRESS_NONE = 0;
    static final int PRESS_BACK = 1;
    static final int PRESS_FWD = 2;
    static final int PRESS_RELOAD = 3;
    static final int PRESS_EXT = 4;
    static final int PRESS_MENU = 5;
    static final int PRESS_MIN = 6;
    static final int PRESS_MAX = 7;
    static final int PRESS_CLOSE = 8;
    static final int PRESS_ADD = 9;
    static final int PRESS_ADDRESS = 10;
    static final int PRESS_TAB_BASE = 100;

    /** 绘制所需状态（由 BrowserWindow / 预览机填充）。 */
    static final class State {
        int tabCount;
        int activeTab;
        String[] titles = new String[0];
        String url = "";
        boolean canGoBack, canGoForward, loading;
        int progress;
        boolean editing;
        String editText = "";
        boolean selectAll;
        int caret;
        boolean menuOpen;
        int pressed = PRESS_NONE;
        int pressedTabClose = -1;
        boolean maximized;
        int extensionCount;
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint s = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rf = new RectF();
    private final Path path = new Path();
    private static final int[] FAV_COLORS = {
            0xFF4285F4, 0xFF34A853, 0xFFA142F4, 0xFFF4B400, 0xFF00ACC1, 0xFFE95420, 0xFF7CB342
    };

    BrowserChromeRenderer() {
        s.setStyle(Paint.Style.STROKE);
        s.setStrokeCap(Paint.Cap.ROUND);
        s.setStrokeJoin(Paint.Join.ROUND);
    }

    void draw(Canvas c, Ui ui, BrowserChromeLayout lay, State st) {
        float d = lay.density;
        float w = lay.width;
        float h = lay.totalH;

        // 背景
        p.setStyle(Paint.Style.FILL);
        p.setColor(TAB_STRIP_BG);
        c.drawRect(0, 0, w, h, p);
        p.setColor(TOOLBAR_BG);
        c.drawRect(0, lay.tabStripH, w, h, p);
        p.setColor(DIVIDER);
        c.drawRect(0, lay.tabStripH - 1f, w, lay.tabStripH, p);

        // 标签
        for (int i = 0; i < lay.tabCount; i++) {
            BrowserChromeLayout.R r = lay.tabs[i];
            boolean active = i == st.activeTab;
            if (active) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(ACTIVE_TAB_BG);
                c.drawRoundRect(r.l, r.t, r.r, lay.tabStripH + 8f * d, 8f * d, 8f * d, p);
            } else if (st.pressed == PRESS_TAB_BASE + i) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0x1AFFFFFF);
                c.drawRoundRect(r.l, r.t + 2f * d, r.r, r.b - 2f * d, 6f * d, 6f * d, p);
            }
            // favicon
            float fcx = r.l + (lay.compact ? 12f : 15f) * d;
            float fcy = (r.t + r.b) / 2f;
            float fr = (lay.compact ? 5.2f : 6.4f) * d;
            p.setStyle(Paint.Style.FILL);
            p.setColor(FAV_COLORS[i % FAV_COLORS.length]);
            c.drawCircle(fcx, fcy, fr, p);
            String title = st.titles != null && i < st.titles.length && st.titles[i] != null && !st.titles[i].isEmpty()
                    ? st.titles[i] : "新标签页";
            String initial = title.trim().isEmpty() ? "A" : title.trim().substring(0, 1).toUpperCase();
            t.setTypeface(Ui.SANS_BOLD);
            t.setTextSize(fr * 1.25f);
            t.setColor(0xFFFFFFFF);
            c.drawText(initial, fcx - t.measureText(initial) / 2f, fcy - (t.getFontMetrics().ascent + t.getFontMetrics().descent) / 2f, t);

            // 标题
            float tx = fcx + fr + 5f * d;
            float limit = r.r - (lay.compact ? 14f : 24f) * d;
            t.setTypeface(Ui.SANS);
            t.setTextSize((lay.compact ? 10f : 11.5f) * d);
            t.setColor(active ? TEXT : MUTED);
            String shown = fitText(t, title, Math.max(0f, limit - tx));
            c.save();
            c.clipRect(tx, r.t, Math.max(tx, limit), r.b);
            c.drawText(shown, tx, fcy - (t.getFontMetrics().ascent + t.getFontMetrics().descent) / 2f, t);
            c.restore();

            // 关闭按钮
            if (i == st.activeTab || (r.r - r.l) > 88f * d) {
                BrowserChromeLayout.R cr = lay.tabClose[i];
                if (st.pressedTabClose == i) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(0x33FFFFFF);
                    c.drawCircle((cr.l + cr.r) / 2f, (cr.t + cr.b) / 2f, cr.r - cr.l, p);
                }
                drawX(c, (cr.l + cr.r) / 2f, (cr.t + cr.b) / 2f, (lay.compact ? 3.2f : 3.8f) * d,
                        active ? TEXT : MUTED, 1.35f * d);
            }
        }
        // 新建标签 +
        {
            BrowserChromeLayout.R r = lay.addTab;
            float cx = (r.l + r.r) / 2f, cy = (r.t + r.b) / 2f;
            if (st.pressed == PRESS_ADD) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0x26FFFFFF);
                c.drawCircle(cx, cy, 11f * d, p);
            }
            s.setColor(st.tabCount >= 6 ? DISABLED : TEXT);
            s.setStrokeWidth(1.7f * d);
            float q = (lay.compact ? 4.2f : 5f) * d;
            c.drawLine(cx - q, cy, cx + q, cy, s);
            c.drawLine(cx, cy - q, cx, cy + q, s);
        }

        // 窗口按钮：最小化 / 最大化 / 关闭
        drawWindowControls(c, lay, st);

        // 导航按钮
        float bcx = (lay.backBtn.l + lay.backBtn.r) / 2f, bcy = (lay.backBtn.t + lay.backBtn.b) / 2f;
        float fcx2 = (lay.fwdBtn.l + lay.fwdBtn.r) / 2f;
        float rcx = (lay.reloadBtn.l + lay.reloadBtn.r) / 2f;
        if (st.pressed == PRESS_BACK) circleHover(c, bcx, bcy, 16f * d);
        if (st.pressed == PRESS_FWD) circleHover(c, fcx2, bcy, 16f * d);
        if (st.pressed == PRESS_RELOAD) circleHover(c, rcx, bcy, 16f * d);
        drawArrow(c, bcx, bcy, false, st.canGoBack ? TEXT : DISABLED, d);
        drawArrow(c, fcx2, bcy, true, st.canGoForward ? TEXT : DISABLED, d);
        if (st.loading) drawX(c, rcx, bcy, 4.6f * d, TEXT, 1.8f * d);
        else drawReload(c, rcx, bcy, 6f * d, TEXT, d);

        // 地址栏
        BrowserChromeLayout.R a = lay.address;
        float ar = (a.b - a.t) / 2f;
        p.setStyle(Paint.Style.FILL);
        p.setColor(ADDRESS_BG);
        c.drawRoundRect(a.l, a.t, a.r, a.b, ar, ar, p);
        if (st.editing) {
            s.setStyle(Paint.Style.STROKE);
            s.setColor(ACCENT);
            s.setStrokeWidth(1.8f * d);
            c.drawRoundRect(a.l + 0.5f, a.t + 0.5f, a.r - 0.5f, a.b - 0.5f, ar, ar, s);
        }
        // 站点图标
        float icx = a.l + 16f * d, icy = (a.t + a.b) / 2f;
        String url = st.url == null ? "" : st.url;
        drawSiteIcon(c, icx, icy, url.startsWith("https://") || st.editing, d);

        float tx = icx + 11f * d;
        float tr = a.r - 11f * d;
        String shown;
        boolean placeholder = false;
        if (st.editing) {
            shown = st.editText == null ? "" : st.editText;
            if (shown.isEmpty()) { shown = "搜索或输入网址"; placeholder = true; }
        } else {
            shown = url;
            if (shown.isEmpty() || shown.startsWith("about:") || shown.startsWith("https://aura-start")) {
                shown = "搜索或输入网址"; placeholder = true;
            }
        }
        Paint.FontMetrics fm = t.getFontMetrics();
        float baseY = icy - (fm.ascent + fm.descent) / 2f;
        t.setTypeface(Ui.SANS);
        t.setTextSize((lay.compact ? 11.5f : 12.5f) * d);
        t.setColor(placeholder ? 0xFF7B8085 : TEXT);
        c.save();
        c.clipRect(tx, a.t + 2f * d, tr, a.b - 2f * d);
        if (st.editing && st.selectAll && !shown.isEmpty() && !placeholder) {
            float tw = Math.min(t.measureText(shown), tr - tx);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x404C8DFF);
            c.drawRect(tx - 1f * d, a.t + 5f * d, tx + tw + 2f * d, a.b - 5f * d, p);
        }
        float maxW = tr - tx;
        String drawStr = fitText(t, shown, maxW);
        c.drawText(drawStr, tx, baseY, t);
        if (st.editing && !placeholder && !st.selectAll) {
            int caret = Math.max(0, Math.min(st.caret, shown.length()));
            float cx = tx + t.measureText(shown.substring(0, caret));
            if (cx > tr) cx = tr;
            s.setStyle(Paint.Style.STROKE);
            s.setColor(ACCENT);
            s.setStrokeWidth(1.8f * d);
            c.drawLine(cx, a.t + 6f * d, cx, a.b - 6f * d, s);
        }
        c.restore();

        // 右侧：扩展 / 菜单
        float ecx = (lay.extBtn.l + lay.extBtn.r) / 2f, ecy = (lay.extBtn.t + lay.extBtn.b) / 2f;
        float mcx = (lay.menuBtn.l + lay.menuBtn.r) / 2f;
        if (st.pressed == PRESS_EXT) circleHover(c, ecx, ecy, 16f * d);
        if (st.pressed == PRESS_MENU) circleHover(c, mcx, ecy, 16f * d);
        drawPuzzle(c, ecx, ecy, 7f * d, TEXT, d);
        if (st.extensionCount > 0) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(ACCENT);
            c.drawCircle(ecx + 7f * d, ecy - 6f * d, 2.4f * d, p);
        }
        p.setStyle(Paint.Style.FILL);
        p.setColor(TEXT);
        for (int i = -1; i <= 1; i++) c.drawCircle(mcx, ecy + i * 5.2f * d, 1.75f * d, p);

        // 进度条
        if (st.loading && st.progress > 0) {
            float pw = Math.max(10f * d, w * Math.min(100, st.progress) / 100f);
            p.setStyle(Paint.Style.FILL);
            p.setColor(ACCENT);
            c.drawRect(0, h - 2.5f * d, pw, h, p);
        }

        // 下拉菜单
        if (st.menuOpen) {
            BrowserChromeLayout.R first = lay.menuItems[0];
            BrowserChromeLayout.R last = lay.menuItems[lay.menuItems.length - 1];
            float pad = 6f * d;
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x55000000);
            c.drawRoundRect(first.l - 2f * d, first.t - pad + 3f * d, last.r + 2f * d,
                    last.b + pad + 3f * d, 10f * d, 10f * d, p);
            p.setColor(MENU_BG);
            c.drawRoundRect(first.l, first.t - pad, last.r, last.b + pad, 8f * d, 8f * d, p);
            s.setStyle(Paint.Style.STROKE);
            s.setColor(0x1AFFFFFF);
            s.setStrokeWidth(1f * d);
            c.drawRoundRect(first.l, first.t - pad, last.r, last.b + pad, 8f * d, 8f * d, s);
            t.setTypeface(Ui.SANS);
            t.setTextSize(12.5f * d);
            for (int i = 0; i < lay.menuItems.length; i++) {
                BrowserChromeLayout.R mr = lay.menuItems[i];
                if (i == 4) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(0x1FFFFFFF);
                    c.drawRect(mr.l + 10f * d, mr.t, mr.r - 10f * d, mr.t + 1f * d, p);
                }
                if (st.pressed == PRESS_MENU + 1 + i) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(0x22FFFFFF);
                    c.drawRoundRect(mr.l + 4f * d, mr.t + 2f * d, mr.r - 4f * d, mr.b - 2f * d,
                            5f * d, 5f * d, p);
                }
                t.setColor(i == 4 ? 0xFFF28B82 : TEXT);
                float mcy2 = (mr.t + mr.b) / 2f;
                c.drawText(BrowserChromeLayout.MENU_ITEMS[i], mr.l + 14f * d,
                        mcy2 - (t.getFontMetrics().ascent + t.getFontMetrics().descent) / 2f, t);
            }
        }
    }

    private void drawWindowControls(Canvas c, BrowserChromeLayout lay, State st) {
        float d = lay.density;
        // minimize
        {
            BrowserChromeLayout.R r = lay.minBtn;
            float cx = (r.l + r.r) / 2f, cy = (r.t + r.b) / 2f;
            if (st.pressed == PRESS_MIN) circleHover(c, cx, cy, 11f * d);
            s.setStyle(Paint.Style.STROKE);
            s.setColor(TEXT);
            s.setStrokeWidth(1.4f * d);
            c.drawLine(cx - 5f * d, cy, cx + 5f * d, cy, s);
        }
        // maximize / restore
        {
            BrowserChromeLayout.R r = lay.maxBtn;
            float cx = (r.l + r.r) / 2f, cy = (r.t + r.b) / 2f;
            if (st.pressed == PRESS_MAX) circleHover(c, cx, cy, 11f * d);
            s.setStyle(Paint.Style.STROKE);
            s.setColor(TEXT);
            s.setStrokeWidth(1.3f * d);
            if (st.maximized) {
                c.drawRect(cx - 5f * d, cy - 2.5f * d, cx + 2.5f * d, cy + 5f * d, s);
                c.drawRect(cx - 2.5f * d, cy - 5f * d, cx + 5f * d, cy + 2.5f * d, s);
            } else {
                c.drawRect(cx - 4.5f * d, cy - 4.5f * d, cx + 4.5f * d, cy + 4.5f * d, s);
            }
        }
        // close
        {
            BrowserChromeLayout.R r = lay.closeBtn;
            float cx = (r.l + r.r) / 2f, cy = (r.t + r.b) / 2f;
            if (st.pressed == PRESS_CLOSE) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFFD93025);
                c.drawCircle(cx, cy, 11f * d, p);
            }
            drawX(c, cx, cy, 4.8f * d, st.pressed == PRESS_CLOSE ? 0xFFFFFFFF : TEXT, 1.45f * d);
        }
    }

    private void circleHover(Canvas c, float cx, float cy, float r) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x2AFFFFFF);
        c.drawCircle(cx, cy, r, p);
    }

    private void drawX(Canvas c, float cx, float cy, float q, int color, float w) {
        s.setStyle(Paint.Style.STROKE);
        s.setColor(color);
        s.setStrokeWidth(w);
        c.drawLine(cx - q, cy - q, cx + q, cy + q, s);
        c.drawLine(cx + q, cy - q, cx - q, cy + q, s);
    }

    private void drawArrow(Canvas c, float cx, float cy, boolean right, int color, float d) {
        float dir = right ? 1f : -1f;
        s.setStyle(Paint.Style.STROKE);
        s.setColor(color);
        s.setStrokeWidth(1.9f * d);
        float x0 = cx - 6f * d * dir, x1 = cx + 5f * d * dir;
        c.drawLine(x0, cy, x1, cy, s);
        c.drawLine(x1, cy, x1 - 5.5f * d * dir, cy - 5.5f * d, s);
        c.drawLine(x1, cy, x1 - 5.5f * d * dir, cy + 5.5f * d, s);
    }

    private void drawReload(Canvas c, float cx, float cy, float r, int color, float d) {
        s.setStyle(Paint.Style.STROKE);
        s.setColor(color);
        s.setStrokeWidth(1.8f * d);
        rf.set(cx - r, cy - r, cx + r, cy + r);
        c.drawArc(rf, 40f, 280f, false, s);
        // 箭头尖（约 40° 处，右上偏右）
        float ax = cx + r * 0.66f, ay = cy - r * 0.72f;
        c.drawLine(ax, ay, ax + 4f * d, ay + 1f * d, s);
        c.drawLine(ax, ay, ax - 0.6f * d, ay + 4.5f * d, s);
    }

    private void drawSiteIcon(Canvas c, float cx, float cy, boolean secure, float d) {
        if (secure) {
            // 小锁：锁体 + 锁梁
            p.setStyle(Paint.Style.FILL);
            p.setColor(MUTED);
            c.drawRoundRect(cx - 3.8f * d, cy - 0.6f * d, cx + 3.8f * d, cy + 5.2f * d,
                    1.4f * d, 1.4f * d, p);
            s.setStyle(Paint.Style.STROKE);
            s.setColor(MUTED);
            s.setStrokeWidth(1.4f * d);
            rf.set(cx - 2.6f * d, cy - 5f * d, cx + 2.6f * d, cy + 1.5f * d);
            c.drawArc(rf, 180f, 180f, false, s);
        } else {
            s.setStyle(Paint.Style.STROKE);
            s.setColor(MUTED);
            s.setStrokeWidth(1.4f * d);
            c.drawCircle(cx, cy, 5.6f * d, s);
            p.setStyle(Paint.Style.FILL);
            p.setColor(MUTED);
            c.drawCircle(cx, cy - 2.6f * d, 1.1f * d, p);
            c.drawRect(cx - 0.9f * d, cy - 0.3f * d, cx + 0.9f * d, cy + 3.4f * d, p);
        }
    }

    /** 简单拼图图标：方形主体 + 顶部圆凸起 */
    private void drawPuzzle(Canvas c, float cx, float cy, float r, int color, float d) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawRoundRect(cx - r, cy - r * 0.55f, cx + r, cy + r, 2.2f * d, 2.2f * d, p);
        c.drawCircle(cx, cy - r * 0.62f, r * 0.48f, p);
        p.setColor(TOOLBAR_BG);
        c.drawCircle(cx + r * 0.18f, cy + r * 0.2f, r * 0.34f, p);
    }

    static String fitText(Paint pt, String str, float maxW) {
        if (str == null) return "";
        if (maxW <= 0f) return "";
        if (pt.measureText(str) <= maxW) return str;
        String ell = "…";
        float ew = pt.measureText(ell);
        int lo = 0, hi = str.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (pt.measureText(str.substring(0, mid)) + ew <= maxW) lo = mid;
            else hi = mid - 1;
        }
        return str.substring(0, Math.max(0, lo)) + ell;
    }
}
