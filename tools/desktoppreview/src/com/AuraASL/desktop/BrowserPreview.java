package com.AuraASL.desktop;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

/** 宿主预览机用的内嵌浏览器窗口效果图：复用真实 Chrome 顶栏渲染器 + 模拟页面内容。 */
public final class BrowserPreview {
    private BrowserPreview() {}

    /**
     * variant: 0 起始页, 1 example.com 页面（多标签）, 2 扩展管理, 3 规则编辑, 4 地址栏编辑态
     */
    public static void draw(Canvas c, float x, float y, float w, float h, float d, int variant) {
        Ui u = new Ui(d);
        float r = 12f * d;
        // 阴影
        for (int i = 5; i >= 1; i--) {
            float e = i * 2.4f * d;
            u.f.setStyle(Paint.Style.FILL);
            u.f.setColor(0x14000000);
            c.drawRoundRect(x - e, y - e + 7f * d, x + w + e, y + h + e + 7f * d, r + e, r + e, u.f);
        }
        Path clip = new Path();
        clip.addRoundRect(x, y, x + w, y + h, r, r, Path.Direction.CW);
        c.save();
        c.clipPath(clip);

        BrowserChromeLayout lay = new BrowserChromeLayout();
        boolean compact = h < 230f * d || w < 360f * d;
        int tabCount = variant == 0 ? 1 : (variant == 1 ? 2 : (variant == 2 ? 3 : 2));
        lay.compute(w, d, tabCount, compact, false);
        BrowserChromeRenderer.State st = new BrowserChromeRenderer.State();
        st.tabCount = tabCount;
        st.activeTab = variant == 1 ? 0 : (variant == 2 ? 1 : 0);
        st.titles = new String[tabCount];
        for (int i = 0; i < tabCount; i++) st.titles[i] = "新标签页";
        if (variant == 1) {
            st.titles[0] = "Example Domain";
            st.titles[1] = "新标签页";
            st.url = "https://example.com/";
            st.canGoBack = true;
            st.canGoForward = false;
        } else if (variant == 2) {
            st.titles[0] = "Aura 浏览器";
            st.titles[1] = "扩展";
            st.titles[2] = "规则";
            st.url = "https://aura.internal/extensions";
            st.canGoBack = true;
            st.extensionCount = 1;
        } else if (variant == 3) {
            st.titles[0] = "规则";
            st.titles[1] = "扩展";
            st.url = "https://aura.internal/rules";
            st.canGoBack = true;
            st.extensionCount = 1;
        } else if (variant == 4) {
            st.titles[0] = "新标签页";
            st.titles[1] = "示例";
            st.url = "https://example.com/";
            st.editing = true;
            st.editText = "example.com";
            st.selectAll = false;
            st.caret = 11;
        } else {
            st.url = "";
        }
        st.loading = variant == 1;
        st.progress = 62;

        float ch = lay.totalH;
        // ---------- 页面区 ----------
        if (variant == 0 || variant == 4) {
            drawStart(c, u, x, y + ch, w, h - ch, d);
        } else if (variant == 1) {
            drawExample(c, u, x, y + ch, w, h - ch, d);
        } else if (variant == 2) {
            drawExtensions(c, u, x, y + ch, w, h - ch, d);
        } else {
            drawRules(c, u, x, y + ch, w, h - ch, d);
        }

        // ---------- 顶栏 ----------
        c.save();
        c.translate(x, y);
        new BrowserChromeRenderer().draw(c, u, lay, st);
        c.restore();

        c.restore();
        // 外框
        u.s.setStyle(Paint.Style.STROKE);
        u.s.setStrokeWidth(1.2f * d);
        u.s.setColor(0x59000000);
        c.drawRoundRect(x, y, x + w, y + h, r, r, u.s);
    }

    private static void drawStart(Canvas c, Ui u, float x, float y, float w, float h, float d) {
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFF202124);
        c.drawRect(x, y, x + w, y + h, u.f);
        float cx = x + w / 2f;
        float cy = y + Math.max(h * 0.19f, 17f * d);
        u.f.setColor(0xFF4285F4);
        c.drawCircle(cx, cy, 17f * d, u.f);
        u.f.setColor(0xFF8AB4F8);
        c.drawCircle(cx - 5f * d, cy - 5f * d, 8f * d, u.f);
        u.setText(u.t, 17f * d, 0xFF202124, true);
        u.textC(c, "A", cx, cy, u.t);
        u.setText(u.t, 16.5f * d, 0xFFE8EAED, true);
        u.textC(c, "Aura 浏览器", cx, cy + 34f * d, u.t);
        u.setText(u.t, 10f * d, 0xFF9AA0A6, false);
        u.textC(c, "系统 WebView · 本地代理改写 · 扩展兼容层", cx, cy + 50f * d, u.t);
        float sw = Math.min(500f * d, w * 0.82f), sx = cx - sw / 2f, sy = cy + 62f * d, sh = 30f * d;
        u.fillRound(c, sx, sy, sx + sw, sy + sh, sh / 2f, 0xFF292A2D);
        u.strokeRound(c, sx, sy, sx + sw, sy + sh, sh / 2f, 1f * d, 0xFF3C4043);
        u.setText(u.t, 11.5f * d, 0xFF7B8085, false);
        u.textL(c, "搜索或输入网址", sx + 15f * d, sy + sh / 2f, u.t);

        String[] labels = {"Bing", "example", "httpbin", "扩展", "规则"};
        int[] cols = {0xFF4285F4, 0xFF34A853, 0xFFEA8600, 0xFFA142F4, 0xFF00ACC1};
        if (h > sh + 124f * d) {
            float tw = 76f * d, th = 42f * d, gap = 7f * d;
            float totalW = labels.length * tw + (labels.length - 1) * gap;
            float tx = cx - totalW / 2f, ty = sy + sh + 7f * d;
            for (int i = 0; i < labels.length; i++) {
                float l = tx + i * (tw + gap);
                u.fillRound(c, l, ty, l + tw, ty + th, 9f * d, 0xFF292A2D);
                u.strokeRound(c, l, ty, l + tw, ty + th, 9f * d, 1f * d, 0xFF3C4043);
                u.fillRound(c, l + tw / 2f - 10f * d, ty + 5f * d, l + tw / 2f + 10f * d, ty + 25f * d, 6f * d, cols[i]);
                u.setText(u.t, 9.5f * d, 0xFF202124, true);
                u.textC(c, labels[i].substring(0, 1), l + tw / 2f, ty + 15f * d, u.t);
                u.setText(u.t, 9f * d, 0xFFE8EAED, false);
                u.textC(c, labels[i], l + tw / 2f, ty + 34f * d, u.t);
            }
        }
    }

    private static void drawExample(Canvas c, Ui u, float x, float y, float w, float h, float d) {
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFFFFFFF);
        c.drawRect(x, y, x + w, y + h, u.f);
        float lx = x + Math.max(40f * d, w * 0.10f);
        float ly = y + Math.max(36f * d, h * 0.18f);
        u.setText(u.t, 26f * d, 0xFF202124, true);
        u.textL(c, "Example Domain", lx, ly, u.t);
        u.setText(u.t, 13f * d, 0xFF333333, false);
        float paraY = ly + 44f * d;
        String[] lines = {
                "This domain is for use in illustrative examples in documents. You may",
                "use this domain in literature without prior coordination or asking for",
                "permission."
        };
        for (String ln : lines) {
            u.textL(c, ln, lx, paraY, u.t);
            paraY += 22f * d;
        }
        u.setText(u.t, 13f * d, 0xFF1A0DAB, false);
        u.textL(c, "More information...", lx, paraY + 10f * d, u.t);
        // 隔离世界注入的示例扩展徽标（右下角）
        float bw = 250f * d, bh = 36f * d;
        float bx = x + w - bw - 18f * d, by = y + h - bh - 18f * d;
        u.fillRound(c, bx, by, bx + bw, by + bh, 18f * d, 0xFF1E3A2F);
        u.strokeRound(c, bx, by, bx + bw, by + bh, 18f * d, 1f * d, 0xFF2E7D5B);
        u.setText(u.t, 11f * d, 0xFFB7F4D6, true);
        u.textC(c, "AuraASL 示例扩展已注入 · 后台回复 pong", bx + bw / 2f, by + bh / 2f, u.t);
    }

    private static void drawExtensions(Canvas c, Ui u, float x, float y, float w, float h, float d) {
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFF202124);
        c.drawRect(x, y, x + w, y + h, u.f);
        float lx = x + 26f * d, ly = y + 20f * d;
        u.setText(u.t, 20f * d, 0xFFE8EAED, true);
        u.textL(c, "扩展管理", lx, ly, u.t);
        u.setText(u.t, 11f * d, 0xFF9AA0A6, false);
        u.textL(c, "Chrome / Firefox 扩展兼容层：MV2 / MV3 子集 · 隔离世界内容脚本 · 隐藏后台页 · DNR 静态规则",
                lx, ly + 22f * d, u.t);
        float by = ly + 44f * d;
        u.fillRound(c, lx, by, lx + 210f * d, by + 32f * d, 16f * d, 0xFF8AB4F8);
        u.setText(u.t, 11.5f * d, 0xFF202124, true);
        u.textC(c, "选择扩展包（ZIP / CRX / XPI）", lx + 105f * d, by + 16f * d, u.t);
        u.fillRound(c, lx + 222f * d, by, lx + 350f * d, by + 32f * d, 16f * d, 0xFF3C4043);
        u.setText(u.t, 11.5f * d, 0xFFE8EAED, false);
        u.textC(c, "安装示例扩展", lx + 286f * d, by + 16f * d, u.t);
        float cy = by + 48f * d;
        if (cy + 96f * d < y + h) {
            u.fillRound(c, lx, cy, x + w - 26f * d, cy + 92f * d, 10f * d, 0xFF292A2D);
            u.strokeRound(c, lx, cy, x + w - 26f * d, cy + 92f * d, 10f * d, 1f * d, 0xFF3C4043);
            u.setText(u.t, 14f * d, 0xFFE8EAED, true);
            u.textL(c, "AuraASL 示例扩展", lx + 14f * d, cy + 20f * d, u.t);
            u.fillRound(c, lx + 150f * d, cy + 10f * d, lx + 204f * d, cy + 28f * d, 9f * d, 0xFF1E3A2F);
            u.setText(u.t, 10f * d, 0xFF7CE0A3, true);
            u.textC(c, "已启用", lx + 177f * d, cy + 19f * d, u.t);
            u.setText(u.t, 11f * d, 0xFF9AA0A6, false);
            u.textL(c, "v1.0 · MV3 · 内容脚本 1 组 · 后台 service_worker.js · DNR 规则集 1 个",
                    lx + 14f * d, cy + 44f * d, u.t);
            u.textL(c, "在 example.com 页面显示注入徽标，并给请求加上 X-Aura-Sample: 1",
                    lx + 14f * d, cy + 63f * d, u.t);
            if (cy + 136f * d < y + h) {
                u.setText(u.t, 11f * d, 0xFF8FA3BD, false);
                u.textL(c, "明文 HTTP 改写走 127.0.0.1 本地代理，HTTPS GET/HEAD 由 WebView 拦截层重发后改写。",
                        lx, cy + 114f * d, u.t);
            }
        }
    }

    private static void drawRules(Canvas c, Ui u, float x, float y, float w, float h, float d) {
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFF202124);
        c.drawRect(x, y, x + w, y + h, u.f);
        float lx = x + 26f * d, ly = y + 20f * d;
        u.setText(u.t, 20f * d, 0xFFE8EAED, true);
        u.textL(c, "改写规则", lx, ly, u.t);
        u.setText(u.t, 11f * d, 0xFF9AA0A6, false);
        u.textL(c, "明文 HTTP 由本地代理改写；HTTPS GET / HEAD 由 WebView 拦截重发后改写（JSON 内嵌配置）。",
                lx, ly + 22f * d, u.t);
        float ty = ly + 40f * d;
        float th = Math.max(60f * d, Math.min(170f * d, y + h - ty - 60f * d));
        u.fillRound(c, lx, ty, x + w - 26f * d, ty + th, 8f * d, 0xFF17181A);
        u.strokeRound(c, lx, ty, x + w - 26f * d, ty + th, 8f * d, 1f * d, 0xFF3C4043);
        u.m.setTextSize(11f * d);
        u.m.setTypeface(Ui.MONO);
        u.m.setColor(0xFFE8EAED);
        String[] code = {
                "{",
                "  \"rules\": [",
                "    { \"match\": \"*://httpbin.org/*\",",
                "      \"requestHeaders\": { \"set\": { \"X-Aura-Client\": \"AuraASL/1.7\" } } },",
                "    { \"match\": \"*://example.com/*\",",
                "      \"replace\": [ { \"from\": \"Example Domain\", \"to\": \"AuraASL 示例域\" } ] }",
                "  ]",
                "}"
        };
        float cy = ty + 16f * d;
        for (String ln : code) {
            if (cy > ty + th - 8f * d) break;
            c.drawText(ln, lx + 12f * d, cy, u.m);
            cy += 16f * d;
        }
        if (h > th + 150f * d) {
            float by = ty + th + 10f * d;
            u.fillRound(c, lx, by, lx + 140f * d, by + 30f * d, 15f * d, 0xFF8AB4F8);
            u.setText(u.t, 11.5f * d, 0xFF202124, true);
            u.textC(c, "保存并立即生效", lx + 70f * d, by + 15f * d, u.t);
            u.fillRound(c, lx + 152f * d, by, lx + 254f * d, by + 30f * d, 15f * d, 0xFF3C4043);
            u.setText(u.t, 11.5f * d, 0xFFE8EAED, false);
            u.textC(c, "恢复默认", lx + 203f * d, by + 15f * d, u.t);
        }
    }
}
