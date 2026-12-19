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

        System.out.println(fails == 0 ? "SNAPSHOT PASS" : fails + " FAILED");
        System.exit(fails == 0 ? 0 : 1);
    }
}
