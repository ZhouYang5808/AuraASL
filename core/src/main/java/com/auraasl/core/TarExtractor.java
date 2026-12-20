package com.auraasl.core;

import android.system.ErrnoException;
import android.system.Os;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * 极简 tar 解包器（ustar / GNU longname / pax）。
 *
 * 不用 commons-compress 的原因：需要在解包时直接落地 unix mode 和符号链接，
 * 而这些信息只有 tar header 里有；顺便还能把绝对符号链接改写成相对链接——
 * 这一步很关键，因为内核解析符号链接时用的是真实根，绝对目标会跑出 rootfs。
 */
final class TarExtractor {

    interface Progress {
        void onBytes(long done);
    }

    private TarExtractor() {}

    private static final class PendingLink {
        final String path;
        final String target;

        PendingLink(String path, String target) {
            this.path = path;
            this.target = target;
        }
    }

    static void extract(File archive, File dest, Progress cb) throws IOException {
        try (InputStream raw = new BufferedInputStream(new FileInputStream(archive), 1 << 20)) {
            extract(raw, dest, cb);
        }
    }

    /**
     * 流式解包：tar.gz 直接从输入流读，不落中间文件。
     * 旧环境导入（478 MB 的 tar.gz）走这里：手机剩余空间只有 1 GB 左右时，
     * 先落盘再解包要两份空间，直接流式解压只用解包后的一份。
     */
    static void extract(InputStream inRaw, File dest, Progress cb) throws IOException {
        extract(inRaw, dest, cb, false);
    }

    /**
     * @param merge true 时是"补全"模式：解到已有 rootfs 上，同名文件覆盖，不删其他文件；
     *              false 时调用方已经清空了目标目录。
     */
    static void extract(InputStream inRaw, File dest, Progress cb, boolean merge) throws IOException {
        long total = 0;
        byte[] hdr = new byte[512];
        byte[] buf = new byte[64 * 1024];

        Map<String, String> pax = new HashMap<>();
        String longName = null;
        String longLink = null;
        List<PendingLink> hardlinks = new ArrayList<>();
        List<String[]> dirModes = new ArrayList<>();

        InputStream raw = inRaw instanceof BufferedInputStream
                ? inRaw : new BufferedInputStream(inRaw, 1 << 20);
        try (InputStream in = new GZIPInputStream(raw, 1 << 20)) {

            boolean sawEnd = false;
            while (true) {
                if (!readFully(in, hdr, 512)) {
                    /*
                     * 正常 GNU tar 在结尾至少写一个全 0 的 512 字节块。
                     * 1.28 旧代码把 EOF 当正常结束：旧环境打包中途挂掉导致 tar 流
                     * 被截断时，已经解出的部分会被当成完整导入，表现为"迁移成功
                     * 但某些 npm 包/文件莫名消失"。这里必须要求见到结束块。
                     */
                    if (!sawEnd) {
                        throw new IOException("tar 数据不完整（旧环境打包中断或被截断）");
                    }
                    break;
                }
                if (isZero(hdr)) { sawEnd = true; break; }

                String name = readStr(hdr, 0, 100);
                long mode = readNum(hdr, 100, 8);
                long size = readNum(hdr, 124, 12);
                char type = (char) (hdr[156] & 0xff);
                String link = readStr(hdr, 157, 100);
                String prefix = readStr(hdr, 345, 155);
                if (prefix.length() > 0 && !name.startsWith("/")) {
                    name = prefix + "/" + name;
                }

                if (type == 'x' || type == 'g') {           // pax extended header
                    byte[] data = new byte[(int) size];
                    if (!readFully(in, data, (int) size)) break;
                    skipPadding(in, size);
                    total += 512 + ((size + 511) / 512) * 512;
                    parsePax(data, pax);
                    continue;
                }
                if (type == 'L' || type == 'K') {           // GNU long name / link
                    byte[] data = new byte[(int) size];
                    if (!readFully(in, data, (int) size)) break;
                    skipPadding(in, size);
                    total += 512 + ((size + 511) / 512) * 512;
                    String s = new String(data, StandardCharsets.UTF_8);
                    int z = s.indexOf('\0');
                    if (z >= 0) s = s.substring(0, z);
                    if (type == 'L') longName = s; else longLink = s;
                    continue;
                }

                if (pax.containsKey("path")) name = pax.get("path");
                else if (longName != null) name = longName;
                if (pax.containsKey("linkpath")) link = pax.get("linkpath");
                else if (longLink != null) link = longLink;

                pax.clear();
                longName = null;
                longLink = null;

                String rel = sanitize(name);
                if (rel == null) {
                    skipData(in, size);
                    total += 512 + ((size + 511) / 512) * 512;
                    if (cb != null) cb.onBytes(total);
                    continue;
                }

                File out = new File(dest, rel);
                long dataBlocks = ((size + 511) / 512) * 512;

                switch (type) {
                    case '5': {   // directory
                        out.mkdirs();
                        dirModes.add(new String[]{out.getAbsolutePath(), Long.toString(mode)});
                        skipData(in, size);
                        break;
                    }
                    case '2': {   // symlink
                        out.getParentFile().mkdirs();
                        deleteQuietly(out);
                        String target = rewriteLink(rel, link);
                        try {
                            Os.symlink(target, out.getAbsolutePath());
                        } catch (ErrnoException e) {
                            // 目标已存在或不允许：忽略
                        }
                        skipData(in, size);
                        break;
                    }
                    case '1': {   // hardlink
                        out.getParentFile().mkdirs();
                        String t = sanitize(link);
                        if (t != null) hardlinks.add(new PendingLink(rel, t));
                        skipData(in, size);
                        break;
                    }
                    case '3':
                    case '4':
                    case '6': {   // device / fifo：无权限创建，留空文件占位
                        out.getParentFile().mkdirs();
                        closeQuietly(new FileOutputStream(out));
                        skipData(in, size);
                        break;
                    }
                    default: {    // regular file
                        out.getParentFile().mkdirs();
                        deleteQuietly(out);
                        try (OutputStream os = new FileOutputStream(out)) {
                            long remain = size;
                            while (remain > 0) {
                                int n = in.read(buf, 0, (int) Math.min(buf.length, remain));
                                if (n < 0) throw new EOFException("tar 截断");
                                os.write(buf, 0, n);
                                remain -= n;
                                total += n;
                                if (cb != null) cb.onBytes(total);
                            }
                        }
                        long pad = dataBlocks - size;
                        if (pad > 0) skipFully(in, pad);
                        total += 512;
                        if (cb != null) cb.onBytes(total);
                        chmod(out, mode);
                        continue;
                    }
                }
                total += 512 + dataBlocks;
                if (cb != null) cb.onBytes(total);
            }
        }

        for (PendingLink pl : hardlinks) {
            File out = new File(dest, pl.path);
            File src = new File(dest, pl.target);
            out.getParentFile().mkdirs();
            deleteQuietly(out);
            try {
                Os.link(src.getAbsolutePath(), out.getAbsolutePath());
            } catch (ErrnoException e) {
                try {
                    copyFile(src, out);
                } catch (IOException ignored) {
                }
            }
        }

        // 目录权限最后统一设置，避免解包过程中目录不可写
        for (String[] dm : dirModes) {
            try {
                Os.chmod(dm[0], Integer.parseInt(dm[1]));
            } catch (Exception ignored) {
            }
        }
    }

    private static void parsePax(byte[] data, Map<String, String> out) {
        int i = 0;
        while (i < data.length) {
            int sp = i;
            while (sp < data.length && data[sp] != ' ') sp++;
            if (sp >= data.length) break;
            int len;
            try {
                len = Integer.parseInt(new String(data, i, sp - i, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                break;
            }
            if (len <= 0 || i + len > data.length) break;
            String rec = new String(data, sp + 1, i + len - sp - 2, StandardCharsets.UTF_8);
            int eq = rec.indexOf('=');
            if (eq > 0) out.put(rec.substring(0, eq), rec.substring(eq + 1));
            i += len;
        }
    }

    /** 把绝对符号链接目标改成相对目标 */
    private static String rewriteLink(String rel, String target) {
        if (target == null || !target.startsWith("/")) return target;
        String dirRel = rel;
        int slash = dirRel.lastIndexOf('/');
        dirRel = slash >= 0 ? dirRel.substring(0, slash) : "";
        String[] from = dirRel.isEmpty() ? new String[0] : dirRel.split("/");
        String[] to = target.substring(1).isEmpty() ? new String[0] : target.substring(1).split("/");
        int i = 0;
        while (i < from.length && i < to.length && from[i].equals(to[i])) i++;
        StringBuilder sb = new StringBuilder();
        for (int k = i; k < from.length; k++) sb.append("../");
        for (int k = i; k < to.length; k++) {
            sb.append(to[k]);
            if (k != to.length - 1) sb.append('/');
        }
        return sb.length() == 0 ? "." : sb.toString();
    }

    private static String sanitize(String name) {
        if (name == null) return null;
        String n = name.replace('\\', '/');
        while (n.startsWith("./")) n = n.substring(2);
        if (n.startsWith("/") || n.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String part : n.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                int idx = sb.lastIndexOf("/");
                if (idx < 0) return null;
                sb.setLength(idx);
                continue;
            }
            if (sb.length() > 0) sb.append('/');
            sb.append(part);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void chmod(File f, long mode) {
        try {
            Os.chmod(f.getAbsolutePath(), (int) (mode & 07777));
        } catch (Exception ignored) {
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src);
             OutputStream os = new FileOutputStream(dst)) {
            byte[] b = new byte[64 * 1024];
            int n;
            while ((n = in.read(b)) > 0) os.write(b, 0, n);
        }
    }

    private static boolean isZero(byte[] b) {
        for (byte v : b) if (v != 0) return false;
        return true;
    }

    private static String readStr(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static long readNum(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) {          // GNU base-256
            long v = b[off] & 0x7f;
            for (int i = 1; i < len; i++) v = (v << 8) | (b[off + i] & 0xff);
            return v;
        }
        long v = 0;
        for (int i = off; i < off + len; i++) {
            byte c = b[i];
            if (c == 0 || c == ' ') continue;
            if (c < '0' || c > '7') break;
            v = v * 8 + (c - '0');
        }
        return v;
    }

    private static boolean readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static void skipData(InputStream in, long size) throws IOException {
        long pad = ((size + 511) / 512) * 512;
        skipFully(in, pad);
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = ((size + 511) / 512) * 512 - size;
        skipFully(in, pad);
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        while (n > 0) {
            long s = in.skip(n);
            if (s <= 0) {
                if (in.read() < 0) return;
                s = 1;
            }
            n -= s;
        }
    }

    private static void deleteQuietly(File f) {
        if (f.exists() || isSymlink(f)) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static boolean isSymlink(File f) {
        try {
            return Os.lstat(f.getAbsolutePath()).st_mode != 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void closeQuietly(OutputStream os) {
        try {
            os.close();
        } catch (IOException ignored) {
        }
    }
}
