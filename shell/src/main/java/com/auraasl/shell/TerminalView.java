package com.auraasl.shell;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.InputType;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import java.nio.charset.StandardCharsets;

/**
 * 极简终端视图：等宽字体、按色块 + 文本段渲染、支持回滚与软件键盘。
 */
public class TerminalView extends View {

    public interface Listener {
        void onTerminalResize(int cols, int rows);

        void onTerminalInput(byte[] data);
    }

    private TerminalEmulator emu;
    private Listener listener;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint();
    private float cellW, cellH, ascent;
    private int cols = 80, rows = 24;

    /** 默认字号用 dp（物理尺寸），一屏至少保证这么多列 */
    private static final float DEFAULT_TEXT_DP = 13f;
    private static final float MIN_TEXT_DP = 10.5f;
    private static final int   MIN_COLS = 46;
    private float textDp = DEFAULT_TEXT_DP;
    /** 只在自动布局时做列数兜底；用户手动设过字号就不再干预 */
    private boolean autoFit = true;

    private int scrollOffset;          // 0 = 最底部

    private float lastTouchY;
    private boolean dragging;
    private float downY, downX;

    public TerminalView(Context c) {
        this(c, null);
    }

    public TerminalView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    public TerminalView(Context c, AttributeSet a, int defStyle) {
        super(c, a, defStyle);
        init();
    }

    private void init() {
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
        paint.setTypeface(Typeface.MONOSPACE);
        applyTextSize(DEFAULT_TEXT_DP);
        paint.setColor(0xFFE4E4E4);
        bgPaint.setColor(TerminalEmulator.DEFAULT_BG);
        emu = new TerminalEmulator(cols, rows);
        scrollOffset = 0;
    }

    /**
     * 终端字号必须用 dp，不能用 sp。
     *
     * sp 会跟随系统的「字体大小 / 显示大小」一起放大。用户把手机字体调大之后，
     * 13sp 变成 17sp，一行从 46 列掉到 28 列：apt 每行 80 列的 Get: 被折成三行，
     * 几百行输出几秒就把回滚缓冲冲干净 —— 屏幕看起来就是「只剩最后一条」，
     * 而且每条日志都被截断成片段。终端是个网格，字号只能由应用自己定。
     */
    private void applyTextSize(float dp) {
        textDp = dp;
        paint.setTextSize(getResources().getDisplayMetrics().density * dp);
        measureCell();
    }

    private void measureCell() {
        Paint.FontMetrics fm = paint.getFontMetrics();
        cellW = paint.measureText("M");
        if (cellW <= 0) cellW = 8f;
        cellH = (float) Math.ceil(fm.descent - fm.ascent + fm.leading);
        if (cellH <= 0) cellH = 20f;
        ascent = fm.ascent;
    }

    public void setEmulator(TerminalEmulator e) {
        emu = e;
        scrollOffset = 0;
        postInvalidate();
    }

    public TerminalEmulator getEmulator() {
        return emu;
    }

    /** 已经从这个 PTY 收到过多少字节：用来判断 shell 到底有没有起来 */
    public long getReceivedBytes() {
        return emu == null ? 0 : emu.getReceivedBytes();
    }

    public void setListener(Listener l) {
        listener = l;
        if (getWidth() > 0) recomputeSize(getWidth(), getHeight());
    }

    public int getCols() {
        return cols;
    }

    public int getRows() {
        return rows;
    }

    public void setTextSizeSp(float dp) {
        autoFit = false;                 // 用户显式指定了字号，不再自动缩
        applyTextSize(dp);
        recomputeSize(getWidth(), getHeight());
        invalidate();
    }

    // ------------------------------------------------------------------

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        recomputeSize(w, h);
    }

    private void recomputeSize(int w, int h) {
        if (w <= 0 || h <= 0) return;
        int nc = Math.max(20, (int) (w / cellW));

        /*
         * 列数兜底：13dp 在 3.5x 密度、1080px 宽的机器上只有 39 列，
         * 一条 apt 的 Get: 行就要折三行，日志瞬间被打散。宁可字小一点，
         * 也要先保证 MIN_COLS 列 —— 这是终端可用性的下限。
         */
        if (autoFit && nc < MIN_COLS && textDp > MIN_TEXT_DP) {
            float nd = Math.max(MIN_TEXT_DP, textDp * nc / (float) MIN_COLS);
            if (nd < textDp - 0.2f) {
                applyTextSize(nd);
                nc = Math.max(20, (int) (w / cellW));
            }
        }

        int nr = Math.max(8, (int) (h / cellH));
        if (nc != cols || nr != rows) {
            cols = nc;
            rows = nr;
            if (emu != null) emu.resize(cols, rows);
            if (listener != null) listener.onTerminalResize(cols, rows);
        }
        invalidate();
    }

    // ------------------------------------------------------------------

    /*
     * 重绘合并：读 PTY 的线程每收到一块数据就请求一次重绘，
     * 输出快的时候一帧内能有几十次请求。这里用一个标志位把同一帧的
     * 多次请求压成一次 invalidate，避免把 UI 线程的消息队列灌满。
     */
    private volatile boolean redrawPending;

    public void requestRedraw() {
        if (redrawPending) return;
        redrawPending = true;
        postInvalidate();
    }

    /* 一屏快照缓冲：绘制在锁外进行，读 PTY 的线程不再被掉帧拖住 */
    private char[] snapText;
    private short[] snapFg, snapBg, snapAttr;
    private final int[] snapMeta = new int[8];
    /* drawRow 复用缓冲：避免每个颜色段都 StringBuilder + String 分配 */
    private char[] textBuf = new char[128];
    private final char[] oneChar = new char[1];
    /* Paint 状态缓存：属性没变就不再跨 JNI 调 setter */
    private int paintColor = Integer.MIN_VALUE;
    private boolean paintBold, paintUnder, paintStrike;

    private void usePaint(int color, int attr) {
        if (color != paintColor) {
            paint.setColor(color);
            paintColor = color;
        }
        boolean b = (attr & TerminalEmulator.A_BOLD) != 0;
        if (b != paintBold) {
            paint.setFakeBoldText(b);
            paintBold = b;
        }
        boolean u = (attr & TerminalEmulator.A_UNDERLINE) != 0;
        if (u != paintUnder) {
            paint.setUnderlineText(u);
            paintUnder = u;
        }
        boolean st = (attr & TerminalEmulator.A_STRIKE) != 0;
        if (st != paintStrike) {
            paint.setStrikeThruText(st);
            paintStrike = st;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        redrawPending = false;
        canvas.drawColor(TerminalEmulator.DEFAULT_BG);

        TerminalEmulator e = emu;
        if (e == null) return;

        synchronized (e) {
            /* 缓冲区必须按「模拟器当前的屏幕尺寸」分配：两者在 resize 期间可能不一致 */
            int need = e.screen().cols * e.screen().rows;
            if (snapText == null || snapText.length < need) {
                snapText = new char[need];
                snapFg = new short[need];
                snapBg = new short[need];
                snapAttr = new short[need];
            }
            e.snapshot(scrollOffset, snapText, snapFg, snapBg, snapAttr, snapMeta);
        }

        int stride = snapMeta[5];              /* 快照里每行的跨度 */
        int vrows = Math.min(snapMeta[4], rows);
        int vcols = Math.min(stride, cols);

        for (int r = 0; r < vrows; r++)
            drawRow(canvas, r, r * cellH, snapText, snapFg, snapBg, snapAttr, r * stride, vcols);

        // 光标（只在底部、且不是备用屏时显示）
        if (scrollOffset == 0 && snapMeta[2] == 1 && snapMeta[3] == 0) {
            int cx = snapMeta[0], cy = snapMeta[1];
            if (cx >= 0 && cx < vcols && cy >= 0 && cy < vrows) {
                int i = cy * stride + cx;
                bgPaint.setColor(0xFF7FBF5F);
                canvas.drawRect(cx * cellW, cy * cellH, (cx + 1) * cellW, (cy + 1) * cellH, bgPaint);
                usePaint(TerminalEmulator.DEFAULT_BG, 0);
                oneChar[0] = snapText[i];
                canvas.drawText(oneChar, 0, 1, cx * cellW, cy * cellH - ascent, paint);
            }
        }
    }

    private void drawRow(Canvas canvas, int r, float top, char[] text, short[] fg, short[] bg,
                         short[] attr, int base, int count) {
        // 背景色块
        int x = 0;
        while (x < count) {
            int c = bg[base + x];
            int run = 1;
            while (x + run < count && bg[base + x + run] == c) run++;
            int color = c == TerminalEmulator.COLOR_DEFAULT ? TerminalEmulator.DEFAULT_BG
                    : TerminalEmulator.PALETTE[c & 0xFF];
            if ((attr[base + x] & TerminalEmulator.A_REVERSE) != 0) {
                int f = fg[base + x];
                color = f == TerminalEmulator.COLOR_DEFAULT ? TerminalEmulator.DEFAULT_FG
                        : TerminalEmulator.PALETTE[f & 0xFF];
            }
            if (color != TerminalEmulator.DEFAULT_BG) {
                bgPaint.setColor(color);
                canvas.drawRect(x * cellW, top, (x + run) * cellW, top + cellH, bgPaint);
            }
            x += run;
        }

        // 文本
        x = 0;
        while (x < count) {
            int f = fg[base + x];
            int a = attr[base + x];
            int run = 1;
            while (x + run < count && fg[base + x + run] == f && attr[base + x + run] == a) run++;

            if ((a & TerminalEmulator.A_INVISIBLE) == 0) {
                if (textBuf.length < run) textBuf = new char[run];
                int n = 0;
                boolean hasGlyph = false;
                for (int i = 0; i < run; i++) {
                    char ch = text[base + x + i];
                    if (ch == 0) continue;             // 宽字符占位
                    textBuf[n++] = ch;
                    if (ch != ' ') hasGlyph = true;
                }
                /*
                 * 纯空白的段不画（空格字形没有像素；下划线/删除线会画线，单独保留）。
                 * 终端一行 80 列里大半是尾部空白，跳过能省掉大量无意义的 drawText。
                 */
                boolean lineAttr = (a & (TerminalEmulator.A_UNDERLINE
                        | TerminalEmulator.A_STRIKE)) != 0;
                /* 尾部空白没有任何像素：Monospace 下不需要为它们排字形 */
                if (!lineAttr) {
                    while (n > 0 && textBuf[n - 1] == ' ') n--;
                }
                if (n > 0 && (hasGlyph || lineAttr)) {
                    int color = f == TerminalEmulator.COLOR_DEFAULT ? TerminalEmulator.DEFAULT_FG
                            : TerminalEmulator.PALETTE[f & 0xFF];
                    if ((a & TerminalEmulator.A_REVERSE) != 0) {
                        int b2 = bg[base + x];
                        color = b2 == TerminalEmulator.COLOR_DEFAULT ? TerminalEmulator.DEFAULT_BG
                                : TerminalEmulator.PALETTE[b2 & 0xFF];
                    }
                    if ((a & TerminalEmulator.A_BOLD) != 0) color = brighten(color);
                    usePaint(color, a);
                    canvas.drawText(textBuf, 0, n, x * cellW, top - ascent, paint);
                }
            }
            x += run;
        }
    }

    private static int brighten(int c) {
        int r = Math.min(255, ((c >> 16) & 0xFF) + 40);
        int g = Math.min(255, ((c >> 8) & 0xFF) + 40);
        int b = Math.min(255, (c & 0xFF) + 40);
        return Color.rgb(r, g, b);
    }

    // ------------------------------------------------------------------
    // 输入
    // ------------------------------------------------------------------

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downY = lastTouchY = e.getY();
                downX = e.getX();
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dy = lastTouchY - e.getY();
                if (Math.abs(dy) > cellH / 2) {
                    dragging = true;
                    int lines = (int) (dy / cellH);
                    if (lines != 0) {
                        lastTouchY -= lines * cellH;
                        scrollByLines(lines);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (!dragging && Math.abs(e.getY() - downY) < cellH
                        && Math.abs(e.getX() - downX) < cellW * 2) {
                    requestFocus();
                    showKeyboard();
                }
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    private void scrollByLines(int lines) {
        int hist = emu == null ? 0 : emu.historySize();
        scrollOffset = Math.max(0, Math.min(hist, scrollOffset + lines));
        invalidate();
    }

    public void showKeyboard() {
        InputMethodManager imm =
                (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo out) {
        /*
         * TYPE_NULL：让输入法直接发按键事件，而不是走"文本组合"。
         *
         * 之前这里用的是 TYPE_TEXT_VARIATION_VISIBLE_PASSWORD —— 那是终端类应用
         * 为了绕开联想/组合输入常用的写法，但在 MIUI/HyperOS、ColorOS 这类 ROM 上，
         * 任何 *_PASSWORD 变体都会被判定成密码框，连带三个后果：
         *   1) 弹"安全键盘"（无剪贴板、无联想、键位也不一样）；
         *   2) 该页面禁止截屏 / 录屏（系统按密码页处理，和 FLAG_SECURE 无关）；
         *   3) 部分 ROM 还会把这一页从最近任务快照里抹掉。
         *
         * TYPE_NULL 同样没有联想和组合输入（终端要的就是逐键上屏），
         * 但不会被识别成密码框，输入法就是普通键盘。
         */
        out.inputType = InputType.TYPE_NULL;
        out.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_ACTION_NONE;
        out.packageName = getContext().getPackageName();
        out.initialSelStart = 0;
        out.initialSelEnd = 0;
        out.initialCapsMode = 0;
        return new BaseInputConnection(this, true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                /* 软键盘的回车在不同 IME 上分别以 '\n' 或 sendKeyEvent 形式到来，
                 * 终端只认 CR，这里统一掉（bash 的 icrnl 也能吃，但会多一次回显） */
                send(text.toString().replace('\n', '\r').getBytes(StandardCharsets.UTF_8));
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int before, int after) {
                for (int i = 0; i < before; i++) send(new byte[]{0x7f});
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    return handleKeyEvent(event);
                }
                return true;
            }
        };
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (handleKeyEvent(event)) return true;
        return super.onKeyDown(keyCode, event);
    }

    private boolean handleKeyEvent(KeyEvent e) {
        int ctrl = e.isCtrlPressed() ? 1 : 0;
        boolean altDown = e.isAltPressed();
        String seq = null;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_ENTER:
                seq = altDown ? "\u001b\r" : "\r";
                break;
            case KeyEvent.KEYCODE_DEL:
                seq = "\u007f";
                break;
            case KeyEvent.KEYCODE_FORWARD_DEL:
                seq = "\u001b[3~";
                break;
            case KeyEvent.KEYCODE_TAB:
                seq = e.isShiftPressed() ? "\u001b[Z" : "\t";
                break;
            case KeyEvent.KEYCODE_ESCAPE:
                seq = "\u001b";
                break;
            case KeyEvent.KEYCODE_DPAD_UP:
                seq = "\u001b[A";
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                seq = "\u001b[B";
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                seq = "\u001b[C";
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                seq = "\u001b[D";
                break;
            case KeyEvent.KEYCODE_MOVE_HOME:
                seq = "\u001b[H";
                break;
            case KeyEvent.KEYCODE_MOVE_END:
                seq = "\u001b[F";
                break;
            case KeyEvent.KEYCODE_PAGE_UP:
                seq = "\u001b[5~";
                break;
            case KeyEvent.KEYCODE_PAGE_DOWN:
                seq = "\u001b[6~";
                break;
            case KeyEvent.KEYCODE_INSERT:
                seq = "\u001b[2~";
                break;
            default:
                break;
        }
        if (seq == null && ctrl == 1) {
            int kc = e.getKeyCode();
            if (kc >= KeyEvent.KEYCODE_A && kc <= KeyEvent.KEYCODE_Z) {
                int ch = kc - KeyEvent.KEYCODE_A + 1;
                if (altDown) seq = "\u001b" + (char) ch;
                else seq = String.valueOf((char) ch);
            } else if (kc == KeyEvent.KEYCODE_SPACE) {
                seq = "\u0000";
            } else if (kc == KeyEvent.KEYCODE_LEFT_BRACKET) {
                seq = "\u001b";
            }
        }
        if (seq != null) {
            send(seq.getBytes(StandardCharsets.UTF_8));
            return true;
        }
        int unicode = e.getUnicodeChar(e.getMetaState() & ~KeyEvent.META_CTRL_MASK
                & ~KeyEvent.META_ALT_MASK);
        if (unicode != 0 && !e.isCtrlPressed() && !e.isAltPressed()) {
            send(new String(Character.toChars(unicode)).getBytes(StandardCharsets.UTF_8));
            return true;
        }
        return false;
    }

    public void send(byte[] data) {
        if (listener != null && data != null && data.length > 0) {
            scrollOffset = 0;
            listener.onTerminalInput(data);
        }
    }

    public void sendString(String s) {
        send(s.getBytes(StandardCharsets.UTF_8));
    }

    public void scrollToBottom() {
        scrollOffset = 0;
        invalidate();
    }
}
