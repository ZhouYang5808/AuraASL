package com.auraasl.preview;

import com.AuraASL.desktop.TerminalBackend;

import java.nio.charset.StandardCharsets;

/**
 * 宿主端预览用的内存终端后端：模拟一个带颜色提示符的 shell。
 * 只用于截图核对界面渲染（真实运行走 CoreTerminalBackend → AuraASL 核心 PTY）。
 */
public final class FakeTerminalBackend implements TerminalBackend {

    public static TerminalBackend.Factory factory() {
        return FakeTerminalBackend::new;
    }

    private Callback cb;
    private final StringBuilder input = new StringBuilder();
    private boolean closed;

    @Override
    public void open(int cols, int rows, Callback cb) {
        this.cb = cb;
        this.closed = false;
        emit("\u001b[1;32mauraasl@auraasl-phone\u001b[0m:\u001b[1;34m~\u001b[0m$ ");
        cb.onState(STATE_CONNECTED, "已连接核心会话 1");
    }

    @Override
    public void write(byte[] data) {
        if (closed || data == null) return;
        // 按 UTF-8 解码（粘贴 / 中文输入会一次送整段多字节字符）
        String s = new String(data, StandardCharsets.UTF_8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n') {
                emit("\r\n");
                String cmd = input.toString().trim();
                input.setLength(0);
                exec(cmd);
            } else if (c == 0x7F || c == 0x08) {
                if (input.length() > 0) {
                    input.deleteCharAt(input.length() - 1);
                    emit("\b \b");
                }
            } else if (c == 0x03) {
                emit("^C\r\n");
                input.setLength(0);
                prompt();
            } else if (c == 0x0C) {
                emit("\u001b[2J\u001b[H");
                prompt();
            } else if (c == '\t') {
                input.append("  ");
                emit("  ");
            } else if (c >= 0x20 && c != 0x7F) {
                input.append(c);
                emit(String.valueOf(c));
            }
        }
    }

    private void exec(String cmd) {
        if (cmd.isEmpty()) {
            prompt();
            return;
        }
        if (cmd.equals("clear")) {
            emit("\u001b[2J\u001b[H");
        } else if (cmd.equals("uname") || cmd.equals("uname -a")) {
            emit("Linux auraasl-phone 6.8.0-auraasl #1 SMP aarch64 GNU/Linux\r\n");
        } else if (cmd.equals("ls") || cmd.equals("ls -l")) {
            emit("\u001b[1;34mbin\u001b[0m   \u001b[1;34mboot\u001b[0m  \u001b[1;34mdev\u001b[0m  " +
                    "\u001b[1;34metc\u001b[0m  \u001b[1;34mhome\u001b[0m  \u001b[1;34mproc\u001b[0m  " +
                    "\u001b[1;34mroot\u001b[0m  \u001b[1;34msys\u001b[0m  \u001b[1;34mtmp\u001b[0m  \u001b[1;34musr\u001b[0m  \u001b[1;34mvar\u001b[0m\r\n");
        } else if (cmd.equals("pwd")) {
            emit("/root\r\n");
        } else if (cmd.equals("help")) {
            emit("\u001b[1;33mAuraASL 可用命令（预览桩输出）\u001b[0m\r\n");
            for (int i = 1; i <= 26; i++) {
                String name = String.format("%2d", i);
                emit("  [" + name + "] \u001b[32mapt\u001b[0m / \u001b[36mcoreutils\u001b[0m / " +
                        "\u001b[35mvim\u001b[0m / \u001b[31mhtop\u001b[0m / \u001b[34mpython3\u001b[0m  — Ubuntu 24.04 userland\r\n");
            }
        } else if (cmd.startsWith("echo ")) {
            emit(cmd.substring(5) + "\r\n");
        } else {
            emit("bash: " + cmd + ": command not found\r\n");
        }
        prompt();
    }

    private void prompt() {
        emit("\u001b[1;32mauraasl@auraasl-phone\u001b[0m:\u001b[1;34m~\u001b[0m$ ");
    }

    private void emit(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (cb != null) cb.onOutput(b, b.length);
    }

    @Override
    public void resize(int cols, int rows) {
        // 预览桩不需要真正改 winsize
    }

    @Override
    public void close() {
        closed = true;
    }
}
