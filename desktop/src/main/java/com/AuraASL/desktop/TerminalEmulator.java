package com.AuraASL.desktop;

/**
 * 一个够用的 xterm 子集：SGR 颜色、光标移动、滚屏、滚动区、擦除、
 * 备用屏（vim/top 需要）、UTF-8、DSR/DA 应答、回滚缓冲。
 *
 * 没有做完整 VT500 解析器，但覆盖了 bash / apt / nano / vim / htop 的常用序列。
 */
public final class TerminalEmulator {

    public interface Responder {
        void onResponse(byte[] data);
    }

    private long receivedBytes;

    public static final int COLOR_DEFAULT = 256;

    public static final int A_BOLD = 1;
    public static final int A_DIM = 2;
    public static final int A_ITALIC = 4;
    public static final int A_UNDERLINE = 8;
    public static final int A_REVERSE = 16;
    public static final int A_INVISIBLE = 32;
    public static final int A_STRIKE = 64;

    /** 256 色 xterm 调色板 */
    public static final int[] PALETTE = new int[256];
    public static final int DEFAULT_FG = 0xFFE4E4E4;
    public static final int DEFAULT_BG = 0xFF0C0C0F;

    static {
        int[] base = {
                0x000000, 0xCD3131, 0x0DBC79, 0xE5E510, 0x2472C8, 0xBC3FBC, 0x11A8CD, 0xE5E5E5,
                0x666666, 0xF14C4C, 0x23D18B, 0xF5F543, 0x3B8EEA, 0xD670D6, 0x29B8DB, 0xFFFFFF
        };
        for (int i = 0; i < 16; i++) PALETTE[i] = 0xFF000000 | base[i];
        int idx = 16;
        int[] steps = {0, 95, 135, 175, 215, 255};
        for (int r = 0; r < 6; r++)
            for (int g = 0; g < 6; g++)
                for (int b = 0; b < 6; b++)
                    PALETTE[idx++] = 0xFF000000 | (steps[r] << 16) | (steps[g] << 8) | steps[b];
        for (int i = 0; i < 24; i++) {
            int v = 8 + i * 10;
            PALETTE[idx++] = 0xFF000000 | (v << 16) | (v << 8) | v;
        }
    }

    static final class Line {
        char[] text;
        short[] fg, bg, attr;

        Line(int cols) {
            text = new char[cols];
            fg = new short[cols];
            bg = new short[cols];
            attr = new short[cols];
            java.util.Arrays.fill(text, ' ');
            java.util.Arrays.fill(fg, (short) COLOR_DEFAULT);
            java.util.Arrays.fill(bg, (short) COLOR_DEFAULT);
        }
    }

    static final class Screen {
        int cols, rows;
        char[] text;
        short[] fg, bg, attr;
        int cx, cy;
        int scrollTop, scrollBottom;

        Screen(int cols, int rows) {
            this.cols = cols;
            this.rows = rows;
            text = new char[cols * rows];
            fg = new short[cols * rows];
            bg = new short[cols * rows];
            attr = new short[cols * rows];
            scrollTop = 0;
            scrollBottom = rows - 1;
            clearAll();
        }

        void clearAll() {
            java.util.Arrays.fill(text, ' ');
            java.util.Arrays.fill(fg, (short) COLOR_DEFAULT);
            java.util.Arrays.fill(bg, (short) COLOR_DEFAULT);
            java.util.Arrays.fill(attr, (short) 0);
            cx = cy = 0;
        }

        void clearRow(int y, int from) {
            if (y < 0 || y >= rows) return;
            if (from < 0) from = 0;
            for (int x = from; x < cols; x++) clearCell(y, x);
        }

        void clearCell(int y, int x) {
            /*
             * 1.31：光标的 cx 允许停在 cols（待折行位置），上层若直接拿它
             * 调 clearCell，会写到下一行开头；最后一行就是越界崩溃。
             * 这里做一次兜底，任何越界调用直接忽略。
             */
            if (y < 0 || y >= rows || x < 0 || x >= cols) return;
            int i = y * cols + x;
            text[i] = ' ';
            fg[i] = (short) COLOR_DEFAULT;
            bg[i] = (short) COLOR_DEFAULT;
            attr[i] = 0;
        }
    }

    // ------------------------------------------------------------------

    private Screen main, alt, cur;
    private boolean useAlt;
    /*
     * 回滚缓冲用 ArrayList + 逻辑起点，而不是 ArrayDeque：
     * 从底部取第 N 行是 O(1)（ArrayDeque 只能从头迭代，
     * 回滚一屏 24 行就是 24 × 3000 次迭代，每帧都做一遍）。
     */
    private final java.util.ArrayList<Line> history = new java.util.ArrayList<>();
    private int histHead;
    private static final int MAX_HISTORY = 3000;

    private int fg = COLOR_DEFAULT, bg = COLOR_DEFAULT, attr = 0;
    private int savedX, savedY, savedFg, savedBg, savedAttr;
    private int tabStop = 8;

    private Responder responder;
    public volatile int version;

    // 解析器状态
    private int state = S_GROUND;
    private static final int S_GROUND = 0, S_ESC = 1, S_CSI = 2, S_OSC = 3, S_OSC_ESC = 4;
    private final int[] params = new int[16];
    private int paramCount;
    private int paramCur;
    private boolean paramSeen;
    private char privateMark;
    private char intermediate;
    private final StringBuilder osc = new StringBuilder();

    // UTF-8
    private int utfCp, utfNeed;

    public TerminalEmulator(int cols, int rows) {
        main = new Screen(cols, rows);
        alt = new Screen(cols, rows);
        cur = main;
    }

    public void setResponder(Responder r) {
        responder = r;
    }

    public int getCols() {
        return cur.cols;
    }

    public int getRows() {
        return cur.rows;
    }

    public Screen screen() {
        return cur;
    }

    public int historySize() {
        return history.size() - histHead;
    }

    /** fromEnd = 0 表示最新的一行 */
    public Line historyLine(int fromEnd) {
        int i = history.size() - 1 - fromEnd;
        if (i < histHead || i < 0) return null;
        return history.get(i);
    }

    /**
     * 文本选择用：按「文档行号」读取一行（doc = 0 是最早保留的回滚行，
     * historySize() 起是当前屏幕第 0 行），不足 cols 的位置补空格，宽字符占位格是 0。
     */
    public synchronized void copyDocLine(int doc, int cols, char[] out) {
        if (out == null || cols <= 0) return;
        int n = Math.min(cols, out.length);
        java.util.Arrays.fill(out, 0, n, ' ');
        if (doc < 0) return;
        int hist = history.size() - histHead;
        if (doc < hist) {
            Line l = historyLine(hist - 1 - doc);
            if (l != null) {
                int c = Math.min(n, l.text.length);
                System.arraycopy(l.text, 0, out, 0, c);
            }
            return;
        }
        int sy = doc - hist;
        Screen s = cur;
        if (sy >= 0 && sy < s.rows) {
            int c = Math.min(n, s.cols);
            System.arraycopy(s.text, sy * s.cols, out, 0, c);
        }
    }

    /** 文本选择用：取文档行 doc、列 col 的字符（越界返回空格） */
    public synchronized char docCharAt(int doc, int col) {
        if (doc < 0 || col < 0) return ' ';
        int hist = history.size() - histHead;
        if (doc < hist) {
            Line l = historyLine(hist - 1 - doc);
            return (l != null && col < l.text.length) ? l.text[col] : ' ';
        }
        int sy = doc - hist;
        Screen s = cur;
        if (sy < 0 || sy >= s.rows || col >= s.cols) return ' ';
        return s.text[sy * s.cols + col];
    }

    private void pushHistory(Line l) {
        history.add(l);
        if (history.size() - histHead > MAX_HISTORY) histHead++;
        /* 头部积压够多再真正搬一次，避免每滚一行就移动整个数组 */
        if (histHead > 512) {
            history.subList(0, histHead).clear();
            histHead = 0;
        }
    }

    public boolean isAltScreen() {
        return useAlt;
    }

    /**
     * 当前可见屏上最后一个非空行的文本（去掉行尾空白）。
     * 卡住自动诊断用：末行若还是 shell 提示符，说明命令早就跑完了，不算卡住。
     */
    public synchronized String lastNonEmptyLine() {
        Screen s = cur;
        for (int r = s.rows - 1; r >= 0; r--) {
            int base = r * s.cols;
            int end = base + s.cols;
            while (end > base) {
                char c = s.text[end - 1];
                if (c != ' ' && c != 0 && c != '\t') break;
                end--;
            }
            if (end > base) return new String(s.text, base, end - base);
        }
        return "";
    }

    /**
     * 把「当前可见的一屏」拷到调用方缓冲区，让绘制在锁外进行。
     *
     * 之前 onDraw 全程持有 emu 的监视器：一帧 5~10ms 就等于让读 PTY 的线程
     * 干等同样的时间，输出快的时候直接变成卡顿。快照只拷贝 4 个数组
     * （一屏 80x24 约 12KB），比整帧绘制便宜一个数量级。
     *
     * meta = [cx, cy, cursorVisible, altScreen, rows, cols, historySize]
     */
    public synchronized void snapshot(int scrollOffset, char[] t, short[] f, short[] b,
                                      short[] a, int[] meta) {
        Screen s = cur;
        int hist = history.size() - histHead;
        int first = hist - scrollOffset;

        for (int r = 0; r < s.rows; r++) {
            int base = r * s.cols;
            int doc = first + r;
            if (doc < hist) {
                Line l = historyLine(hist - 1 - doc);
                if (l != null) {
                    int cc = Math.min(s.cols, l.text.length);
                    System.arraycopy(l.text, 0, t, base, cc);
                    System.arraycopy(l.fg, 0, f, base, cc);
                    System.arraycopy(l.bg, 0, b, base, cc);
                    System.arraycopy(l.attr, 0, a, base, cc);
                    for (int x = cc; x < s.cols; x++) blankCell(t, f, b, a, base + x);
                    continue;
                }
            } else {
                int sy = doc - hist;
                if (sy >= 0 && sy < s.rows) {
                    int src = sy * s.cols;
                    System.arraycopy(s.text, src, t, base, s.cols);
                    System.arraycopy(s.fg, src, f, base, s.cols);
                    System.arraycopy(s.bg, src, b, base, s.cols);
                    System.arraycopy(s.attr, src, a, base, s.cols);
                    continue;
                }
            }
            for (int x = 0; x < s.cols; x++) blankCell(t, f, b, a, base + x);
        }

        meta[0] = s.cx;
        meta[1] = s.cy;
        meta[2] = cursorVisible ? 1 : 0;
        meta[3] = useAlt ? 1 : 0;
        meta[4] = s.rows;
        meta[5] = s.cols;
        meta[6] = hist;
    }

    private static void blankCell(char[] t, short[] f, short[] b, short[] a, int i) {
        t[i] = ' ';
        f[i] = (short) COLOR_DEFAULT;
        b[i] = (short) COLOR_DEFAULT;
        a[i] = 0;
    }

    // ------------------------------------------------------------------

    public synchronized void resize(int cols, int rows) {
        if (cols <= 0 || rows <= 0) return;
        main = resizeScreen(main, cols, rows);
        alt = resizeScreen(alt, cols, rows);
        cur = useAlt ? alt : main;
        /*
         * 1.31：软键盘弹出时终端会从几十行缩到十来行，但 ESC 7 / CSI s
         * 保存的光标行号没跟着缩。gh 的交互提示（survey）会在每次重绘时
         * ESC 8 恢复光标，恢复到一个已不存在的行后，下一次打印就数组越界，
         * 读线程把它当成"会话结束"。这里一并把保存位置钳进新尺寸。
         */
        savedX = clamp(savedX, 0, cols - 1);
        savedY = clamp(savedY, 0, rows - 1);
        version++;
    }

    private Screen resizeScreen(Screen s, int cols, int rows) {
        Screen n = new Screen(cols, rows);
        int cc = Math.min(cols, s.cols);
        int rr = Math.min(rows, s.rows);
        for (int y = 0; y < rr; y++) {
            System.arraycopy(s.text, y * s.cols, n.text, y * cols, cc);
            System.arraycopy(s.fg, y * s.cols, n.fg, y * cols, cc);
            System.arraycopy(s.bg, y * s.cols, n.bg, y * cols, cc);
            System.arraycopy(s.attr, y * s.cols, n.attr, y * cols, cc);
        }
        n.cx = clamp(s.cx, 0, cols - 1);
        n.cy = clamp(s.cy, 0, rows - 1);
        return n;
    }

    // ------------------------------------------------------------------

    public long getReceivedBytes() {
        return receivedBytes;
    }

    public synchronized void feed(byte[] data, int len) {
        receivedBytes += len;
        for (int i = 0; i < len; ) {
            /*
             * 快速路径（1.33）：普通输出（ls/apt/cat）95% 以上是连续的可打印
             * ASCII。以前每个字节都要走 feed -> handleByte -> ground -> putChar
             * 四次调用和一次 charWidth/边界检查。这里在 GROUND 状态一次吃掉
             * 整段可打印 ASCII，按行成批写入 cell，语义与逐字节 putChar 完全一致
             * （包括 cx==cols 的待折行与自动滚屏）。
             */
            if (state == S_GROUND && utfNeed == 0) {
                int j = i;
                while (j < len) {
                    int c = data[j] & 0xFF;
                    if (c < 0x20 || c >= 0x7F) break;
                    j++;
                }
                if (j > i) {
                    asciiRun(data, i, j);
                    i = j;
                    continue;
                }
            }
            int b = data[i++] & 0xFF;
            if (utfNeed > 0) {
                if ((b & 0xC0) == 0x80) {
                    utfCp = (utfCp << 6) | (b & 0x3F);
                    if (--utfNeed == 0) emit(utfCp);
                    continue;
                }
                utfNeed = 0;
                emit(0xFFFD);
            }
            if (b < 0x80) {
                handleByte(b);
            } else if ((b & 0xE0) == 0xC0) {
                utfCp = b & 0x1F;
                utfNeed = 1;
            } else if ((b & 0xF0) == 0xE0) {
                utfCp = b & 0x0F;
                utfNeed = 2;
            } else if ((b & 0xF8) == 0xF0) {
                utfCp = b & 0x07;
                utfNeed = 3;
            } else {
                handleByte('?');
            }
        }
        version++;
    }

    /* data[from..to) 全是 0x20..0x7E：每字符宽度 1、无控制语义 */
    private void asciiRun(byte[] data, int from, int to) {
        Screen s = cur;
        if (s.rows <= 0 || s.cols <= 0) return;
        if (s.cy < 0) s.cy = 0;
        else if (s.cy >= s.rows) s.cy = s.rows - 1;
        if (s.cx < 0) s.cx = 0;
        else if (s.cx > s.cols) s.cx = s.cols;

        short sfg = (short) fg, sbg = (short) bg, sattr = (short) attr;
        int i = from;
        while (i < to) {
            if (s.cx >= s.cols) {
                s.cx = 0;
                lineFeed();
                continue;
            }
            int n = s.cols - s.cx;
            int rem = to - i;
            if (n > rem) n = rem;
            int idx = s.cy * s.cols + s.cx;
            char[] text = s.text;
            short[] afg = s.fg, abg = s.bg, aattr = s.attr;
            for (int k = 0; k < n; k++) {
                int j = idx + k;
                text[j] = (char) (data[i + k] & 0xFF);
                afg[j] = sfg;
                abg[j] = sbg;
                aattr[j] = sattr;
            }
            s.cx += n;
            i += n;
        }
    }

    private void emit(int cp) {
        if (cp > 0xFFFF) cp = '?';           // 不做代理对，够用
        handleByte(cp);
    }

    private void handleByte(int c) {
        switch (state) {
            case S_GROUND:
                ground(c);
                break;
            case S_ESC:
                esc(c);
                break;
            case S_CSI:
                csi(c);
                break;
            case S_OSC:
                if (c == 0x07) {
                    state = S_GROUND;
                } else if (c == 0x1B) {
                    state = S_OSC_ESC;
                } else if (osc.length() < 256) {
                    osc.append((char) c);
                }
                break;
            case S_OSC_ESC:
                if (c == '\\') {
                    state = S_GROUND;
                } else {
                    state = S_GROUND;
                    handleByte(c);
                }
                break;
        }
    }

    private void ground(int c) {
        Screen s = cur;
        switch (c) {
            case 0x1B:
                state = S_ESC;
                return;
            case 0x07:
            case 0x00:
                return;
            case '\r':
                s.cx = 0;
                return;
            case '\n':
            case 0x0B:
            case 0x0C:
                lineFeed();
                return;
            case '\b':
                if (s.cx > 0) s.cx--;
                return;
            case '\t': {
                int nx = ((s.cx / tabStop) + 1) * tabStop;
                s.cx = Math.min(s.cols - 1, nx);
                return;
            }
            default:
                break;
        }
        if (c < 0x20) return;
        putChar((char) c);
    }

    private static int charWidth(char c) {
        if (c < 0x1100) return 1;
        if ((c >= 0x1100 && c <= 0x115F) || (c >= 0x2E80 && c <= 0xA4CF)
                || (c >= 0xAC00 && c <= 0xD7A3) || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0xFE30 && c <= 0xFE6F) || (c >= 0xFF00 && c <= 0xFF60)
                || (c >= 0xFFE0 && c <= 0xFFE6)) {
            return 2;
        }
        return 1;
    }

    /*
     * 真正的 VT 语义：光标可以停在 cols 这个"待折行"位置。
     * 旧实现把 cx 夹在 cols-1，于是写满一行后下一个字符会覆盖掉行尾那个字符，
     * 每折一次行就丢一个字 —— 日志里 "进程 849 被信号 31 终止" 变成 "进程 84"，
     * 调试时非常容易看错。
     */
    private void putChar(char c) {
        Screen s = cur;
        if (s.rows <= 0 || s.cols <= 0) return;
        /* 兜底：任何路径把光标带到屏幕外，都先拉回合法范围再写 */
        if (s.cy < 0) s.cy = 0;
        else if (s.cy >= s.rows) s.cy = s.rows - 1;
        if (s.cx < 0) s.cx = 0;
        else if (s.cx > s.cols) s.cx = s.cols;
        int w = charWidth(c);
        if (s.cx >= s.cols || s.cx + w > s.cols) {
            s.cx = 0;
            lineFeed();
        }
        int i = s.cy * s.cols + s.cx;
        s.text[i] = c;
        s.fg[i] = (short) fg;
        s.bg[i] = (short) bg;
        s.attr[i] = (short) attr;
        if (w == 2 && s.cx + 1 < s.cols) {
            int j = i + 1;
            s.text[j] = 0;               // 占位，渲染时跳过
            s.fg[j] = (short) fg;
            s.bg[j] = (short) bg;
            s.attr[j] = (short) attr;
        }
        s.cx += w;
    }

    private void lineFeed() {
        Screen s = cur;
        if (s.rows <= 0) return;
        if (s.cy < 0) s.cy = 0;
        else if (s.cy >= s.rows) s.cy = s.rows - 1;
        if (s.cy == s.scrollBottom) {
            scrollUp(1);
        } else if (s.cy < s.rows - 1) {
            s.cy++;
        }
    }

    private void scrollUp(int n) {
        Screen s = cur;
        if (n <= 0 || s.rows <= 0) return;
        int topRow = clamp(s.scrollTop, 0, s.rows - 1);
        int botRow = clamp(s.scrollBottom, topRow, s.rows - 1);
        int steps = Math.min(n, botRow - topRow + 1);
        for (int k = 0; k < steps; k++) {
            if (!useAlt && topRow == 0) {
                Line l = new Line(s.cols);
                int base = topRow * s.cols;
                System.arraycopy(s.text, base, l.text, 0, s.cols);
                System.arraycopy(s.fg, base, l.fg, 0, s.cols);
                System.arraycopy(s.bg, base, l.bg, 0, s.cols);
                System.arraycopy(s.attr, base, l.attr, 0, s.cols);
                pushHistory(l);
            }
            int top = topRow * s.cols;
            int bottom = botRow * s.cols;
            int len = (botRow - topRow) * s.cols;
            if (len > 0) {
                System.arraycopy(s.text, top + s.cols, s.text, top, len);
                System.arraycopy(s.fg, top + s.cols, s.fg, top, len);
                System.arraycopy(s.bg, top + s.cols, s.bg, top, len);
                System.arraycopy(s.attr, top + s.cols, s.attr, top, len);
            }
            for (int x = 0; x < s.cols; x++) {
                int i = bottom + x;
                s.text[i] = ' ';
                s.fg[i] = (short) COLOR_DEFAULT;
                s.bg[i] = (short) COLOR_DEFAULT;
                s.attr[i] = 0;
            }
        }
    }

    private void scrollDown(int n) {
        Screen s = cur;
        if (n <= 0 || s.rows <= 0) return;
        int topRow = clamp(s.scrollTop, 0, s.rows - 1);
        int botRow = clamp(s.scrollBottom, topRow, s.rows - 1);
        int steps = Math.min(n, botRow - topRow + 1);
        for (int k = 0; k < steps; k++) {
            int top = topRow * s.cols;
            int len = (botRow - topRow) * s.cols;
            if (len > 0) {
                System.arraycopy(s.text, top, s.text, top + s.cols, len);
                System.arraycopy(s.fg, top, s.fg, top + s.cols, len);
                System.arraycopy(s.bg, top, s.bg, top + s.cols, len);
                System.arraycopy(s.attr, top, s.attr, top + s.cols, len);
            }
            for (int x = 0; x < s.cols; x++) {
                int i = top + x;
                s.text[i] = ' ';
                s.fg[i] = (short) COLOR_DEFAULT;
                s.bg[i] = (short) COLOR_DEFAULT;
                s.attr[i] = 0;
            }
        }
    }

    // ------------------------------------------------------------------

    private void esc(int c) {
        state = S_GROUND;
        Screen s = cur;
        switch (c) {
            case '[':
                resetParams();
                state = S_CSI;
                break;
            case ']':
                osc.setLength(0);
                state = S_OSC;
                break;
            case '(':
            case ')':
            case '*':
            case '+':
                intermediate = (char) c;
                state = S_ESC;                 // 等下一个字符，忽略
                break;
            case '7':
                savedX = clamp(s.cx, 0, s.cols - 1);
                savedY = clamp(s.cy, 0, s.rows - 1);
                savedFg = fg;
                savedBg = bg;
                savedAttr = attr;
                break;
            case '8':
                /* 保存位置可能来自更大的终端尺寸，恢复时必须重新钳一次 */
                s.cx = clamp(savedX, 0, s.cols - 1);
                s.cy = clamp(savedY, 0, s.rows - 1);
                fg = savedFg;
                bg = savedBg;
                attr = savedAttr;
                break;
            case 'D':
                lineFeed();
                break;
            case 'E':
                s.cx = 0;
                lineFeed();
                break;
            case 'M':
                if (s.cy == s.scrollTop) scrollDown(1);
                else if (s.cy > 0) s.cy--;
                break;
            case 'c':
                reset();
                break;
            default:
                break;
        }
    }

    private void resetParams() {
        paramCount = 0;
        paramCur = 0;
        paramSeen = false;
        privateMark = 0;
        intermediate = 0;
        java.util.Arrays.fill(params, 0);
    }

    private int p(int i, int def) {
        if (i >= paramCount) return def;
        return params[i] == 0 ? def : params[i];
    }

    private int p0(int i) {
        return i < paramCount ? params[i] : 0;
    }

    private void csi(int c) {
        Screen s = cur;

        if (c >= '0' && c <= '9') {
            paramCur = paramCur * 10 + (c - '0');
            paramSeen = true;
            return;
        }
        if (c == ';') {
            if (paramCount < params.length) params[paramCount++] = paramCur;
            paramCur = 0;
            paramSeen = false;
            return;
        }
        if (c == '?' || c == '>' || c == '<' || c == '=') {
            privateMark = (char) c;
            return;
        }
        if (c >= 0x20 && c <= 0x2F) {
            intermediate = (char) c;
            return;
        }
        if (c == 0x1B) {
            state = S_ESC;
            return;
        }

        if (paramSeen || c == ';') {
            if (paramCount < params.length) params[paramCount++] = paramCur;
        }
        state = S_GROUND;

        switch (c) {
            case 'A':
                s.cy = Math.max(s.scrollTop, s.cy - p(0, 1));
                break;
            case 'B':
                s.cy = Math.min(s.scrollBottom, s.cy + p(0, 1));
                break;
            case 'C':
                s.cx = Math.min(s.cols - 1, s.cx + p(0, 1));
                break;
            case 'D':
                s.cx = Math.max(0, s.cx - p(0, 1));
                break;
            case 'E': {
                int n = p(0, 1);
                s.cy = Math.min(s.scrollBottom, s.cy + n);
                s.cx = 0;
                break;
            }
            case 'F': {
                int n = p(0, 1);
                s.cy = Math.max(s.scrollTop, s.cy - n);
                s.cx = 0;
                break;
            }
            case 'G':
                s.cx = clamp(p(0, 1) - 1, 0, s.cols - 1);
                break;
            case 'd':
                s.cy = clamp(p(0, 1) - 1, 0, s.rows - 1);
                break;
            case 'H':
            case 'f':
                s.cy = clamp(p(0, 1) - 1, 0, s.rows - 1);
                s.cx = clamp(p(1, 1) - 1, 0, s.cols - 1);
                break;
            case 'J': {
                int mode = p0(0);
                if (mode == 0) {
                    s.clearRow(s.cy, s.cx);
                    for (int y = s.cy + 1; y < s.rows; y++) s.clearRow(y, 0);
                } else if (mode == 1) {
                    for (int y = 0; y < s.cy; y++) s.clearRow(y, 0);
                    for (int x = 0; x <= s.cx && x < s.cols; x++) s.clearCell(s.cy, x);
                } else {
                    for (int y = 0; y < s.rows; y++) s.clearRow(y, 0);
                }
                break;
            }
            case 'K': {
                int mode = p0(0);
                if (mode == 0) s.clearRow(s.cy, s.cx);
                else if (mode == 1) {
                    for (int x = 0; x <= s.cx && x < s.cols; x++) s.clearCell(s.cy, x);
                } else s.clearRow(s.cy, 0);
                break;
            }
            case 'L':
                insertLines(p(0, 1));
                break;
            case 'M':
                deleteLines(p(0, 1));
                break;
            case 'P':
                deleteChars(p(0, 1));
                break;
            case '@':
                insertChars(p(0, 1));
                break;
            case 'X': {
                int n = p(0, 1);
                for (int x = s.cx; x < Math.min(s.cols, s.cx + n); x++) s.clearCell(s.cy, x);
                break;
            }
            case 'S':
                scrollUp(p(0, 1));
                break;
            case 'T':
                scrollDown(p(0, 1));
                break;
            case 'r':
                s.scrollTop = clamp(p(0, 1) - 1, 0, s.rows - 1);
                s.scrollBottom = clamp(p(1, s.rows) - 1, s.scrollTop, s.rows - 1);
                s.cx = 0;
                s.cy = s.scrollTop;
                break;
            case 'm':
                sgr();
                break;
            case 'h':
            case 'l':
                setMode(c == 'h');
                break;
            case 'n':
                if (p0(0) == 6) {
                    /* 待折行时 cx == cols，CPR 报的列不能超过终端宽度 */
                    int rx = Math.min(s.cx + 1, s.cols);
                    int ry = Math.min(s.cy + 1, s.rows);
                    reply("\u001b[" + ry + ";" + rx + "R");
                } else if (p0(0) == 5) reply("\u001b[0n");
                break;
            case 'c':
                reply("\u001b[?62;22c");
                break;
            case 's':
                savedX = clamp(s.cx, 0, s.cols - 1);
                savedY = clamp(s.cy, 0, s.rows - 1);
                break;
            case 'u':
                s.cx = clamp(savedX, 0, s.cols - 1);
                s.cy = clamp(savedY, 0, s.rows - 1);
                break;
            default:
                break;
        }
    }

    private void insertLines(int n) {
        Screen s = cur;
        if (n <= 0 || s.rows <= 0) return;
        int topRow = clamp(s.scrollTop, 0, s.rows - 1);
        int botRow = clamp(s.scrollBottom, topRow, s.rows - 1);
        if (s.cy < topRow || s.cy > botRow) return;
        int steps = Math.min(n, botRow - s.cy + 1);
        for (int k = 0; k < steps; k++) {
            int top = s.cy * s.cols;
            int len = (botRow - s.cy) * s.cols;
            if (len > 0) {
                System.arraycopy(s.text, top, s.text, top + s.cols, len);
                System.arraycopy(s.fg, top, s.fg, top + s.cols, len);
                System.arraycopy(s.bg, top, s.bg, top + s.cols, len);
                System.arraycopy(s.attr, top, s.attr, top + s.cols, len);
            }
            for (int x = 0; x < s.cols; x++) s.clearCell(s.cy, x);
        }
    }

    private void deleteLines(int n) {
        Screen s = cur;
        if (n <= 0 || s.rows <= 0) return;
        int topRow = clamp(s.scrollTop, 0, s.rows - 1);
        int botRow = clamp(s.scrollBottom, topRow, s.rows - 1);
        if (s.cy < topRow || s.cy > botRow) return;
        int steps = Math.min(n, botRow - s.cy + 1);
        for (int k = 0; k < steps; k++) {
            int top = s.cy * s.cols;
            int len = (botRow - s.cy) * s.cols;
            if (len > 0) {
                System.arraycopy(s.text, top + s.cols, s.text, top, len);
                System.arraycopy(s.fg, top + s.cols, s.fg, top, len);
                System.arraycopy(s.bg, top + s.cols, s.bg, top, len);
                System.arraycopy(s.attr, top + s.cols, s.attr, top, len);
            }
            for (int x = 0; x < s.cols; x++) s.clearCell(botRow, x);
        }
    }

    private void deleteChars(int n) {
        Screen s = cur;
        int row = s.cy * s.cols;
        int cx = Math.min(s.cx, s.cols - 1);      /* cx 可能是待折行的 cols */
        int len = s.cols - cx - n;
        if (len <= 0) {
            s.clearRow(s.cy, cx);
            return;
        }
        System.arraycopy(s.text, row + cx + n, s.text, row + cx, len);
        System.arraycopy(s.fg, row + cx + n, s.fg, row + cx, len);
        System.arraycopy(s.bg, row + cx + n, s.bg, row + cx, len);
        System.arraycopy(s.attr, row + cx + n, s.attr, row + cx, len);
        for (int x = s.cols - n; x < s.cols; x++) s.clearCell(s.cy, x);
    }

    private void insertChars(int n) {
        Screen s = cur;
        int row = s.cy * s.cols;
        int cx = Math.min(s.cx, s.cols - 1);
        int len = s.cols - cx - n;
        if (len <= 0) {
            s.clearRow(s.cy, 0);
            return;
        }
        System.arraycopy(s.text, row + cx, s.text, row + cx + n, len);
        System.arraycopy(s.fg, row + cx, s.fg, row + cx + n, len);
        System.arraycopy(s.bg, row + cx, s.bg, row + cx + n, len);
        System.arraycopy(s.attr, row + cx, s.attr, row + cx + n, len);
        for (int x = cx; x < cx + n && x < s.cols; x++) s.clearCell(s.cy, x);
    }

    private void setMode(boolean on) {
        if (privateMark != '?') return;
        for (int i = 0; i < paramCount; i++) {
            switch (params[i]) {
                case 25:
                    cursorVisible = on;
                    break;
                case 1049:
                case 47:
                case 1047:
                    switchAlt(on);
                    break;
                default:
                    break;
            }
        }
    }

    public boolean cursorVisible = true;

    private void switchAlt(boolean on) {
        if (on == useAlt) return;
        useAlt = on;
        cur = on ? alt : main;
        if (on) alt.clearAll();
    }

    private void sgr() {
        if (paramCount == 0) {
            fg = COLOR_DEFAULT;
            bg = COLOR_DEFAULT;
            attr = 0;
            return;
        }
        for (int i = 0; i < paramCount; i++) {
            int v = params[i];
            switch (v) {
                case 0:
                    fg = COLOR_DEFAULT;
                    bg = COLOR_DEFAULT;
                    attr = 0;
                    break;
                case 1:
                    attr |= A_BOLD;
                    break;
                case 2:
                    attr |= A_DIM;
                    break;
                case 3:
                    attr |= A_ITALIC;
                    break;
                case 4:
                    attr |= A_UNDERLINE;
                    break;
                case 7:
                    attr |= A_REVERSE;
                    break;
                case 8:
                    attr |= A_INVISIBLE;
                    break;
                case 9:
                    attr |= A_STRIKE;
                    break;
                case 21:
                case 22:
                    attr &= ~(A_BOLD | A_DIM);
                    break;
                case 23:
                    attr &= ~A_ITALIC;
                    break;
                case 24:
                    attr &= ~A_UNDERLINE;
                    break;
                case 27:
                    attr &= ~A_REVERSE;
                    break;
                case 28:
                    attr &= ~A_INVISIBLE;
                    break;
                case 29:
                    attr &= ~A_STRIKE;
                    break;
                case 39:
                    fg = COLOR_DEFAULT;
                    break;
                case 49:
                    bg = COLOR_DEFAULT;
                    break;
                default:
                    if (v >= 30 && v <= 37) fg = v - 30;
                    else if (v >= 40 && v <= 47) bg = v - 40;
                    else if (v >= 90 && v <= 97) fg = v - 90 + 8;
                    else if (v >= 100 && v <= 107) bg = v - 100 + 8;
                    else if (v == 38 || v == 48) {
                        if (i + 4 < paramCount && params[i + 1] == 5) {
                            int idx = params[i + 2] & 0xFF;
                            if (v == 38) fg = idx; else bg = idx;
                            i += 2;
                        } else if (i + 4 < paramCount && params[i + 1] == 2) {
                            int r = params[i + 2] & 0xFF, g = params[i + 3] & 0xFF, b = params[i + 4] & 0xFF;
                            int rgb = 0xFF000000 | (r << 16) | (g << 8) | b;
                            // 存入调色板之外的近似：直接量化到 256 色
                            int q = quantize(r, g, b);
                            if (v == 38) fg = q; else bg = q;
                            i += 4;
                        }
                    }
                    break;
            }
        }
    }

    private static int quantize(int r, int g, int b) {
        int ri = Math.round(r / 51f), gi = Math.round(g / 51f), bi = Math.round(b / 51f);
        return 16 + 36 * ri + 6 * gi + bi;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void reply(String s) {
        if (responder != null) responder.onResponse(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * 1.31：解析异常后的兜底修复。
     *
     * 正常路径已经做了越界保护，这里只把可能被异常路径留下的非法坐标
     * （光标、保存位置、滚动区）拉回合法范围，保证后续 feed 能继续。
     */
    public synchronized void repair() {
        for (Screen s : new Screen[]{main, alt}) {
            if (s == null || s.cols <= 0 || s.rows <= 0) continue;
            s.cx = clamp(s.cx, 0, s.cols - 1);
            s.cy = clamp(s.cy, 0, s.rows - 1);
            s.scrollTop = clamp(s.scrollTop, 0, s.rows - 1);
            s.scrollBottom = clamp(s.scrollBottom, s.scrollTop, s.rows - 1);
        }
        if (cur != null && cur.cols > 0 && cur.rows > 0) {
            savedX = clamp(savedX, 0, cur.cols - 1);
            savedY = clamp(savedY, 0, cur.rows - 1);
        }
    }

    /* 换会话时 UI 线程调它，而读 PTY 的线程可能正在 feed()：必须同一把锁 */
    public synchronized void reset() {        main.clearAll();
        alt.clearAll();
        useAlt = false;
        cur = main;
        fg = bg = COLOR_DEFAULT;
        attr = 0;
        history.clear();
        histHead = 0;
        version++;
    }
}
