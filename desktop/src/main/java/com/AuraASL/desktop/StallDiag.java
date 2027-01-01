package com.AuraASL.desktop;

/**
 * 卡住自动诊断的文本整形（纯字符串处理，宿主单测覆盖）：
 * 核心的 logTail 是 16KB 的环形日志，只有最后面的「现场」几行有用，
 * 手机屏上也就放得下十来行，所以裁成尾巴 + 一句说明。
 */
final class StallDiag {
    private StallDiag() {
    }

    /** 打到终端里的现场最多留多少字符（手机屏一屏约 20 行 × 60 列） */
    static final int MAX_CHARS = 1100;

    /**
     * @param dump     核心日志尾巴（可能上万字符）
     * @param quietSec 已经多少秒没有新输出
     */
    static String format(String dump, long quietSec) {
        StringBuilder sb = new StringBuilder();
        sb.append("[AuraASL] 终端 ").append(quietSec).append(" 秒没有新输出，已自动抓取核心现场")
          .append("（把这张截图发给开发者即可定位）：\n");
        String body = tail(dump, MAX_CHARS);
        if (body.isEmpty()) {
            sb.append("（核心没有返回日志：可能还没连上核心服务）\n");
        } else {
            sb.append(body).append('\n');
        }
        sb.append("[AuraASL] 命令还在后台跑着，先别关窗口；解包大文件（Unpacking…）本来就要一两分钟，请等它跑完，")
          .append("千万别按 Ctrl+C（中途打断会留下半装的包，之后还得重装）。确实是卡在提问/等输入再按 Ctrl+C。\n");
        return sb.toString();
    }

    /** 取日志的最后 max 个字符，尽量从整行开始（不把一行拦腰截断） */
    static String tail(String s, int max) {
        if (s == null) return "";
        String t = s.replace("\r", "").replaceAll("\n{3,}", "\n\n").trim();
        if (t.isEmpty()) return "";
        if (t.length() <= max) return t;
        int from = t.length() - max;
        int nl = t.indexOf('\n', from);
        if (nl >= 0 && nl + 1 < t.length()) from = nl + 1;
        return t.substring(from);
    }
}
