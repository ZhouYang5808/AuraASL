package com.AuraASL.desktop;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;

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
    /* 外部客户程序窗口（1.4 显示服务）：TEXT 文本网格 / PIXELS RGBA 像素帧 */
    static final int APP_CLIENT = 5;
    /** 浏览器：外部独立 APK（com.AuraASL.browser），不占桌面 Canvas 窗口，由 DesktopView 直接启动 */
    static final int APP_BROWSER = 6;
    /** 桌面 Dock / 概览里展示的应用数（文件、终端、编辑器、设置、关于、浏览器；不含外部客户窗口） */
    static final int APP_COUNT = 6;
    static final int CLIENT_TEXT = 0;
    static final int CLIENT_PIXELS = 1;
    static final String[] NAMES = {"文件", "终端", "文本编辑器", "设置", "关于", "浏览器"};

    static final int TAP_NONE = 0;
    static final int TAP_SETTINGS_TOGGLE_KB = 1;
    static final int TAP_FILES = 2;

    static final int HIT_NONE = 0;
    static final int HIT_CLOSE = 1;
    static final int HIT_HEADER = 2;
    static final int HIT_CONTENT = 3;

    // 终端文本选择浮动操作条按钮
    static final int SEL_BTN_COPY = 0;
    static final int SEL_BTN_ALL = 1;
    static final int SEL_BTN_CANCEL = 2;
    private static final String[] SEL_LABELS = {"复制", "全选", "取消"};

    interface Host {
        void toggleKeyboard();
        boolean keyboardOpen();
        /** 分体键盘面板顶部 y，用来把当前窗口顶到键盘上方 */
        float keyboardTop();
        /** 左侧 Dock 的右边界 x，窗口贴合时从它右边开始，避免文字被 Dock 挡住 */
        float leftInset();
        /** 后台线程有新输出 / 状态变化时请求重绘（会转成 postInvalidate） */
        void redraw();
        /** 复制选中的终端文本到系统剪贴板（并给用户提示） */
        void copyText(String text);
        /** 读取手机系统剪贴板里的文本（Ctrl+V 粘贴用；没有文本返回空串） */
        String readClipboard();
        /** 轻提示（剪贴板为空、复制失败等） */
        void hint(String text);
        /** 切回界面线程执行（核心文件回调在后台线程） */
        void runOnUi(Runnable r);
        /** 文件管理器里点了 .deb：弹出「打开方式」选择（终端安装 / 文本编辑器 / 取消） */
        void askOpenDeb(String name, String path, long size);
    }

    static final class Win {
        final int app;
        float x, y, w, h;

        // 终端（真实 PTY 会话：xterm 模拟器 + 核心后端）
        TerminalSession term;
        float cellH;          // 当前行高（双指滚轮把位移换算成行数）
        float scrollAcc;      // 滚轮余量（不足一行时先攒着）

        // 文本编辑器
        TextBuffer buf;

        // 文件（真实核心 rootfs / 手机共享目录）
        String filesPath = "/root";
        ArrayList<GuestFileService.Entry> files = new ArrayList<>();
        boolean filesLoading;
        boolean filesStarted;
        String filesError;
        long filesReqSeq;

        // 文本编辑器从核心文件打开时：文件名 / 路径与「保存」按钮位置
        String editorName;
        String editorPath;
        float saveL, saveT, saveR, saveB;
        boolean saveShown;

        // 外部客户程序窗口
        int clientId, clientKind, clientW, clientH;   // clientW/H：文本=列/行；像素=客户像素尺寸
        String clientName, clientTitle, clientText;
        ExternalInput clientSink;
        Bitmap clientBitmap;
        int[] clientPixels;              // 1.35：保留 ARGB 帧缓存，局部更新直接改它再 setPixels
        // 最近一次绘制的客户内容几何（屏幕坐标 / 像素），用于把触控换算成客户坐标
        float clientPadX, clientPadY, clientCellW, clientCellH;
        float clientImgX, clientImgY, clientImgW, clientImgH;
        int clientCols, clientRows;

        boolean isClient() { return app == APP_CLIENT; }

        // 双指滚轮：内容纵向滚动（像素）
        float scrollY;
        float maxScrollPx;
        boolean followCaret = true;    // 编辑器：输入时跟随光标

        // 终端文本选择：按文档行号（0 = 最早保留的回滚行）+ 列锚定
        boolean selActive;
        boolean selDragging;
        int selWordRow, selWordC0, selWordC1;   // 长按选中的词（含首尾两列）
        int selDragRow, selDragCol;             // 拖动端点所在的格
        // 最近一次绘制时的终端布局（触摸命中 / 高亮 / 操作条定位都按它换算）
        float termLeft, termTop, termCellW, termCellH;
        int termRows, termCols, termDocBase;
        // 选区浮条
        boolean selBarShown;
        float selBarX, selBarY, selBarW, selBarH;
        final float[] selBtnL = new float[3], selBtnR = new float[3];

        int selStartRow() {
            return selWordRow != selDragRow ? Math.min(selWordRow, selDragRow) : selWordRow;
        }

        int selStartCol() {
            if (selWordRow < selDragRow) return selWordC0;
            if (selWordRow > selDragRow) return selDragCol;
            return Math.min(selWordC0, selDragCol);
        }

        int selEndRow() {
            return selWordRow != selDragRow ? Math.max(selWordRow, selDragRow) : selWordRow;
        }

        int selEndCol() {
            if (selWordRow < selDragRow) return selDragCol;
            if (selWordRow > selDragRow) return selWordC1;
            return Math.max(selWordC1, selDragCol);
        }

        // 键盘弹出时的“可见条带”适配
        boolean fitted;
        float preX, preY, preW, preH;

        Win(int app) {
            this.app = app;
            if (app == APP_EDITOR) buf = new TextBuffer();
        }

        boolean isText() { return app == APP_TERMINAL || app == APP_EDITOR; }
    }

    static final class Hit {
        int type;
        Win win;
    }

    static final int FILE_COLS = 4;

    private final Ui ui;
    private final Host host;
    private final float d;
    private final TerminalBackend.Factory backendFactory;
    private final GuestFileService fileService;
    private final ArrayList<Win> wins = new ArrayList<>();
    private Win textFocus;
    private int cascade;
    private final java.util.concurrent.atomic.AtomicInteger clientSeq =
            new java.util.concurrent.atomic.AtomicInteger(1);

    private float W, H, topBar;

    DeskWindows(Ui ui, Host host, TerminalBackend.Factory backendFactory,
                GuestFileService fileService) {
        this.ui = ui;
        this.host = host;
        this.d = ui.d;
        this.backendFactory = backendFactory;
        this.fileService = fileService;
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
            if (app == APP_TERMINAL) {
                w.term = new TerminalSession(backendFactory::create, host::redraw);
            }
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
        if (app == APP_FILES) {
            // 首次打开进主目录；再次从 Dock 打开时刷新当前目录（终端里新建的文件立刻可见）
            String p = w.filesStarted ? w.filesPath : "/root";
            w.filesStarted = true;
            navigate(w, p);
        }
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
        if (w != null && (w.isText() || w.isClient())) textFocus = w;
    }

    /** 关闭窗口并释放资源；notifyClient 时通知外部客户程序（用户点关闭 / 退出桌面） */
    private void removeWin(Win w, boolean notifyClient) {
        if (w == null) return;
        wins.remove(w);
        if (textFocus == w) textFocus = null;
        if (w.term != null) w.term.close();
        if (w.isClient()) {
            if (w.clientBitmap != null) {
                try { w.clientBitmap.recycle(); } catch (Throwable ignored) { }
                w.clientBitmap = null;
            }
            w.clientPixels = null;
            if (notifyClient && w.clientSink != null) {
                try { w.clientSink.onClosed(w.clientId); } catch (Throwable ignored) { }
            }
        }
    }

    void close(Win w) {
        removeWin(w, true);
    }

    /** 退出桌面：关掉所有终端会话（否则核心里的 shell 会一直挂着），并通知外部窗口 */
    void shutdown() {
        for (Win w : new ArrayList<>(wins)) removeWin(w, true);
        wins.clear();
        textFocus = null;
    }

    /** 关闭最顶层窗口；没有窗口返回 false */
    boolean closeTop() {
        if (wins.isEmpty()) return false;
        close(wins.get(wins.size() - 1));
        return true;
    }

    /** 返回键：最上层是文件窗口且不在根目录时回上一级（返回 true 表示已处理） */
    boolean filesBack() {
        if (wins.isEmpty()) return false;
        Win w = wins.get(wins.size() - 1);
        if (w.app != APP_FILES || w.filesPath == null || "/".equals(w.filesPath)) return false;
        navigate(w, parentPath(w.filesPath));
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

    // ---------------- 外部客户程序窗口（显示服务） ----------------

    int allocClientId() {
        return clientSeq.getAndIncrement();
    }

    private Win findClient(int id) {
        for (int i = wins.size() - 1; i >= 0; i--) {
            Win w = wins.get(i);
            if (w.app == APP_CLIENT && w.clientId == id) return w;
        }
        return null;
    }

    boolean isClient(Win w) {
        return w != null && w.app == APP_CLIENT;
    }

    /**
     * 按客户程序的规格创建窗口：TEXT 为 cols×rows 字符网格（窗口随格子数定尺寸），
     * PIXELS 按像素尺寸等比铺满屏幕内可用区域（窗口内容区与客户坐标一一对应缩放）。
     */
    Win createClientWindow(int id, String client, String title, int width, int height, int kind,
                           ExternalInput sink) {
        if (findClient(id) != null) return findClient(id);
        Win w = new Win(APP_CLIENT);
        w.clientId = id;
        w.clientName = client == null ? "" : client;
        w.clientTitle = title == null ? "" : title;
        w.clientKind = kind == CLIENT_PIXELS ? CLIENT_PIXELS : CLIENT_TEXT;
        w.clientSink = sink;
        w.clientW = Math.max(1, width);
        w.clientH = Math.max(1, height);
        if (w.clientKind == CLIENT_TEXT) {
            w.clientW = Math.min(1000, w.clientW);
            w.clientH = Math.min(400, w.clientH);
            float cellW = 12f * d * 0.61f;      // 与 drawClient 的等宽字体对应
            float cellH = 16f * d;
            float pad = 12f * d;
            w.w = Ui.clamp(w.clientW * cellW + 2f * pad, 240f * d, W * 0.86f);
            w.h = headerH() + Ui.clamp(w.clientH * cellH + 2f * pad, 90f * d, H * 0.66f);
        } else {
            float maxW = W * 0.80f;
            float maxH = Math.max(120f * d, (H - topBar - 44f * d) * 0.80f);
            float sc = Math.min(maxW / w.clientW, maxH / w.clientH);
            if (sc <= 0f) sc = 0.1f;
            w.w = Math.max(180f * d, w.clientW * sc);
            w.h = headerH() + Math.max(90f * d, w.clientH * sc);
        }
        float cx = W / 2f, cy = topBar + (H - topBar) / 2f;
        w.x = cx - w.w / 2f;
        w.y = cy - w.h / 2f;
        wins.add(w);
        clamp(w);
        textFocus = w;      // 新窗口获得输入焦点
        if (host.keyboardOpen()) fitOne(w, host.keyboardTop());
        return w;
    }

    void setClientTitle(int id, String title) {
        Win w = findClient(id);
        if (w == null) return;
        w.clientTitle = title == null ? "" : title;
    }

    void setClientText(int id, String text) {
        Win w = findClient(id);
        if (w == null) return;
        w.clientText = text == null ? "" : text;
    }

    boolean setClientPixels(int id, int width, int height, byte[] rgba) {
        Win w = findClient(id);
        if (w == null || width < 1 || height < 1 || rgba == null || rgba.length != width * height * 4) {
            return false;
        }
        int n = width * height;
        int[] px = new int[n];
        for (int i = 0, j = 0; i < n; i++, j += 4) {
            int r = rgba[j] & 0xFF, g = rgba[j + 1] & 0xFF, b = rgba[j + 2] & 0xFF, a = rgba[j + 3] & 0xFF;
            px[i] = (a << 24) | (r << 16) | (g << 8) | b;
        }
        try {
            // 注意：Bitmap.createBitmap(colors,...) 返回不可变位图，局部更新要用可变位图
            Bitmap bm = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bm.setPixels(px, 0, width, 0, 0, width, height);
            if (w.clientBitmap != null) {
                try { w.clientBitmap.recycle(); } catch (Throwable ignored) { }
            }
            w.clientBitmap = bm;
            w.clientPixels = px;
            w.clientW = width;
            w.clientH = height;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 像素窗口局部更新（1.35）：只把 RGBA 块写进已有帧的对应矩形（不重建位图、不重新解码全帧）。
     * 这样图形应用（X11/VNC 桥）每次只推变化的小块，避免整帧 base64 + Binder 大事务。
     */
    boolean setClientPixelsRect(int id, int x, int y, int width, int height, byte[] rgba) {
        Win w = findClient(id);
        if (w == null || w.clientKind != CLIENT_PIXELS || w.clientBitmap == null || w.clientPixels == null) {
            return false;
        }
        if (x < 0 || y < 0 || width < 1 || height < 1) return false;
        int iw = w.clientW, ih = w.clientH;
        if (iw < 1 || ih < 1 || x + width > iw || y + height > ih) return false;
        if (rgba == null || rgba.length != width * height * 4) return false;
        int[] px = w.clientPixels;
        int k = 0;
        for (int yy = 0; yy < height; yy++) {
            int base = (y + yy) * iw + x;
            for (int xx = 0; xx < width; xx++, k += 4) {
                int r = rgba[k] & 0xFF, g = rgba[k + 1] & 0xFF, b = rgba[k + 2] & 0xFF, a = rgba[k + 3] & 0xFF;
                px[base + xx] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        try {
            w.clientBitmap.setPixels(px, y * iw + x, iw, x, y, width, height);
        } catch (Throwable t) {
            return false;
        }
        return true;
    }

    /** 客户程序主动关闭（核心转来的 CLOSE 命令）：不再回调 onClosed，避免重复 CLOSED */
    void closeClientWindow(int id) {
        Win w = findClient(id);
        if (w != null) removeWin(w, false);
    }

    /** 核心断开 / 桌面关闭：把所有外部窗口从桌面清掉（不回调已失效的客户端） */
    void closeAllClients(boolean notifyClient) {
        for (Win w : new ArrayList<>(wins)) {
            if (w.app == APP_CLIENT) removeWin(w, notifyClient);
        }
    }

    private static float clampF(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void sendClientInput(Win w, int type, int x, int y, String text) {
        if (w == null || w.app != APP_CLIENT || w.clientSink == null || !wins.contains(w)) return;
        try {
            w.clientSink.onInput(w.clientId, type, x, y, text == null ? "" : text);
        } catch (Throwable ignored) {
        }
    }

    /** 触控 → 客户坐标：phase 0=按下 1=移动 2=抬起 */
    void clientPointer(Win w, int phase, float sx, float sy) {
        if (w == null || w.app != APP_CLIENT || w.clientSink == null || !wins.contains(w)) return;
        int type = phase == 0 ? ExternalInput.POINTER_DOWN
                : (phase == 1 ? ExternalInput.POINTER_MOVE : ExternalInput.POINTER_UP);
        int cx, cy;
        if (w.clientKind == CLIENT_TEXT) {
            float cw = w.clientCellW > 0.01f ? w.clientCellW : 1f;
            float ch = w.clientCellH > 0.01f ? w.clientCellH : 1f;
            int cols = Math.max(1, w.clientCols), rows = Math.max(1, w.clientRows);
            cx = (int) Math.floor((sx - w.clientPadX) / cw);
            cy = (int) Math.floor((sy - w.clientPadY) / ch);
            cx = Math.max(0, Math.min(cols - 1, cx));
            cy = Math.max(0, Math.min(rows - 1, cy));
        } else {
            if (w.clientImgW <= 0.01f || w.clientImgH <= 0.01f) return;
            float fx = (sx - w.clientImgX) / w.clientImgW;
            float fy = (sy - w.clientImgY) / w.clientImgH;
            cx = (int) Math.floor(clampF(fx, 0f, 0.9999f) * w.clientW);
            cy = (int) Math.floor(clampF(fy, 0f, 0.9999f) * w.clientH);
            cx = Math.max(0, Math.min(w.clientW - 1, cx));
            cy = Math.max(0, Math.min(w.clientH - 1, cy));
        }
        sendClientInput(w, type, cx, cy, "");
    }

    void sendClientKey(Win w, String token) {
        if (w == null || w.app != APP_CLIENT || token == null) return;
        sendClientInput(w, ExternalInput.KEY, 0, 0, token);
    }

    // ---------------- 双指滚轮 ----------------

    /** 双指上下滑：dyPx > 0 表示手指向下滑（往前翻，看更早的内容） */
    boolean scroll(float dyPx) {
        Win w = wins.isEmpty() ? null : wins.get(wins.size() - 1);
        return scroll(w, dyPx);
    }

    /** 指定窗口的滚动（dyPx > 0：手指向下滑，往前翻看更早的内容） */
    boolean scroll(Win w, float dyPx) {
        if (w == null) return false;
        if (w.app == APP_TERMINAL) {
            // 终端：把像素位移换算成整行，滚动模拟器的回滚缓冲
            if (w.term == null || w.cellH <= 0.5f) return false;
            w.scrollAcc += dyPx;
            int lines = (int) (w.scrollAcc / w.cellH);
            if (lines == 0) return false;
            w.scrollAcc -= lines * w.cellH;
            boolean moved = w.term.scrollByLines(lines);
            syncTermScroll(w);
            return moved;
        }
        if (w.app != APP_EDITOR && w.app != APP_FILES) return false;
        float before = w.scrollY;
        w.scrollY = Ui.clamp(w.scrollY - dyPx, 0f, Math.max(0f, w.maxScrollPx));
        if (w.app == APP_EDITOR) w.followCaret = false;
        return w.scrollY != before;
    }

    private void syncTermScroll(Win w) {
        if (w.term == null || w.cellH <= 0f) return;
        int hist = w.term.historySize();
        w.maxScrollPx = hist * w.cellH;
        w.scrollY = (hist - w.term.scrollOffset()) * w.cellH;
    }

    // ---------------- 终端文本选择 ----------------

    boolean hasSelection() {
        for (Win w : wins) if (w.selActive) return true;
        return false;
    }

    void clearSelections() {
        for (Win w : wins) {
            w.selActive = false;
            w.selDragging = false;
            w.selBarShown = false;
        }
    }

    private void clearSelection(Win w) {
        if (w == null) return;
        w.selActive = false;
        w.selDragging = false;
        w.selBarShown = false;
    }

    boolean canSelect(Win w) {
        return w != null && w.app == APP_TERMINAL && w.term != null
                && w.termCols > 0 && w.termRows > 0 && w.termCellW > 0f && w.termCellH > 0f;
    }

    /** 长按终端内容：选中按点所在的词（落在空白上就是那一格），随后可拖动扩展 */
    boolean beginTermSelection(Win w, float x, float y) {
        if (!canSelect(w)) return false;
        int row = (int) ((y - w.termTop) / w.termCellH);
        int col = (int) ((x - w.termLeft) / w.termCellW);
        row = Math.max(0, Math.min(w.termRows - 1, row));
        col = Math.max(0, Math.min(w.termCols - 1, col));
        int doc = w.termDocBase + row;
        TerminalEmulator e = w.term.emulator();
        char[] line = new char[w.termCols];
        synchronized (e) {
            e.copyDocLine(doc, w.termCols, line);
        }
        if (col > 0 && line[col] == 0) col--;   // 宽字符占位格 → 主格
        int c0 = col, c1 = col;
        if (line[col] != ' ') {
            while (c0 > 0 && line[c0 - 1] != ' ') c0--;
            while (c1 + 1 < w.termCols && line[c1 + 1] != ' ') c1++;
        }
        w.selWordRow = doc;
        w.selWordC0 = c0;
        w.selWordC1 = c1;
        w.selDragRow = doc;
        w.selDragCol = col;
        w.selActive = true;
        w.selDragging = true;
        w.selBarShown = false;
        return true;
    }

    /** 选中状态下拖动：端点跟到手指所在格（按文档行列存，滚动与刷新不影响选区） */
    void updateTermSelection(Win w, float x, float y) {
        if (w == null || !w.selActive || !w.selDragging || w.term == null) return;
        if (w.termCols <= 0 || w.termRows <= 0 || w.termCellW <= 0f || w.termCellH <= 0f) return;
        int row = (int) ((y - w.termTop) / w.termCellH);
        int col = (int) ((x - w.termLeft) / w.termCellW);
        row = Math.max(0, Math.min(w.termRows - 1, row));
        col = Math.max(0, Math.min(w.termCols - 1, col));
        int doc = w.termDocBase + row;
        TerminalEmulator e = w.term.emulator();
        char ch;
        synchronized (e) {
            ch = e.docCharAt(doc, col);
        }
        if (ch == 0 && col > 0) col--;
        if (doc == w.selDragRow && col == w.selDragCol) return;
        w.selDragRow = doc;
        w.selDragCol = col;
    }

    void endTermSelection(Win w) {
        if (w != null) w.selDragging = false;
    }

    Win selectionBarWinAt(float x, float y) {
        for (int i = wins.size() - 1; i >= 0; i--) {
            Win w = wins.get(i);
            if (!w.selActive || !w.selBarShown) continue;
            if (x < w.selBarX || x > w.selBarX + w.selBarW
                    || y < w.selBarY || y > w.selBarY + w.selBarH) continue;
            Hit h = hitTest(x, y);
            if (h == null || h.win != w) continue;
            return w;
        }
        return null;
    }

    int selectionBarButtonAt(Win w, float x, float y) {
        if (w == null || !w.selBarShown) return -1;
        for (int b = 0; b < 3; b++) {
            if (x >= w.selBtnL[b] && x <= w.selBtnR[b]) return b;
        }
        return -1;
    }

    void selectionAction(Win w, int btn) {
        if (w == null || !w.selActive) return;
        if (btn == SEL_BTN_COPY) {
            String text = selectedText(w);
            if (text.isEmpty()) host.hint("没有可复制的文本");
            else host.copyText(text);
        } else if (btn == SEL_BTN_ALL) {
            selectAll(w);
        } else {
            clearSelection(w);
        }
    }

    private void selectAll(Win w) {
        if (w == null || w.term == null) return;
        TerminalEmulator e = w.term.emulator();
        int hist, rows, cols;
        synchronized (e) {
            hist = e.historySize();
            rows = e.getRows();
            cols = e.getCols();
        }
        int useCols = Math.max(cols, w.termCols);
        w.selActive = true;
        w.selDragging = false;
        w.selWordRow = 0;
        w.selWordC0 = 0;
        w.selWordC1 = 0;
        w.selDragRow = Math.max(0, hist + rows - 1);
        w.selDragCol = Math.max(0, useCols - 1);
    }

    /** 把选区拼成文本：行尾去空格、跳过宽字符占位、去掉整体首尾空行 */
    private String selectedText(Win w) {
        if (w == null || !w.selActive || w.term == null) return "";
        int sr = w.selStartRow(), sc = w.selStartCol();
        int er = w.selEndRow(), ec = w.selEndCol();
        TerminalEmulator e = w.term.emulator();
        StringBuilder sb = new StringBuilder();
        synchronized (e) {
            int hist = e.historySize();
            int total = hist + e.getRows();
            int cols = Math.max(e.getCols(), w.termCols);
            if (total <= 0 || cols <= 0) return "";
            if (sr < 0) { sr = 0; sc = 0; }
            if (er >= total) { er = total - 1; ec = cols - 1; }
            if (er < sr) return "";
            char[] line = new char[cols];
            for (int doc = sr; doc <= er; doc++) {
                e.copyDocLine(doc, cols, line);
                int from = doc == sr ? Math.max(0, Math.min(cols - 1, sc)) : 0;
                int to = doc == er ? Math.max(0, Math.min(cols - 1, ec)) : cols - 1;
                int end = to;
                while (end >= from && line[end] == ' ') end--;
                if (sb.length() > 0) sb.append('\n');
                for (int x = from; x <= end; x++) {
                    char ch = line[x];
                    if (ch != 0) sb.append(ch);
                }
            }
        }
        String s = sb.toString();
        int a = 0, b = s.length();
        while (a < b && s.charAt(a) == '\n') a++;
        while (b > a && s.charAt(b - 1) == '\n') b--;
        return s.substring(a, b);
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

    /** 当前键盘输入目标：终端 / 编辑器 / 外部客户窗口都接键盘 */
    private Win inputTarget() {
        if (textFocus != null && wins.contains(textFocus) && textFocus.app == APP_CLIENT) return textFocus;
        return focusedText();
    }

    boolean isTerminal(Win w) {
        return w != null && w.app == APP_TERMINAL && w.term != null;
    }

    /** 终端输入统一入口：会话已结束（exit / 出错）时先重开一个新会话，再交按键 */
    private void termWrite(Win w, String s) {
        if (w == null || w.term == null) return;
        if (w.term.isEnded()) w.term.restart("会话已结束，正在重新打开终端…");
        w.term.write(s);
    }

    private void termWrite(Win w, byte[] b) {
        if (w == null || w.term == null) return;
        if (w.term.isEnded()) w.term.restart("会话已结束，正在重新打开终端…");
        w.term.write(b);
    }

    void typeChar(char c) {
        Win w = inputTarget();
        if (w != null && w.app == APP_CLIENT) {
            sendClientKey(w, String.valueOf(c));
            return;
        }
        w = targetOrOpen();
        if (w.app == APP_EDITOR) {
            w.buf.insert(c);
            w.followCaret = true;
        } else if (w.term != null) {
            termWrite(w, String.valueOf(c).getBytes(StandardCharsets.UTF_8));
        }
    }

    void backspace() {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) {
            sendClientKey(w, "Backspace");
        } else if (w.app == APP_EDITOR) {
            w.buf.backspace();
            w.followCaret = true;
        } else if (w.term != null) {
            termWrite(w, "\u007f");
        }
    }

    void deleteForward() {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) {
            sendClientKey(w, "Delete");
        } else if (w.app == APP_EDITOR) {
            w.buf.deleteForward();
            w.followCaret = true;
        } else if (w.term != null) {
            termWrite(w, "\u001b[3~");
        }
    }

    void tab() {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) {
            sendClientKey(w, "Tab");
        } else if (w.app == APP_EDITOR) {
            w.buf.insert("  ");
            w.followCaret = true;
        } else if (w.term != null) {
            termWrite(w, "\t");
        }
    }

    void enter() {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) {
            sendClientKey(w, "Enter");
        } else if (w.app == APP_EDITOR) {
            w.buf.insert('\n');
            w.followCaret = true;
        } else if (w.term != null) {
            termWrite(w, "\r");
        }
    }

    void arrow(int dir) {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) {
            String k = dir == KeyboardLayout.ACT_LEFT ? "Left"
                    : dir == KeyboardLayout.ACT_RIGHT ? "Right"
                    : dir == KeyboardLayout.ACT_UP ? "Up"
                    : dir == KeyboardLayout.ACT_DOWN ? "Down" : null;
            if (k != null) sendClientKey(w, k);
            return;
        }
        if (w.app == APP_EDITOR) {
            if (dir == KeyboardLayout.ACT_LEFT) w.buf.moveLeft();
            else if (dir == KeyboardLayout.ACT_RIGHT) w.buf.moveRight();
            w.followCaret = true;
            return;
        }
        if (w.term != null) {
            int d = -1;
            if (dir == KeyboardLayout.ACT_UP) d = 0;
            else if (dir == KeyboardLayout.ACT_DOWN) d = 1;
            else if (dir == KeyboardLayout.ACT_LEFT) d = 2;
            else if (dir == KeyboardLayout.ACT_RIGHT) d = 3;
            if (d >= 0) {
                if (w.term.isEnded()) w.term.restart("会话已结束，正在重新打开终端…");
                w.term.arrow(d);
            }
        }
    }

    /** Ctrl+字母：终端里发对应的控制字节（Ctrl+C=0x03、Ctrl+L=0x0C…）；外部窗口发 "Ctrl+X"；Ctrl+V 粘贴剪贴板 */
    void controlChar(char c) {
        Win w = inputTarget();
        if (w != null && w.app == APP_CLIENT) {
            sendClientKey(w, "Ctrl+" + Character.toUpperCase(c));
            return;
        }
        int up = Character.toUpperCase(c);
        if (up == 'V') {
            pasteClipboard();
            return;
        }
        if (!isTerminal(w)) return;
        if (up >= '@' && up <= '_') {
            termWrite(w, new byte[]{(byte) (up & 0x1F)});
        }
    }

    /** Ctrl+V：把手机剪贴板文本粘贴到当前窗口（终端写入 PTY，编辑器插入光标处） */
    void pasteClipboard() {
        Win w = inputTarget();
        if (w == null) {
            host.hint("先打开终端或编辑器再粘贴");
            return;
        }
        String text = host.readClipboard();
        if (ClipboardText.isEmpty(text)) {
            host.hint("剪贴板为空");
            return;
        }
        pasteText(w, text);
    }

    /** 粘贴一段文本：终端里换行按回车逐行送出（\r\n 归一为 \r），编辑器里归一为 \n 后插入光标处 */
    void pasteText(Win w, String text) {
        if (w == null || text == null || text.isEmpty()) return;
        if (w.app == APP_EDITOR) {
            String norm = ClipboardText.forEditor(text);
            w.buf.insert(norm);
            w.followCaret = true;
            host.hint("已粘贴 " + norm.length() + " 个字符");
            host.redraw();
        } else if (isTerminal(w)) {
            String norm = ClipboardText.forTerminal(text);
            termWrite(w, norm);
            host.hint("已粘贴 " + norm.length() + " 个字符");
            host.redraw();
        } else {
            host.hint("当前窗口不支持粘贴");
        }
    }

    /** Esc 键：终端里当转义键发给 PTY；外部窗口发 "Escape" */
    void sendEsc() {
        Win w = inputTarget();
        if (w != null && w.app == APP_CLIENT) sendClientKey(w, "Escape");
        else if (isTerminal(w)) termWrite(w, new byte[]{0x1B});
    }

    /** Alt+字符：终端里按 Meta（ESC 前缀）发送；外部窗口发 "Alt+X"；编辑器退回普通输入 */
    void altChar(char c) {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) {
            sendClientKey(w, "Alt+" + Character.toUpperCase(c));
            return;
        }
        if (isTerminal(w)) {
            byte[] cs = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            byte[] out = new byte[cs.length + 1];
            out[0] = 0x1B;
            System.arraycopy(cs, 0, out, 1, cs.length);
            termWrite(w, out);
            return;
        }
        if (w.app == APP_EDITOR) {
            w.buf.insert(c);
            w.followCaret = true;
        }
    }

    /** Home 键：终端 ESC[H；编辑器行首；外部窗口 "Home" */
    void homeKey() {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) sendClientKey(w, "Home");
        else if (w.app == APP_EDITOR) {
            w.buf.moveLineStart();
            w.followCaret = true;
        } else if (isTerminal(w)) termWrite(w, "\u001b[H");
    }

    /** End 键：终端 ESC[F；编辑器行尾；外部窗口 "End" */
    void endKey() {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) sendClientKey(w, "End");
        else if (w.app == APP_EDITOR) {
            w.buf.moveLineEnd();
            w.followCaret = true;
        } else if (isTerminal(w)) termWrite(w, "\u001b[F");
    }

    /** PgUp / PgDn（dir=-1/+1）：终端 ESC[5~ / ESC[6~；外部窗口 "PageUp" / "PageDown" */
    void pageKey(int dir) {
        Win w = inputTarget();
        if (w == null) return;
        if (w.app == APP_CLIENT) {
            sendClientKey(w, dir < 0 ? "PageUp" : "PageDown");
        } else if (isTerminal(w)) {
            termWrite(w, dir < 0 ? "\u001b[5~" : "\u001b[6~");
        }
    }

    // ---------------- 内容点击 ----------------

    int tapContent(Win w, float px, float py) {
        float contentTop = w.y + headerH();
        if (w.app == APP_FILES) {
            float barH = fileBarH();
            if (py >= contentTop && py < contentTop + barH) {
                // 点路径条 = 返回上一级目录
                if (w.filesPath != null && !"/".equals(w.filesPath)) navigate(w, parentPath(w.filesPath));
                return TAP_NONE;
            }
            if (w.filesError != null) {
                navigate(w, w.filesPath);
                return TAP_NONE;
            }
            if (w.filesLoading && w.files.isEmpty()) return TAP_NONE;
            float padX = filePadX();
            float cellW = (w.w - 2f * padX) / FILE_COLS;
            float cellH = fileCellH();
            float gy0 = contentTop + barH + 8f * d - w.scrollY;
            float gx = px - (w.x + padX);
            float gy = py - gy0;
            if (gx < 0 || gy < 0) return TAP_NONE;
            int col = (int) (gx / cellW);
            int row = (int) (gy / cellH);
            if (col < 0 || col >= FILE_COLS) return TAP_NONE;
            int idx = row * FILE_COLS + col;
            if (idx >= filesItemCount(w)) return TAP_NONE;
            boolean parent = filesParentShown(w);
            if (parent && idx == 0) {
                navigate(w, parentPath(w.filesPath));
                return TAP_NONE;
            }
            int ei = idx - (parent ? 1 : 0);
            if (ei < 0 || ei >= w.files.size()) return TAP_NONE;
            GuestFileService.Entry e = w.files.get(ei);
            String child = joinPath(w.filesPath, e.name);
            if (e.dir) navigate(w, child);
            else openGuestFile(w, child, e);
            return TAP_NONE;
        }
        if (w.app == APP_EDITOR) {
            if (w.saveShown && px >= w.saveL && px <= w.saveR
                    && py >= w.saveT && py <= w.saveB) {
                saveGuestFile(w);
                return TAP_NONE;
            }
            textFocus = w;
            return TAP_NONE;
        }
        if (w.app == APP_CLIENT) {
            textFocus = w;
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

    // ---------------- 文件浏览：核心 rootfs / 手机共享目录 ----------------

    private float fileBarH() { return 36f * d; }
    private float fileCellH() { return 84f * d; }
    private float filePadX() { return 14f * d; }

    private static String joinPath(String base, String name) {
        if (base == null || base.isEmpty() || "/".equals(base)) return "/" + name;
        return base.endsWith("/") ? base + name : base + "/" + name;
    }

    private static String parentPath(String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) return "/";
        int slash = path.lastIndexOf('/');
        return slash <= 0 ? "/" : path.substring(0, slash);
    }

    private boolean filesParentShown(Win w) {
        return w.filesPath != null && !"/".equals(w.filesPath);
    }

    private int filesItemCount(Win w) {
        return w.files.size() + (filesParentShown(w) ? 1 : 0);
    }

    private String filePathLabel(String path) {
        if (path == null || path.isEmpty() || "/root".equals(path)) return "主目录";
        if ("/".equals(path)) return "根目录 /";
        if (path.startsWith("/root/")) return "主目录" + path.substring(5);
        if ("/mnt/phone".equals(path)) return "共享文件夹";
        if (path.startsWith("/mnt/phone/")) return "共享文件夹" + path.substring(10);
        if ("/sdcard".equals(path)) return "手机存储";
        if (path.startsWith("/sdcard/")) return "手机存储" + path.substring(7);
        return path;
    }

    private String fileTitleSuffix(String path) {
        if (path == null || path.isEmpty() || "/root".equals(path)) return "主目录";
        if ("/".equals(path)) return "根目录";
        if ("/mnt/phone".equals(path)) return "共享文件夹";
        if ("/sdcard".equals(path)) return "手机存储";
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        if (path.startsWith("/mnt/phone/")) return "共享文件夹 / " + base;
        if (path.startsWith("/sdcard/")) return "手机存储 / " + base;
        return base.isEmpty() ? "根目录" : base;
    }

    private void navigate(Win w, String path) {
        if (w == null) return;
        final String p = (path == null || path.isEmpty()) ? "/" : path;
        w.filesPath = p;
        w.filesLoading = true;
        w.filesError = null;
        w.scrollY = 0f;
        w.maxScrollPx = 0f;
        final long seq = ++w.filesReqSeq;
        fileService.list(p, (rp, entries, error) -> host.runOnUi(() -> {
            if (seq != w.filesReqSeq || !wins.contains(w)) return;
            w.filesLoading = false;
            if (error != null) {
                w.filesError = error;
                w.files = new ArrayList<>();
            } else {
                w.filesError = null;
                ArrayList<GuestFileService.Entry> vis = new ArrayList<>();
                if (entries != null) {
                    for (GuestFileService.Entry e : entries) {
                        if (e == null || e.name == null || e.name.isEmpty()) continue;
                        if (e.name.startsWith(".")) continue;   // 默认隐藏点文件（.bashrc 等）
                        vis.add(e);
                    }
                }
                w.files = vis;
                w.scrollY = 0f;
            }
            host.redraw();
        }));
        host.redraw();
    }

    private void openGuestFile(Win filesWin, String path, GuestFileService.Entry e) {
        if (isDebFile(e.name)) {
            host.askOpenDeb(e.name, path, e.size);
            return;
        }
        openTextFile(e.name, path, e.size);
    }

    /** 是否是 Debian 安装包（文件管理器里单独提供「打开方式」：终端安装） */
    static boolean isDebFile(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".deb");
    }

    /** shell 单引号转义：路径里可能有空格、中文、单引号 */
    static String shellQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /**
     * 1.21 的内联兜底命令（写安装脚本失败时用）。apt 会先把 deb 复制进缓存再解包，
     * 空间紧张时容易半装；1.22 起正常走 {@link #debInstallScript()} 的补齐脚本（1.23 起只补缺失字节）。
     * 必须全程无人值守（debconf 预置 + noninteractive + 先续完半装）。
     */
    /**
     * 1.22：安装脚本放到 guest 的固定路径，由游标终端 bash 执行，不再把几百字节塞进
     * tty 单行输入（canonical 行缓冲有 4096 字节上限，脚本一长就会截断）。
     */
    static final String INSTALL_SCRIPT_PATH = "/root/.auraasl-install-code.sh";

    /**
     * 桌面 1.23：.deb 补齐脚本（写进 guest 后由终端 bash 执行）。
     *
     * 真机 1.22 装完仍报 NLS MISSING 的定位：官方 code_1.151.1_arm64.deb 装完 884MB，
     * 按字节累计 out/nls.messages.json 正好在 87.2%~87.4% 处；真机上 cli.js（50.6%）在，
     * 而 nls.messages.json 及它之后的约 109MB（out/vs/**、product.json、resources.pak…）
     * 全缺或被截断——就是解包到 87% 时空间耗尽留下的半装。之后 dpkg -i 要整包重解、每个
     * 文件还先写一份 .dpkg-new（等于要双倍空间，206MB 的 code 二进制就先过不去），
     * apt --reinstall 又要复制 226MB 缓存，所以怎么都补不上。
     * 这里改成“只补缺的字节、原地写入”：
     *  1) 用 dpkg-deb -c 读安装包自带清单，和磁盘逐文件比大小（不依赖 dpkg 数据库）；
     *  2) 缺的 / 大小不对的才补：先清 apt 缓存索引与重复安装包，空间仍不够再删
     *     Copilot 运行时(219MB)/扩展/语言包/许可文件等可选大块，然后流式 tar 原地提取
     *     （不建 .dpkg-new、不复制缓存，只需补齐那点字节）；
     *  3) 补完再比一次：0 缺失且关键入口文件非空才报“可以启动了”，并打印启动命令；
     *  4) 仍不够就打印还差多少 MB、当前可用多少 MB 和诊断行，截图即可定位。
     */
    static String debInstallScript() {
        return """
                #!/bin/bash
                # AuraASL desktop 1.25 — VS Code .deb 补齐器
                # 不再跑 dpkg -i / apt install（它们要复制 226MB 缓存、还要为每个文件建 .dpkg-new 临时副本，
                # 空间紧时必然半装）；改成：按安装包清单逐文件核对大小，只把缺的 / 大小不对的文件用 tar 原地解出来。
                DEB="$1"
                APP=/usr/share/code
                OUT="$APP/resources/app/out"
                export DEBIAN_FRONTEND=noninteractive
                PRUNED_LOG=""
                say() { printf '[AuraASL] %s\\n' "$*"; }
                free_kb() {
                  local d="$APP" k
                  [ -d "$d" ] || d=/
                  k=$(df -Pk "$d" 2>/dev/null | awk 'NR==2{print $4}')
                  case "$k" in ''|*[!0-9]*) k=0 ;; esac
                  printf '%s\\n' "$k"
                }
                kb2mb() { printf '%s' $(( ($1 + 1023) / 1024 )); }

                if [ -z "$DEB" ] || [ ! -f "$DEB" ]; then
                  say "给的安装包不可读（${DEB:-空}），到常见下载目录里找一下…"
                  for d in /mnt/phone/Download /mnt/phone/Downloads /sdcard/Download /sdcard/Downloads /root/Downloads; do
                    [ -d "$d" ] || continue
                    f=$(ls -t "$d"/code*.deb "$d"/*arm64*.deb 2>/dev/null | head -n 1)
                    if [ -n "$f" ]; then DEB="$f"; break; fi
                  done
                fi
                if [ -z "$DEB" ] || [ ! -f "$DEB" ]; then say "找不到 .deb 安装包，请重新下载后再点「用终端安装」"; exit 1; fi
                mkdir -p "$APP" 2>/dev/null
                say "安装包：$DEB（$(stat -c %s "$DEB" 2>/dev/null) 字节）"

                # 1) 从安装包自身读文件清单（路径 + 大小）；不依赖 dpkg 数据库
                dpkg-deb -c "$DEB" > /tmp/auraasl-deb-list 2>/tmp/auraasl-deb-err
                if [ $? -ne 0 ] || [ ! -s /tmp/auraasl-deb-list ]; then
                  say "这个安装包读不出来（可能没下载完整）。请把它删掉，重新下载 arm64 的 .deb 再试。"
                  head -n 3 /tmp/auraasl-deb-err 2>/dev/null
                  exit 1
                fi
                awk '$1 ~ /^-/ { size=$3; name=$6; for (i=7;i<=NF;i++) name=name" "$i; printf "%s\\t%s\\n", size, name }' /tmp/auraasl-deb-list > /tmp/auraasl-deb-files
                say "安装包里共 $(wc -l < /tmp/auraasl-deb-files) 个文件"

                # 2) 扫磁盘上这些文件的实际大小（一次 find+awk 比对，避免几千次 stat）
                SCAN="$APP /usr/share/appdata /usr/share/applications /usr/share/bash-completion /usr/share/mime /usr/share/pixmaps /usr/share/zsh"
                scan_disk() {
                  find $SCAN -type f -printf '%s %p\\n' 2>/dev/null | awk '{ s=$1; sub(/^[0-9]+ /, ""); print s "\\t." $0 }'
                }
                compare_raw() { # $1 输出文件（每行 size<TAB>path）；stdout: "缺失个数 缺失字节数"
                  scan_disk > /tmp/auraasl-disk-files
                  rm -f "$1"
                  awk -v out="$1" 'BEGIN{FS="\\t"}
                    FILENAME==ARGV[1] { disk[$2]=$1; next }
                    { if (!($2 in disk) || disk[$2] != $1) { print $1 "\\t" $2 > out; n++; b+=$1 } }
                    END { printf "%d %d\\n", n+0, b+0 }' /tmp/auraasl-disk-files /tmp/auraasl-deb-files
                }
                filter_missing() { # $1 raw清单 $2 排除清单（已主动删掉的包内文件） $3 输出文件；stdout: "个数 字节数"
                  rm -f "$3"
                  awk -v out="$3" 'BEGIN{FS="\\t"}
                    FILENAME==ARGV[1] { ex[$0]=1; next }
                    { if (!($2 in ex)) { print $2 > out; n++; b+=$1 } }
                    END { printf "%d %d\\n", n+0, b+0 }' "$2" "$1"
                }

                : > /tmp/auraasl-pruned
                RES=$(compare_raw /tmp/auraasl-missing.raw)
                NFILES=${RES%% *}
                NEED_BYTES=${RES#* }
                if [ "$NFILES" = 0 ]; then
                  say "对照安装包比对：文件已齐全（0 个缺失）"
                else
                  say "对照安装包比对：缺 $NFILES 个文件，约 $(kb2mb $((NEED_BYTES / 1024))) MB"

                  # 3) 腾空间：空间不够（或本来就紧）时，按“越不影响启动越先删”的顺序清理，直到放得下
                  need_kb() { printf '%s' $(( NEED_BYTES / 1024 + 16384 )); }
                  enough() { [ "$(free_kb)" -ge "$(need_kb)" ]; }
                  prune_path() { # $1 说明，其余为路径（包内文件记进排除表，防止又被装回去）
                    local label="$1" p before after
                    shift
                    before=$(free_kb)
                    for p in "$@"; do
                      [ -e "$p" ] || continue
                      find "$p" -type f -printf '%p\\n' 2>/dev/null | awk '{ print "." $0 }' >> /tmp/auraasl-pruned
                      rm -rf "$p" 2>/dev/null
                    done
                    after=$(free_kb)
                    if [ "$after" -gt "$before" ]; then
                      say "腾空间：$label（+$(( (after - before) / 1024 )) MB，现可用 $(( after / 1024 )) MB）"
                      PRUNED_LOG="${PRUNED_LOG}${label}；"
                    fi
                  }
                  cleanup_apt() {
                    local before after f
                    before=$(free_kb)
                    for f in /var/cache/apt/archives/*.deb; do
                      [ -f "$f" ] || continue
                      [ "$f" = "$DEB" ] && continue
                      rm -f "$f" 2>/dev/null
                    done
                    rm -rf /var/cache/apt/archives/partial/* /var/lib/apt/lists/* 2>/dev/null
                    find "$APP" -name '*.dpkg-new' -delete 2>/dev/null
                    after=$(free_kb)
                    if [ "$after" -gt "$before" ]; then
                      say "腾空间：清掉 apt 缓存与软件源索引（+$(( (after - before) / 1024 )) MB，现可用 $(( after / 1024 )) MB）"
                    fi
                  }
                  cleanup_dup_debs() {
                    local before after d f any=0
                    before=$(free_kb)
                    d=$(dirname "$DEB")
                    for f in "$d"/*.deb /mnt/phone/Download/*.deb /sdcard/Download/*.deb /root/Downloads/*.deb; do
                      [ -f "$f" ] || continue
                      [ "$f" = "$DEB" ] && continue
                      case "$(basename "$f")" in
                        code*|Code*|*vscode*|*VSCode*) rm -f "$f" 2>/dev/null; any=1 ;;
                      esac
                    done
                    after=$(free_kb)
                    if [ "$any" = 1 ] && [ "$after" -gt "$before" ]; then
                      say "腾空间：删掉多余的旧安装包（+$(( (after - before) / 1024 )) MB，现可用 $(( after / 1024 )) MB）"
                    fi
                  }
                  prune_locales() {
                    local before after d f
                    before=$(free_kb)
                    d="$APP/locales"
                    [ -d "$d" ] || return 0
                    for f in "$d"/*; do
                      [ -f "$f" ] || continue
                      case "$f" in */en-US.pak|*/en-US.json) continue ;; esac
                      printf '.%s\\n' "$f" >> /tmp/auraasl-pruned
                      rm -f "$f" 2>/dev/null
                    done
                    after=$(free_kb)
                    if [ "$after" -gt "$before" ]; then
                      say "腾空间：删掉英文以外的界面语言包（+$(( (after - before) / 1024 )) MB，现可用 $(( after / 1024 )) MB）"
                      PRUNED_LOG="${PRUNED_LOG}其他语言包；"
                    fi
                  }

                  if ! enough; then cleanup_apt; fi
                  if ! enough; then cleanup_dup_debs; fi
                  if ! enough; then prune_path "Chromium 许可文件" "$APP/LICENSES.chromium.html"; fi
                  if ! enough; then prune_path "远程隧道小程序" "$APP/bin/code-tunnel"; fi
                  if ! enough; then prune_locales; fi
                  if ! enough; then prune_path "Copilot 扩展" "$APP/resources/app/extensions/copilot"; fi
                  if ! enough; then prune_path "Copilot 本地模型运行时（约 200 MB）" "$APP/resources/app/node_modules.asar.unpacked/@microsoft/copilot-sdk-linux-arm64"; fi
                  if ! enough; then prune_path "npm 缓存" /root/.npm/_cacache /root/.cache; fi

                  # 清理后重新比对（被主动删掉的包内文件不再补回）
                  RES=$(compare_raw /tmp/auraasl-missing.raw)
                  RES=$(filter_missing /tmp/auraasl-missing.raw /tmp/auraasl-pruned /tmp/auraasl-missing)
                  NFILES=${RES%% *}
                  NEED_BYTES=${RES#* }
                  FREE_KB=$(free_kb)
                  say "清理后可用 $(( FREE_KB / 1024 )) MB，需要补 $NFILES 个文件约 $(kb2mb $((NEED_BYTES / 1024))) MB"

                  if [ "$NFILES" = 0 ]; then
                    say "清单已对上，不用解包"
                  elif [ "$FREE_KB" -lt $(( NEED_BYTES / 1024 + 4096 )) ]; then
                    say "空间不够：补齐还需要约 $(kb2mb $((NEED_BYTES / 1024))) MB，现在只剩 $(( FREE_KB / 1024 )) MB"
                    say "请删掉手机里不用的照片/视频/重复安装包腾地方，再点一次「用终端安装」"
                  else
                    # 4) 只把缺的/大小不对的文件用 tar 原地解出来：不复制缓存、不建 .dpkg-new，不需要双倍空间
                    say "从安装包里原地补缺失文件（不联网、不重装整个包，约 1~3 分钟；屏幕安静是正常的，千万别按 Ctrl+C）…"
                    ( dpkg-deb --fsys-tarfile "$DEB" 2>/tmp/auraasl-deb-err | tar -x -C / -T /tmp/auraasl-missing ) 2>/tmp/auraasl-tar-err &
                    TPID=$!
                    WAITED=0
                    while kill -0 "$TPID" 2>/dev/null; do
                      sleep 15
                      WAITED=$((WAITED + 15))
                      kill -0 "$TPID" 2>/dev/null || break
                      say "…正在解包补齐（已等 ${WAITED} 秒）"
                    done
                    wait "$TPID"
                    say "解包结束（返回 $?）"
                    RES=$(compare_raw /tmp/auraasl-missing.raw)
                    RES=$(filter_missing /tmp/auraasl-missing.raw /tmp/auraasl-pruned /tmp/auraasl-missing)
                    NFILES=${RES%% *}
                    NEED_BYTES=${RES#* }
                  fi
                fi

                # 5) 验收：清单全部对上 + 关键入口文件非空
                ok=1
                [ "$NFILES" = 0 ] || ok=0
                for f in "$OUT/cli.js" "$OUT/main.js" "$OUT/nls.messages.json" "$OUT/nls.messages.js" "$APP/resources/app/product.json"; do
                  [ -s "$f" ] || ok=0
                done
                if [ "$ok" = 1 ]; then
                  # 1.24：/usr/bin/code 必须写相对链接。AuraASL 里 guest 的绝对符号链接
                  # 由内核按真实根解析，/usr/share/code/... 在 Android 根上不存在，一执行
                  # 就 "No such file or directory"；相对链接 ../share/code/bin/code 才能用。
                  if [ -x "$APP/bin/code" ]; then
                    ln -sfn ../share/code/bin/code /usr/bin/code 2>/dev/null && say "命令链接 /usr/bin/code → ../share/code/bin/code"
                    # 1.25：VS Code 是图形程序，必须经 aura-gui（Xvfb 虚拟显示 + x11vnc 画面 + aura-x11 桥）
                    # 才会在 AuraASL 桌面里开出窗口；没有 DISPLAY 时直接跑 code 会静默退出。
                    # 这里放一个薄包装：--help / --version 等命令行查询照常走真 CLI，其它情况自动交给
                    # aura-gui（它会给 code 补 --wait 与 --user-data-dir，root 下也符合 bin/code 的要求）。
                    cat > /usr/local/bin/code <<'AURACODEWRAP'
                #!/bin/sh
                for a in "$@"; do
                  case "$a" in
                    -h|--help|-v|--version|--status|--list-extensions|--install-extension|--uninstall-extension|--update-extensions|--show-versions|--locate-shell-integration-path|--locate-extension) exec /usr/bin/code "$@" ;;
                  esac
                done
                if [ ! -x /usr/bin/code ]; then
                  echo "code: 还没有安装 VS Code（/usr/bin/code 不存在）。请先在桌面文件管理器里点 code_..._arm64.deb →「用终端安装」。" >&2
                  exit 127
                fi
                if [ -z "$DISPLAY" ] && [ -x /usr/local/bin/aura-gui ]; then
                  exec /usr/local/bin/aura-gui code "$@"
                fi
                exec /usr/bin/code "$@"
                AURACODEWRAP
                    chmod 755 /usr/local/bin/code
                    say "图形启动包装 /usr/local/bin/code → 无 DISPLAY 时自动走 aura-gui"
                  fi
                  if [ -x /usr/local/bin/aura-gui ]; then
                    say "VS Code 文件完整，可以启动了（缺 0 个文件）"
                    say "启动命令：code（自动走 aura-gui 在桌面窗口里打开 VS Code）"
                    say "首次打开需要 Xvfb / x11vnc：aura-gui 会问是否用 apt 安装，按 Y 回车；也可直接敲 aura-gui code"
                  else
                    say "VS Code 文件完整，可以启动了（缺 0 个文件）"
                    say "但未找到 /usr/local/bin/aura-gui：请先重装核心 1.40 并划掉「AuraASL 核心」后台重开，再敲 code"
                  fi
                  if [ -n "$PRUNED_LOG" ]; then
                    say "为腾出空间已移除：${PRUNED_LOG}不影响启动，但 Copilot 等功能会没有"
                  fi
                  timeout 45 dpkg --configure -a </dev/null >/dev/null 2>&1
                else
                  say "VS Code 仍不完整（还差 $NFILES 个文件 / $(kb2mb $((NEED_BYTES / 1024))) MB），下面是诊断（截图给开发者）："
                  say "根目录可用：$(( $(free_kb) / 1024 )) MB"
                  head -n 5 /tmp/auraasl-missing 2>/dev/null
                  tail -n 3 /tmp/auraasl-tar-err 2>/dev/null
                  ls -la "$OUT/nls.messages.json" "$OUT/cli.js" "$OUT/main.js" 2>&1 | head -n 6
                  df -h "$APP" 2>/dev/null | tail -n 2
                  du -sh "$APP" /var/cache/apt /var/lib/apt/lists 2>/dev/null
                  say "可删掉手机里的旧安装包/大文件后，再点一次「用终端安装」重试"
                fi
                """;
    }

    /** 终端里实际敲的命令：bash /root/.auraasl-install-code.sh '<deb 路径>' */
    static String debScriptCommand(String path) {
        return "bash " + shellQuote(INSTALL_SCRIPT_PATH) + " " + shellQuote(path);
    }

    /** 1.21 的内联命令（写脚本失败时回退用） */
    static String debInstallCommand(String path) {
        String q = shellQuote(path);
        return "echo \"code code/add-microsoft-repo boolean false\" | debconf-set-selections 2>/dev/null; "
                + "DEBIAN_FRONTEND=noninteractive dpkg --configure -a; "
                + "DEBIAN_FRONTEND=noninteractive apt install -y " + q + "; "
                // 自检：VS Code 装完若少了 nls.messages.json（半装 / 中途被 Ctrl+C），自动重装一遍补全
                + "if [ -f /usr/share/code/resources/app/out/cli.js ] && [ ! -s /usr/share/code/resources/app/out/nls.messages.json ]; then "
                + "echo \"[AuraASL] VS Code 文件不完整（上次安装被中断过），自动重新解包，约需 1 分钟，期间别按 Ctrl+C…\"; "
                + "DEBIAN_FRONTEND=noninteractive apt install --reinstall -y " + q + "; fi; "
                + "if [ -f /usr/share/code/resources/app/out/cli.js ] && [ -s /usr/share/code/resources/app/out/nls.messages.json ]; then "
                + "echo \"[AuraASL] VS Code 文件完整，可以启动\"; "
                + "elif [ -f /usr/share/code/resources/app/out/cli.js ]; then "
                + "echo \"[AuraASL] 仍缺 nls.messages.json：多半是存储空间不足，先看 df -h / 的剩余空间\"; fi";
    }

    /**
     * 用系统终端窗口执行 apt install 安装 .deb：
     *  - 复用活着的终端：先 Ctrl+C 清掉可能残留的输入 / 前台进程，再敲命令；
     *  - 终端会话已结束（退出 / 出错）或正在启动：由 TerminalSession 重开 / 等提示符出来再敲，
     *    不把字节灌给还没起来的 auraasl-init / bash（否则会被回显一下后直接断会话）。
     */
    /**
     * 每秒由桌面 tick 调用：有终端刚投递过命令、静默 20 秒又没回到提示符，
     * 就抓一次核心「现场」直接打在终端屏幕上（自动诊断，不用用户做任何操作）。
     */
    void pollStall() {
        long now = System.currentTimeMillis();
        for (int i = wins.size() - 1; i >= 0; i--) {
            final Win w = wins.get(i);
            if (!isTerminal(w)) continue;
            if (!w.term.checkInstallStall(now)) continue;
            final TerminalSession ts = w.term;
            Thread t = new Thread(() -> {
                String dump = ts.captureDiagnostic();
                host.runOnUi(() -> {
                    ts.showDiagnostic(dump);
                    host.redraw();
                });
            }, "desk-stall-diag");
            t.setDaemon(true);
            t.start();
        }
    }

    /** 预览机：立刻把一次卡住诊断打到最上面的终端窗口（真实触发靠 pollStall 每秒轮询） */
    void shimStallDiag() {
        for (int i = wins.size() - 1; i >= 0; i--) {
            final Win w = wins.get(i);
            if (!isTerminal(w)) continue;
            w.term.showDiagnostic(w.term.captureDiagnostic());
            return;
        }
    }

    void installDeb(String name, String path) {
        if (path == null || path.isEmpty()) return;
        final Win t = open(APP_TERMINAL);
        if (t.term == null) return;
        final String label = name == null ? path : name;
        if (fileService != null) {
            // 1.22：先把完整脚本写进 guest（避免长命令塞进 tty 单行缓冲被截断），成功后终端只敲一行 bash
            host.hint("正在准备安装 " + label + "…");
            fileService.write(INSTALL_SCRIPT_PATH, debInstallScript(), (p, ok, error) -> host.runOnUi(() -> {
                if (t.term == null || !wins.contains(t)) return;
                boolean ended = t.term.isEnded();
                t.term.submit(ok ? debScriptCommand(path) : debInstallCommand(path));
                host.hint((ended ? "终端会话已结束，已重新打开并安装 " : "正在终端安装 ")
                        + label + "…");
                host.redraw();
            }));
            host.redraw();
            return;
        }
        // 没有文件服务（预览/老接口）：直接回退到 1.21 的内联安装命令
        boolean ended = t.term.isEnded();
        t.term.submit(debInstallCommand(path));
        host.hint((ended ? "终端会话已结束，已重新打开并安装 " : "正在终端安装 ") + label + "…");
        host.redraw();
    }

    /** 用文本编辑器打开（从文件管理器普通点击或 .deb 的「打开方式」进入） */
    void openTextFile(String name, String path, long size) {
        if (size > 512L * 1024) {
            host.hint("文件太大（" + formatSize(size) + "），暂不打开");
            return;
        }
        host.hint("正在打开 " + name + "…");
        fileService.read(path, 262144, (rp, text, sz, truncated, error) -> host.runOnUi(() -> {
            if (error != null) {
                host.hint("打开失败：" + error);
                return;
            }
            if (text == null) {
                host.hint("这是二进制文件，无法用文本编辑器打开");
                return;
            }
            Win ed = open(APP_EDITOR);
            ed.buf.setText(text);
            ed.editorName = name;
            ed.editorPath = path;
            ed.scrollY = 0f;
            ed.followCaret = true;
            textFocus = ed;
            host.hint("已打开 " + name + (truncated ? "（仅显示前 256 KB）" : ""));
            host.redraw();
        }));
    }

    private void saveGuestFile(Win w) {
        if (w == null || w.editorPath == null || w.editorPath.isEmpty()) return;
        final String path = w.editorPath;
        final String content = w.buf.text();
        host.hint("正在保存…");
        fileService.write(path, content, (rp, ok, error) -> host.runOnUi(() -> {
            if (!wins.contains(w)) return;
            if (ok) {
                int bytes = content.getBytes(StandardCharsets.UTF_8).length;
                host.hint("已保存 " + w.editorName + "（" + formatSize(bytes) + "）");
            } else {
                host.hint("保存失败：" + (error == null ? "未知错误" : error));
            }
        }));
    }

    private static String formatSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024L * 1024) {
            double k = b / 1024.0;
            return (k >= 100 ? String.format(java.util.Locale.US, "%.0f", k)
                    : String.format(java.util.Locale.US, "%.1f", k)) + " KB";
        }
        return String.format(java.util.Locale.US, "%.1f", b / (1024.0 * 1024.0)) + " MB";
    }

    private static String fitText(Paint p, String s, float maxW) {
        if (s == null) return "";
        if (maxW <= 0 || s.isEmpty()) return "";
        if (p.measureText(s) <= maxW) return s;
        String ell = "…";
        float ew = p.measureText(ell);
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (p.measureText(s, 0, mid) + ew <= maxW) lo = mid;
            else hi = mid - 1;
        }
        return s.substring(0, lo) + ell;
    }

    // ---------------- 绘制入口 ----------------

    void draw(Canvas c) {
        for (Win w : wins) drawWin(c, w);
    }

    private String titleFor(Win w) {
        switch (w.app) {
            case APP_TERMINAL: return w.term == null ? "终端" : w.term.title();
            case APP_EDITOR: return "文本编辑器 — "
                    + (w.editorName == null || w.editorName.isEmpty() ? "未命名" : w.editorName);
            case APP_FILES: return "文件 — " + fileTitleSuffix(w.filesPath);
            case APP_SETTINGS: return "设置";
            case APP_CLIENT: {
                String t = w.clientTitle == null || w.clientTitle.isEmpty() ? "外部窗口" : w.clientTitle;
                return w.clientName == null || w.clientName.isEmpty() ? t : t + " — " + w.clientName;
            }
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
                case APP_CLIENT: drawClient(c, w, w.x, w.y + hh, w.w, w.h - hh); break;
                default: drawAbout(c, w, w.x, w.y + hh, w.w, w.h - hh); break;
            }
        } finally {
            c.restore();
        }

        // 终端文本选择浮条（画在窗口内最上层，裁剪在圆角窗口里）
        if (w.app == APP_TERMINAL && w.selActive) drawSelBar(c, w);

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

    /** 终端底色 / 默认前景色（沿用 Ubuntu 紫底浅字；ANSI 0 号色仍是黑） */
    private static final int TERM_BG = 0xFF300A24;
    private static final int TERM_FG = 0xFFEEEEEC;

    private final Paint termPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint termBg = new Paint();
    private char[] snapText, snapOne = new char[1], termRun = new char[256];
    private short[] snapFg, snapBg, snapAttr;
    private final int[] snapMeta = new int[8];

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
        u.f.setColor(TERM_BG);
        c.drawRect(x, y, x + ww, y + hh, u.f);

        TerminalSession ts = w.term;
        if (ts == null) return;

        boolean compact = hh < 150f * d;   // 键盘弹出时的矮条带：压紧字号与边距
        termPaint.setTypeface(Ui.MONO);
        termPaint.setTextSize((compact ? 10.5f : 12.5f) * d);
        Paint.FontMetrics fm = termPaint.getFontMetrics();
        float cellW = termPaint.measureText("M");
        if (cellW < 1f) cellW = termPaint.getTextSize() * 0.6f;
        float cellH = (float) Math.ceil(fm.descent - fm.ascent + fm.leading);
        if (cellH < 1f) cellH = termPaint.getTextSize() * 1.25f;

        float padX = (compact ? 6f : 10f) * d;
        float padY = (compact ? 4f : 7f) * d;
        float rightPad = 10f * d;          // 给右侧滚动条留位置
        int cols = Math.max(10, (int) ((ww - padX - rightPad) / cellW));
        int rows = Math.max(2, (int) ((hh - 2f * padY) / cellH));
        w.cellH = cellH;
        ts.ensureLayout(cols, rows);

        TerminalEmulator e = ts.emulator();
        synchronized (e) {
            int need = e.screen().cols * e.screen().rows;
            if (snapText == null || snapText.length < need) {
                snapText = new char[need];
                snapFg = new short[need];
                snapBg = new short[need];
                snapAttr = new short[need];
            }
            e.snapshot(ts.scrollOffset(), snapText, snapFg, snapBg, snapAttr, snapMeta);
        }

        syncTermScroll(w);

        int stride = snapMeta[5];
        int vrows = Math.min(snapMeta[4], rows);
        int vcols = Math.min(stride, cols);
        float left0 = x + padX;
        float top0 = y + padY;
        // 记录本次布局：触摸换算格子、选择高亮与浮条定位都用它
        w.termLeft = left0;
        w.termTop = top0;
        w.termCellW = cellW;
        w.termCellH = cellH;
        w.termRows = vrows;
        w.termCols = vcols;
        w.termDocBase = snapMeta[6] - ts.scrollOffset();

        // 先铺网格底色（含 ANSI 显式背景 / 反显）
        for (int r = 0; r < vrows; r++) {
            drawTermRowBg(c, r, top0 + r * cellH, snapBg, snapAttr, snapFg, r * stride, vcols, left0, cellW, cellH);
        }
        // 再画文字
        termPaint.setStyle(Paint.Style.FILL);
        for (int r = 0; r < vrows; r++) {
            drawTermRowText(c, r, top0 + r * cellH - fm.ascent, snapText, snapFg, snapBg, snapAttr,
                    r * stride, vcols, left0, cellW, cellH);
        }

        // 文本选择高亮：半透明橙色盖在选中格上（文字仍可见）
        if (w.selActive) {
            int sr = w.selStartRow(), sc = w.selStartCol();
            int er = w.selEndRow(), ec = w.selEndCol();
            termBg.setStyle(Paint.Style.FILL);
            termBg.setColor(0x55E95420);
            for (int r = 0; r < vrows; r++) {
                int doc = w.termDocBase + r;
                if (doc < sr || doc > er) continue;
                int from = doc == sr ? sc : 0;
                int to = doc == er ? ec : vcols - 1;
                if (from < 0) from = 0;
                if (to >= vcols) to = vcols - 1;
                if (from > to) continue;
                c.drawRect(left0 + from * cellW, top0 + r * cellH,
                        left0 + (to + 1) * cellW, top0 + (r + 1) * cellH, termBg);
            }
        }

        // 光标：在底部（未回滚）且不是备用屏时显示橙色块状光标
        if (ts.scrollOffset() == 0 && snapMeta[2] == 1 && snapMeta[3] == 0) {
            int cx = snapMeta[0], cy = snapMeta[1];
            if (cx >= 0 && cx < vcols && cy >= 0 && cy < vrows) {
                float cxp = left0 + cx * cellW;
                float cyp = top0 + cy * cellH;
                termBg.setStyle(Paint.Style.FILL);
                termBg.setColor(Ui.ORANGE);
                c.drawRect(cxp, cyp, cxp + cellW, cyp + cellH, termBg);
                char ch = snapText[cy * stride + cx];
                if (ch != 0 && ch != ' ') {
                    termPaint.setColor(TERM_BG);
                    snapOne[0] = ch;
                    c.drawText(snapOne, 0, 1, cxp, cyp - fm.ascent, termPaint);
                }
            }
        }

        // 还没收到任何输出时：在终端里显示连接状态 / 错误原因
        if (!ts.gotOutput()) {
            String msg = ts.statusMessage();
            if (msg != null && !msg.isEmpty()) {
                termPaint.setColor(0xFF9FE37F);
                ArrayList<String> lines = new ArrayList<>();
                for (String part : msg.split("\n")) {
                    wrap(termPaint, part, Math.max(40f * d, ww - 2f * padX), lines);
                }
                float ly = top0;
                for (String line : lines) {
                    if (ly + cellH > y + hh - padY) break;
                    c.drawText(line, left0, ly - fm.ascent, termPaint);
                    ly += cellH;
                }
            }
        }
    }

    /** 终端文本选择的浮动操作条：复制 / 全选 / 取消（优先浮在选区上方，放不下就放下方） */
    private void drawSelBar(Canvas c, Win w) {
        if (!w.selActive || w.termCellW <= 0f || w.termCellH <= 0f || w.termRows <= 0) {
            w.selBarShown = false;
            return;
        }
        int sr = w.selStartRow(), er = w.selEndRow();
        int r0 = sr - w.termDocBase, r1 = er - w.termDocBase;
        if (r1 < 0 || r0 >= w.termRows) {
            w.selBarShown = false;
            return;
        }
        int vr0 = Math.max(0, Math.min(w.termRows - 1, r0));
        int vr1 = Math.max(0, Math.min(w.termRows - 1, r1));
        Ui u = ui;
        float barH = 34f * d;
        float pad = 4f * d;
        u.setText(u.t, 12.5f * d, 0xFFFFFFFF, true);
        float[] bw = new float[3];
        float total = pad * 2f;
        for (int i = 0; i < 3; i++) {
            bw[i] = u.t.measureText(SEL_LABELS[i]) + 26f * d;
            total += bw[i];
        }
        float barW = total;

        float minY = w.y + headerH() + 6f * d;
        float maxY = w.y + w.h - barH - 6f * d;
        float above = w.termTop + vr0 * w.termCellH - barH - 8f * d;
        float below = w.termTop + (vr1 + 1) * w.termCellH + 8f * d;
        boolean placeAbove = above >= minY;
        float by;
        if (placeAbove) by = above;
        else if (below <= maxY) by = below;
        else by = Math.max(minY, Math.min(maxY, above));

        int from = (vr0 == r0) ? w.selStartCol() : 0;
        int to = (sr == er) ? w.selEndCol() : w.termCols - 1;
        if (from < 0) from = 0;
        if (to >= w.termCols) to = w.termCols - 1;
        if (to < from) to = from;
        float cx = w.termLeft + (from + to + 1) / 2f * w.termCellW;
        float padX = 8f * d;
        float minX = w.x + padX, maxX = w.x + w.w - padX - barW;
        float bx = maxX >= minX ? Ui.clamp(cx - barW / 2f, minX, maxX) : minX;

        w.selBarX = bx;
        w.selBarY = by;
        w.selBarW = barW;
        w.selBarH = barH;
        w.selBarShown = true;
        float cur = bx + pad;
        for (int i = 0; i < 3; i++) {
            w.selBtnL[i] = cur;
            w.selBtnR[i] = cur + bw[i];
            cur += bw[i];
        }

        u.fillRound(c, bx, by, bx + barW, by + barH, 11f * d, 0xF224242A);
        u.strokeRound(c, bx, by, bx + barW, by + barH, 11f * d, 1f * d, 0x40FFFFFF);
        for (int i = 0; i < 3; i++) {
            float l = w.selBtnL[i], r = w.selBtnR[i];
            if (i == SEL_BTN_COPY) {
                u.fillRound(c, l + 2f * d, by + 5f * d, r - 2f * d, by + barH - 5f * d, 7f * d, Ui.ORANGE);
                u.setText(u.t, 12.5f * d, 0xFFFFFFFF, true);
            } else {
                u.setText(u.t, 12.5f * d, 0xFFECECEF, false);
            }
            u.textC(c, SEL_LABELS[i], (l + r) / 2f, by + barH / 2f, u.t);
        }
    }

    private void drawTermRowBg(Canvas c, int r, float top, short[] bg, short[] attr, short[] fg,
                               int base, int count, float left, float cellW, float cellH) {
        int x = 0;
        while (x < count) {
            int b = bg[base + x];
            int a = attr[base + x];
            int run = 1;
            while (x + run < count && bg[base + x + run] == b && attr[base + x + run] == a) run++;
            int color = b == TerminalEmulator.COLOR_DEFAULT ? TERM_BG
                    : TerminalEmulator.PALETTE[b & 0xFF];
            if ((a & TerminalEmulator.A_REVERSE) != 0) {
                int f = fg[base + x];
                color = f == TerminalEmulator.COLOR_DEFAULT ? TERM_FG
                        : TerminalEmulator.PALETTE[f & 0xFF];
            }
            if (color != TERM_BG) {
                termBg.setStyle(Paint.Style.FILL);
                termBg.setColor(color);
                c.drawRect(left + x * cellW, top, left + (x + run) * cellW, top + cellH, termBg);
            }
            x += run;
        }
    }

    private void drawTermRowText(Canvas c, int r, float baseline, char[] text, short[] fg, short[] bg,
                                 short[] attr, int base, int count, float left, float cellW, float cellH) {
        int x = 0;
        while (x < count) {
            int f = fg[base + x];
            int a = attr[base + x];
            int run = 1;
            while (x + run < count && fg[base + x + run] == f && attr[base + x + run] == a) run++;
            if ((a & TerminalEmulator.A_INVISIBLE) == 0) {
                if (termRun.length < run) termRun = new char[run];
                int n = 0;
                boolean hasGlyph = false;
                for (int i = 0; i < run; i++) {
                    char ch = text[base + x + i];
                    if (ch == 0) continue;            // 宽字符占位
                    termRun[n++] = ch;
                    if (ch != ' ') hasGlyph = true;
                }
                boolean lineAttr = (a & (TerminalEmulator.A_UNDERLINE
                        | TerminalEmulator.A_STRIKE)) != 0;
                if (!lineAttr) {
                    while (n > 0 && termRun[n - 1] == ' ') n--;
                }
                if (n > 0 && (hasGlyph || lineAttr)) {
                    int color = f == TerminalEmulator.COLOR_DEFAULT ? TERM_FG
                            : TerminalEmulator.PALETTE[f & 0xFF];
                    if ((a & TerminalEmulator.A_REVERSE) != 0) {
                        int b2 = bg[base + x];
                        color = b2 == TerminalEmulator.COLOR_DEFAULT ? TERM_BG
                                : TerminalEmulator.PALETTE[b2 & 0xFF];
                    }
                    if ((a & TerminalEmulator.A_BOLD) != 0) color = brighten(color);
                    termPaint.setColor(color);
                    c.drawText(termRun, 0, n, left + x * cellW, baseline, termPaint);
                }
            }
            x += run;
        }
    }

    private static int brighten(int c) {
        int r = Math.min(255, ((c >> 16) & 0xFF) + 40);
        int g = Math.min(255, ((c >> 8) & 0xFF) + 40);
        int b = Math.min(255, (c & 0xFF) + 40);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    // ---------------- 文本编辑器 ----------------

    private void drawEditor(Canvas c, Win w, float x, float y, float ww, float hh) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xFFFCFBF8);
        c.drawRect(x, y, x + ww, y + hh, u.f);

        boolean compact = hh < 130f * d;
        boolean hasSave = w.editorPath != null && !w.editorPath.isEmpty();
        float padX = 16f * d;
        float padTop = (hasSave ? (compact ? 30f : 38f) : (compact ? 5f : 12f)) * d;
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

        // 从核心文件打开时：顶部文件名 + 右侧「保存」按钮
        if (hasSave) {
            float sw = 52f * d, sh = 24f * d;
            float sl = x + ww - padX - sw, st = y + 8f * d;
            w.saveL = sl;
            w.saveT = st;
            w.saveR = sl + sw;
            w.saveB = st + sh;
            w.saveShown = true;
            u.fillRound(c, sl, st, sl + sw, st + sh, 8f * d, 0xFFE95420);
            u.setText(u.t, 11.5f * d, 0xFFFFFFFF, true);
            u.textC(c, "保存", sl + sw / 2f, st + sh / 2f, u.t);
            u.setText(u.t, 11f * d, 0xFF7A8085, false);
            float maxLabel = ww - 2f * padX - sw - 10f * d;
            u.textL(c, fitText(u.t, w.editorPath, Math.max(20f * d, maxLabel)),
                    x + padX, st + sh / 2f, u.t);
        } else {
            w.saveShown = false;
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
        float barH = fileBarH();
        u.f.setColor(0xFFF1F0ED);
        c.drawRect(x, y, x + ww, y + barH, u.f);
        u.f.setColor(0xFFE2E0DC);
        c.drawRect(x, y + barH - 1f * d, x + ww, y + barH, u.f);

        String right = w.filesLoading ? "读取中…"
                : (w.filesError != null ? "读取失败" : w.files.size() + " 个项目");
        u.setText(u.t, 11f * d, 0xFF8A8F94, false);
        u.textR(c, right, x + ww - 14f * d, y + barH / 2f, u.t);
        float labelMax = ww - 28f * d - u.t.measureText(right) - 12f * d;
        u.setText(u.t, 13f * d, 0xFF2E3436, true);
        u.textL(c, fitText(u.t, filePathLabel(w.filesPath), Math.max(24f * d, labelMax)),
                x + 14f * d, y + barH / 2f, u.t);

        // 网格
        float padX = filePadX();
        float cellW = (ww - 2f * padX) / FILE_COLS;
        float cellH = fileCellH();
        boolean parent = filesParentShown(w);
        int count = filesItemCount(w);
        int rows = (count + FILE_COLS - 1) / FILE_COLS;
        float contentH = 8f * d + rows * cellH + 6f * d;
        float viewH = Math.max(0f, hh - barH);
        w.maxScrollPx = Math.max(0f, contentH - viewH);
        w.scrollY = Ui.clamp(w.scrollY, 0f, w.maxScrollPx);
        float gy0 = y + barH + 8f * d - w.scrollY;

        c.save();
        c.clipRect(x, y + barH, x + ww, y + hh);

        if (w.filesError != null) {
            drawFilesMessage(c, x, y + barH, ww, hh - barH, w.filesError, "点按重试", 0xFFB3261E);
        } else if (w.filesLoading && w.files.isEmpty()) {
            drawFilesMessage(c, x, y + barH, ww, hh - barH, "正在读取核心目录…", null, 0xFF8A8F94);
        } else if (count == 0) {
            drawFilesMessage(c, x, y + barH, ww, hh - barH, "此文件夹为空", null, 0xFF8A8F94);
        } else {
            for (int i = 0; i < count; i++) {
                int col = i % FILE_COLS, row = i / FILE_COLS;
                float top = gy0 + row * cellH;
                if (top + cellH < y + barH || top > y + hh) continue;
                float cx = x + padX + col * cellW + cellW / 2f;
                boolean isParent = parent && i == 0;
                String name;
                boolean dir;
                long size = 0;
                if (isParent) {
                    name = "上一级";
                    dir = true;
                } else {
                    GuestFileService.Entry e = w.files.get(i - (parent ? 1 : 0));
                    name = e.name;
                    dir = e.dir;
                    size = e.size;
                }
                if (isParent) {
                    u.fillRound(c, cx - 24f * d, top + 3f * d, cx + 24f * d, top + cellH - 4f * d,
                            10f * d, 0x0FE95420);
                }
                float iy = top + 27f * d;
                if (dir) Icons.folder(c, u, cx, iy, 26f * d);
                else Icons.doc(c, u, cx, iy, 26f * d);
                if (isParent) {
                    u.s.setStyle(Paint.Style.STROKE);
                    u.s.setStrokeWidth(2f * d);
                    u.s.setColor(0xFFE95420);
                    c.drawLine(cx, iy + 5f * d, cx, iy - 6f * d, u.s);
                    c.drawLine(cx - 5f * d, iy - 1f * d, cx, iy - 6f * d, u.s);
                    c.drawLine(cx + 5f * d, iy - 1f * d, cx, iy - 6f * d, u.s);
                }
                u.setText(u.t, 11.5f * d, 0xFF33383D, false);
                u.textC(c, fitText(u.t, name, cellW - 10f * d), cx, top + 59f * d, u.t);
                if (!dir && !isParent) {
                    u.setText(u.t, 9.5f * d, 0xFF8A8F94, false);
                    u.textC(c, formatSize(size), cx, top + 74f * d, u.t);
                }
            }
        }
        c.restore();
    }

    private void drawFilesMessage(Canvas c, float x, float y, float ww, float hh,
                                  String msg, String sub, int color) {
        Ui u = ui;
        u.setText(u.t, 12.5f * d, color, false);
        ArrayList<String> lines = new ArrayList<>();
        wrap(u.t, msg == null ? "" : msg, Math.max(40f * d, ww - 32f * d), lines);
        float lh = 18f * d;
        float total = lines.size() * lh + (sub != null ? 22f * d : 0f);
        float ly = y + Math.max(12f * d, (hh - total) / 2f);
        for (String line : lines) {
            u.textC(c, line, x + ww / 2f, ly + lh / 2f, u.t);
            ly += lh;
        }
        if (sub != null) {
            u.setText(u.t, 11f * d, 0xFFE95420, false);
            u.textC(c, sub, x + ww / 2f, ly + 10f * d, u.t);
        }
    }

    // ---------------- 外部客户程序窗口 ----------------

    private static final int CLIENT_BG = 0xFF1E1F22;

    /**
     * 外部窗口内容：文本按等宽网格画；像素帧按客户尺寸等比缩放（保持宽高比、居中、黑边），
     * 同时记下内容区几何，触控按它换算成客户坐标回传。
     */
    private void drawClient(Canvas c, Win w, float x, float y, float ww, float hh) {
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(w.clientKind == CLIENT_TEXT ? 0xFF1B1C1F : 0xFF141518);
        c.drawRect(x, y, x + ww, y + hh, u.f);

        if (w.clientKind == CLIENT_TEXT) {
            termPaint.setTypeface(Ui.MONO);
            termPaint.setTextSize(12f * d);
            Paint.FontMetrics fm = termPaint.getFontMetrics();
            float cellW = termPaint.measureText("M");
            if (cellW < 1f) cellW = 12f * d * 0.6f;
            float cellH = (float) Math.ceil(fm.descent - fm.ascent + fm.leading);
            if (cellH < 1f) cellH = 16f * d;
            float pad = 12f * d;
            int cols = Math.max(1, (int) ((ww - 2f * pad) / cellW));
            int rows = Math.max(1, (int) ((hh - 2f * pad) / cellH));
            w.clientPadX = x + pad;
            w.clientPadY = y + pad;
            w.clientCellW = cellW;
            w.clientCellH = cellH;
            w.clientCols = cols;
            w.clientRows = rows;

            termPaint.setStyle(Paint.Style.FILL);
            termPaint.setColor(0xFFD4D4D4);
            String text = w.clientText;
            if (text == null || text.isEmpty()) {
                termPaint.setColor(0xFF7A8085);
                c.drawText("外部窗口（等待客户程序推送文本…）", x + pad, y + pad - fm.ascent, termPaint);
                return;
            }
            String[] lines = text.split("\n", -1);
            for (int r = 0; r < Math.min(rows, lines.length); r++) {
                String line = lines[r];
                if (line.length() > cols) line = line.substring(0, cols);
                c.drawText(line, x + pad, y + pad + r * cellH - fm.ascent, termPaint);
            }
            return;
        }

        // PIXELS
        w.clientPadX = x;
        w.clientPadY = y;
        if (w.clientBitmap == null) {
            termPaint.setTypeface(android.graphics.Typeface.DEFAULT);
            termPaint.setTextSize(12f * d);
            termPaint.setStyle(Paint.Style.FILL);
            termPaint.setColor(0xFF7A8085);
            c.drawText("外部窗口（等待客户程序推送像素帧…）", x + 14f * d, y + 22f * d, termPaint);
            w.clientImgW = 0f;
            w.clientImgH = 0f;
            return;
        }
        int bw = w.clientBitmap.getWidth(), bh = w.clientBitmap.getHeight();
        if (bw < 1 || bh < 1) return;
        float sc = Math.min(ww / bw, hh / bh);
        int dw = Math.max(1, Math.round(bw * sc)), dh = Math.max(1, Math.round(bh * sc));
        float left = x + (ww - dw) / 2f, top = y + (hh - dh) / 2f;
        w.clientImgX = left;
        w.clientImgY = top;
        w.clientImgW = dw;
        w.clientImgH = dh;
        // 1.35：直接画到目标矩形（不再每次局部更新都重建整张缩放位图）
        c.drawBitmap(w.clientBitmap, new Rect(0, 0, bw, bh),
                new Rect(Math.round(left), Math.round(top), Math.round(left) + dw, Math.round(top) + dh), null);
    }

    // ---------------- 设置 ----------------

    // ---------------- 设置 ----------------

    private static final String[][] SETTINGS_ROWS = {
            {"外观", "Ubuntu 风格 · 横屏 · 全屏沉浸"},
            {"输入", "点按 · 长按选词/拖图标 · 双指滚动"},
            {"分体键盘", "点右侧开关，或右上角「键盘」按钮"},
            {"关于", "AuraASL 桌面 1.25 · 图形应用 · 内嵌浏览器 · com.AuraASL.desktop"},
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
        u.textC(c, "版本 1.5 · Ubuntu 风格图形桌面（横屏）", cx, y + 98f * d, u.t);

        String[] info = {
                "包名　com.AuraASL.desktop",
                "终端　核心 PTY（真实 bash）· 文件　核心 rootfs",
                "窗口　显示服务已向核心开放（外部程序可开窗）",
                "交互　直接触控 · 长按选词复制 · 双指滚轮",
        };
        u.setText(u.t, 11.5f * d, 0xFF4F555A, false);
        for (int i = 0; i < info.length; i++) {
            u.textC(c, info[i], cx, y + 122f * d + i * 18f * d, u.t);
        }
        u.setText(u.t, 10f * d, 0xFF9AA0A6, false);
        u.textC(c, "AuraASL 项目 · 2026", cx, y + hh - 14f * d, u.t);
    }
}
