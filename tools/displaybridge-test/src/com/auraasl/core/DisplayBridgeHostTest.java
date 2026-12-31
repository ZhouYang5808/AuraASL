package com.auraasl.core;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/** 显示桥宿主单测：真实 TCP 回环 + 真实行协议 + 假 IAuraDisplay，验证核心 ↔ 客户程序全链路 */
public final class DisplayBridgeHostTest {
    static int fails;

    static void check(boolean ok, String msg) {
        if (!ok) {
            fails++;
            System.out.println("FAIL: " + msg);
        }
    }

    static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    static final class FakeDisplay implements IAuraDisplay {
        int next = 100;
        final ArrayList<String> created = new ArrayList<>();
        final ArrayList<String> closed = new ArrayList<>();
        final Map<Integer, IAuraInputCallback> cbs = new HashMap<>();
        final Map<Integer, String> titles = new HashMap<>();
        final Map<Integer, String> texts = new HashMap<>();
        final Map<Integer, int[]> pixels = new HashMap<>();
        final ArrayList<String> rects = new ArrayList<>();
        final Map<Integer, Integer> kinds = new HashMap<>();
        int closeAllCount;

        @Override public int createWindow(String client, String title, int w, int h, int kind, IAuraInputCallback input) {
            int id = next++;
            created.add(client + "|" + title + "|" + w + "x" + h + "|kind" + kind);
            cbs.put(id, input);
            kinds.put(id, kind);
            return id;
        }

        @Override public void setTitle(int id, String title) { titles.put(id, title); }

        @Override public void setText(int id, String text) { texts.put(id, text); }

        @Override public void setPixels(int id, int w, int h, byte[] rgba) { pixels.put(id, new int[]{w, h, rgba.length}); }

        @Override public void setPixelsRect(int id, int x, int y, int w, int h, byte[] rgba) {
            rects.add(id + "|" + x + "," + y + "|" + w + "x" + h + "|" + rgba.length);
        }

        @Override public void closeWindow(int id) { closed.add(String.valueOf(id)); cbs.remove(id); }

        @Override public void closeAll() { closeAllCount++; }
    }

    static final class Client {
        final Socket s;
        final BufferedReader in;
        final OutputStream out;

        Client(int port) throws Exception {
            s = new Socket("127.0.0.1", port);
            s.setSoTimeout(3000);
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            out = s.getOutputStream();
        }

        void send(String line) throws Exception {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        String read() throws Exception {
            String l = in.readLine();
            return l == null ? "<EOF>" : l;
        }

        String cmd(String line) throws Exception {
            send(line);
            return read();
        }

        void close() throws Exception { s.close(); }
    }

    public static void main(String[] a) throws Exception {
        // 1) 桌面未注册：应报错而不是挂住
        DisplayBridge bare = new DisplayBridge();
        bare.start();
        Client c0 = new Client(bare.port());
        check(c0.cmd("HELLO test").equals("OK aura-display 1"), "HELLO 握手");
        String r0 = c0.cmd("CREATE TEXT 10 3 无桌面");
        check(r0.startsWith("ERR"), "未注册桌面时 CREATE 应报错：" + r0);
        c0.close();
        bare.shutdown();

        // 2) 完整链路
        DisplayBridge bridge = new DisplayBridge();
        bridge.start();
        int port = bridge.port();
        check(port > 0, "端口 > 0");
        FakeDisplay fd = new FakeDisplay();
        bridge.registerDisplay(fd);
        check(bridge.getDisplay() == fd, "getDisplay 返回注册的显示服务");

        Client c = new Client(port);
        check(c.cmd("HELLO aura-cli").equals("OK aura-display 1"), "HELLO");
        check(c.cmd("PING").equals("PONG"), "PING/PONG");
        check(c.cmd("BOGUS").startsWith("ERR"), "未知命令报错");

        String r = c.cmd("CREATE TEXT 40 8 我的 窗口 标题");
        check(r.matches("OK \\d+"), "CREATE TEXT 应答：" + r);
        int id1 = Integer.parseInt(r.substring(3));
        check(fd.created.get(0).equals("aura-cli|我的 窗口 标题|40x8|kind0"), "createWindow 参数：" + fd.created.get(0));
        check(fd.kinds.get(id1) == 0, "TEXT kind");

        String text = "hello\n世界 · AuraASL";
        check(c.cmd("TEXT " + id1 + " " + b64(text)).equals("OK"), "TEXT 应答");
        check(text.equals(fd.texts.get(id1)), "setText 内容一致");
        check(c.cmd("TEXT " + id1 + " !!!not-base64!!!").startsWith("ERR"), "非法 base64 报错");

        check(c.cmd("TITLE " + id1 + " 新 标题 name").equals("OK"), "TITLE 应答");
        check("新 标题 name".equals(fd.titles.get(id1)), "setTitle 内容");

        byte[] px = new byte[2 * 2 * 4];
        for (int i = 0; i < px.length; i++) px[i] = (byte) i;
        String P = Base64.getEncoder().encodeToString(px);
        check(c.cmd("PIXELS " + id1 + " 2 2 " + P).equals("OK"), "PIXELS 应答");
        int[] pi = fd.pixels.get(id1);
        check(pi != null && pi[0] == 2 && pi[1] == 2 && pi[2] == 16, "像素帧尺寸与长度");
        check(c.cmd("PIXELS " + id1 + " 2 2 " + b64("x")).startsWith("ERR"), "像素长度不符报错");
        check(c.cmd("CREATE PIXELS 99999 99999 big").startsWith("ERR"), "超大像素窗口报错");
        check(c.cmd("CREATE NOPE 1 1 t").startsWith("ERR"), "未知窗口类型报错");
        check(c.cmd("CREATE TEXT 0 1 t").startsWith("ERR"), "非法列数报错");

        // 另一个连接不能操作别人的窗口
        Client other = new Client(port);
        check(other.cmd("TEXT " + id1 + " " + b64("hack")).startsWith("ERR"), "跨连接操作被拒绝");
        check(other.cmd("CLOSE " + id1).startsWith("ERR"), "跨连接关闭被拒绝");
        other.close();

        // 桌面回调 → 客户程序异步事件
        IAuraInputCallback cb = fd.cbs.get(id1);
        cb.onInput(id1, IAuraInputCallback.INPUT_POINTER_DOWN, 3, 4, "a");
        String ev = c.read();
        check(ev.equals("INPUT " + id1 + " 0 3 4 " + b64("a")), "指针事件转发：" + ev);
        cb.onInput(id1, IAuraInputCallback.INPUT_KEY, 0, 0, "Enter");
        ev = c.read();
        check(ev.equals("INPUT " + id1 + " 3 0 0 " + b64("Enter")), "按键事件转发：" + ev);
        cb.onClosed(id1);
        ev = c.read();
        check(ev.equals("CLOSED " + id1), "关闭事件转发：" + ev);
        String gone = c.cmd("TEXT " + id1 + " " + b64("x"));
        check(gone.startsWith("ERR"), "已关闭窗口不可再更新：" + gone);

        // 客户端主动 CLOSE
        r = c.cmd("CREATE PIXELS 800 600 code");
        int id2 = Integer.parseInt(r.substring(3));
        check(fd.created.get(1).equals("aura-cli|code|800x600|kind1"), "PIXELS kind 参数：" + fd.created.get(1));
        check(c.cmd("CLOSE " + id2).equals("OK"), "CLOSE 应答");
        check(fd.closed.contains(String.valueOf(id2)), "桌面收到 closeWindow");
        check(c.cmd("CLOSE " + id2).startsWith("ERR"), "重复 CLOSE 报错");

        // 1.35 局部更新 PIXELRECT：必须先在像素窗口上 PIXELS 建帧，再按矩形更新
        r = c.cmd("CREATE PIXELS 4 3 rect");
        check(r.matches("OK \\d+"), "CREATE PIXELS(局部更新用例)：");
        int idP = Integer.parseInt(r.substring(3));
        byte[] full = new byte[4 * 3 * 4];
        for (int i = 0; i < full.length; i++) full[i] = (byte) i;
        check(c.cmd("PIXELS " + idP + " 4 3 " + Base64.getEncoder().encodeToString(full)).equals("OK"), "PIXELS 整帧");
        byte[] block = new byte[2 * 2 * 4];
        for (int i = 0; i < block.length; i++) block[i] = (byte) (0xF0 + i);
        check(c.cmd("PIXELRECT " + idP + " 1 1 2 2 " + Base64.getEncoder().encodeToString(block)).equals("OK"), "PIXELRECT 应答");
        check(!fd.rects.isEmpty() && fd.rects.get(fd.rects.size() - 1).equals(idP + "|1,1|2x2|16"), "PIXELRECT 参数：" + fd.rects);
        check(c.cmd("PIXELRECT " + idP + " 3 0 2 1 " + Base64.getEncoder().encodeToString(new byte[8])).startsWith("ERR"), "局部块越界报错");
        check(c.cmd("PIXELRECT " + idP + " -1 0 1 1 " + Base64.getEncoder().encodeToString(new byte[4])).startsWith("ERR"), "负坐标报错");
        check(c.cmd("PIXELRECT " + idP + " 0 0 2 2 " + Base64.getEncoder().encodeToString(new byte[4])).startsWith("ERR"), "局部块长度不符报错");
        check(c.cmd("PIXELRECT " + idP + " 0 0 0 0 " + Base64.getEncoder().encodeToString(new byte[0])).startsWith("ERR"), "零尺寸块报错");
        check(c.cmd("PIXELRECT " + idP + " 0 0 512 257 " + Base64.getEncoder().encodeToString(new byte[4])).startsWith("ERR"), "超大局部块报错");
        Client otherR = new Client(port);
        check(otherR.cmd("PIXELRECT " + idP + " 0 0 1 1 " + Base64.getEncoder().encodeToString(new byte[4])).startsWith("ERR"), "跨连接局部更新被拒绝");
        otherR.close();
        check(c.cmd("CLOSE " + idP).equals("OK"), "关闭局部更新用例窗口");
        check(c.cmd("PIXELRECT " + idP + " 0 0 1 1 " + Base64.getEncoder().encodeToString(new byte[4])).startsWith("ERR"), "已关闭窗口不可局部更新");
        check(c.cmd("PIXELRECT " + id1 + " 0 0 1 1 " + Base64.getEncoder().encodeToString(new byte[4])).startsWith("ERR"), "文本窗口不接受 PIXELRECT");


        // 连接断开：核心清理它创建的窗口
        r = c.cmd("CREATE TEXT 20 4 bye");
        int id3 = Integer.parseInt(r.substring(3));
        c.close();
        long deadline = System.currentTimeMillis() + 2000;
        while (!fd.closed.contains(String.valueOf(id3)) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        check(fd.closed.contains(String.valueOf(id3)), "连接断开后关闭其窗口");

        // 桌面重连：旧显示服务的窗口从客户端清掉，新服务生效
        Client c2 = new Client(port);
        FakeDisplay fd2 = new FakeDisplay();
        r = c2.cmd("CREATE TEXT 10 2 old");
        // 注意 c2 在 fd 上创建（此时还是旧桌面），随后重连应被清掉
        int idOld = Integer.parseInt(r.substring(3));
        bridge.registerDisplay(fd2);
        check(fd.closeAllCount >= 1, "重连时旧桌面 closeAll");
        String e = c2.read();
        check(e.equals("CLOSED " + idOld), "重连时旧窗口向客户端发 CLOSED：" + e);
        r = c2.cmd("CREATE TEXT 10 2 new");
        int idNew = Integer.parseInt(r.substring(3));
        check(fd2.created.size() == 1 && fd2.created.get(0).endsWith("|10x2|kind0"), "新桌面接管创建");
        c2.close();
        deadline = System.currentTimeMillis() + 2000;
        while (!fd2.closed.contains(String.valueOf(idNew)) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        check(fd2.closed.contains(String.valueOf(idNew)), "新桌面连接断开清理窗口");

        bridge.shutdown();
        boolean refused = false;
        try {
            new Socket("127.0.0.1", port).close();
        } catch (Exception ex) {
            refused = true;
        }
        check(refused, "shutdown 后端口关闭");

        if (fails == 0) System.out.println("DisplayBridgeHostTest: all passed");
        else {
            System.out.println("DisplayBridgeHostTest: " + fails + " failed");
            System.exit(1);
        }
    }
}
