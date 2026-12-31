#!/usr/bin/env python3
"""aura-x11 桥宿主单测：假显示服务（Aura TCP 行协议）+ 假 RFB/VNC 服务。

验证：
  * 显示服务握手、CREATE PIXELS 尺寸 / 标题；
  * RFB 3.8 无密码握手、SetPixelFormat（32bpp 小端 RGBX）、SetEncodings（仅 Raw）；
  * FramebufferUpdate 的 Raw 矩形按 256×256 分块成 PIXELRECT，坐标 / 尺寸 / RGBA 颜色正确；
  * INPUT 指针 按下 / 移动 / 抬起 与 按键（普通字符 / 键名 / Ctrl 组合 / 中文）转成 RFB 事件；
  * 桌面发 CLOSED 后桥退出。

用法：python3 tools/aura-x11/test_bridge.py [桥二进制路径]（默认 /tmp/auraasl_x11_bridge）
"""
import base64
import socket
import struct
import subprocess
import sys
import threading
import time

BRIDGE = sys.argv[1] if len(sys.argv) > 1 else "/tmp/auraasl_x11_bridge"

SW, SH = 300, 260
WIN_ID = 7
fails = []


def check(ok, msg):
    if not ok:
        fails.append(msg)
        print("FAIL:", msg)


def wait_until(cond, timeout=5.0, what="条件"):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.02)
    print("TIMEOUT waiting for", what)
    return False


class FakeAura:
    """假显示服务：读客户端命令，记录窗口 / 像素块，并允许主动发送 INPUT/CLOSED。"""

    def __init__(self):
        self.srv = socket.socket()
        self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(1)
        self.port = self.srv.getsockname()[1]
        self.conn = None
        self.lock = threading.Lock()
        self.hello = None
        self.create = None
        self.tiles = []          # (x, y, w, h, rgba_bytes)
        self.canvas = bytearray(SW * SH * 4)
        self.errors = []
        self.done = threading.Event()
        threading.Thread(target=self.run, daemon=True).start()

    def run(self):
        self.conn, _ = self.srv.accept()
        f = self.conn.makefile("rb")
        while True:
            line = f.readline()
            if not line:
                break
            line = line.rstrip(b"\r\n").decode("utf-8", "replace")
            if line.startswith("HELLO "):
                self.hello = line
                self.reply("OK aura-display 1")
            elif line.startswith("CREATE "):
                self.create = line
                self.reply("OK %d" % WIN_ID)
            elif line.startswith("PIXELRECT "):
                p = line.split(" ")
                if len(p) < 7:
                    self.errors.append("bad PIXELRECT: " + line[:60])
                    self.reply("ERR bad")
                    continue
                wid, x, y, w, h = (int(v) for v in p[1:6])
                data = base64.b64decode(p[6])
                if wid != WIN_ID:
                    self.errors.append("wrong window id %d" % wid)
                    self.reply("ERR id")
                    continue
                if len(data) != w * h * 4:
                    self.errors.append("len mismatch %s" % (p[2:6],))
                    self.reply("ERR len")
                    continue
                if w > 256 or h > 256 or x < 0 or y < 0 or x + w > SW or y + h > SH:
                    self.errors.append("bad tile %d,%d %dx%d" % (x, y, w, h))
                    self.reply("ERR bounds")
                    continue
                with self.lock:
                    self.tiles.append((x, y, w, h, data))
                    for row in range(h):
                        off = ((y + row) * SW + x) * 4
                        self.canvas[off:off + w * 4] = data[row * w * 4:(row + 1) * w * 4]
                self.reply("OK")
            elif line.startswith("CLOSE "):
                self.reply("OK")
            else:
                self.reply("ERR unknown")
        self.done.set()

    def reply(self, s):
        try:
            with self.lock:
                self.conn.sendall((s + "\n").encode())
        except OSError:
            pass

    def send_event(self, line):
        try:
            with self.lock:
                self.conn.sendall((line + "\n").encode())
        except OSError:
            pass


class FakeVNC:
    """假 RFB 3.8 服务：握手、接受 SetPixelFormat / SetEncodings，首帧发 Raw 像素，记录输入事件。"""

    def __init__(self):
        self.srv = socket.socket()
        self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(1)
        self.port = self.srv.getsockname()[1]
        self.lock = threading.Lock()
        self.pixel_format = None
        self.encodings = []
        self.requests = []
        self.keys = []           # (down, keysym)
        self.pointers = []       # (mask, x, y)
        self.version_reply = None
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()

    def recv_exact(self, f, n):
        b = f.read(n)
        if b is None or len(b) < n:
            raise EOFError
        return b

    def run(self):
        try:
            self.conn, _ = self.srv.accept()
            f = self.conn.makefile("rb")
            self.conn.sendall(b"RFB 003.008\n")
            self.version_reply = self.recv_exact(f, 12)
            self.conn.sendall(bytes([1, 1]))       # 1 种安全类型：None(1)
            sel = self.recv_exact(f, 1)
            self.selected_security = sel[0]
            self.conn.sendall(struct.pack(">I", 0))  # SecurityResult OK
            self.shared = self.recv_exact(f, 1)[0]
            # ServerInit: w,h + 16 字节像素格式 + 名称
            pf = struct.pack(">BBBBHHHBBB3x", 32, 24, 0, 1, 255, 255, 255, 16, 8, 0)
            name = b"fake-xvfb"
            self.conn.sendall(struct.pack(">HH", SW, SH) + pf + struct.pack(">I", len(name)) + name)
            framed = False
            while True:
                t = self.recv_exact(f, 1)[0]
                if t == 0:      # SetPixelFormat
                    body = self.recv_exact(f, 19)
                    self.pixel_format = body[3:19]
                elif t == 2:    # SetEncodings
                    hdr = self.recv_exact(f, 3)
                    n = struct.unpack(">H", hdr[1:3])[0]
                    encs = []
                    for _ in range(n):
                        encs.append(struct.unpack(">i", self.recv_exact(f, 4))[0])
                    self.encodings = encs
                elif t == 3:    # FramebufferUpdateRequest
                    body = self.recv_exact(f, 9)
                    inc = body[0]
                    self.requests.append(inc)
                    if not framed:
                        framed = True
                        self.send_first_frame()
                elif t == 4:    # KeyEvent
                    body = self.recv_exact(f, 7)
                    ks = struct.unpack(">I", body[3:7])[0]
                    with self.lock:
                        self.keys.append((body[0], ks))
                elif t == 5:    # PointerEvent
                    body = self.recv_exact(f, 5)
                    mask = body[0]
                    x, y = struct.unpack(">HH", body[1:5])
                    with self.lock:
                        self.pointers.append((mask, x, y))
                else:
                    print("fake vnc: unknown msg type", t)
                    break
        except (EOFError, OSError):
            pass

    def send_first_frame(self):
        # 客户端请求：32bpp 小端 true-color，红 16 绿 8 蓝 0 → 内存里是 [B, G, R, X]
        def pixel(r, g, b):
            return bytes([b, g, r, 0])

        # 整屏渐变：r = x % 256, g = y % 256, b = 128
        rows = bytearray()
        for y in range(SH):
            for x in range(SW):
                rows += pixel(x % 256, y % 256, 128)
        # 第二块覆盖 (10,5) 处 3x2 的纯色 (200,100,50)
        overlay = pixel(200, 100, 50) * (3 * 2)
        rects = [
            (0, 0, SW, SH, bytes(rows)),
            (10, 5, 3, 2, overlay),
        ]
        out = bytearray()
        out += bytes([0, 0]) + struct.pack(">H", len(rects))
        for x, y, w, h, data in rects:
            out += struct.pack(">HHHHi", x, y, w, h, 0) + data
        with self.lock:
            self.conn.sendall(bytes(out))


def main():
    aura = FakeAura()
    vnc = FakeVNC()
    proc = subprocess.Popen([BRIDGE, "--vnc-port", str(vnc.port), "--width", str(SW),
                             "--height", str(SH), "--title", "测试 窗口", "--name", "unit-test",
                             "-p", str(aura.port)],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    try:
        check(wait_until(lambda: aura.create is not None, 5, "CREATE"), "桥应创建窗口")
        check(aura.hello == "HELLO unit-test", "HELLO 客户端名：" + str(aura.hello))
        check(aura.create == "CREATE PIXELS %d %d 测试 窗口" % (SW, SH), "CREATE 参数：" + str(aura.create))

        check(wait_until(lambda: len(aura.tiles) >= 5, 5, "首帧像素块"), "应收到首帧的 5 个分块")
        time.sleep(0.2)

        # RFB 握手
        check(vnc.version_reply == b"RFB 003.008\n", "RFB 版本回复：" + str(vnc.version_reply))
        check(vnc.selected_security == 1, "选择无密码安全类型")
        check(vnc.shared == 1, "ClientInit shared=1")
        pf = vnc.pixel_format
        check(pf is not None and len(pf) == 16, "SetPixelFormat 已发送")
        if pf:
            bpp, depth, big, true = pf[0], pf[1], pf[2], pf[3]
            rmax, gmax, bmax = struct.unpack(">HHH", pf[4:10])
            rsh, gsh, bsh = pf[10], pf[11], pf[12]
            check((bpp, depth, big, true) == (32, 24, 0, 1), "像素格式 32bpp/24/小端/true-color")
            check((rmax, gmax, bmax) == (255, 255, 255), "像素格式 max=255")
            check((rsh, gsh, bsh) == (16, 8, 0), "像素格式 shift 16/8/0")
        check(vnc.encodings == [0], "SetEncodings 仅 Raw：" + str(vnc.encodings))
        check(vnc.requests and vnc.requests[0] == 0, "首个请求为非增量整屏")

        # 分块：300x260 拆成 256x256、44x256、256x4、44x4，外加覆盖块 3x2
        dims = sorted((w, h) for (_, _, w, h, _) in aura.tiles)
        check(all(w <= 256 and h <= 256 for w, h in dims), "分块都不超过 256x256：" + str(dims))
        check((256, 256) in dims and (44, 256) in dims and (256, 4) in dims and (44, 4) in dims,
              "分块尺寸符合预期：" + str(dims))
        check(not aura.errors, "无 PIXELRECT 协议错误：" + str(aura.errors[:2]))

        def px(x, y):
            o = (y * SW + x) * 4
            return tuple(aura.canvas[o:o + 4])

        check(px(0, 0) == (0, 0, 128, 255), "左上角像素 RGBA：" + str(px(0, 0)))
        check(px(255, 255) == (255, 255, 128, 255), "分块接缝像素：" + str(px(255, 255)))
        check(px(299, 259) == (43, 3, 128, 255), "右下角像素：" + str(px(299, 259)))
        check(px(11, 6) == (200, 100, 50, 255), "覆盖块像素：" + str(px(11, 6)))
        check(px(10, 5) == (200, 100, 50, 255), "覆盖块左上像素：" + str(px(10, 5)))
        check(px(13, 5) == (13, 5, 128, 255), "覆盖块右侧原像素：" + str(px(13, 5)))

        # 输入：显示服务 → 桥 → RFB
        aura.send_event("INPUT %d 0 12 34 " % WIN_ID + base64.b64encode(b"").decode())
        aura.send_event("INPUT %d 1 20 40 " % WIN_ID + base64.b64encode(b"").decode())
        aura.send_event("INPUT %d 2 21 41 " % WIN_ID + base64.b64encode(b"").decode())
        aura.send_event("INPUT %d 3 0 0 " % WIN_ID + base64.b64encode(b"a").decode())
        aura.send_event("INPUT %d 3 0 0 " % WIN_ID + base64.b64encode(b"Enter").decode())
        aura.send_event("INPUT %d 3 0 0 " % WIN_ID + base64.b64encode(b"Ctrl+C").decode())
        aura.send_event("INPUT %d 3 0 0 " % WIN_ID + base64.b64encode("中".encode()).decode())
        aura.send_event("INPUT %d 3 0 0 " % WIN_ID + base64.b64encode(b"Shift+Tab").decode())
        aura.send_event("INPUT %d 3 0 0 " % WIN_ID + base64.b64encode(b"Alt+X").decode())

        exp_pointers = [(1, 12, 34), (1, 20, 40), (0, 21, 41)]
        exp_keys = [
            (1, 0x61), (0, 0x61),
            (1, 0xFF0D), (0, 0xFF0D),
            (1, 0xFFE3), (1, 0x63), (0, 0x63), (0, 0xFFE3),
            (1, 0x01004E2D), (0, 0x01004E2D),
            (1, 0xFFE1), (1, 0xFF09), (0, 0xFF09), (0, 0xFFE1),
            (1, 0xFFE9), (1, 0x78), (0, 0x78), (0, 0xFFE9),
        ]
        wait_until(lambda: len(vnc.pointers) >= 3 and len(vnc.keys) >= len(exp_keys), 5, "输入事件")
        time.sleep(0.1)
        check(vnc.pointers == exp_pointers, "指针事件：" + str(vnc.pointers))
        check(vnc.keys == exp_keys, "按键事件：" + str(vnc.keys))

        # 桌面关闭窗口 → CLOSED → 桥退出
        aura.send_event("CLOSED %d" % WIN_ID)
        try:
            rc = proc.wait(timeout=4)
        except subprocess.TimeoutExpired:
            rc = None
        check(rc == 0, "CLOSED 后桥应立即以 0 退出（rc=%s）" % rc)

        # 其它窗口的 CLOSED 不应让桥退出（已经退出就不重复验证）
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()
        out = proc.stdout.read().decode("utf-8", "replace") if proc.stdout else ""
        if fails:
            print("--- bridge output ---")
            print(out)
            print("aura-x11 bridge test: %d failed" % len(fails))
            sys.exit(1)
        print("aura-x11 bridge test: all passed")


if __name__ == "__main__":
    main()
