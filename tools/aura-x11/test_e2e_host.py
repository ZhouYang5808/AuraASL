#!/usr/bin/env python3
"""aura-gui 端到端宿主测试（可选，需要 Xvfb / x11vnc / libX11）。

用真实 Xvfb + 真实 x11vnc + 真实 aura-x11 桥 + 假显示服务 + 一个 ctypes 画的小 X11 窗口，
验证整条链路：
  aura-gui 脚本拉起 Xvfb / x11vnc / X 应用 / aura-x11
  → x11vnc RFB 画面 → 桥 → PIXELRECT 像素落到“桌面”画布
  → 桌面 INPUT → 桥 → RFB → x11vnc → X 应用收到指针 / 按键
  → 桌面 CLOSED → 桥退出 → 脚本收尾、应用结束、进程退出

用法：python3 tools/aura-x11/test_e2e_host.py [桥二进制路径]
"""
import base64
import ctypes.util
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time

BRIDGE = sys.argv[1] if len(sys.argv) > 1 else "/tmp/auraasl_x11_bridge"
HERE = os.path.dirname(os.path.abspath(__file__))
GUI_SH = os.path.join(HERE, "aura-gui.sh")
SW, SH = 640, 400
WIN_ID = 3
fails = []


def check(ok, msg):
    if not ok:
        fails.append(msg)
        print("FAIL:", msg)


def wait_until(cond, timeout=15.0, what="条件"):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.05)
    print("TIMEOUT waiting for", what)
    return False


XAPP_SRC = r'''
import ctypes, os, sys, time
X = ctypes.CDLL("libX11.so.6")
X.XOpenDisplay.restype = ctypes.c_void_p
X.XOpenDisplay.argtypes = [ctypes.c_char_p]
X.XDefaultRootWindow.restype = ctypes.c_ulong
X.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
X.XCreateSimpleWindow.restype = ctypes.c_ulong
X.XCreateSimpleWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_int,
                                  ctypes.c_uint, ctypes.c_uint, ctypes.c_uint, ctypes.c_ulong, ctypes.c_ulong]
X.XSelectInput.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_long]
X.XMapWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
X.XFlush.argtypes = [ctypes.c_void_p]
X.XSync.argtypes = [ctypes.c_void_p, ctypes.c_int]
X.XCreateGC.restype = ctypes.c_void_p
X.XCreateGC.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_void_p]
X.XSetForeground.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_ulong]
X.XFillRectangle.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_uint, ctypes.c_uint]
X.XNextEvent.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
X.XPending.argtypes = [ctypes.c_void_p]

d = X.XOpenDisplay(None)
if not d:
    print("cannot open display", os.environ.get("DISPLAY"), flush=True)
    sys.exit(1)
root = X.XDefaultRootWindow(d)
w = X.XCreateSimpleWindow(d, root, 0, 0, 640, 400, 0, 0, 0xFFFFFF)
X.XSelectInput(d, w, (1 << 15) | (1 << 0) | (1 << 2))   # Exposure | KeyPress | ButtonPress
X.XMapWindow(d, w)
X.XSync(d, 0)
gc = X.XCreateGC(d, w, 0, None)
log = os.environ.get("XAPP_LOG", "/tmp/aura-e2e-xapp.log")
with open(log, "w") as f:
    f.write("started\n"); f.flush()
buf = ctypes.create_string_buffer(256)
drawn = False
while True:
    while X.XPending(d) > 0:
        X.XNextEvent(d, buf)
        raw = buf.raw
        typ = ctypes.c_int.from_buffer_copy(raw, 0).value
        if typ == 12:   # Expose
            if not drawn:
                X.XSetForeground(d, gc, 0xFF0000)      # 红：左上 50x50
                X.XFillRectangle(d, w, gc, 10, 10, 50, 50)
                X.XSetForeground(d, gc, 0x0000FF)      # 蓝：100,20 处 40x30
                X.XFillRectangle(d, w, gc, 100, 20, 40, 30)
                X.XFlush(d)
                drawn = True
                with open(log, "a") as f:
                    f.write("drawn\n"); f.flush()
        elif typ == 4:  # ButtonPress
            x = ctypes.c_int.from_buffer_copy(raw, 64).value
            y = ctypes.c_int.from_buffer_copy(raw, 68).value
            with open(log, "a") as f:
                f.write("button %d %d\n" % (x, y)); f.flush()
        elif typ == 2:  # KeyPress
            kc = ctypes.c_uint.from_buffer_copy(raw, 84).value
            with open(log, "a") as f:
                f.write("key %d\n" % kc); f.flush()
    time.sleep(0.01)
'''


class FakeAura:
    def __init__(self):
        self.srv = socket.socket()
        self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(1)
        self.port = self.srv.getsockname()[1]
        self.conn = None
        self.lock = threading.Lock()
        self.create = None
        self.tiles = 0
        self.canvas = bytearray(SW * SH * 4)
        self.errors = []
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
                self.reply("OK aura-display 1")
            elif line.startswith("CREATE "):
                self.create = line
                self.reply("OK %d" % WIN_ID)
            elif line.startswith("PIXELRECT "):
                p = line.split(" ")
                if len(p) < 7:
                    self.errors.append("bad line")
                    self.reply("ERR")
                    continue
                x, y, w, h = (int(v) for v in p[2:6])
                data = base64.b64decode(p[6])
                with self.lock:
                    self.tiles += 1
                    for row in range(h):
                        off = ((y + row) * SW + x) * 4
                        self.canvas[off:off + w * 4] = data[row * w * 4:(row + 1) * w * 4]
                self.reply("OK")
            else:
                self.reply("ERR")

    def reply(self, s):
        try:
            with self.lock:
                self.conn.sendall((s + "\n").encode())
        except OSError:
            pass

    def send(self, line):
        with self.lock:
            self.conn.sendall((line + "\n").encode())

    def px(self, x, y):
        o = (y * SW + x) * 4
        with self.lock:
            return tuple(self.canvas[o:o + 4])


def main():
    for tool in ("Xvfb", "x11vnc"):
        if shutil.which(tool) is None:
            print("aura-x11 e2e: 跳过（缺少 %s）" % tool)
            return
    if not os.path.exists(BRIDGE):
        print("aura-x11 e2e: 跳过（找不到桥二进制 %s）" % BRIDGE)
        return
    if ctypes.util.find_library("X11") is None:
        print("aura-x11 e2e: 跳过（缺少 libX11）")
        return

    tmp = tempfile.mkdtemp(prefix="aura-gui-e2e-")
    try:
        shutil.copy(BRIDGE, os.path.join(tmp, "aura-x11"))
        os.chmod(os.path.join(tmp, "aura-x11"), 0o755)
        shutil.copy(GUI_SH, os.path.join(tmp, "aura-gui"))
        os.chmod(os.path.join(tmp, "aura-gui"), 0o755)
        xapp = os.path.join(tmp, "xapp.py")
        with open(xapp, "w") as f:
            f.write(XAPP_SRC)
        xlog = os.path.join(tmp, "xapp.log")

        aura = FakeAura()
        env = dict(os.environ)
        env["AURA_DISPLAY_PORT"] = str(aura.port)
        env["XAPP_LOG"] = xlog
        # AURA_GUI 脚本会从自己目录找 aura-x11
        proc = subprocess.Popen(
            ["sh", os.path.join(tmp, "aura-gui"), "--size", "%dx%d" % (SW, SH),
             "--title", "E2E 图形窗口", "--no-install", sys.executable, xapp],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=env)
        out_lines = []

        def pump():
            for ln in proc.stdout:
                out_lines.append(ln.decode("utf-8", "replace"))

        threading.Thread(target=pump, daemon=True).start()

        ok = wait_until(lambda: aura.create is not None, 20, "CREATE PIXELS")
        check(ok, "aura-gui 应拉起桥并创建桌面窗口")
        check(aura.create == "CREATE PIXELS %d %d E2E 图形窗口" % (SW, SH), "CREATE 内容：" + str(aura.create))

        ok = wait_until(lambda: aura.px(20, 20) == (255, 0, 0, 255) and aura.px(110, 30) == (0, 0, 255, 255),
                        25, "X 窗口画面经 Xvfb→x11vnc→桥 落到桌面画布")
        check(ok, "红色 / 蓝色矩形应出现在桌面像素画布（实际 %s / %s）" % (aura.px(20, 20), aura.px(110, 30)))
        check(aura.px(300, 100) == (255, 255, 255, 255), "窗口空白处应为白底：%s" % (aura.px(300, 100),))
        check(not aura.errors, "无协议错误：%s" % aura.errors[:2])

        # 输入：点 (30,30) + 按 a / Enter，应经 RFB 进到 X11 应用
        aura.send("INPUT %d 0 30 30 " % WIN_ID)
        time.sleep(0.1)
        aura.send("INPUT %d 2 30 30 " % WIN_ID)
        time.sleep(0.2)
        aura.send("INPUT %d 3 0 0 " % WIN_ID + base64.b64encode(b"a").decode())
        time.sleep(0.2)
        aura.send("INPUT %d 3 0 0 " % WIN_ID + base64.b64encode(b"Enter").decode())

        def xlog_text():
            try:
                with open(xlog) as f:
                    return f.read()
            except OSError:
                return ""

        ok = wait_until(lambda: "button 30 30" in xlog_text() and xlog_text().count("key ") >= 2,
                        8, "X 应用收到指针 / 按键")
        txt = xlog_text()
        check(ok, "X 应用事件日志应包含 button 30 30 与 2 个 key：%r" % txt)
        check("key 38" in txt, "小写 a 应映射到 keycode 38：%r" % txt)
        check("key 36" in txt, "Enter 应映射到 keycode 36：%r" % txt)

        # 点桌面窗口关闭 → CLOSED → 桥退出 → 脚本 kill 应用并退出
        aura.send("CLOSED %d" % WIN_ID)
        try:
            rc = proc.wait(timeout=12)
        except subprocess.TimeoutExpired:
            proc.kill()
            rc = None
        check(rc == 0, "CLOSED 后 aura-gui 应正常退出（rc=%s）" % rc)
        time.sleep(0.3)
        # 应用进程已经结束（用 mkdtemp 路径找到的 xapp 进程不应再存在）
        try:
            ps = subprocess.run(["pgrep", "-f", xapp], capture_output=True, text=True).stdout.strip()
        except Exception:
            ps = ""
        check(ps == "", "脚本收尾后 X 应用进程应已结束：%s" % ps)

        if fails:
            print("--- aura-gui output ---")
            print("".join(out_lines))
            print("aura-gui e2e: %d failed" % len(fails))
            sys.exit(1)
        print("aura-gui e2e: all passed")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    main()
