package com.AuraASL.desktop;

/** Ctrl+V 剪贴板文本的换行归一（纯逻辑，宿主单测可跑）。 */
final class ClipboardText {
    private ClipboardText() {
    }

    /** 编辑器：CRLF / CR 统一成 LF。 */
    static String forEditor(String s) {
        if (s == null) return "";
        return s.replace("\r\n", "\n").replace('\r', '\n');
    }

    /** 终端：CRLF / LF 统一成 CR（终端里回车按行执行）。 */
    static String forTerminal(String s) {
        if (s == null) return "";
        return s.replace("\r\n", "\r").replace('\n', '\r');
    }

    /** 是否没有可粘贴的文本（null 或长度 0）。 */
    static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }
}
