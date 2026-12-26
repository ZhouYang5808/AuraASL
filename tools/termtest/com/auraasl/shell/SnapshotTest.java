package com.auraasl.shell;

public class SnapshotTest {
    static int fails;

    static String rowText(char[] t, int cols, int r) {
        StringBuilder sb = new StringBuilder();
        for (int x = 0; x < cols; x++) {
            char c = t[r * cols + x];
            if (c != 0) sb.append(c);
        }
        String s = sb.toString();
        int e = s.length();
        while (e > 0 && s.charAt(e - 1) == ' ') e--;
        return s.substring(0, e);
    }

    static void check(boolean ok, String msg) {
        if (!ok) { fails++; System.out.println("FAIL: " + msg); }
    }

    public static void main(String[] a) {
        TerminalEmulator e = new TerminalEmulator(40, 10);
        char[] t = new char[40 * 10];
        short[] f = new short[40 * 10], b = new short[40 * 10], at = new short[40 * 10];
        int[] meta = new int[8];

        e.feed("hello\r\nworld".getBytes(), 12);
        e.snapshot(0, t, f, b, at, meta);
        check(meta[4] == 10 && meta[5] == 40, "meta rows/cols = " + meta[4] + "x" + meta[5]);
        check(meta[1] == 1, "cursor row = " + meta[1]);
        check(meta[0] == 5, "cursor col = " + meta[0]);
        check(rowText(t, 40, 0).equals("hello"), "row0 = [" + rowText(t, 40, 0) + "]");
        check(rowText(t, 40, 1).equals("world"), "row1 = [" + rowText(t, 40, 1) + "]");

        // 灌 100 行，回滚 5 行后应与 historyLine 一致
        for (int i = 0; i < 100; i++) e.feed(("line" + i + "\r\n").getBytes(), ("line" + i + "\r\n").length());
        int hist = e.historySize();
        check(hist > 5, "history = " + hist);
        e.snapshot(5, t, f, b, at, meta);
        check(meta[6] == hist, "meta hist");
        String top = rowText(t, 40, 0);
        String expect = new String(e.historyLine(4).text).trim();
        check(top.equals(expect), "scroll5 row0 = [" + top + "] expect [" + expect + "]");

        // 底部那行必须仍是屏幕最后一行
        e.snapshot(0, t, f, b, at, meta);
        String last = rowText(t, 40, 9);
        check(last.startsWith("line9") || last.isEmpty(), "bottom = [" + last + "]");

        // 1.31：软键盘弹出（终端变矮）后 ESC 8 / CSI u 恢复旧光标不能越界
        TerminalEmulator r = new TerminalEmulator(40, 30);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 24; i++) sb.append("line " + i + "\r\n");
        sb.append("? What account do you want to log into? \u001b7");
        r.feed(sb.toString().getBytes(), sb.length());
        r.resize(40, 8);
        try {
            String redraw = "\u001b8hello\u001b7\u001b8world\u001b[s\u001b[u!";
            r.feed(redraw.getBytes(), redraw.length());
        } catch (Throwable ex) {
            check(false, "缩小后恢复光标抛异常: " + ex);
        }
        r.snapshot(0, new char[40 * 8], new short[40 * 8], new short[40 * 8],
                new short[40 * 8], meta);
        check(meta[4] == 8 && meta[5] == 40, "缩小后尺寸 = " + meta[4] + "x" + meta[5]);

        // 随机转义序列 + 反复改变尺寸，模拟器不能抛任何异常
        TerminalEmulator fz = new TerminalEmulator(40, 20);
        java.util.Random rnd = new java.util.Random(1234);
        String[] seqs = {"\u001b7", "\u001b8", "\u001b[s", "\u001b[u", "\u001b[1;1H",
                "\u001b[99;99H", "\u001b[2J", "\u001b[2K", "\u001b[5L", "\u001b[3M",
                "\u001b[10P", "\u001b[10@", "\u001b[r", "\u001bM", "\u001bD",
                "\r\n", "abc", "\u001b[6n", "\u001b[38;5;200m", "中文"};
        for (int i = 0; i < 4000; i++) {
            try {
                if (rnd.nextInt(12) == 0) {
                    fz.resize(10 + rnd.nextInt(60), 3 + rnd.nextInt(40));
                } else {
                    String s = seqs[rnd.nextInt(seqs.length)];
                    byte[] bs = s.getBytes();
                    fz.feed(bs, bs.length);
                }
            } catch (Throwable ex) {
                check(false, "随机 resize/序列 第 " + i + " 步抛异常: " + ex);
                break;
            }
        }

        // 1.33 快速路径：整块喂入与逐字节喂入必须完全等价（折行、滚屏、UTF-8、转义）
        {
            int cols = 17, rows = 5;
            TerminalEmulator ea = new TerminalEmulator(cols, rows);
            TerminalEmulator eb = new TerminalEmulator(cols, rows);
            StringBuilder ss = new StringBuilder();
            String[] parts = {
                    "The quick brown fox jumps over the lazy dog 0123456789",
                    "\r\n", "\u001b[31mred text\u001b[0m ",
                    "\u001b[1;4mbold under\u001b[0m", "\r\n",
                    "中文宽字符测试 mixed ASCII 1234567890\r\n",
                    "\t", "tabbed", "\b", "!", "\u001b[2J\u001b[1;1H",
            };
            for (int k = 0; k < 30; k++)
                ss.append(parts[k % parts.length]).append(" line").append(k).append("\r\n");
            byte[] all = ss.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ea.feed(all, all.length);
            for (int i = 0; i < all.length; i++) eb.feed(new byte[]{all[i]}, 1);
            int ncell = cols * rows;
            char[] qa = new char[ncell], qb = new char[ncell];
            short[] qfa = new short[ncell], qfb = new short[ncell];
            short[] qba = new short[ncell], qbb = new short[ncell];
            short[] qaa = new short[ncell], qab = new short[ncell];
            int[] qma = new int[8], qmb = new int[8];
            ea.snapshot(0, qa, qfa, qba, qaa, qma);
            eb.snapshot(0, qb, qfb, qbb, qab, qmb);
            check(java.util.Arrays.equals(qa, qb) && java.util.Arrays.equals(qfa, qfb)
                    && java.util.Arrays.equals(qba, qbb) && java.util.Arrays.equals(qaa, qab),
                    "快速路径与逐字节喂入屏幕一致");
            check(java.util.Arrays.equals(qma, qmb), "快速路径与逐字节光标/尺寸一致");
            check(ea.historySize() == eb.historySize(), "快速路径与逐字节回滚行数一致: "
                    + ea.historySize() + " vs " + eb.historySize());
            for (int i = 0; i < Math.min(8, Math.min(ea.historySize(), eb.historySize())); i++) {
                TerminalEmulator.Line la = ea.historyLine(i), lb = eb.historyLine(i);
                check(java.util.Arrays.equals(la.text, lb.text)
                        && java.util.Arrays.equals(la.fg, lb.fg)
                        && java.util.Arrays.equals(la.bg, lb.bg), "历史行 " + i + " 一致");
            }
        }

        // 待折行位置（cx==cols）：第 6 个字符必须落到下一行，而不是覆盖行尾
        {
            TerminalEmulator w = new TerminalEmulator(5, 3);
            byte[] z = "123456789".getBytes();
            w.feed(z, z.length);
            char[] wt = new char[15];
            short[] wf = new short[15], wb = new short[15], wa = new short[15];
            int[] wm = new int[8];
            w.snapshot(0, wt, wf, wb, wa, wm);
            check(rowText(wt, 5, 0).equals("12345"), "5 列折行 row0 = [" + rowText(wt, 5, 0) + "]");
            check(rowText(wt, 5, 1).equals("6789"), "5 列折行 row1 = [" + rowText(wt, 5, 1) + "]");
            check(wm[0] == 4 && wm[1] == 1, "5 列折行后光标 = " + wm[0] + "," + wm[1]);
        }

        System.out.println(fails == 0 ? "SNAPSHOT PASS" : fails + " FAILED");
        System.exit(fails == 0 ? 0 : 1);
    }
}
