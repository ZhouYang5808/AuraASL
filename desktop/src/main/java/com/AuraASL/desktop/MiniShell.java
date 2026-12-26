package com.AuraASL.desktop;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 桌面内置迷你终端（纯 Java，可单测）。
 * 目前是演示实现，还没有接到 AuraASL 核心的 PTY；命令集刻意保持小。
 */
public final class MiniShell {
    public static final String USER_HOST = "auraasl@aura";

    private final List<String> screen = new ArrayList<>();
    private String cwd = "~";
    private String dateOverride; // 测试用

    public MiniShell() {
        screen.add("AuraASL 桌面 · 迷你终端（演示版，尚未接入核心 PTY）");
        screen.add("输入 help 查看可用命令。");
    }

    /** 测试注入固定日期，避免断言依赖系统时钟 */
    MiniShell(String fixedDate) {
        this();
        this.dateOverride = fixedDate;
    }

    public List<String> screen() { return screen; }

    public String cwd() { return cwd; }

    public String prompt() { return USER_HOST + ":" + cwd + "$ "; }

    /** 逻辑路径：~ -> /home/auraasl，~/桌面 -> /home/auraasl/桌面 */
    public String absPath() {
        if ("/".equals(cwd)) return "/";
        if ("~".equals(cwd)) return "/home/auraasl";
        if (cwd.startsWith("~/")) return "/home/auraasl/" + cwd.substring(2);
        return cwd;
    }

    public void clear() { screen.clear(); }

    /** 执行一行命令，把回显与输出都写进 screen */
    public void run(String input) {
        if (input == null) input = "";
        screen.add(prompt() + input);
        String line = input.trim();
        if (line.isEmpty()) return;

        String cmd = line;
        String arg = "";
        int sp = line.indexOf(' ');
        if (sp > 0) {
            cmd = line.substring(0, sp);
            arg = line.substring(sp + 1).trim();
        }

        switch (cmd) {
            case "help":
                screen.add("可用命令（演示终端）：");
                screen.add("  help          显示本帮助");
                screen.add("  ls            列出当前目录");
                screen.add("  pwd           显示当前路径");
                screen.add("  cd [目录]     切换目录（支持 ~ / ..）");
                screen.add("  whoami        当前用户");
                screen.add("  uname -a      系统信息");
                screen.add("  date          当前日期时间");
                screen.add("  echo 文本     回显文本");
                screen.add("  cat 文件      查看文件（仅 README.txt）");
                screen.add("  clear         清屏");
                screen.add("  about         关于 AuraASL 桌面");
                break;
            case "ls":
                if ("/".equals(cwd)) {
                    screen.add("bin  boot  dev  etc  home  proc  sys  tmp  usr  var");
                } else if ("~".equals(cwd)) {
                    screen.add("README.txt  下载  图片  文档  桌面  视频  音乐");
                } else {
                    screen.add("README.txt");
                }
                break;
            case "pwd":
                screen.add(absPath());
                break;
            case "cd":
                cd(arg);
                break;
            case "whoami":
                screen.add("auraasl");
                break;
            case "uname":
                screen.add("Linux aura-phone 6.8.0-auraasl #1 SMP aarch64 GNU/Linux");
                break;
            case "date":
                screen.add(now());
                break;
            case "echo":
                screen.add(arg);
                break;
            case "clear":
                screen.clear();
                break;
            case "cat":
                if ("README.txt".equals(arg) || "readme.txt".equals(arg)) {
                    screen.add("AuraASL 桌面 1.0 —— Ubuntu 风格图形桌面（横屏）");
                    screen.add("右上角「键盘」按钮：左右两侧伸出半透明分体键盘");
                    screen.add("再按一次收起，回到鼠标模式。");
                } else if (arg.isEmpty()) {
                    screen.add("用法：cat README.txt");
                } else {
                    screen.add("cat: " + arg + ": 没有那个文件（演示终端）");
                }
                break;
            case "about":
                screen.add("AuraASL 桌面 1.0 · 仿 Ubuntu 24.04 GNOME 桌面");
                screen.add("包名 com.AuraASL.desktop · 横屏 · 鼠标 + 分体键盘");
                break;
            default:
                screen.add(cmd + ": 未找到命令（输入 help 查看可用命令）");
                break;
        }
    }

    private void cd(String arg) {
        if (arg.isEmpty() || "~".equals(arg)) {
            cwd = "~";
        } else if ("/".equals(arg)) {
            cwd = "/";
        } else if ("..".equals(arg)) {
            if ("/".equals(cwd)) return;
            if ("~".equals(cwd)) {
                cwd = "/";
            } else if (cwd.startsWith("~/")) {
                String rest = cwd.substring(2);
                int p = rest.lastIndexOf('/');
                cwd = p < 0 ? "~" : "~/" + rest.substring(0, p);
            }
        } else if (".".equals(arg)) {
            // 原地不动
        } else if (arg.startsWith("~/")) {
            cwd = arg;
        } else if (cwd.equals("~")) {
            cwd = "~/" + arg;
        } else if (cwd.equals("/")) {
            cwd = "/" + arg;
        } else {
            cwd = cwd + "/" + arg;
        }
    }

    private String now() {
        if (dateOverride != null) return dateOverride;
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm:ss"));
    }
}
