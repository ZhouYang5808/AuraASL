package com.auraasl.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * AuraASL 显示服务中转（核心侧，1.34）：
 *  - 桌面 App 通过 {@link IAuraCore#registerDisplay} 把本地渲染的 IAuraDisplay binder 交给核心；
 *  - 核心在 127.0.0.1 起一个本地 TCP 窗口协议服务，rootfs 里的客户程序（如将来接入的
 *    VS Code 适配器 / 任意脚本）用简单的文本行协议创建窗口、推送文本网格或 RGBA 像素帧、
 *    接收桌面转发的指针 / 按键事件。
 *
 * 协议（UTF-8，每行一条，\n 结尾；base64 均为标准编码）：
 *   客户端 → 核心：
 *     HELLO [name]                          → OK aura-display 1
 *     PING                                  → PONG
 *     CREATE TEXT <cols> <rows> <title...>  → OK <id>
 *     CREATE PIXELS <w> <h> <title...>      → OK <id>      （w/h 为客户像素尺寸）
 *     TITLE <id> <title...>                 → OK
 *     TEXT <id> <base64(utf8)>              → OK
 *     PIXELS <id> <w> <h> <base64(rgba)>    → OK          （长度须为 w*h*4，RGBA 字节序）
 *     PIXELRECT <id> <x> <y> <w> <h> <base64(rgba)> → OK  （1.35 局部更新：只改已有帧的一块，
 *                                                          须先 PIXELS 建帧；单块原始数据上限 128KB 像素）
 *     CLOSE <id>                            → OK
 *   核心 → 客户端（异步事件，可能夹在应答之间）：
 *     INPUT <id> <type> <x> <y> <base64(text)>
 *     CLOSED <id>
 *   失败应答：ERR <message>
 *
 * 说明：该桥不依赖 Android API，可在宿主 JVM 上直接跑协议单测。
 */
public final class DisplayBridge {
    public static final int PROTOCOL_VERSION = 1;
    private static final int MAX_LINE = 12 * 1024 * 1024;      // 单行上限（约 8 MB 原始像素）
    private static final long MAX_PIXELS = 2_000_000L;         // 单帧像素数上限
    private static final long MAX_RECT_PIXELS = 131_072L;      // 单次局部更新像素数上限（512KB 原始数据，Binder 事务安全）
    private static final int MAX_TEXT = 1024 * 1024;           // 文本窗口最大字符数

    private final Object lock = new Object();
    private final Map<Integer, ClientConn> owners = new HashMap<>();
    private IAuraDisplay display;
    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running;

    /** 启动本地窗口协议服务（端口由系统分配，读 {@link #port()}） */
    public void start() throws IOException {
        if (running) return;
        ServerSocket ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        synchronized (lock) {
            server = ss;
            running = true;
        }
        acceptThread = new Thread(() -> acceptLoop(ss), "auraasl-display");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public int port() {
        ServerSocket ss = server;
        return ss == null ? 0 : ss.getLocalPort();
    }

    /**
     * 桌面注册显示服务。若之前注册过另一个桌面实例，先把旧窗口从所有客户端清掉
     * （旧桌面进程已死，无法再显示它们）。
     */
    public void registerDisplay(IAuraDisplay d) {
        IAuraDisplay old;
        // 旧桌面留下的窗口：从归属表移除，并先告诉客户端这些窗口已关闭（否则客户端会一直等）
        ArrayList<ClientConn> notifyConns = new ArrayList<>();
        ArrayList<Integer> notifyIds = new ArrayList<>();
        synchronized (lock) {
            if (display == d) return;
            old = display;
            display = d;
            if (old != null) {
                for (Map.Entry<Integer, ClientConn> e : new ArrayList<>(owners.entrySet())) {
                    owners.remove(e.getKey());
                    ClientConn c = e.getValue();
                    if (c != null) {
                        c.removeWindow(e.getKey());
                        notifyConns.add(c);
                        notifyIds.add(e.getKey());
                    }
                }
            }
        }
        for (int i = 0; i < notifyConns.size(); i++) {
            notifyConns.get(i).sendLine("CLOSED " + notifyIds.get(i));
        }
        if (old != null) {
            try {
                old.closeAll();
            } catch (Throwable ignored) {
            }
        }
    }

    public IAuraDisplay getDisplay() {
        synchronized (lock) {
            return display;
        }
    }

    public void shutdown() {
        ServerSocket ss;
        IAuraDisplay d;
        synchronized (lock) {
            running = false;
            ss = server;
            server = null;
            d = display;
            display = null;
            for (ClientConn c : new HashSet<>(owners.values())) {
                if (c != null) c.close();
            }
            owners.clear();
        }
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
        if (d != null) {
            try {
                d.closeAll();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 供核心 best-effort 写入 rootfs 提示文件（<rootfs>/run/aura/display.port 等） */
    public static boolean writePortFile(File file, int port) {
        if (file == null || port <= 0) return false;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
            try (FileOutputStream out = new FileOutputStream(file, false)) {
                out.write(String.valueOf(port).getBytes(StandardCharsets.US_ASCII));
                out.write('\n');
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------------

    private void acceptLoop(ServerSocket ss) {
        while (running) {
            try {
                Socket s = ss.accept();
                ClientConn c = new ClientConn(s);
                Thread t = new Thread(c, "aura-display-conn");
                t.setDaemon(true);
                t.start();
            } catch (Throwable e) {
                if (!running) break;
            }
        }
    }

    private static String msgOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    private static String b64(String s) {
        byte[] b = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        return Base64.getEncoder().encodeToString(b);
    }

    private static String unb64(String s) throws IllegalArgumentException {
        if (s == null || s.isEmpty()) return "";
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    private final class ClientConn implements Runnable {
        private final Socket sock;
        private final OutputStream out;
        private final Set<Integer> myWindows = new HashSet<>();
        private final Map<Integer, int[]> myPixelSizes = new HashMap<>();   // 像素窗口客户尺寸（校验局部更新越界）
        private volatile boolean closed;

        ClientConn(Socket s) {
            sock = s;
            OutputStream o = null;
            try {
                o = s.getOutputStream();
            } catch (Throwable ignored) {
            }
            out = o;
        }

        void removeWindow(int id) {
            synchronized (myWindows) {
                myWindows.remove(id);
                myPixelSizes.remove(id);
            }
        }

        void close() {
            closed = true;
            try {
                sock.close();
            } catch (Throwable ignored) {
            }
        }

        synchronized void sendLine(String line) {
            if (closed || out == null) return;
            try {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Throwable e) {
                closed = true;
            }
        }

        private void replyErr(String msg) {
            String m = msg == null ? "错误" : msg.replace('\n', ' ').replace('\r', ' ');
            sendLine("ERR " + m);
        }

        @Override
        public void run() {
            String peerName = "client";
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    try {
                        if (line.startsWith("HELLO ")) {
                            String n = line.substring(6).trim();
                            if (!n.isEmpty()) peerName = n;
                            sendLine("OK aura-display " + PROTOCOL_VERSION);
                        } else if (line.equals("HELLO")) {
                            sendLine("OK aura-display " + PROTOCOL_VERSION);
                        } else if (line.equals("PING")) {
                            sendLine("PONG");
                        } else if (line.startsWith("CREATE ")) {
                            handleCreate(line, peerName);
                        } else if (line.startsWith("TITLE ")) {
                            handleTitle(line);
                        } else if (line.startsWith("TEXT ")) {
                            handleText(line);
                        } else if (line.startsWith("PIXELS ")) {
                            handlePixels(line);
                        } else if (line.startsWith("PIXELRECT ")) {
                            handlePixelRect(line);
                        } else if (line.startsWith("CLOSE ")) {
                            handleClose(line);
                        } else {
                            replyErr("未知命令");
                        }
                    } catch (IllegalArgumentException e) {
                        replyErr("参数错误：" + msgOf(e));
                    } catch (Throwable e) {
                        replyErr("执行失败：" + msgOf(e));
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                cleanup();
            }
        }

        private void cleanup() {
            closed = true;
            try {
                sock.close();
            } catch (Throwable ignored) {
            }
            ArrayList<Integer> mine;
            synchronized (myWindows) {
                mine = new ArrayList<>(myWindows);
                myWindows.clear();
                myPixelSizes.clear();
            }
            IAuraDisplay d;
            synchronized (lock) {
                for (Integer id : mine) {
                    ClientConn c = owners.get(id);
                    if (c == this) owners.remove(id);
                }
                d = display;
            }
            if (d != null) {
                for (Integer id : mine) {
                    try {
                        d.closeWindow(id);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        private void handleCreate(String line, String peerName) {
            // CREATE TEXT <cols> <rows> <title...> / CREATE PIXELS <w> <h> <title...>
            String[] p = line.split(" ", 5);
            if (p.length < 4) {
                replyErr("用法：CREATE TEXT|PIXELS <宽> <高> <标题>");
                return;
            }
            String kindName = p[1];
            int w, h;
            try {
                w = Integer.parseInt(p[2]);
                h = Integer.parseInt(p[3]);
            } catch (NumberFormatException e) {
                replyErr("宽高必须是整数");
                return;
            }
            String title = p.length >= 5 && p[4] != null ? p[4] : "";
            int kind;
            if ("TEXT".equals(kindName)) {
                kind = IAuraDisplay.KIND_TEXT;
                if (w < 1 || w > 1000 || h < 1 || h > 400) {
                    replyErr("文本窗口列/行超出范围（1..1000 × 1..400）");
                    return;
                }
            } else if ("PIXELS".equals(kindName)) {
                kind = IAuraDisplay.KIND_PIXELS;
                if (w < 1 || h < 1 || (long) w * h > MAX_PIXELS) {
                    replyErr("像素窗口尺寸超出范围（1.." + MAX_PIXELS + " 像素）");
                    return;
                }
            } else {
                replyErr("窗口类型只能是 TEXT 或 PIXELS");
                return;
            }
            IAuraDisplay d;
            synchronized (lock) {
                d = display;
            }
            if (d == null) {
                replyErr("桌面未运行：请先打开 AuraASL 桌面");
                return;
            }
            final ClientConn self = this;
            IAuraInputCallback input = new IAuraInputCallback.Stub() {
                @Override
                public void onInput(int windowId, int type, int x, int y, String text) {
                    self.sendLine("INPUT " + windowId + " " + type + " " + x + " " + y + " " + b64(text));
                }

                @Override
                public void onClosed(int windowId) {
                    self.sendLine("CLOSED " + windowId);
                    synchronized (lock) {
                        if (owners.get(windowId) == self) owners.remove(windowId);
                    }
                    self.removeWindow(windowId);
                }
            };
            int id;
            try {
                id = d.createWindow(peerName, title, w, h, kind, input);
            } catch (Throwable e) {
                replyErr("桌面未能创建窗口：" + msgOf(e));
                return;
            }
            if (id <= 0) {
                replyErr("桌面未能创建窗口");
                return;
            }
            // 桌面可能在 createWindow 返回前就异步回调了事件（例如立即关闭），这里以最终登记为准
            synchronized (lock) {
                owners.put(id, this);
            }
            synchronized (myWindows) {
                myWindows.add(id);
                if (kind == IAuraDisplay.KIND_PIXELS) myPixelSizes.put(id, new int[]{w, h});
            }
            sendLine("OK " + id);
        }

        private void handleTitle(String line) {
            String[] p = line.split(" ", 3);
            if (p.length < 2) {
                replyErr("用法：TITLE <id> <标题>");
                return;
            }
            int id = parseId(p[1]);
            String title = p.length >= 3 && p[2] != null ? p[2] : "";
            IAuraDisplay d = displayFor(id);
            if (d == null) {
                replyErr("窗口不存在：" + id);
                return;
            }
            try {
                d.setTitle(id, title);
                sendLine("OK");
            } catch (Throwable e) {
                replyErr("设置标题失败：" + msgOf(e));
            }
        }

        private void handleText(String line) {
            String[] p = line.split(" ", 3);
            if (p.length < 2) {
                replyErr("用法：TEXT <id> <base64>");
                return;
            }
            int id = parseId(p[1]);
            String text;
            try {
                text = p.length >= 3 ? unb64(p[2].trim()) : "";
            } catch (IllegalArgumentException e) {
                replyErr("base64 无效");
                return;
            }
            if (text.length() > MAX_TEXT) {
                replyErr("文本过长（上限 " + MAX_TEXT + " 字符）");
                return;
            }
            IAuraDisplay d = displayFor(id);
            if (d == null) {
                replyErr("窗口不存在：" + id);
                return;
            }
            try {
                d.setText(id, text);
                sendLine("OK");
            } catch (Throwable e) {
                replyErr("更新文本失败：" + msgOf(e));
            }
        }

        private void handlePixels(String line) {
            String[] p = line.split(" ", 5);
            if (p.length < 4) {
                replyErr("用法：PIXELS <id> <w> <h> <base64>");
                return;
            }
            int id = parseId(p[1]);
            int w, h;
            try {
                w = Integer.parseInt(p[2]);
                h = Integer.parseInt(p[3]);
            } catch (NumberFormatException e) {
                replyErr("宽高必须是整数");
                return;
            }
            if (w < 1 || h < 1 || (long) w * h > MAX_PIXELS) {
                replyErr("像素帧尺寸超出范围（1.." + MAX_PIXELS + " 像素）");
                return;
            }
            byte[] rgba;
            try {
                rgba = p.length >= 5 && p[4] != null
                        ? Base64.getDecoder().decode(p[4].trim()) : new byte[0];
            } catch (IllegalArgumentException e) {
                replyErr("base64 无效");
                return;
            }
            if (rgba.length != w * h * 4) {
                replyErr("像素数据长度应为 " + (w * h * 4) + " 字节，实际 " + rgba.length);
                return;
            }
            IAuraDisplay d = displayFor(id);
            if (d == null) {
                replyErr("窗口不存在：" + id);
                return;
            }
            try {
                d.setPixels(id, w, h, rgba);
                sendLine("OK");
            } catch (Throwable e) {
                replyErr("更新像素失败：" + msgOf(e));
            }
        }

        private void handlePixelRect(String line) {
            String[] p = line.split(" ", 7);
            if (p.length < 6) {
                replyErr("用法：PIXELRECT <id> <x> <y> <w> <h> <base64>");
                return;
            }
            int id = parseId(p[1]);
            int x, y, w, h;
            try {
                x = Integer.parseInt(p[2]);
                y = Integer.parseInt(p[3]);
                w = Integer.parseInt(p[4]);
                h = Integer.parseInt(p[5]);
            } catch (NumberFormatException e) {
                replyErr("坐标与宽高必须是整数");
                return;
            }
            if (x < 0 || y < 0 || w < 1 || h < 1 || (long) w * h > MAX_RECT_PIXELS) {
                replyErr("局部像素块超出范围（x,y>=0，w,h>=1，w*h<=" + MAX_RECT_PIXELS + "）");
                return;
            }
            int[] size;
            synchronized (myWindows) {
                size = myPixelSizes.get(id);
            }
            if (size == null) {
                replyErr("窗口不存在或不是像素窗口：" + id);
                return;
            }
            if (x + w > size[0] || y + h > size[1]) {
                replyErr("局部像素块越界（窗口 " + size[0] + "x" + size[1] + "）");
                return;
            }
            byte[] rgba;
            try {
                rgba = p.length >= 7 && p[6] != null
                        ? Base64.getDecoder().decode(p[6].trim()) : new byte[0];
            } catch (IllegalArgumentException e) {
                replyErr("base64 无效");
                return;
            }
            if (rgba.length != w * h * 4) {
                replyErr("像素数据长度应为 " + (w * h * 4) + " 字节，实际 " + rgba.length);
                return;
            }
            IAuraDisplay d = displayFor(id);
            if (d == null) {
                replyErr("窗口不存在：" + id);
                return;
            }
            try {
                d.setPixelsRect(id, x, y, w, h, rgba);
                sendLine("OK");
            } catch (Throwable e) {
                replyErr("更新像素块失败：" + msgOf(e));
            }
        }

        private void handleClose(String line) {
            String[] p = line.split(" ");
            if (p.length < 2) {
                replyErr("用法：CLOSE <id>");
                return;
            }
            int id = parseId(p[1]);
            IAuraDisplay d = displayFor(id);
            if (d == null) {
                replyErr("窗口不存在：" + id);
                return;
            }
            synchronized (lock) {
                if (owners.get(id) == this) owners.remove(id);
            }
            removeWindow(id);
            try {
                d.closeWindow(id);
                sendLine("OK");
            } catch (Throwable e) {
                replyErr("关闭窗口失败：" + msgOf(e));
            }
        }

        private int parseId(String s) {
            int id;
            try {
                id = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("窗口 id 必须是整数");
            }
            if (id <= 0) throw new IllegalArgumentException("窗口 id 无效");
            boolean mine;
            synchronized (myWindows) {
                mine = myWindows.contains(id);
            }
            if (!mine) throw new IllegalArgumentException("窗口不存在或不属于当前连接：" + id);
            return id;
        }

        private IAuraDisplay displayFor(int id) {
            // parseId 已校验归属；再取当前登记，防止并发关闭
            synchronized (lock) {
                if (owners.get(id) != this) return null;
                return display;
            }
        }
    }
}
