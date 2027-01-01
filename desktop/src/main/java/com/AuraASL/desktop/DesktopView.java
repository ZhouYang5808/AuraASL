package com.AuraASL.desktop;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * AuraASL 桌面主视图：
 *  - 仿 Ubuntu 24.04 GNOME 横屏桌面：顶栏（活动 / 时钟 / 状态区 + 右上角「键盘」按钮）、左侧 Dock、桌面图标
 *  - 直接触控（不显示鼠标指针）：单指轻点 = 左键（点 Dock 开应用、点窗口按钮 / 文件网格 / 设置开关）
 *  - 单指拖动窗口标题栏 = 移动窗口；长按桌面图标（约 0.4s）后拖动 = 摆放图标位置（会记住）
 *  - 双指上下滑动 = 鼠标滚轮（滚动最上层窗口内容：终端历史 / 编辑器 / 文件列表）
 *  - 右上角按钮：按下后左右两侧滑出半透明分体键盘；再按一次收起，回到触控桌面
 *  - 键盘打开时：双指可同时按左右半键盘，中间区域仍可双指滚动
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
    private static final int G_SEL_BTN = 10;
    private static final int G_DEB_ITEM = 11;
    private static final int G_DEB_BG = 12;

    private static final long LONG_PRESS_MS = 420;

    private static final int DOCK_APPS = 6;      // 前 6 个是应用（最后一个是浏览器）
    private static final int DOCK_COUNT = 7;     // 最后一个是「显示应用程序」

    private final float d;
    private final Ui ui;
    private final SplitKeyboard kb;
    private final DeskWindows wins;
    private final TerminalBackend.Factory terminalFactory;
    private final GuestFileService fileService;

    private Bitmap wallpaper;
    private float W, H, topBarH;

    private final RectF barRect = new RectF();
    private final RectF activitiesRect = new RectF();
    private final RectF kbBtnRect = new RectF();

    private float dockX, dockY, dockW, dockH, dockPitch;
    private float deskIconX, deskIconY, deskIconStep, deskIconSize;

    private boolean overviewOpen;

    private int activePtr = -1;
    private final SparseBooleanArray kbPtrs = new SparseBooleanArray();
    private float downX, downY, lastX, lastY;
    private boolean moved, dragging;
    private int gType = G_NONE, gIndex = -1;
    private DeskWindows.Win gWin;

    // 桌面图标位置（长按拖动后可自由摆放，保存到 SharedPreferences）
    private final float[] iconX = new float[2];
    private final float[] iconY = new float[2];
    private boolean iconPosInit;
    private boolean iconDragging;
    private int iconDragIdx = -1;
    private float iconGrabDX, iconGrabDY;

    // 双指滚轮
    private boolean scrollMode;
    private int scrollPtr1 = -1, scrollPtr2 = -1;
    private float scrollLastAvgY;

    // 终端文本选择：长按选中词后单指拖动扩展选区
    private boolean termSelectDrag;

    // 终端内容区单指上下滑：滚动查看历史输出
    private boolean termScrollDrag;

    private final Runnable longPressTask = new Runnable() {
        @Override public void run() {
            if (activePtr == -1 || moved || iconDragging || termSelectDrag) return;
            if (gType == G_DESK_ICON && gIndex >= 0) {
                iconDragging = true;
                iconDragIdx = gIndex;
                iconGrabDX = iconX[gIndex] - downX;
                iconGrabDY = iconY[gIndex] - downY;
                performHapticFeedback(0);
                invalidate();
            } else if (gType == G_WIN_CONTENT && gWin != null
                    && wins.beginTermSelection(gWin, downX, downY)) {
                // 长按终端内容：选中按点所在的词，随后手指拖动扩展选区
                termSelectDrag = true;
                performHapticFeedback(0);
                invalidate();
            }
        }
    };

    private String hintText;
    private long hintUntil;

    // .deb「打开方式」弹窗（自绘：部分 ROM 的系统 AlertDialog 只渲染标题 / 取消，setItems 列表不显示）
    private boolean debDialogOpen;
    private String debName = "", debPath = "";
    private String debArch, debHostArch;
    private long debSize;
    private int[] debActions = new int[0];
    private String[] debLabels = new String[0];
    private final RectF debPanel = new RectF();
    private final ArrayList<RectF> debBtnRects = new ArrayList<>();
    private final ArrayList<String> debTextLines = new ArrayList<>();
    private final ArrayList<Float> debTextSizes = new ArrayList<>();
    private final ArrayList<Integer> debTextColors = new ArrayList<>();
    private int batteryPct = 100;
    private String clockText = "";
    private boolean attached;
    private DesktopBrowser browser;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final DateTimeFormatter clockFmt = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA);

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!attached) return;
            updateClock();
            readBattery();
            wins.pollStall();
            invalidate();
            handler.postDelayed(this, 1000);
        }
    };

    /** 全局界面缩放系数（预览机与测试共用）：实际 UI 密度 = 系统 density × 该值。 */
    public static float uiScale() { return Ui.UI_SCALE; }

    /** 预览机：立刻演示一次「卡住自动诊断」打在终端上的样子 */
    public void shimStallDiag() { wins.shimStallDiag(); invalidate(); }

    public DesktopView(Context ctx, TerminalBackend.Factory terminalFactory,
                       GuestFileService.Factory fileFactory) {
        super(ctx);
        this.terminalFactory = terminalFactory;
        this.fileService = fileFactory.create();
        d = Ui.scaledDensity(getResources().getDisplayMetrics().density);
        ui = new Ui(d);
        topBarH = 38f * d;

        kb = new SplitKeyboard(ui, new SplitKeyboard.Sink() {
            @Override public void onChar(char c, boolean ctrl, boolean alt) {
                if (browser != null && browser.isVisible()) {
                    browser.handleChar(c, ctrl, alt);
                    invalidate();
                    return;
                }
                if (ctrl) handleCtrl(c);
                else if (alt) wins.altChar(c);
                else wins.typeChar(c);
                invalidate();
            }

            @Override public void onFunction(int action) {
                if (browser != null && browser.isVisible() && browser.handleFunction(action)) {
                    invalidate();
                    return;
                }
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
            @Override public void redraw() { postInvalidate(); }
            @Override public void copyText(String text) {
                try {
                    ClipboardManager cm = (ClipboardManager) DesktopView.this.getContext()
                            .getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("AuraASL 终端", text));
                } catch (Throwable ignored) {
                }
                showHint("已复制 " + text.length() + " 个字符");
            }
            @Override public String readClipboard() {
                try {
                    ClipboardManager cm = (ClipboardManager) DesktopView.this.getContext()
                            .getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null && cm.hasPrimaryClip()) {
                        ClipData cd = cm.getPrimaryClip();
                        if (cd != null && cd.getItemCount() > 0) {
                            CharSequence cs = cd.getItemAt(0).coerceToText(DesktopView.this.getContext());
                            if (cs != null) return cs.toString();
                        }
                    }
                } catch (Throwable ignored) {
                }
                return "";
            }
            @Override public void hint(String text) { showHint(text); }
            @Override public void runOnUi(Runnable r) {
                if (r == null) return;
                if (!DesktopView.this.post(r)) r.run();
            }
            @Override public void askOpenDeb(final String name, final String path, final long size) {
                askOpenDebDialog(name, path, size);
            }
        }, terminalFactory, fileService);

        setFocusable(true);
        setClickable(true);
        updateClock();
        readBattery();
    }

    /** .deb 的「打开方式」（桌面 1.14 起自绘弹窗）：架构不兼容时提示并引导下载 arm64 版本 */
    private void askOpenDebDialog(final String name, final String path, final long size) {
        debName = name == null ? "" : name;
        debPath = path == null ? "" : path;
        debSize = size;
        debArch = DebPackage.archFromName(debName);
        debHostArch = DebPackage.hostArch();
        boolean foreign = DebPackage.isForeign(debArch, debHostArch);
        String url = foreign ? DebPackage.arm64Url(debName) : null;

        ArrayList<Integer> acts = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        if (foreign) {
            if (url != null) {
                acts.add(DebPackage.ACT_DOWNLOAD_ARM64);
                labels.add("用浏览器下载 arm64 版");
            }
            acts.add(DebPackage.ACT_EDITOR);
            labels.add("用文本编辑器打开");
            if (url == null) {
                acts.add(DebPackage.ACT_FORCE_INSTALL);
                labels.add("仍在终端尝试安装");
            }
            acts.add(DebPackage.ACT_CANCEL);
            labels.add("取消");
        } else {
            acts.add(DebPackage.ACT_INSTALL);
            labels.add("用终端安装（自动完成，不提问）");
            acts.add(DebPackage.ACT_EDITOR);
            labels.add("用文本编辑器打开");
            acts.add(DebPackage.ACT_CANCEL);
            labels.add("取消");
        }
        debActions = new int[acts.size()];
        for (int i = 0; i < debActions.length; i++) debActions[i] = acts.get(i);
        debLabels = labels.toArray(new String[0]);
        debDialogOpen = true;
        layoutDebDialog();
        invalidate();
    }

    private void closeDebDialog() {
        if (!debDialogOpen) return;
        debDialogOpen = false;
        debActions = new int[0];
        debLabels = new String[0];
        debBtnRects.clear();
        debTextLines.clear();
        debTextSizes.clear();
        debTextColors.clear();
        invalidate();
    }

    /** 计算弹窗面板、换行正文与按钮的位置（绘制与命中测试共用） */
    private void layoutDebDialog() {
        debTextLines.clear();
        debTextSizes.clear();
        debTextColors.clear();
        debBtnRects.clear();
        if (!debDialogOpen) return;
        Ui u = ui;
        float padX = 18f * d;
        float pw = Math.min(390f * d, Math.max(120f * d, W - 48f * d));
        float textW = pw - 2f * padX;

        // 正文：文件名（大小）/ 路径 / 架构说明
        float sName = 12.5f * d, sPath = 11.5f * d, sInfo = 12f * d;
        addDebLines(u.t, debName + "（" + DebPackage.formatSize(debSize) + "）", 0xFFFFFFFF, sName, textW);
        addDebLines(u.t, debPath, 0xB3FFFFFF, sPath, textW);
        boolean foreign = DebPackage.isForeign(debArch, debHostArch);
        if (foreign) {
            addDebLines(u.t, "安装包架构：" + debArch + "，当前系统：" + debHostArch, 0xFFFFA07A, sInfo, textW);
            addDebLines(u.t, "两者不兼容，直接安装会失败（需要 arm64 版本）。", 0xFFFFA07A, sInfo, textW);
        } else if (debArch != null) {
            addDebLines(u.t, "架构：" + debArch + "（与当前系统 " + (debHostArch == null ? "未知" : debHostArch) + " 一致）",
                    0x99FFFFFF, sInfo, textW);
        }

        float padTop = 16f * d, padBottom = 16f * d;
        float titleH = 26f * d, gapTitle = 10f * d, gapBtns = 16f * d;
        float lineH = 17f * d;
        float btnH = 38f * d, btnGap = 8f * d;
        float textH = debTextLines.size() * lineH;
        float btnTotalH = debLabels.length * btnH + Math.max(0, debLabels.length - 1) * btnGap;
        float ph = padTop + titleH + gapTitle + textH + gapBtns + btnTotalH + padBottom;

        float topBar = Math.max(topBarH, 0f);
        float top = Math.max(topBar + 8f * d, (H - ph) / 2f);
        if (top + ph > H - 4f * d) top = Math.max(topBar + 4f * d, H - 4f * d - ph);
        float left = Math.max(4f * d, (W - pw) / 2f);
        debPanel.set(left, top, left + pw, top + ph);

        float by = top + ph - padBottom - btnTotalH;
        for (int i = 0; i < debLabels.length; i++) {
            RectF r = new RectF(left + padX, by, left + pw - padX, by + btnH);
            debBtnRects.add(r);
            by += btnH + btnGap;
        }
    }

    /** 按宽度逐字换行后追加到弹窗正文 */
    private void addDebLines(android.graphics.Paint p, String text, int color, float size, float maxW) {
        p.setTypeface(Ui.SANS);
        p.setTextSize(size);
        p.setColor(color);
        for (String line : wrapText(p, text == null ? "" : text, maxW)) {
            String s = line.trim();
            if (s.isEmpty() && !debTextLines.isEmpty()) continue;
            debTextLines.add(line);
            debTextSizes.add(size);
            debTextColors.add(color);
        }
    }

    /** 逐字符折行，适配任意长文件名 / 路径（不依赖系统 Layout） */
    static List<String> wrapText(android.graphics.Paint p, String s, float maxW) {
        ArrayList<String> out = new ArrayList<>();
        if (s == null) s = "";
        if (maxW <= 0f || s.isEmpty()) {
            out.add(s);
            return out;
        }
        int n = s.length();
        int start = 0;
        while (start < n) {
            int end = start + 1;
            while (end <= n && p.measureText(s, start, end) <= maxW) end++;
            end--;                              // 回退到最后一个放得下的字符
            if (end <= start) end = start + 1;  // 单个字符都超宽：至少放一个，避免死循环
            // 路径 / 句子优先在 '/' 或空格后折行，避免出现 "…64.de" + "b" 这种断词
            if (end < n) {
                for (int k = end - 1; k > start; k--) {
                    char ch = s.charAt(k);
                    if (ch == '/' || ch == ' ' || ch == '，' || ch == '、') {
                        end = k + 1;
                        break;
                    }
                }
            }
            out.add(s.substring(start, end));
            start = end;
        }
        if (out.isEmpty()) out.add("");
        return out;
    }

    private void activateDebItem(int idx) {
        if (!debDialogOpen || idx < 0 || idx >= debActions.length) {
            closeDebDialog();
            return;
        }
        int act = debActions[idx];
        String name = debName, path = debPath;
        long size = debSize;
        closeDebDialog();
        switch (act) {
            case DebPackage.ACT_INSTALL:
            case DebPackage.ACT_FORCE_INSTALL:
                wins.installDeb(name, path);
                break;
            case DebPackage.ACT_EDITOR:
                wins.openTextFile(name, path, size);
                break;
            case DebPackage.ACT_DOWNLOAD_ARM64: {
                String url = DebPackage.arm64Url(name);
                if (url == null) {
                    showHint("请手动下载 arm64 版本的 .deb 安装包");
                    break;
                }
                if (browser != null) browser.openUrl(url);
                else showHint("内嵌浏览器未初始化");
                break;
            }
            default:
                break;
        }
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
        if (browser != null) browser.onDesktopResized(W, H, topBarH, dockX + dockW);
        if (!iconPosInit) {
            for (int i = 0; i < 2; i++) {
                iconX[i] = deskIconX;
                iconY[i] = deskIconY + i * deskIconStep;
            }
            iconPosInit = true;
            loadIconPositions();
        }
        for (int i = 0; i < 2; i++) clampIcon(i, iconX[i], iconY[i]);
        if (debDialogOpen) layoutDebDialog();
    }

    // ---------------- 桌面图标位置（可拖动 + 持久化） ----------------

    private void loadIconPositions() {
        try {
            SharedPreferences sp = getContext().getSharedPreferences("auraasl_desktop", 0);
            if (sp != null && sp.getBoolean("icons_moved", false)) {
                for (int i = 0; i < 2; i++) {
                    iconX[i] = sp.getFloat("icon_x" + i, iconX[i]);
                    iconY[i] = sp.getFloat("icon_y" + i, iconY[i]);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void saveIconPositions() {
        try {
            SharedPreferences sp = getContext().getSharedPreferences("auraasl_desktop", 0);
            if (sp == null) return;
            SharedPreferences.Editor ed = sp.edit();
            ed.putBoolean("icons_moved", true);
            for (int i = 0; i < 2; i++) {
                ed.putFloat("icon_x" + i, iconX[i]);
                ed.putFloat("icon_y" + i, iconY[i]);
            }
            ed.apply();
        } catch (Throwable ignored) {
        }
    }

    private void clampIcon(int i, float cx, float cy) {
        if (i < 0 || i >= 2) return;
        float minX = dockX + dockW + 30f * d;
        float maxX = Math.max(minX, W - 30f * d);
        float minY = topBarH + 38f * d;
        float maxY = Math.max(minY, H - 42f * d);
        iconX[i] = Ui.clamp(cx, minX, maxX);
        iconY[i] = Ui.clamp(cy, minY, maxY);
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
        // Ctrl 锁存后按下的字母：终端里发控制字节（Ctrl+C / Ctrl+L / Ctrl+D…）
        wins.controlChar(c);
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
                else wins.sendEsc();
                break;
            case KeyboardLayout.ACT_LEFT:
            case KeyboardLayout.ACT_RIGHT:
            case KeyboardLayout.ACT_UP:
            case KeyboardLayout.ACT_DOWN:
                wins.arrow(action);
                break;
            case KeyboardLayout.ACT_HOME:
                wins.homeKey();
                break;
            case KeyboardLayout.ACT_END:
                wins.endKey();
                break;
            case KeyboardLayout.ACT_PGUP:
                wins.pageKey(-1);
                break;
            case KeyboardLayout.ACT_PGDN:
                wins.pageKey(1);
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
            float cx = iconX[i], cy = iconY[i];
            if (x >= cx - 36f * d && x <= cx + 36f * d
                    && y >= cy - 36f * d && y <= cy + 44f * d) return i;
        }
        return -1;
    }

    private int overviewIconAt(float x, float y) {
        if (!overviewOpen) return -1;
        float cellW = Math.min(112f * d, (W - 64f * d) / DeskWindows.APP_COUNT);
        float icon = Math.min(60f * d, cellW * 0.62f);
        float totalW = DeskWindows.APP_COUNT * cellW;
        float startX = (W - totalW) / 2f;
        float cy = H * 0.45f;
        int app = (int) ((x - startX) / cellW);
        if (app < 0 || app >= DeskWindows.APP_COUNT) return -1;
        if (y >= cy - icon * 0.75f && y <= cy + icon * 0.9f) return app;
        return -1;
    }

    // ---------------- 触摸：直接点按 + 长按拖图标 + 双指滚轮 + 分体键盘 ----------------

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
                if (scrollMode) return true;
                if (activePtr == -1) {
                    activePtr = id;
                    downX = lastX = x;
                    downY = lastY = y;
                    moved = false;
                    dragging = false;
                    iconDragging = false;
                    iconDragIdx = -1;
                    termSelectDrag = false;
                    termScrollDrag = false;
                    beginGesture(x, y);
                    if (gType == G_DESK_ICON
                            || (gType == G_WIN_CONTENT && wins.canSelect(gWin))) {
                        removeCallbacks(longPressTask);
                        postDelayed(longPressTask, LONG_PRESS_MS);
                    }
                } else {
                    // 第二根手指落下：进入双指滚轮（鼠标滚轮）
                    enterScrollMode(id, y);
                }
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (scrollMode) {
                    float y1 = Float.NaN, y2 = Float.NaN;
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        int id = e.getPointerId(i);
                        if (id == scrollPtr1) y1 = e.getY(i);
                        else if (id == scrollPtr2) y2 = e.getY(i);
                    }
                    if (!Float.isNaN(y1) && !Float.isNaN(y2)) {
                        float avg = (y1 + y2) / 2f;
                        float dy = avg - scrollLastAvgY;
                        scrollLastAvgY = avg;
                        if (dy != 0f) wins.scroll(dy);
                        invalidate();
                    }
                    return true;
                }
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int id = e.getPointerId(i);
                    float x = e.getX(i), y = e.getY(i);
                    if (kbPtrs.get(id)) {
                        if (kb.isOpen()) kb.pointerMove(id, x, y);
                    } else if (id == activePtr) {
                        if (termSelectDrag) {
                            // 选区拖动：端点跟手（不触发窗口拖动 / 点击）
                            wins.updateTermSelection(gWin, x, y);
                            lastX = x;
                            lastY = y;
                            continue;
                        }
                        if (termScrollDrag) {
                            // 终端单指上下滑：逐帧把纵向位移换算成整行，翻看历史输出
                            wins.scroll(gWin, y - lastY);
                            lastX = x;
                            lastY = y;
                            invalidate();
                            continue;
                        }
                        float dx = x - lastX, dy = y - lastY;
                        if (iconDragging && iconDragIdx >= 0) {
                            // 长按后图标跟手移动（限制在 Dock 右侧的桌面区域内）
                            clampIcon(iconDragIdx, x + iconGrabDX, y + iconGrabDY);
                            lastX = x;
                            lastY = y;
                            continue;
                        }
                        if (!moved) {
                            float total = (float) Math.hypot(x - downX, y - downY);
                            if (total > 9f * d) {
                                moved = true;
                                removeCallbacks(longPressTask);
                                // 终端内容区：单指竖向滑动 → 滚历史（横向滑动不算，避免误触）
                                if (gType == G_WIN_CONTENT && wins.isTerminal(gWin)
                                        && Math.abs(y - downY) > Math.abs(x - downX)) {
                                    termScrollDrag = true;
                                }
                            }
                        }
                        if (moved) {
                            if (termScrollDrag) {
                                // 从越过阈值这一帧开始跟手滚动（不跳行）
                                wins.scroll(gWin, y - lastY);
                                lastX = x;
                                lastY = y;
                                invalidate();
                                continue;
                            }
                            // 外部像素/文本窗口：按住拖动 = 指针移动，不拖窗口
                            if (gType == G_WIN_CONTENT && wins.isClient(gWin)) {
                                wins.clientPointer(gWin, 1, x, y);
                            }
                            continueGesture(dx, dy);
                            lastX = x;
                            lastY = y;
                            continue;
                        }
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
                if (scrollMode && (id == scrollPtr1 || id == scrollPtr2)) {
                    scrollMode = false;
                    scrollPtr1 = scrollPtr2 = -1;
                    if (id == activePtr) {
                        activePtr = -1;
                        gType = G_NONE;
                    } else {
                        // 剩下的手指继续按住，但本轮手势已经变成滚动，不再触发点击
                        moved = true;
                        gType = G_NONE;
                        gWin = null;
                    }
                    invalidate();
                    return true;
                }
                if (id == activePtr) {
                    removeCallbacks(longPressTask);
                    termScrollDrag = false;
                    if (termSelectDrag) {
                        termSelectDrag = false;
                        wins.endTermSelection(gWin);
                        activePtr = -1;
                        dragging = false;
                        gType = G_NONE;
                        gWin = null;
                        invalidate();
                        return true;
                    }
                    if (gType == G_WIN_CONTENT && wins.isClient(gWin)) {
                        wins.clientPointer(gWin, 2, x, y);
                    }
                    if (iconDragging) {
                        int di = iconDragIdx;
                        iconDragging = false;
                        iconDragIdx = -1;
                        if (di >= 0) {
                            clampIcon(di, Math.round(iconX[di]), Math.round(iconY[di]));
                        }
                        saveIconPositions();
                    } else if (!moved) {
                        endGesture(x, y);
                    }
                    activePtr = -1;
                    dragging = false;
                    gType = G_NONE;
                    gWin = null;
                    invalidate();
                }
                return true;
            }

            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(longPressTask);
                kbPtrs.clear();
                kb.cancelPointers();
                activePtr = -1;
                scrollMode = false;
                scrollPtr1 = scrollPtr2 = -1;
                dragging = false;
                iconDragging = false;
                iconDragIdx = -1;
                termSelectDrag = false;
                termScrollDrag = false;
                wins.endTermSelection(gWin);
                gType = G_NONE;
                gWin = null;
                invalidate();
                return true;
            }
        }
        return true;
    }

    private void enterScrollMode(int secondId, float secondY) {
        removeCallbacks(longPressTask);
        termSelectDrag = false;
        termScrollDrag = false;
        wins.endTermSelection(gWin);
        if (iconDragging) {
            saveIconPositions();
            iconDragging = false;
            iconDragIdx = -1;
        }
        dragging = false;
        moved = true;
        gType = G_NONE;
        gWin = null;
        scrollMode = true;
        scrollPtr1 = activePtr;
        scrollPtr2 = secondId;
        scrollLastAvgY = (lastY + secondY) / 2f;
        invalidate();
    }

    private void beginGesture(float x, float y) {
        gType = G_NONE;
        gIndex = -1;
        gWin = null;

        // 自绘弹窗（.deb 打开方式）在最上层：命中按钮，或点空白关闭
        if (debDialogOpen) {
            for (int i = 0; i < debBtnRects.size(); i++) {
                if (debBtnRects.get(i).contains(x, y)) {
                    gType = G_DEB_ITEM;
                    gIndex = i;
                    return;
                }
            }
            gType = G_DEB_BG;
            return;
        }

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
        // 终端文本选择的浮动操作条（在窗口内容之上）
        DeskWindows.Win sbw = wins.selectionBarWinAt(x, y);
        if (sbw != null) {
            gWin = sbw;
            gIndex = wins.selectionBarButtonAt(sbw, x, y);
            gType = gIndex >= 0 ? G_SEL_BTN : G_NONE;
            return;
        }
        // 新的一次点按：先清掉之前的文本选择（长按会在 420ms 后重新选词）
        wins.clearSelections();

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
                if (wins.isClient(hit.win)) wins.clientPointer(hit.win, 0, x, y);
            }
            return;
        }
        // 桌面图标
        int ki = deskIconAt(x, y);
        if (ki >= 0) {
            gType = G_DESK_ICON;
            gIndex = ki;
        }
        // 点到被浏览器窗口压在下面的画布窗口 / 桌面图标：先把内嵌浏览器最小化到后台
        if (browser != null && browser.isVisible()
                && (gType == G_WIN_HEADER || gType == G_WIN_CONTENT || gType == G_WIN_CLOSE
                || gType == G_DESK_ICON)) {
            browser.hide();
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
                if (overviewOpen && browser != null) browser.hide();
                break;
            case G_DOCK:
                if (gIndex >= 0 && gIndex < DOCK_APPS) {
                    if (gIndex == DOCK_APPS - 1) launch(DeskWindows.APP_BROWSER);
                    else launch(gIndex);
                } else if (gIndex == DOCK_APPS) overviewOpen = !overviewOpen;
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
                if (gIndex == DeskWindows.APP_COUNT - 1) launch(DeskWindows.APP_BROWSER);
                else if (gIndex >= 0) launch(gIndex);
                break;
            case G_OVERVIEW_BG:
                overviewOpen = false;
                break;
            case G_SEL_BTN:
                wins.selectionAction(gWin, gIndex);
                break;
            case G_DEB_ITEM:
                activateDebItem(gIndex);
                break;
            case G_DEB_BG:
                closeDebDialog();
                break;
            default:
                break;
        }
    }

    private void toggleKeyboard() {
        kb.toggle();
        if (kb.isOpen()) wins.fitAboveKeyboard();
        else wins.restoreFitted();
        if (browser != null) browser.fitAboveKeyboard(kb.isOpen());
        invalidate();
    }

    /** 接入桌面内嵌浏览器（由 DesktopActivity 注入 EmbeddedBrowserController）。 */
    void setBrowser(DesktopBrowser browser) {
        this.browser = browser;
    }

    private void launch(int app) {
        overviewOpen = false;
        if (app == DeskWindows.APP_BROWSER) {
            openBrowser();
            return;
        }
        if (browser != null) browser.hide();
        wins.open(app);
        invalidate();
    }

    private void openBrowser() {
        overviewOpen = false;
        if (browser != null) browser.open();
        else showHint("内嵌浏览器未初始化");
        invalidate();
    }

    // 供内嵌浏览器控制器读取桌面几何 / 键盘状态
    float topBarHeightPx() { return topBarH; }
    float dockRightPx() { return dockX + dockW; }
    boolean keyboardOpen() { return kb.isOpen(); }
    float keyboardTopPx() { return kb.panelTop(); }

    void ensureKeyboard(boolean open) {
        if (kb.isOpen() != open) toggleKeyboard();
    }

    void showHint(String text) {
        hintText = text;
        hintUntil = SystemClock.uptimeMillis() + 1800;
        invalidate();
    }

    /** 退出桌面时调用：关掉所有终端会话，释放核心 PTY / 文件服务绑定 */
    void shutdown() {
        if (browser != null) browser.destroy();
        wins.shutdown();
        fileService.shutdown();
    }

    // ---------------- 外部客户程序窗口（显示服务，任意线程可调；内部转到界面线程） ----------------

    /** 分配窗口 id 并排队创建（核心/客户程序在启动前就能拿到 id） */
    public int extCreateWindow(final String client, final String title, final int width,
                               final int height, final int kind, final ExternalInput sink) {
        final int id = wins.allocClientId();
        boolean ok = post(() -> {
            if (browser != null && browser.isVisible()) browser.hide();
            wins.createClientWindow(id, client, title, width, height, kind, sink);
            invalidate();
        });
        return ok ? id : 0;
    }

    public void extSetTitle(final int id, final String title) {
        post(() -> {
            wins.setClientTitle(id, title);
            invalidate();
        });
    }

    public void extSetText(final int id, final String text) {
        post(() -> {
            wins.setClientText(id, text);
            invalidate();
        });
    }

    public void extSetPixels(final int id, final int width, final int height, final byte[] rgba) {
        if (rgba == null) return;
        final byte[] copy = rgba;   // Binder 已复制；保留引用少一次拷贝
        post(() -> {
            if (wins.setClientPixels(id, width, height, copy)) invalidate();
        });
    }

    /** 像素窗口局部更新（1.35）：把客户 RGBA 块并入已有帧，只重绘该区域 */
    public void extSetPixelsRect(final int id, final int x, final int y, final int width,
                                 final int height, final byte[] rgba) {
        if (rgba == null) return;
        final byte[] copy = rgba;
        post(() -> {
            if (wins.setClientPixelsRect(id, x, y, width, height, copy)) invalidate();
        });
    }

    public void extCloseWindow(final int id) {
        post(() -> {
            wins.closeClientWindow(id);
            invalidate();
        });
    }

    public void extCloseAll() {
        post(() -> {
            wins.closeAllClients(false);
            invalidate();
        });
    }

    /** 返回键：先关概览 → 收键盘 → 文件窗口返回上一级目录 → 关最上层窗口；都没有返回 false */
    boolean handleBack() {
        if (debDialogOpen) {
            closeDebDialog();
            return true;
        }
        if (overviewOpen) {
            overviewOpen = false;
            invalidate();
            return true;
        }
        if (wins.hasSelection()) {
            wins.clearSelections();
            invalidate();
            return true;
        }
        if (kb.isOpen()) {
            kb.setOpen(false);
            wins.restoreFitted();
            if (browser != null) browser.fitAboveKeyboard(false);
            invalidate();
            return true;
        }
        if (browser != null && browser.isVisible()) {
            if (browser.handleBack()) {
                invalidate();
                return true;
            }
            browser.hide();
            invalidate();
            return true;
        }
        if (wins.filesBack()) {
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
        drawDebDialog(c);
    }

    /** 自绘「打开方式」弹窗：深色圆角面板 + 文件信息 + 架构提示 + 竖排按钮 */
    private void drawDebDialog(Canvas c) {
        if (!debDialogOpen) return;
        Ui u = ui;
        u.f.setStyle(Paint.Style.FILL);
        u.f.setColor(0xB3000000);
        c.drawRect(0, 0, W, H, u.f);

        float padX = 18f * d;
        float x0 = debPanel.left + padX;
        u.fillRound(c, debPanel.left, debPanel.top, debPanel.right, debPanel.bottom, 14f * d, 0xF5262429);
        u.strokeRound(c, debPanel.left, debPanel.top, debPanel.right, debPanel.bottom, 14f * d,
                1f * d, 0x33FFFFFF);

        // 标题
        float titleCy = debPanel.top + 16f * d + 13f * d;
        u.setText(u.t, 15f * d, 0xFFFFFFFF, true);
        u.textL(c, "打开方式", x0, titleCy, u.t);

        // 正文行
        float lineH = 17f * d;
        float ty = debPanel.top + 16f * d + 26f * d + 10f * d;
        for (int i = 0; i < debTextLines.size(); i++) {
            float size = i < debTextSizes.size() ? debTextSizes.get(i) : 12f * d;
            int color = i < debTextColors.size() ? debTextColors.get(i) : 0xFFFFFFFF;
            u.setText(u.t, size, color, false);
            u.textL(c, debTextLines.get(i), x0, ty + lineH / 2f, u.t);
            ty += lineH;
        }

        // 按钮
        for (int i = 0; i < debBtnRects.size() && i < debLabels.length; i++) {
            RectF r = debBtnRects.get(i);
            boolean pressed = activePtr != -1 && !moved && gType == G_DEB_ITEM && gIndex == i;
            int action = i < debActions.length ? debActions[i] : DebPackage.ACT_CANCEL;
            int bg;
            if (action == DebPackage.ACT_INSTALL || action == DebPackage.ACT_DOWNLOAD_ARM64) {
                bg = pressed ? 0xFFF5793B : 0xFFE95420;
            } else {
                bg = pressed ? 0x4DFFFFFF : 0x24FFFFFF;
            }
            u.fillRound(c, r.left, r.top, r.right, r.bottom, 9f * d, bg);
            u.setText(u.t, 12.5f * d, 0xFFFFFFFF, true);
            u.textC(c, debLabels[i], (r.left + r.right) / 2f, (r.top + r.bottom) / 2f, u.t);
        }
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
                int app = i == DOCK_APPS - 1 ? DeskWindows.APP_BROWSER : i;
                Icons.app(c, u, app, cx, cy, isz);
                boolean running = app == DeskWindows.APP_BROWSER
                        ? (browser != null && browser.isRunning())
                        : wins.hasApp(app);
                if (running) {
                    u.f.setStyle(Paint.Style.FILL);
                    u.f.setColor(Ui.ORANGE);
                    c.drawCircle(dockX + 5f * d, cy, 2f * d, u.f);
                }
            } else {
                Icons.grid(c, u, cx, cy, isz * 0.5f);
            }
        }

    }

    private void drawDesktopIcons(Canvas c) {
        Ui u = ui;
        for (int i = 0; i < 2; i++) {
            float cx = iconX[i], cy = iconY[i];
            boolean pressed = activePtr != -1 && !moved && gType == G_DESK_ICON && gIndex == i;
            boolean drag = iconDragging && iconDragIdx == i;
            if (pressed || drag) {
                u.fillRound(c, cx - 36f * d, cy - 34f * d, cx + 36f * d, cy + 44f * d,
                        10f * d, drag ? 0x59FFFFFF : 0x33FFFFFF);
            }
            if (drag) {
                // 长按拿起后的浮起阴影
                u.f.setStyle(Paint.Style.FILL);
                u.f.setColor(0x4D000000);
                c.drawCircle(cx, cy + 5f * d, 27f * d, u.f);
            }
            float isz = deskIconSize * 0.86f * (drag ? 1.10f : 1f);
            if (i == 0) Icons.home(c, u, cx, cy, isz);
            else Icons.trash(c, u, cx, cy, isz);

            u.setText(u.t, 11.5f * d, 0xFFFFFFFF, false);
            u.t.setShadowLayer(3f * d, 0, 1f * d, 0xBB000000);
            u.textC(c, i == 0 ? "主目录" : "回收站", cx, cy + 35f * d, u.t);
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

        float cellW = Math.min(112f * d, (W - 64f * d) / DeskWindows.APP_COUNT);
        float icon = Math.min(60f * d, cellW * 0.62f);
        float totalW = DeskWindows.APP_COUNT * cellW;
        float startX = (W - totalW) / 2f;
        float cy = H * 0.45f;

        for (int i = 0; i < DeskWindows.APP_COUNT; i++) {
            float cx = startX + i * cellW + cellW / 2f;
            boolean pressed = activePtr != -1 && !moved && gType == G_OVERVIEW_ICON && gIndex == i;
            if (pressed) {
                u.fillRound(c, cx - icon * 0.7f, cy - icon * 0.7f, cx + icon * 0.7f, cy + icon * 0.7f,
                        18f * d, 0x33FFFFFF);
            }
            int app = i == DeskWindows.APP_COUNT - 1 ? DeskWindows.APP_BROWSER : i;
            Icons.app(c, u, app, cx, cy, icon);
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
}
