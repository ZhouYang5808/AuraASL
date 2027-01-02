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
        check(leftCount == 31, tag + ": 左半 31 键，实际 " + leftCount);
        check(rightCount == 33, tag + ": 右半 33 键，实际 " + rightCount);
        check(l.keys.size() == 64, tag + ": 共 64 键，实际 " + l.keys.size());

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

        // 字符映射：大小写 + 数字/符号上档
        check(KeyboardLayout.charFor('q', false) == 'q', "q -> q");
        check(KeyboardLayout.charFor('q', true) == 'Q', "q -> Q");
        check(KeyboardLayout.charFor(';', true) == ':', "; -> :");
        check(KeyboardLayout.charFor('/', true) == '?', "/ -> ?");
        check(KeyboardLayout.charFor('1', true) == '!', "1 -> !");
        check(KeyboardLayout.charFor('5', true) == '%', "5 -> %");
        check(KeyboardLayout.charFor('0', true) == ')', "0 -> )");
        check(KeyboardLayout.charFor('-', true) == '_', "- -> _");
        check(KeyboardLayout.charFor('=', true) == '+', "= -> +");
        check(KeyboardLayout.charFor('[', true) == '{', "[ -> {");
        check(KeyboardLayout.charFor(']', true) == '}', "] -> }");
        check(KeyboardLayout.charFor('\\', true) == '|', "\\ -> |");
        check(KeyboardLayout.charFor('\'', true) == '"', "' -> \"");
        check(KeyboardLayout.charFor(',', true) == '<', ", -> <");
        check(KeyboardLayout.charFor('.', true) == '>', ". -> >");
        check(KeyboardLayout.charFor('`', true) == '~', "` -> ~");

        // 键盘补全：数字、符号、Alt 与导航键都在
        KeyboardLayout full = KeyboardLayout.build();
        String need = "0123456789-=[]\\;',./`";
        for (char ch : need.toCharArray()) {
            KeyboardLayout.Key hit = null;
            for (KeyboardLayout.Key k : full.keys) {
                if (k.action == KeyboardLayout.ACT_CHAR && k.ch == ch) { hit = k; break; }
            }
            check(hit != null, "键盘含字符键 " + ch);
        }
        boolean hasAlt = false, hasHome = false, hasEnd = false, hasPg = false;
        for (KeyboardLayout.Key k : full.keys) {
            if (k.action == KeyboardLayout.ACT_ALT) hasAlt = true;
            if (k.action == KeyboardLayout.ACT_HOME) hasHome = true;
            if (k.action == KeyboardLayout.ACT_END) hasEnd = true;
            if (k.action == KeyboardLayout.ACT_PGUP || k.action == KeyboardLayout.ACT_PGDN) hasPg = true;
        }
        check(hasAlt && hasHome && hasEnd && hasPg, "键盘含 Alt / Home / End / PgUp / PgDn");
        full.compute(2400f, 1080f, 38f * 3f, 3f);
        KeyboardLayout.Key q = null;
        for (KeyboardLayout.Key k : full.keys) if (k.action == KeyboardLayout.ACT_CHAR && k.ch == 'q') q = k;
        check(q != null && q.w < 56f * 3f && q.h < 31f * 3f,
                "键帽缩小（q " + (q == null ? 0 : q.w) + "x" + (q == null ? 0 : q.h) + "px）");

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
        tb.insert("one\ntwo");
        tb.moveLineStart();
        check(tb.caret() == 4, "Home 到行首：" + tb.caret());
        tb.moveLineEnd();
        check(tb.caret() == 7, "End 到行尾：" + tb.caret());
        tb.moveLeft();
        tb.moveLeft();
        tb.moveLeft();
        tb.moveLeft();
        tb.moveLineStart();
        check(tb.caret() == 0, "首行 Home：" + tb.caret());
        tb.moveLineEnd();
        check(tb.caret() == 3, "首行 End：" + tb.caret());
        tb.clear();
        check(tb.text().isEmpty() && tb.caret() == 0, "clear");

        // 终端会话（与核心后端的接口契约；用内存桩验证）
        final int[] openedCols = {0}, openedRows = {0}, resizedCols = {0}, resizedRows = {0};
        final int[] openedCount = {0};
        final boolean[] closed = {false};
        final java.util.ArrayList<String> written = new java.util.ArrayList<>();
        final TerminalBackend.Callback[] cbRef = new TerminalBackend.Callback[1];
        TerminalSession.BackendProvider provider = () -> new TerminalBackend() {
            @Override
            public void open(int cols, int rows, Callback cb) {
                openedCount[0]++;
                openedCols[0] = cols;
                openedRows[0] = rows;
                cbRef[0] = cb;
                cb.onState(STATE_CONNECTED, "已连接核心会话 1");
            }

            @Override
            public void write(byte[] data) {
                written.add(new String(data, java.nio.charset.StandardCharsets.UTF_8));
            }

            @Override
            public void resize(int cols, int rows) {
                resizedCols[0] = cols;
                resizedRows[0] = rows;
            }

            @Override
            public void close() {
                closed[0] = true;
            }

            @Override
            public String diagDump() { return ""; }
        };
        TerminalSession ts = new TerminalSession(provider, null);
        ts.ensureLayout(60, 20);
        check(openedCount[0] == 1, "后端只打开一次");
        check(openedCols[0] == 60 && openedRows[0] == 20,
                "会话以窗口尺寸打开: " + openedCols[0] + "x" + openedRows[0]);
        check(ts.emulator().getCols() == 60 && ts.emulator().getRows() == 20, "模拟器尺寸同步");
        check(ts.state() == TerminalBackend.STATE_CONNECTED, "状态=已连接");
        check(ts.title().contains("核心"), "标题显示已连接: " + ts.title());
        check(!ts.gotOutput(), "初始未收到输出");

        byte[] hello = "hello\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        cbRef[0].onOutput(hello, hello.length);
        check(ts.gotOutput(), "收到输出后标记");
        TerminalEmulator em = ts.emulator();
        char[] st = new char[60 * 20];
        short[] sf = new short[60 * 20], sbg = new short[60 * 20], sa = new short[60 * 20];
        int[] meta = new int[8];
        synchronized (em) { em.snapshot(0, st, sf, sbg, sa, meta); }
        check(new String(st, 0, 5).equals("hello"), "首行文本: " + new String(st, 0, 5));
        check(meta[0] == 0 && meta[1] == 1, "光标到下一行: " + meta[0] + "," + meta[1]);

        // 多行输出 → 产生回滚历史 → 双指滚轮按行回看 / 输入时回到底部
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 45; i++) many.append("line ").append(i).append("\r\n");
        byte[] mb = many.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        cbRef[0].onOutput(mb, mb.length);
        check(ts.historySize() >= 20, "回滚历史行数: " + ts.historySize());
        int hist = ts.historySize();
        check(ts.scrollByLines(5) && ts.scrollOffset() == 5, "向上滚 5 行: " + ts.scrollOffset());
        check(ts.scrollByLines(-100) && ts.scrollOffset() == 0, "滚到底部");
        ts.scrollByLines(4);
        check(ts.scrollOffset() == 4, "滚动到第 4 行");
        ts.write("abc");
        check(ts.scrollOffset() == 0, "输入后回到底部");
        check(written.contains("abc"), "写入到达后端: " + written);
        ts.arrow(0);
        ts.arrow(2);
        check(written.contains("\u001b[A") && written.contains("\u001b[D"), "方向键转义序列");
        check(ts.scrollByLines(99999) && ts.scrollOffset() == hist, "最多滚到历史顶部");

        // 文本选择用：按文档行号读回滚行 / 当前屏幕行
        char[] dl = new char[60];
        synchronized (em) {
            em.copyDocLine(0, 60, dl);
            check(new String(dl, 0, 5).equals("hello"), "文档首行=hello: " + new String(dl, 0, 8));
            check(em.docCharAt(0, 1) == 'e', "docCharAt(0,1)=e");
            int last = em.historySize() + em.getRows() - 1;
            em.copyDocLine(last, 60, dl);
            check(new String(dl, 0, 5).equals("     "), "屏幕末行空白: [" + new String(dl, 0, 5) + "]");
            em.copyDocLine(99999, 60, dl);
            check(new String(dl, 0, 5).equals("     "), "越界文档行补空格");
            check(em.docCharAt(-1, 0) == ' ' && em.docCharAt(0, -1) == ' ', "越界返回空格");
            // 文档行号与回滚偏移无关：historySize() 起就是屏幕第 0 行
            int hist2 = em.historySize();
            char[] row = new char[60];
            em.copyDocLine(hist2, 60, row);
            char[] snapRow = new char[60];
            char[] st2 = new char[60 * 24];
            short[] sf2 = new short[60 * 24], sb2 = new short[60 * 24], sa2 = new short[60 * 24];
            int[] meta2 = new int[8];
            em.snapshot(0, st2, sf2, sb2, sa2, meta2);
            System.arraycopy(st2, 0, snapRow, 0, 60);
            check(java.util.Arrays.equals(row, snapRow), "文档行 hist 与屏幕第 0 行一致");
        }

        // 窗口尺寸变化（键盘展开 / 收起）→ 模拟器与后端同步 resize
        ts.ensureLayout(80, 24);
        check(openedCount[0] == 1, "尺寸变化不重开会话");
        check(resizedCols[0] == 80 && resizedRows[0] == 24, "resize 转发后端: " + resizedCols[0] + "x" + resizedRows[0]);
        check(em.getCols() == 80 && em.getRows() == 24, "模拟器 resize");

        ts.close();
        check(closed[0], "关闭会话");

        // 连接失败：状态与标题
        TerminalSession bad = new TerminalSession(() -> new TerminalBackend() {
            @Override public void open(int c, int r, Callback cb) {
                cb.onState(STATE_ERROR, "核心尚未安装 Ubuntu 24.04 rootfs");
            }
            @Override public void write(byte[] d) {}
            @Override public void resize(int c, int r) {}
            @Override public void close() {}
            @Override public String diagDump() { return ""; }
        }, null);
        bad.ensureLayout(60, 20);
        check(bad.state() == TerminalBackend.STATE_ERROR, "错误状态");
        check(bad.statusMessage().contains("rootfs"), "错误原因可见: " + bad.statusMessage());
        check(bad.title().contains("未连接"), "错误标题: " + bad.title());

        // ---- 1.15：命令投递时机（.deb 安装）与会话结束后的自动重连 ----
        final java.util.ArrayList<String> log2 = new java.util.ArrayList<>();
        final java.util.ArrayList<TerminalBackend.Callback> cbs = new java.util.ArrayList<>();
        final java.util.ArrayList<TerminalBackend> backends = new java.util.ArrayList<>();
        final boolean[] oldClosed = {false};
        TerminalSession.BackendProvider prov2 = () -> new TerminalBackend() {
            final int my = backends.size();
            @Override public void open(int cols, int rows, Callback cb) {
                cbs.add(cb);
            }
            @Override public void write(byte[] data) {
                log2.add("w" + my + ":" + new String(data, java.nio.charset.StandardCharsets.UTF_8));
            }
            @Override public void resize(int c, int r) {}
            @Override public void close() {
                if (my == 0) oldClosed[0] = true;
            }
            @Override public String diagDump() { return ""; }
        };
        TerminalSession s2 = new TerminalSession(() -> {
            TerminalBackend b = prov2.create();
            backends.add(b);
            return b;
        }, null);
        s2.ensureLayout(80, 24);
        check(backends.size() == 1, "首次开会话只建一个后端");
        // 新会话还没出提示符：命令与按键都先攒着，不灌给还在启动的 init / bash
        s2.submit("apt install -y '/mnt/phone/Download/code_a.deb'");
        s2.write("l");
        check(log2.isEmpty(), "提示符前不写任何字节: " + log2);
        byte[] prompt = "root@auraasl:~# ".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        cbs.get(0).onState(TerminalBackend.STATE_CONNECTED, "已连接核心会话 1");
        cbs.get(0).onOutput(prompt, prompt.length);
        check(log2.size() == 2, "提示符后补发命令与按键: " + log2);
        check(log2.get(0).equals("w0:apt install -y '/mnt/phone/Download/code_a.deb'\r"),
                "新会话命令不带 Ctrl+C: " + log2.get(0));
        check(log2.get(1).equals("w0:l"), "提前敲的键按序补发: " + log2.get(1));

        // 活会话：先单独发 Ctrl+C 清残留，命令隔一小会儿再发（不能和 ^C 挤在同一批字节里，
        // 否则 tty 收到 ^C 冲刷输入队列会把命令吃掉一截——真机自动安装命令变 "pt install …"）
        log2.clear();
        s2.submit("echo hi");
        check(log2.size() == 1 && log2.get(0).equals("w0:\u0003"),
                "活会话先单独 Ctrl+C，命令延后: " + log2);
        try { Thread.sleep(TerminalSession.INTR_SETTLE_MS + 250); } catch (InterruptedException ignored) {}
        check(log2.size() == 2 && log2.get(1).equals("w0:echo hi\r"),
                "隔开后补发命令: " + log2);
        // 延时期间又有新提交：旧的延后命令作废，只发最新的
        log2.clear();
        s2.submit("first");
        s2.submit("second");
        try { Thread.sleep(TerminalSession.INTR_SETTLE_MS + 250); } catch (InterruptedException ignored) {}
        StringBuilder joined = new StringBuilder();
        for (String x : log2) joined.append('[').append(x).append(']');
        check(!joined.toString().contains("first\r"), "被新提交取代的旧命令不再发: " + joined);
        check(joined.toString().contains("[w0:second\r]"), "只发最新命令: " + joined);

        // 会话结束（exit / 出错）：重开新会话，等新提示符再送命令
        log2.clear();
        cbs.get(0).onState(TerminalBackend.STATE_CLOSED, "会话已结束");
        check(s2.isEnded(), "会话结束后 isEnded");
        s2.submit("apt install -y '/mnt/phone/Download/code_b.deb'");
        check(oldClosed[0], "旧后端被关闭");
        check(backends.size() == 2, "重开一个新会话: " + backends.size());
        check(log2.isEmpty(), "新会话提示符前不发命令: " + log2);
        cbs.get(1).onOutput(prompt, prompt.length);
        check(log2.size() == 1 && log2.get(0).equals("w1:apt install -y '/mnt/phone/Download/code_b.deb'\r"),
                "重开后在提示符送命令: " + log2);
        // 旧后端迟到的回调不能污染新会话
        cbs.get(0).onState(TerminalBackend.STATE_CLOSED, "会话已结束");
        check(!s2.isEnded(), "旧后端迟到回调被丢弃");

        // 用户敲键盘：会话已结束时先重开，按键等提示符再补发
        log2.clear();
        cbs.get(1).onState(TerminalBackend.STATE_CLOSED, "会话已结束");
        s2.restart("会话已结束，正在重新打开终端…");
        check(backends.size() == 3, "restart 新建会话: " + backends.size());
        s2.write("ls\r");
        check(log2.isEmpty(), "重开后提示符前按键排队: " + log2);
        cbs.get(2).onOutput(prompt, prompt.length);
        check(log2.size() == 1 && log2.get(0).equals("w2:ls\r"), "重开后按键补发: " + log2);
        s2.close();

        // 文本缓冲：打开文件时整段载入、光标回到开头
        TextBuffer ftb = new TextBuffer();
        ftb.setText("abc\ndef");
        check("abc\ndef".equals(ftb.text()) && ftb.caret() == 0, "setText 载入内容且光标归零");
        ftb.insert("X");
        check("Xabc\ndef".equals(ftb.text()) && ftb.caret() == 1, "载入后输入从开头插入");
        ftb.setText("");
        check(ftb.length() == 0 && ftb.caret() == 0, "setText 空串");

        // 核心文件接口行协议解析（与 core 的 GuestFiles 对应）
        GuestFileProto.ListResult lr = GuestFileProto.parseList(
                "OK\nd\tDesktop\t0\nf\tnotes.txt\t170\nf\tmy\\tfile.txt\t5\n");
        check(lr.error == null, "列目录成功: " + lr.error);
        check(lr.entries.size() == 3, "列目录 3 项: " + lr.entries.size());
        check(lr.entries.get(0).dir && "Desktop".equals(lr.entries.get(0).name), "目录项 Desktop");
        check(!lr.entries.get(1).dir && "notes.txt".equals(lr.entries.get(1).name)
                && lr.entries.get(1).size == 170, "文件项 notes.txt/170");
        check("my\tfile.txt".equals(lr.entries.get(2).name), "转义文件名还原: " + lr.entries.get(2).name);
        check(lr.entries.get(0).name.equals("Desktop"), "目录名");
        GuestFileProto.ListResult lrErr = GuestFileProto.parseList(
                "ERR\t核心尚未安装 Ubuntu 24.04 rootfs");
        check(lrErr.error != null && lrErr.error.contains("rootfs") && lrErr.entries.isEmpty(),
                "列目录错误透传: " + lrErr.error);
        check(GuestFileProto.parseList("OK\n").entries.isEmpty(), "空目录");
        check(GuestFileProto.parseList(null).error != null, "空响应报错");

        GuestFileProto.ReadResult rr = GuestFileProto.parseRead("OK\t5\tT\t0\nhello");
        check(rr.error == null && rr.text.equals("hello") && rr.size == 5
                && !rr.binary && !rr.truncated, "读文本成功");
        GuestFileProto.ReadResult rrT = GuestFileProto.parseRead("OK\t999\tT\t1\nhead");
        check(rrT.truncated && rrT.text.equals("head") && rrT.size == 999, "读文本截断标记");
        GuestFileProto.ReadResult rrB = GuestFileProto.parseRead("OK\t999\tB\t1\n");
        check(rrB.binary && rrB.text == null && rrB.truncated, "二进制文件不返回正文");
        GuestFileProto.ReadResult rrE = GuestFileProto.parseRead("ERR\t拒绝访问");
        check(rrE.error != null && rrE.error.contains("拒绝"), "读文件错误透传: " + rrE.error);

        GuestFileProto.WriteResult wr = GuestFileProto.parseWrite("OK\t76");
        check(wr.ok && wr.error == null && wr.size == 76, "保存成功 + 字节数");
        GuestFileProto.WriteResult wrE = GuestFileProto.parseWrite("ERR\t磁盘已满");
        check(!wrE.ok && wrE.error != null && wrE.error.contains("磁盘"), "保存错误透传: " + wrE.error);

        // 内嵌浏览器：地址归一化
        check("https://example.com".equals(BrowserUrl.normalize("example.com")), "URL 自动补 https");
        check("http://example.com/a".equals(BrowserUrl.normalize(" http://example.com/a ")), "URL 保留 http");
        check("https://cn.bing.com/search?q=hello%20world".equals(BrowserUrl.normalize("hello world")),
                "空格当搜索: " + BrowserUrl.normalize("hello world"));
        check("https://cn.bing.com/search?q=auraasl".equals(BrowserUrl.normalize("auraasl")),
                "无点号当搜索: " + BrowserUrl.normalize("auraasl"));
        check("https://aura.internal/rules".equals(BrowserUrl.normalize("https://aura.internal/rules")),
                "内置页 URL 保留");
        check(BrowserUrl.normalize("   ") == null, "空地址返回 null");
        check(BrowserUrl.normalize("a+b&c").contains("a%2Bb%26c"), "搜索参数转义: " + BrowserUrl.normalize("a+b&c"));

        // 内嵌浏览器：电脑网页模式（1.8）—— 默认手机 UA 换成桌面 Chrome UA，保留内核 Chrome 版本
        String androidUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP2A; wv) AppleWebKit/537.36"
                + " (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.39 Mobile Safari/537.36";
        String desktopUa = BrowserDesktopMode.desktopUserAgent(androidUa);
        check(desktopUa.startsWith("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36"), "桌面 UA 头部: " + desktopUa);
        check(desktopUa.contains("Chrome/131.0.6778.39"), "桌面 UA 沿用内核 Chrome 版本: " + desktopUa);
        check(desktopUa.endsWith("Safari/537.36") && !desktopUa.contains(" Mobile "), "桌面 UA 无 Mobile 标记");
        check(!desktopUa.contains("Android") && !desktopUa.contains("wv"), "桌面 UA 无 Android / wv 标记");
        check(BrowserDesktopMode.desktopUserAgent(null).contains("Chrome/120.0.0.0"), "空 UA 用回退版本");
        check(BrowserDesktopMode.desktopUserAgent("Mozilla/5.0 (Linux; Android 14)").contains("Chrome/120.0.0.0"),
                "解析不到 Chrome 版本用回退");
        check(BrowserDesktopMode.desktopUserAgent("Chrome/").contains("Chrome/120.0.0.0"), "Chrome/ 空版本用回退");
        check(BrowserDesktopMode.DESKTOP_JS.contains("userAgentData") && BrowserDesktopMode.DESKTOP_JS.contains("mobile"),
                "桌面 JS 修正 userAgentData.mobile");

        // 内嵌浏览器：Chrome 顶栏几何（标签栏 / 工具栏 / 菜单）
        float[] widthsDp = {360f, 420f, 700f, 1000f};
        int[] tabCounts = {1, 2, 4, 6};
        for (float wdp : widthsDp) {
            for (int tc : tabCounts) {
                for (int compact = 0; compact <= 1; compact++) {
                    BrowserChromeLayout layout = new BrowserChromeLayout();
                    float d = 3f;
                    float w = wdp * d;
                    layout.compute(w, d, tc, compact == 1, true);
                    String tag = "顶栏 " + wdp + "dp/" + tc + "标签" + (compact == 1 ? "/紧凑" : "");
                    check(layout.totalH > 0 && layout.totalH < 80f * d, tag + ": 总高合理 " + layout.totalH);
                    check(layout.tabStripH > 0 && layout.toolbarH > 0, tag + ": 两行高>0");
                    float stripH = layout.tabStripH;
                    float toolbarTop = layout.tabStripH, toolbarBottom = layout.totalH;
                    // 标签/新建/窗口按钮都在标签栏内且不重叠
                    for (int i = 0; i < tc; i++) {
                        BrowserChromeLayout.R r = layout.tabs[i];
                        check(r.l >= 0 && r.r <= w && r.t >= 0 && r.b <= stripH + 0.01f, tag + ": 标签在栏内 " + i);
                        check(r.r > r.l, tag + ": 标签宽>0 " + i);
                        if (i > 0) check(r.l >= layout.tabs[i - 1].r - 0.01f, tag + ": 标签不重叠 " + i);
                    }
                    check(layout.addTab.l >= 0 && layout.addTab.r <= layout.minBtn.l + 0.01f,
                            tag + ": 新建按钮在窗口按钮左侧");
                    for (int i = 0; i < tc; i++) {
                        check(layout.addTab.l >= layout.tabs[i].r - 0.01f, tag + ": 新建按钮不压标签 " + i);
                    }
                    check(layout.minBtn.r <= layout.maxBtn.l + 0.01f
                            && layout.maxBtn.r <= layout.closeBtn.l + 0.01f
                            && layout.closeBtn.r <= w + 0.01f, tag + ": 窗口三键不重叠且在窗口内");
                    // 工具栏：前进后退刷新、地址栏、扩展、菜单
                    check(layout.backBtn.r <= layout.fwdBtn.l + 0.01f
                            && layout.fwdBtn.r <= layout.reloadBtn.l + 0.01f, tag + ": 导航三键不重叠");
                    check(layout.address.l > layout.reloadBtn.r && layout.address.r < layout.extBtn.l,
                            tag + ": 地址栏在导航键与右侧图标之间");
                    check(layout.address.r > layout.address.l + 60f * d, tag + ": 地址栏宽度足够");
                    check(layout.extBtn.r <= layout.menuBtn.l + 0.01f && layout.menuBtn.r <= w + 0.01f,
                            tag + ": 扩展/菜单按钮在窗口内");
                    check(layout.menuBtn.l >= layout.address.r, tag + ": 菜单按钮不压地址栏");
                    for (int i = 0; i < BrowserChromeLayout.MENU_ITEMS.length; i++) {
                        BrowserChromeLayout.R m = layout.menuItems[i];
                        check(m.l >= 0 && m.r <= w && m.r > m.l, tag + ": 菜单项在窗口内 " + i);
                        if (i > 0) check(m.t >= layout.menuItems[i - 1].b - 0.01f, tag + ": 菜单项不重叠 " + i);
                    }
                    // 命中测试
                    if (tc > 0) {
                        BrowserChromeLayout.R r0 = layout.tabs[0];
                        check(layout.tabAt(r0.l + 2f * d, (r0.t + r0.b) / 2f) == 0, tag + ": 标签命中");
                        check(layout.tabCloseAt(layout.tabClose[0].l + 1f, layout.tabClose[0].t + 1f) == 0,
                                tag + ": 关闭按钮命中");
                    }
                    check(layout.menuAt(layout.menuItems[2].l + 4f, layout.menuItems[2].t + 4f) == 2,
                            tag + ": 菜单命中");
                    check(layout.address.has(layout.address.l + 2f, layout.address.t + 2f), tag + ": 地址栏命中");
                }
            }
        }
        // 紧凑模式总高明显更小（给键盘上方留出页面区）
        BrowserChromeLayout normal = new BrowserChromeLayout();
        normal.compute(700f * 3f, 3f, 2, false, false);
        BrowserChromeLayout small = new BrowserChromeLayout();
        small.compute(700f * 3f, 3f, 2, true, false);
        check(small.totalH < normal.totalH - 8f * 3f, "紧凑顶栏更矮: " + small.totalH + " < " + normal.totalH);

        // .deb 架构检测（桌面 1.14）：文件名 → 架构，arm64 系统上的 amd64 包判为不兼容
        check("amd64".equals(DebPackage.archFromName("code_1.151.1-1797643246_amd64.deb")), "文件名取 amd64");
        check("arm64".equals(DebPackage.archFromName("code_1.151.1_arm64.deb")), "文件名取 arm64");
        check("all".equals(DebPackage.archFromName("fonts-noto_all.deb")), "架构无关包 all");
        check(DebPackage.archFromName("code_1.151.1_arm64.deb.part") == null, ".part 不算 deb");
        check(DebPackage.archFromName("something.deb") == null, "没有下划线架构后缀返回 null");
        check(DebPackage.archFromName(null) == null, "null 文件名");
        check("amd64".equals(DebPackage.normalizeArch("x86_64")) && "arm64".equals(DebPackage.normalizeArch("aarch64")),
                "归一 x86_64→amd64 / aarch64→arm64");
        check("arm64".equals(DebPackage.hostArch()) || "amd64".equals(DebPackage.hostArch()),
                "宿主架构可识别: " + DebPackage.hostArch());
        check(DebPackage.isForeign("amd64", "arm64"), "amd64 包在 arm64 上不兼容");
        check(!DebPackage.isForeign("arm64", "arm64"), "arm64 包在 arm64 上兼容");
        check(!DebPackage.isForeign("all", "arm64"), "all 包永远兼容");
        check(!DebPackage.isForeign(null, "arm64"), "未知架构不拦截");
        check(DebPackage.arm64Url("code_1.151.1-1797643246_amd64.deb")
                .equals("https://code.visualstudio.com/sha/download?build=stable&os=linux-deb-arm64"), "VS Code arm64 下载地址");
        check(DebPackage.arm64Url("other_amd64.deb") == null, "未知软件不给下载地址");
        check("263 MB".equals(DebPackage.formatSize(263L * 1024 * 1024)), "体积 263 MB: " + DebPackage.formatSize(263L * 1024 * 1024));
        check("1.2 GB".equals(DebPackage.formatSize((long) (1.2 * 1024 * 1024 * 1024))), "体积 1.2 GB");
        check("512 B".equals(DebPackage.formatSize(512)), "体积 512 B");
        check("1.5 KB".equals(DebPackage.formatSize(1536)), "体积 1.5 KB");
        // Ctrl+V 剪贴板文本换行归一
        check("a\nb".equals(ClipboardText.forEditor("a\r\nb")), "编辑器 CRLF→LF");
        check("a\nb".equals(ClipboardText.forEditor("a\rb")), "编辑器 CR→LF");
        check("a\rb".equals(ClipboardText.forTerminal("a\r\nb")), "终端 CRLF→CR");
        check("a\rb".equals(ClipboardText.forTerminal("a\nb")), "终端 LF→CR");
        check("echo 粘贴".equals(ClipboardText.forTerminal("echo 粘贴")), "单行中文不变");
        check("".equals(ClipboardText.forEditor(null)) && "".equals(ClipboardText.forTerminal(null)), "null 视为空");
        check(ClipboardText.isEmpty(null) && ClipboardText.isEmpty("") && !ClipboardText.isEmpty(" "), "空判断");

        // .deb 安装命令：无人值守（预置 VS Code 不加微软源 + noninteractive + 先续完半装 + 单引号转义）
        String cmd = DeskWindows.debInstallCommand("/mnt/phone/Download/it's code_arm64.deb");
        check(cmd.contains("code code/add-microsoft-repo boolean false"), "预置不加微软源: " + cmd);
        check(cmd.contains("debconf-set-selections"), "用 debconf-set-selections 预置");
        check(cmd.contains("DEBIAN_FRONTEND=noninteractive dpkg --configure -a"), "先续完半装且非交互");
        check(cmd.contains("DEBIAN_FRONTEND=noninteractive apt install -y"), "安装走非交互");
        check(cmd.contains("'/mnt/phone/Download/it'\\''s code_arm64.deb'"), "路径单引号转义正确: " + cmd);
        check(!cmd.contains("\n"), "命令是单行，可直接交给终端");
        check(DeskWindows.debInstallCommand("/a/b.deb").startsWith("echo "), "以预置答案开头");
        // 自检自愈：装完缺 nls.messages.json 就自动 --reinstall，完整时给确认提示
        check(cmd.contains("[ ! -s /usr/share/code/resources/app/out/nls.messages.json ]"), "缺 nls 文件会自检");
        check(cmd.contains("apt install --reinstall -y '/mnt/phone/Download/it'\\''s code_arm64.deb'"), "自动重装补全");
        check(cmd.contains("VS Code 文件完整"), "完整时给确认提示");
        check(cmd.contains("df -h"), "仍缺失时提示看磁盘空间");

        // ---- 1.23：不再 dpkg -i，改成按安装包清单比大小 + 只补缺失字节 + 先腾空间 ----
        String script = DeskWindows.debInstallScript();
        check(script.startsWith("#!/bin/bash"), "安装脚本带 shebang");
        check(script.contains("dpkg-deb -c \"$DEB\""), "用安装包自己的文件清单");
        check(!script.contains("dpkg -i \"$DEB\""), "不再整包 dpkg -i（每个文件要 .dpkg-new 双倍空间）");
        check(!script.contains("apt install -y"), "不再走 apt install（会先复制 226MB 缓存）");
        check(script.contains("dpkg-deb --fsys-tarfile \"$DEB\""), "缺失文件从同一个 deb 流式提取");
        check(script.contains("tar -x -C / -T /tmp/auraasl-missing"), "只解清单里缺的 / 大小不对的文件");
        check(script.contains("find $SCAN -type f -printf '%s %p\\n'"), "按磁盘文件大小和包清单逐项比对");
        check(script.contains("df -Pk \"$d\""), "按安装目录所在分区算可用空间");
        check(script.contains("copilot-sdk-linux-arm64"), "空间不够时删 Copilot 运行时腾 200MB");
        check(script.contains("LICENSES.chromium.html"), "先删许可文件等可选大块");
        check(script.contains("bin/code-tunnel"), "再删远程隧道小程序");
        check(script.contains("prune_locales"), "再删非英文语言包");
        check(script.contains("/var/cache/apt/archives/*.deb"), "先清 apt 缓存里的旧 deb");
        check(script.contains("空间不够：补齐还需要约"), "空间仍不够时明确说还差多少");
        check(script.contains("VS Code 文件完整，可以启动了"), "完整时给确认提示");
        check(script.contains("启动命令：code（自动走 aura-gui"), "启动命令指向 aura-gui 图形启动器");
        // ---- 1.25：/usr/local/bin/code 包装：无 DISPLAY 自动转 aura-gui；查帮助/版本照常走 CLI ----
        check(script.contains("/usr/local/bin/code"), "创建 /usr/local/bin/code 包装");
        check(script.contains("exec /usr/local/bin/aura-gui code \"$@\""), "无 DISPLAY 时转 aura-gui code");
        check(script.contains("--help|-v|--version"), "帮助/版本查询不走图形启动");
        check(script.contains("printf '[AuraASL] %s\\n' \"$*\""), "脚本内换行转义为真实 \\n");
        check(!script.contains("\\n\"\"\""), "脚本没有残留 Java 转义");
        check(script.contains("du -sh \"$APP\" /var/cache/apt /var/lib/apt/lists"), "仍缺失时打印占用诊断");
        // ---- 1.24：/usr/bin/code 必须写相对链接（绝对符号链接在 AuraASL 里按真实根解析不到） ----
        check(script.contains("ln -sfn ../share/code/bin/code /usr/bin/code"), "/usr/bin/code 写相对符号链接");
        check(!script.contains("ln -sf \"$APP/bin/code\" /usr/bin/code"), "不再写绝对路径符号链接");
        check(DeskWindows.debScriptCommand("/mnt/phone/Download/it's code_arm64.deb")
                        .equals("bash '/root/.auraasl-install-code.sh' '/mnt/phone/Download/it'\\''s code_arm64.deb'"),
                "脚本命令路径单引号转义正确");

        // ---- 1.19：卡住自动诊断（提示符识别 / 现场裁剪 / 只报一次 / 回提示符即解除） ----
        check(TerminalSession.looksLikePrompt("root@auraasl:~# "), "识别 root 提示符");
        check(TerminalSession.looksLikePrompt("auraasl@auraasl-phone:~$ "), "识别普通用户提示符");
        check(!TerminalSession.looksLikePrompt("Progress: [ 60%] [########]"), "进度条不算提示符");
        check(!TerminalSession.looksLikePrompt("Add Microsoft apt repository for Visual Studio Code? [yes/no]"), "提问行不算提示符");
        check(!TerminalSession.looksLikePrompt(""), "空行不算提示符");
        check(!TerminalSession.looksLikePrompt(null), "null 不算提示符");
        String diag = StallDiag.format(" 9200.001 I 现场：共 5 个访客任务\n 9200.002 I 现场：pid=3833 gpg S/pipe_read\n", 20);
        check(diag.contains("终端 20 秒没有新输出"), "诊断头部带秒数: " + diag);
        check(diag.contains("现场：pid=3833 gpg"), "诊断带核心现场");
        check(diag.contains("Ctrl+C"), "诊断给操作提示");
        check(StallDiag.format("", 20).contains("没有返回日志"), "空现场有兜底说明");
        check("abc".equals(StallDiag.tail("abc", 10)), "短日志原样");
        StringBuilder bigLog = new StringBuilder();
        for (int i = 0; i < 200; i++) bigLog.append("  line ").append(i).append(" 现场：内容\n");
        String cut = StallDiag.tail(bigLog.toString(), 400);
        check(cut.length() <= 400 && cut.trim().startsWith("line "), "长日志按整行裁尾: " + cut.length());

        TerminalBackend quietBackend = new TerminalBackend() {
            @Override public void open(int c, int r, Callback cb) {}
            @Override public void write(byte[] d) {}
            @Override public void resize(int c, int r) {}
            @Override public void close() {}
            @Override public String diagDump() { return "现场：demo"; }
        };
        TerminalSession stallS = new TerminalSession(() -> quietBackend, null);
        stallS.ensureLayout(80, 24);
        stallS.submit("apt install -y /mnt/phone/Download/code_arm64.deb");
        stallS.feedNotice("root@auraasl:~# apt install -y /mnt/phone/Download/code_arm64.deb\r\n");
        stallS.feedNotice("Progress: [ 60%] [################            ]");
        long t0 = System.currentTimeMillis();
        check(!stallS.checkInstallStall(t0 + 1000), "刚开始不算卡住");
        check(stallS.checkInstallStall(t0 + 30000), "静默 20 秒判定卡住");
        check(!stallS.checkInstallStall(t0 + 60000), "同一次投递只报一次");
        check("现场：demo".equals(stallS.captureDiagnostic()), "能取回核心现场");
        String beforeDiag = stallS.emulator().lastNonEmptyLine();
        stallS.showDiagnostic("现场：demo");
        check(!beforeDiag.equals(stallS.emulator().lastNonEmptyLine()), "诊断已经打到终端屏幕上");

        TerminalSession promptS = new TerminalSession(() -> quietBackend, null);
        promptS.ensureLayout(80, 24);
        promptS.submit("true");
        promptS.feedNotice("root@auraasl:~# ");
        check(!promptS.checkInstallStall(System.currentTimeMillis() + 30000), "已回到提示符不算卡住");

        // 1.21/1.22：解包大包（末行 Unpacking code (…)）时静默很久也不算卡住，避免误报诱导用户 Ctrl+C 造成半装
        check(TerminalSession.looksLikeUnpacking("Unpacking code (1.151.1-1797642995) ..."), "识别 Unpacking 行");
        check(TerminalSession.looksLikeUnpacking("Preparing to unpack .../code_arm64.deb ..."), "识别 Preparing to unpack 行");
        check(!TerminalSession.looksLikeUnpacking("Progress: [ 60%] [####        ]"), "进度条不算 Unpacking");
        check(!TerminalSession.looksLikeUnpacking("root@auraasl:~# "), "提示符不算 Unpacking");
        TerminalSession unpackS = new TerminalSession(() -> quietBackend, null);
        unpackS.ensureLayout(80, 24);
        unpackS.submit("apt install -y /mnt/phone/Download/code_arm64.deb");
        unpackS.feedNotice("root@auraasl:~# apt install -y /mnt/phone/Download/code_arm64.deb\r\n");
        unpackS.feedNotice("Unpacking code (1.151.1-1797642995) ...\r\n");
        long u0 = System.currentTimeMillis();
        check(!unpackS.checkInstallStall(u0 + 30000), "解包期间 30 秒静默不报警");
        check(!unpackS.checkInstallStall(u0 + TerminalSession.UNPACK_QUIET_MS - 1000), "解包期间接近 5 分钟仍不报警");
        check(unpackS.checkInstallStall(u0 + TerminalSession.UNPACK_QUIET_MS + 1000), "解包超过 5 分钟才报警");
        String diagBlock = StallDiag.format("现场：x", TerminalSession.UNPACK_QUIET_MS / 1000);
        check(diagBlock.contains((TerminalSession.UNPACK_QUIET_MS / 1000) + " 秒"), "提示里写实际秒数: " + diagBlock.substring(0, 60));

        // 伪装成 arm64 手机的流程（预览机同样用它截图）
        DebPackage.overrideHostArchForPreview("arm64");
        check("arm64".equals(DebPackage.hostArch()), "覆盖宿主架构 arm64");
        check(DebPackage.isForeign("amd64", DebPackage.hostArch()), "arm64 手机上 amd64 包不兼容");
        check(!DebPackage.isForeign("arm64", DebPackage.hostArch()), "arm64 手机上 arm64 包兼容");
        DebPackage.overrideHostArchForPreview(null);

        if (fails == 0) System.out.println("DesktopCoreTest OK（键盘几何 / 文本缓冲 / 终端会话 / 文件协议 / 内嵌浏览器顶栏与地址 / 电脑网页 UA / .deb 架构检测 / 卡住自动诊断）");
        else System.out.println("DesktopCoreTest FAILED: " + fails);
        if (fails > 0) System.exit(1);
    }
}
