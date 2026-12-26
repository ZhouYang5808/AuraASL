package com.AuraASL.desktop;

import java.util.List;

/** 桌面纯逻辑单测：宿主 JVM 直接跑，不依赖 Android */
public final class DesktopCoreTest {
    static int fails;

    static void check(boolean ok, String msg) {
        if (!ok) {
            fails++;
            System.out.println("FAIL: " + msg);
        }
    }

    static void testKeyboardGeometry(float sw, float sh, float top, float d, String tag) {
        KeyboardLayout l = KeyboardLayout.build();
        l.compute(sw, sh, top, d);
        float lx0 = l.panelLeftX(), lx1 = l.panelLeftX() + l.panelW();
        float rx0 = l.panelRightX(), rx1 = l.panelRightX() + l.panelW();
        float py0 = l.panelY(), py1 = l.panelY() + l.panelH();

        check(l.panelW() > 0 && l.panelH() > 0, tag + ": 面板尺寸>0");
        check(lx0 >= 0 && rx1 <= sw + 0.01f, tag + ": 面板在屏内");
        check(py0 >= top && py1 <= sh + 0.01f, tag + ": 面板在顶栏下方且不进底部");
        check(Math.abs(lx1 - rx0) > 0, tag + ": 左右面板不重叠");
        check(Math.abs((sw - rx1) - lx0) < 0.01f, tag + ": 左右边距对称");

        int leftCount = 0, rightCount = 0;
        for (KeyboardLayout.Key k : l.keys) {
            if (k.left) leftCount++; else rightCount++;
            float px0 = k.left ? lx0 : rx0;
            float px1 = k.left ? lx1 : rx1;
            check(k.x >= px0 - 0.01f && k.x + k.w <= px1 + 0.01f, tag + ": 键在面板内 " + k.label);
            check(k.y >= py0 - 0.01f && k.y + k.h <= py1 + 0.01f, tag + ": 键纵向在面板内 " + k.label);
            check(k.w > 0 && k.h > 0, tag + ": 键尺寸>0 " + k.label);
            // 命中测试：键中心命中回自己
            KeyboardLayout.Key hit = l.hitTest(k.x + k.w / 2, k.y + k.h / 2);
            check(hit == k, tag + ": 中心命中自己 " + k.label);
            check(l.inPanel(k.x + k.w / 2, k.y + k.h / 2), tag + ": inPanel " + k.label);
        }
        check(leftCount == 20, tag + ": 左半 20 键，实际 " + leftCount);
        check(rightCount == 22, tag + ": 右半 22 键，实际 " + rightCount);

        // 两两不重叠
        List<KeyboardLayout.Key> keys = l.keys;
        int overlap = 0;
        for (int i = 0; i < keys.size(); i++) {
            KeyboardLayout.Key a = keys.get(i);
            for (int j = i + 1; j < keys.size(); j++) {
                KeyboardLayout.Key b = keys.get(j);
                boolean ox = a.x + a.w > b.x + 0.01f && b.x + b.w > a.x + 0.01f;
                boolean oy = a.y + a.h > b.y + 0.01f && b.y + b.h > a.y + 0.01f;
                if (ox && oy) overlap++;
            }
        }
        check(overlap == 0, tag + ": 任意两键不重叠（" + overlap + " 对重叠）");

        // 中央缝隙里不应该命中任何键
        float midX = sw / 2f;
        check(l.hitTest(midX, py0 + l.panelH() / 2f) == null, tag + ": 中央缝隙不命中");
    }

    public static void main(String[] a) {
        // 常见手机横屏：2400x1080 @2.75x / 2340x1080 @2.75x / 1080p 平板
        testKeyboardGeometry(2400f, 1080f, 40f * 3.0f, 3.0f, "2400x1080@3.0");
        testKeyboardGeometry(2340f, 1080f, 36f * 2.75f, 2.75f, "2340x1080@2.75");
        testKeyboardGeometry(1920f, 1200f, 36f * 2f, 2f, "1920x1200@2");
        testKeyboardGeometry(3200f, 1440f, 36f * 4f, 4f, "3200x1440@4");

        // 字符映射
        check(KeyboardLayout.charFor('q', false) == 'q', "q -> q");
        check(KeyboardLayout.charFor('q', true) == 'Q', "q -> Q");
        check(KeyboardLayout.charFor(';', true) == ':', "; -> :");
        check(KeyboardLayout.charFor('/', true) == '?', "/ -> ?");

        // 文本缓冲
        TextBuffer tb = new TextBuffer();
        tb.insert('a');
        tb.insert('c');
        tb.insert('b');
        check(tb.text().equals("acb") && tb.caret() == 3, "insert");
        tb.moveLeft();
        tb.insert('X');
        check(tb.text().equals("acXb") && tb.caret() == 3, "insert at caret: " + tb.text());
        check(tb.backspace() && tb.text().equals("acb") && tb.caret() == 2, "backspace");
        tb.moveLeft();
        check(tb.deleteForward() && tb.text().equals("ab") && tb.caret() == 1, "deleteForward: " + tb.text());
        tb.moveLeft();
        tb.moveLeft();
        check(tb.backspace() == false && tb.text().equals("ab"), "backspace at start");
        tb.clear();
        check(tb.text().isEmpty() && tb.caret() == 0, "clear");

        // 迷你终端
        MiniShell sh = new MiniShell("2026年12月26日 23:30:00");
        check(sh.absPath().equals("/home/auraasl"), "pwd 初始");
        sh.run("pwd");
        check(sh.screen().get(sh.screen().size() - 1).equals("/home/auraasl"), "pwd 输出");
        sh.run("echo hello world");
        check(sh.screen().get(sh.screen().size() - 1).equals("hello world"), "echo 输出");
        sh.run("ls");
        check(sh.screen().get(sh.screen().size() - 1).contains("桌面"), "ls 输出");
        sh.run("cd 桌面");
        check(sh.absPath().equals("/home/auraasl/桌面"), "cd 桌面: " + sh.absPath());
        sh.run("cd ..");
        check(sh.absPath().equals("/home/auraasl"), "cd ..: " + sh.absPath());
        sh.run("cd /");
        check(sh.absPath().equals("/"), "cd /");
        sh.run("cd ~");
        check(sh.absPath().equals("/home/auraasl"), "cd ~");
        sh.run("date");
        check(sh.screen().get(sh.screen().size() - 1).equals("2026年12月26日 23:30:00"), "date");
        sh.run("不存在的命令");
        check(sh.screen().get(sh.screen().size() - 1).contains("未找到命令"), "未知命令");
        int before = sh.screen().size();
        sh.run("clear");
        check(sh.screen().isEmpty(), "clear 清屏: " + before);
        sh.run("clear");
        sh.run("help");
        boolean hasHelp = false;
        for (String s : sh.screen()) if (s.contains("可用命令")) hasHelp = true;
        check(hasHelp, "help");

        // 提示符
        check(sh.prompt().equals("auraasl@aura:~$ "), "prompt: [" + sh.prompt() + "]");

        if (fails == 0) System.out.println("DesktopCoreTest OK（键盘几何 / 文本缓冲 / 迷你终端）");
        else System.out.println("DesktopCoreTest FAILED: " + fails);
        if (fails > 0) System.exit(1);
    }
}
