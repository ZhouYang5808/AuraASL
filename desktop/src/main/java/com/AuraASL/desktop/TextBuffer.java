package com.AuraASL.desktop;

/** 文本编辑窗口的字符缓冲（纯 Java，可单测） */
public final class TextBuffer {
    private final StringBuilder sb = new StringBuilder();
    private int caret;

    public void insert(char c) {
        sb.insert(caret, c);
        caret++;
    }

    public void insert(String s) {
        sb.insert(caret, s);
        caret += s.length();
    }

    public boolean backspace() {
        if (caret <= 0) return false;
        sb.deleteCharAt(caret - 1);
        caret--;
        return true;
    }

    public boolean deleteForward() {
        if (caret >= sb.length()) return false;
        sb.deleteCharAt(caret);
        return true;
    }

    public void moveLeft() {
        if (caret > 0) caret--;
    }

    public void moveRight() {
        if (caret < sb.length()) caret++;
    }

    /** Home：移到当前行行首 */
    public void moveLineStart() {
        int i = caret;
        while (i > 0 && sb.charAt(i - 1) != '\n') i--;
        caret = i;
    }

    /** End：移到当前行行尾（换行符之前） */
    public void moveLineEnd() {
        int n = sb.length();
        int i = caret;
        while (i < n && sb.charAt(i) != '\n') i++;
        caret = i;
    }

    public String text() { return sb.toString(); }
    public int caret() { return caret; }
    public int length() { return sb.length(); }

    public void clear() {
        sb.setLength(0);
        caret = 0;
    }

    /** 载入整段文本（打开文件用）：光标回到开头 */
    public void setText(String s) {
        sb.setLength(0);
        caret = 0;
        if (s != null) sb.append(s);
    }
}
