package com.AuraASL.desktop;

/**
 * Chrome 风格窗口顶栏的纯几何模型（标签栏 + 工具栏 + 菜单），
 * 绘制与触摸命中共用同一套矩形，宿主 JVM 预览机也能直接跑。
 */
final class BrowserChromeLayout {
    static final String[] MENU_ITEMS = {"新建标签页", "主页", "扩展管理", "规则编辑", "关闭窗口"};

    static final class R {
        float l, t, r, b;
        void set(float l, float t, float r, float b) { this.l = l; this.t = t; this.r = r; this.b = b; }
        boolean has(float x, float y) { return x >= l && x <= r && y >= t && y <= b; }
    }

    float width, density;
    float tabStripH, toolbarH, totalH;
    boolean compact, menuOpen;
    int tabCount;
    float tabW;
    final R addTab = new R();
    final R minBtn = new R(), maxBtn = new R(), closeBtn = new R();
    final R backBtn = new R(), fwdBtn = new R(), reloadBtn = new R();
    final R address = new R(), extBtn = new R(), menuBtn = new R();
    final R[] tabs = new R[8];
    final R[] tabClose = new R[8];
    final R[] menuItems = new R[MENU_ITEMS.length];

    BrowserChromeLayout() {
        for (int i = 0; i < tabs.length; i++) { tabs[i] = new R(); tabClose[i] = new R(); }
        for (int i = 0; i < menuItems.length; i++) menuItems[i] = new R();
    }

    void compute(float widthPx, float d, int tabCount, boolean compact, boolean menuOpen) {
        this.width = widthPx;
        this.density = d;
        this.tabCount = Math.max(0, Math.min(tabs.length, tabCount));
        this.compact = compact;
        this.menuOpen = menuOpen;
        tabStripH = (compact ? 27f : 34f) * d;
        toolbarH = (compact ? 35f : 40f) * d;
        totalH = tabStripH + toolbarH;

        float ctrlW = (compact ? 25f : 30f) * d;
        closeBtn.set(width - ctrlW - 2f * d, 0, width - 2f * d, tabStripH);
        maxBtn.set(width - 2f * ctrlW - 2f * d, 0, width - ctrlW - 2f * d, tabStripH);
        minBtn.set(width - 3f * ctrlW - 2f * d, 0, width - 2f * ctrlW - 2f * d, tabStripH);

        float left = 6f * d;
        float avail = Math.max(60f * d, width - left - 3f * ctrlW - 6f * d);
        float addW = (compact ? 24f : 30f) * d;
        if (this.tabCount > 0) {
            tabW = Math.min(172f * d, Math.max(44f * d, (avail - addW) / this.tabCount));
            if (tabW * this.tabCount + addW > avail) {
                tabW = Math.max(26f * d, (avail - addW) / this.tabCount);
            }
            for (int i = 0; i < this.tabCount; i++) {
                float l = left + i * tabW;
                float r = Math.min(width - 3f * ctrlW - addW - 2f * d, l + tabW - 2f * d);
                tabs[i].set(l, (compact ? 2f : 4f) * d, r, tabStripH);
                float cs = 16f * d;
                tabClose[i].set(r - cs - 4f * d, (tabStripH - cs) / 2f, r - 4f * d, (tabStripH + cs) / 2f);
            }
            float addL = Math.min(width - 3f * ctrlW - addW - 2f * d, left + this.tabCount * tabW);
            addTab.set(addL, 0, addL + addW, tabStripH);
        } else {
            addTab.set(left, 0, left + addW, tabStripH);
            tabW = 0;
        }
        // 标签多到挤不下时，把 + 按钮收进最后一个标签末尾（这里限制最多 6 个标签，仍保证可点）
        if (this.tabCount > 0 && addTab.l >= width - 3f * ctrlW) {
            addTab.set(width - 3f * ctrlW - addW, 0, width - 3f * ctrlW, tabStripH);
        }

        float tb = tabStripH;
        float btn = (compact ? 31f : 35f) * d;
        float by = tb + (toolbarH - btn) / 2f;
        float bx = 4f * d;
        backBtn.set(bx, by, bx + btn, by + btn);
        fwdBtn.set(bx + btn, by, bx + 2f * btn, by + btn);
        reloadBtn.set(bx + 2f * btn, by, bx + 3f * btn, by + btn);

        float rightBtn = (compact ? 32f : 35f) * d;
        menuBtn.set(width - rightBtn - 2f * d, by, width - 2f * d, by + btn);
        extBtn.set(menuBtn.l - rightBtn, by, menuBtn.l, by + btn);

        float al = reloadBtn.r + 4f * d;
        float ar = extBtn.l - 4f * d;
        float ah = Math.min(toolbarH - (compact ? 8f : 10f) * d, 32f * d);
        float at = tb + (toolbarH - ah) / 2f;
        address.set(al, at, ar, at + ah);

        float mw = 184f * d;
        float ih = 34f * d;
        float ml = Math.max(4f * d, width - mw - 6f * d);
        float mt = totalH + 4f * d;
        for (int i = 0; i < menuItems.length; i++) {
            menuItems[i].set(ml, mt + i * ih, ml + mw, mt + (i + 1) * ih);
        }
    }

    int tabAt(float x, float y) {
        for (int i = 0; i < tabCount; i++) if (tabs[i].has(x, y)) return i;
        return -1;
    }

    int tabCloseAt(float x, float y) {
        for (int i = 0; i < tabCount; i++) if (tabClose[i].has(x, y)) return i;
        return -1;
    }

    int menuAt(float x, float y) {
        if (!menuOpen) return -1;
        for (int i = 0; i < menuItems.length; i++) if (menuItems[i].has(x, y)) return i;
        return -1;
    }
}
