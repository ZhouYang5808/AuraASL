package com.AuraASL.desktop;

import java.util.ArrayList;

/**
 * 核心文件接口的行协议解析（与 core 的 GuestFiles 对应，纯 Java 便于单测）：
 *  列目录 "OK\n" 后每行 "d|f\t<escapedName>\t<size>\n"；失败 "ERR\t<message>"
 *  读文件 "OK\t<size>\tT|B\t<0|1>\n<content>"；失败 "ERR\t<message>"
 *  写文件 "OK\t<newSize>"；失败 "ERR\t<message>"
 */
final class GuestFileProto {
    private GuestFileProto() {}

    static final class ListResult {
        ArrayList<GuestFileService.Entry> entries;
        String error;
    }

    static final class ReadResult {
        String text;
        long size;
        boolean truncated;
        boolean binary;
        String error;
    }

    static final class WriteResult {
        boolean ok;
        long size;
        String error;
    }

    static String unescape(String s) {
        if (s == null || s.indexOf('\\') < 0) return s == null ? "" : s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 't') b.append('\t');
                else if (n == 'n') b.append('\n');
                else if (n == 'r') b.append('\r');
                else if (n == '\\') b.append('\\');
                else b.append(n);
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    private static String errText(String wire) {
        if (wire == null) return "核心无响应";
        int nl = wire.indexOf('\n');
        String head = nl < 0 ? wire : wire.substring(0, nl);
        if (head.startsWith("ERR\t")) {
            String m = head.substring(4).trim();
            return m.isEmpty() ? "操作失败" : m;
        }
        if (head.equals("ERR")) return "操作失败";
        return null;
    }

    static ListResult parseList(String wire) {
        ListResult r = new ListResult();
        r.entries = new ArrayList<>();
        String err = errText(wire);
        if (err != null) {
            r.error = err;
            return r;
        }
        int nl = wire.indexOf('\n');
        String head = nl < 0 ? wire : wire.substring(0, nl);
        if (!head.equals("OK")) {
            r.error = "目录数据格式异常";
            return r;
        }
        if (nl < 0) return r;
        String body = wire.substring(nl + 1);
        int from = 0;
        while (from < body.length()) {
            int to = body.indexOf('\n', from);
            if (to < 0) to = body.length();
            if (to > from) {
                String line = body.substring(from, to);
                String[] f = line.split("\t", 3);
                if (f.length >= 2) {
                    String name = unescape(f[1]);
                    if (!name.isEmpty()) {
                        boolean dir = "d".equals(f[0]);
                        long size = 0;
                        if (f.length >= 3) {
                            try {
                                size = Long.parseLong(f[2]);
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        r.entries.add(new GuestFileService.Entry(name, dir, size));
                    }
                }
            }
            from = to + 1;
        }
        return r;
    }

    static ReadResult parseRead(String wire) {
        ReadResult r = new ReadResult();
        String err = errText(wire);
        if (err != null) {
            r.error = err;
            return r;
        }
        int nl = wire.indexOf('\n');
        String head = nl < 0 ? wire : wire.substring(0, nl);
        String[] p = head.split("\t", -1);
        if (p.length < 4 || !"OK".equals(p[0])) {
            r.error = "文件数据格式异常";
            return r;
        }
        try {
            r.size = Long.parseLong(p[1]);
        } catch (NumberFormatException ignored) {
        }
        r.binary = "B".equals(p[2]);
        r.truncated = "1".equals(p[3]);
        if (!r.binary) {
            r.text = nl < 0 ? "" : wire.substring(nl + 1);
        }
        return r;
    }

    static WriteResult parseWrite(String wire) {
        WriteResult r = new WriteResult();
        String err = errText(wire);
        if (err != null) {
            r.error = err;
            return r;
        }
        String head = wire;
        int nl = head.indexOf('\n');
        if (nl >= 0) head = head.substring(0, nl);
        String[] p = head.split("\t", -1);
        if (!"OK".equals(p[0])) {
            r.error = "保存结果格式异常";
            return r;
        }
        r.ok = true;
        if (p.length >= 2) {
            try {
                r.size = Long.parseLong(p[1]);
            } catch (NumberFormatException ignored) {
            }
        }
        return r;
    }
}
