package com.auraasl.core;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.webkit.MimeTypeMap;
import android.provider.DocumentsProvider;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * SAF（Storage Access Framework）文档提供者：把 rootfs 的 / 暴露成系统文件管理器里的
 * 一个「存储位置 / 根目录」。
 *
 * 为什么用 DocumentsProvider：
 *   Android 上普通 app 既没有 root 也没有 /dev/fuse 权限，做不了真正的 bind mount，
 *   也无法把私有目录 link 到 /sdcard（scoped storage + 共享存储不支持 symlink/权限位）。
 *   DocumentsProvider 是系统给文件管理器的标准「挂载点」机制：注册后系统「文件」、
 *   Google Files 以及所有基于 DocumentsUI 的文件管理器侧栏里会出现
 *   「AuraASL Linux 根目录」，点进去就是 /bin /etc /usr /root ...，可以像本地文件夹
 *   一样浏览、复制、粘贴、重命名、删除、用别的 app 打开。
 *
 * 关键点：rootfs 里的符号链接大量使用**绝对目标**（/etc/alternatives/awk ->
 *   /usr/bin/mawk）。普通 Java File 在宿主文件系统上解析会把它们解到 Android 的 /
 *   （宿主根），完全错误。所以这里自己做 chroot 语义的 symlink 解析（resolve()）：
 *     - 绝对链接从 rootfs 根重新解析
 *     - 相对链接相对当前逻辑目录
 *     - ".." 在根处被钳制，永远不会逃出 rootfs
 *     - 链接跳数上限 40（防环）
 *   所有读写路径都走 resolve() 得到的宿主 File。
 *
 * 删除/重命名用 hostOfNode()：只解析父目录，最后一段不跟随链接，这样删掉 /bin
 *   这类链接时删的是链接本身，而不是删掉它指向的 usr/bin。
 */
public class RootfsProvider extends DocumentsProvider {

    public static final String AUTHORITY = "com.auraasl.core.files";

    private static final String ROOT_ID = "auraasl-root";
    private static final int MAX_SYMLINK_HOPS = 40;

    private static final String[] DEFAULT_ROOT_PROJECTION = {
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_AVAILABLE_BYTES,
            Root.COLUMN_MIME_TYPES,
    };

    private static final String[] DEFAULT_DOCUMENT_PROJECTION = {
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_ICON,
    };

    @Override
    public boolean onCreate() {
        return true;
    }

    // ------------------------------------------------------------------
    // 基础路径 / id 编解码
    // ------------------------------------------------------------------

    private File rootfs() {
        return new File(getContext().getFilesDir(), "rootfs");
    }

    private boolean installed() {
        File r = rootfs();
        return new File(r, ".auraasl/.installed").exists()
                && new File(r, "bin/bash").exists();
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /** documentId = 逻辑相对路径的 hex（空串 = 根目录） */
    private static String encodeId(String rel) {
        if (rel == null || rel.isEmpty()) return "";
        byte[] b = rel.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(HEX[(x >> 4) & 0xf]).append(HEX[x & 0xf]);
        }
        return sb.toString();
    }

    private static String decodeId(String docId) throws FileNotFoundException {
        if (docId == null || docId.isEmpty()) return "";
        if ((docId.length() & 1) != 0) throw new FileNotFoundException("无效的文档 ID");
        byte[] b = new byte[docId.length() / 2];
        for (int i = 0; i < b.length; i++) {
            int hi = Character.digit(docId.charAt(i * 2), 16);
            int lo = Character.digit(docId.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new FileNotFoundException("无效的文档 ID");
            b[i] = (byte) ((hi << 4) | lo);
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    private static String parentRel(String rel) {
        int i = rel.lastIndexOf('/');
        return i < 0 ? "" : rel.substring(0, i);
    }

    private static String baseRel(String rel) {
        int i = rel.lastIndexOf('/');
        return i < 0 ? rel : rel.substring(i + 1);
    }

    private static boolean isSymlink(File host) {
        try {
            StructStat st = Os.lstat(host.getAbsolutePath());
            return (st.st_mode & OsConstants.S_IFMT) == OsConstants.S_IFLNK;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean lexists(File host) {
        try {
            Os.lstat(host.getAbsolutePath());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * chroot 语义解析：把 rootfs 内的逻辑相对路径解析成宿主真实 File（跟随全部符号链接）。
     *
     * 绝对链接从 rootfs 根重新开始；相对链接相对当前已解析目录；".." 在根处被钳制。
     * 这样 rootfs 里的 /etc/alternatives/awk -> /usr/bin/mawk 会落到
     * rootfs/usr/bin/mawk，而不是宿主的 /usr/bin/mawk。
     */
    private File resolve(String rel) throws FileNotFoundException {
        final File root = rootfs();
        String path = rel == null ? "" : rel;
        int hops = 0;

        while (true) {
            String[] segs = path.split("/", -1);
            StringBuilder built = new StringBuilder();
            boolean restarted = false;

            for (int i = 0; i < segs.length; i++) {
                String seg = segs[i];
                if (seg.isEmpty() || seg.equals(".")) continue;
                if (seg.equals("..")) {
                    int idx = built.lastIndexOf("/");
                    if (idx < 0) built.setLength(0);
                    else built.setLength(idx);
                    continue;
                }
                String cand = built.length() == 0 ? seg : built + "/" + seg;
                File host = new File(root, cand);

                if (isSymlink(host)) {
                    if (++hops > MAX_SYMLINK_HOPS) {
                        throw new FileNotFoundException("符号链接层数过多：" + rel);
                    }
                    String target;
                    try {
                        target = Os.readlink(host.getAbsolutePath());
                    } catch (Throwable t) {
                        throw new FileNotFoundException("读取符号链接失败：" + cand);
                    }
                    StringBuilder rest = new StringBuilder();
                    for (int j = i + 1; j < segs.length; j++) {
                        if (segs[j].isEmpty()) continue;
                        if (rest.length() > 0) rest.append('/');
                        rest.append(segs[j]);
                    }
                    String prefix;
                    if (target.startsWith("/")) {
                        prefix = target.substring(1);
                    } else {
                        prefix = built.length() == 0 ? target : built + "/" + target;
                    }
                    String next = prefix;
                    if (rest.length() > 0) {
                        next = next.isEmpty() ? rest.toString() : next + "/" + rest;
                    }
                    path = next;
                    restarted = true;
                    break;
                }
                built.setLength(0);
                built.append(cand);
            }

            if (!restarted) {
                String finalRel = built.toString();
                return finalRel.isEmpty() ? root : new File(root, finalRel);
            }
        }
    }

    /**
     * 指向逻辑路径对应的节点本身：父目录按 chroot 语义解析（跟随父级链接），
     * 最后一段**不跟随**符号链接。用于 rename / delete，避免把符号链接当目标删掉。
     */
    private File hostOfNode(String rel) throws FileNotFoundException {
        if (rel.isEmpty()) return rootfs();
        File parent = resolve(parentRel(rel));
        return new File(parent, baseRel(rel));
    }

    private static String sanitizeName(String name) throws FileNotFoundException {
        if (name == null || name.isEmpty() || name.indexOf('/') >= 0
                || name.indexOf('\0') >= 0 || name.equals(".") || name.equals("..")) {
            throw new FileNotFoundException("非法名称：" + name);
        }
        return name;
    }

    // ------------------------------------------------------------------
    // 文档行构造
    // ------------------------------------------------------------------

    private static String mimeOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) return "application/octet-stream";
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (m != null) return m;
        switch (ext) {
            case "md": return "text/markdown";
            case "conf": case "cfg": case "ini": case "rc": case "log":
            case "list": case "toml": case "env": case "service": case "bp":
                return "text/plain";
            case "sh": case "bash": case "zsh": return "application/x-sh";
            case "json": return "application/json";
            case "yaml": case "yml": return "text/yaml";
            case "py": return "text/x-python";
            case "c": case "h": return "text/x-c";
            case "cpp": case "cc": case "hpp": return "text/x-c++";
            case "js": case "mjs": case "cjs": return "application/javascript";
            case "java": return "text/x-java";
            case "rs": return "text/rust";
            case "go": return "text/x-go";
            case "mk": case "cmake": return "text/plain";
            case "diff": case "patch": return "text/x-diff";
            default: return "application/octet-stream";
        }
    }

    private void addDocRow(MatrixCursor cursor, String[] proj, String rel, File host) {
        boolean dir = host.isDirectory();
        String name = rel.isEmpty() ? "/" : baseRel(rel);

        int flags = 0;
        if (dir) {
            flags |= Document.FLAG_DIR_SUPPORTS_CREATE
                    | Document.FLAG_DIR_PREFERS_LAST_MODIFIED;
            if (!rel.isEmpty()) {
                flags |= Document.FLAG_SUPPORTS_DELETE
                        | Document.FLAG_SUPPORTS_RENAME
                        | Document.FLAG_SUPPORTS_MOVE
                        | Document.FLAG_SUPPORTS_COPY
                        | Document.FLAG_SUPPORTS_REMOVE;
            }
        } else {
            flags |= Document.FLAG_SUPPORTS_DELETE
                    | Document.FLAG_SUPPORTS_RENAME
                    | Document.FLAG_SUPPORTS_MOVE
                    | Document.FLAG_SUPPORTS_COPY
                    | Document.FLAG_SUPPORTS_REMOVE;
            if (host.canWrite()) flags |= Document.FLAG_SUPPORTS_WRITE;
        }

        Object[] row = new Object[proj.length];
        for (int i = 0; i < proj.length; i++) {
            switch (proj[i]) {
                case Document.COLUMN_DOCUMENT_ID:
                    row[i] = encodeId(rel);
                    break;
                case Document.COLUMN_DISPLAY_NAME:
                    row[i] = name;
                    break;
                case Document.COLUMN_MIME_TYPE:
                    row[i] = dir ? Document.MIME_TYPE_DIR : mimeOf(name);
                    break;
                case Document.COLUMN_SIZE:
                    row[i] = dir ? 0L : host.length();
                    break;
                case Document.COLUMN_LAST_MODIFIED:
                    row[i] = host.lastModified();
                    break;
                case Document.COLUMN_FLAGS:
                    row[i] = flags;
                    break;
                case Document.COLUMN_ICON:
                    row[i] = R.drawable.ic_core;
                    break;
                default:
                    row[i] = null;
            }
        }
        cursor.addRow(row);
    }

    // ------------------------------------------------------------------
    // DocumentsProvider API
    // ------------------------------------------------------------------

    @Override
    public Cursor queryRoots(String[] projection) {
        String[] proj = projection != null ? projection : DEFAULT_ROOT_PROJECTION;
        MatrixCursor result = new MatrixCursor(proj);
        if (!installed()) return result;

        File r = rootfs();
        long available = 0;
        try {
            available = new StatFs(r.getAbsolutePath()).getAvailableBytes();
        } catch (Throwable ignored) {
        }

        Object[] row = new Object[proj.length];
        for (int i = 0; i < proj.length; i++) {
            switch (proj[i]) {
                case Root.COLUMN_ROOT_ID:
                    row[i] = ROOT_ID;
                    break;
                case Root.COLUMN_DOCUMENT_ID:
                    row[i] = "";
                    break;
                case Root.COLUMN_TITLE:
                    row[i] = "AuraASL Linux 根目录";
                    break;
                case Root.COLUMN_SUMMARY:
                    row[i] = "Ubuntu 24.04 ARM · /";
                    break;
                case Root.COLUMN_FLAGS:
                    row[i] = Root.FLAG_LOCAL_ONLY
                            | Root.FLAG_SUPPORTS_CREATE
                            | Root.FLAG_SUPPORTS_IS_CHILD;
                    break;
                case Root.COLUMN_ICON:
                    row[i] = R.drawable.ic_core;
                    break;
                case Root.COLUMN_AVAILABLE_BYTES:
                    row[i] = available;
                    break;
                case Root.COLUMN_MIME_TYPES:
                    row[i] = "*/*";
                    break;
                default:
                    row[i] = null;
            }
        }
        result.addRow(row);
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection)
            throws FileNotFoundException {
        String[] proj = projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION;
        MatrixCursor result = new MatrixCursor(proj);
        String rel = decodeId(documentId);
        File host = resolve(rel);
        if (!host.exists() && !isSymlink(host)) {
            throw new FileNotFoundException("不存在：" + rel);
        }
        addDocRow(result, proj, rel, host);
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection,
                                      String sortOrder) throws FileNotFoundException {
        String[] proj = projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION;
        MatrixCursor result = new MatrixCursor(proj);

        String parentRel = decodeId(parentDocumentId);
        File dir = resolve(parentRel);
        if (!dir.isDirectory()) {
            throw new FileNotFoundException("不是目录：" + parentRel);
        }

        File[] raw = dir.listFiles();
        if (raw == null) return result;

        List<File> list = new ArrayList<>();
        Collections.addAll(list, raw);
        Collections.sort(list, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                boolean da = a.isDirectory();
                boolean db = b.isDirectory();
                if (da != db) return da ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });

        for (File f : list) {
            String name = f.getName();
            if (name.isEmpty() || name.equals(".") || name.equals("..")) continue;

            String childRel = parentRel.isEmpty() ? name : parentRel + "/" + name;
            File target;
            if (isSymlink(f)) {
                try {
                    target = resolve(childRel);
                } catch (FileNotFoundException e) {
                    continue;   /* 悬空链接不列出 */
                }
            } else {
                target = f;
            }
            if (!target.exists()) continue;
            if (!target.isDirectory() && !target.isFile()) continue; /* fifo/socket/设备不列出 */

            addDocRow(result, proj, childRel, target);
        }
        return result;
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode,
                                             CancellationSignal signal)
            throws FileNotFoundException {
        String rel = decodeId(documentId);
        File f = resolve(rel);
        if (f.isDirectory()) {
            throw new FileNotFoundException("目录不能用文件方式打开：" + rel);
        }
        if (!f.exists()) {
            throw new FileNotFoundException("文件不存在：" + rel);
        }

        if (mode == null) mode = "r";
        int flags;
        switch (mode) {
            case "r":
                flags = ParcelFileDescriptor.MODE_READ_ONLY;
                break;
            case "w":
            case "wt":
                flags = ParcelFileDescriptor.MODE_WRITE_ONLY
                        | ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_TRUNCATE;
                break;
            case "wa":
                flags = ParcelFileDescriptor.MODE_WRITE_ONLY
                        | ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_APPEND;
                break;
            case "rwt":
                flags = ParcelFileDescriptor.MODE_READ_WRITE
                        | ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_TRUNCATE;
                break;
            case "rw":
            default:
                flags = ParcelFileDescriptor.MODE_READ_WRITE
                        | ParcelFileDescriptor.MODE_CREATE;
                break;
        }
        return ParcelFileDescriptor.open(f, flags);
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        String parentRel = decodeId(parentDocumentId);
        File dir = resolve(parentRel);
        if (!dir.isDirectory()) {
            throw new FileNotFoundException("父目录不存在：" + parentRel);
        }
        String name = sanitizeName(displayName);
        File node = new File(dir, name);
        if (lexists(node)) {
            throw new FileNotFoundException("已存在同名文件：" + name);
        }

        if (Document.MIME_TYPE_DIR.equals(mimeType)) {
            if (!node.mkdir()) {
                throw new FileNotFoundException("创建目录失败：" + name);
            }
        } else {
            try {
                if (!node.createNewFile()) {
                    throw new FileNotFoundException("创建文件失败：" + name);
                }
            } catch (IOException e) {
                throw new FileNotFoundException("创建文件失败：" + e.getMessage());
            }
        }
        return encodeId(parentRel.isEmpty() ? name : parentRel + "/" + name);
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        String rel = decodeId(documentId);
        if (rel.isEmpty()) throw new FileNotFoundException("不能删除根目录");
        File node = hostOfNode(rel);
        if (!lexists(node)) throw new FileNotFoundException("不存在：" + rel);
        if (!deleteRecursive(node)) {
            throw new FileNotFoundException("删除失败：" + rel);
        }
    }

    private static boolean deleteRecursive(File f) {
        if (isSymlink(f) || !f.isDirectory()) {
            return f.delete();
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                if (!deleteRecursive(c)) return false;
            }
        }
        return f.delete();
    }

    @Override
    public String renameDocument(String documentId, String displayName)
            throws FileNotFoundException {
        String rel = decodeId(documentId);
        if (rel.isEmpty()) throw new FileNotFoundException("不能重命名根目录");
        String newName = sanitizeName(displayName);
        File node = hostOfNode(rel);
        if (!lexists(node)) throw new FileNotFoundException("不存在：" + rel);
        File dst = new File(node.getParentFile(), newName);
        if (lexists(dst)) {
            throw new FileNotFoundException("已存在同名文件：" + newName);
        }
        if (!node.renameTo(dst)) {
            throw new FileNotFoundException("重命名失败：" + rel);
        }
        String parent = parentRel(rel);
        return encodeId(parent.isEmpty() ? newName : parent + "/" + newName);
    }

    @Override
    public void removeDocument(String documentId, String parentDocumentId)
            throws FileNotFoundException {
        deleteDocument(documentId);
    }

    @Override
    public String moveDocument(String sourceDocumentId, String sourceParentDocumentId,
                               String targetParentDocumentId) throws FileNotFoundException {
        String rel = decodeId(sourceDocumentId);
        if (rel.isEmpty()) throw new FileNotFoundException("不能移动根目录");
        String name = baseRel(rel);
        String targetRel = decodeId(targetParentDocumentId);

        File src = hostOfNode(rel);
        if (!lexists(src)) throw new FileNotFoundException("源不存在：" + rel);
        File dstDir = resolve(targetRel);
        if (!dstDir.isDirectory()) {
            throw new FileNotFoundException("目标不是目录：" + targetRel);
        }
        File dst = new File(dstDir, name);
        if (lexists(dst)) {
            throw new FileNotFoundException("目标已存在：" + name);
        }
        if (!src.renameTo(dst)) {
            throw new FileNotFoundException("移动失败：" + rel);
        }
        return encodeId(targetRel.isEmpty() ? name : targetRel + "/" + name);
    }

    /**
     * 系统「文件」里从一个位置复制到另一个位置（例如手机「下载」→「AuraASL Linux 根目录」）。
     * 以前只实现了 move，没有 copy，文档上也没有 FLAG_SUPPORTS_COPY，系统文件管理器
     * 里选不中「复制」，目录也无法整体拷进来。
     */
    @Override
    public String copyDocument(String sourceDocumentId, String targetParentDocumentId)
            throws FileNotFoundException {
        String rel = decodeId(sourceDocumentId);
        if (rel.isEmpty()) throw new FileNotFoundException("不能复制根目录");
        String targetRel = decodeId(targetParentDocumentId);

        File srcNode = hostOfNode(rel);
        if (!lexists(srcNode)) throw new FileNotFoundException("源不存在：" + rel);
        File dstDir = resolve(targetRel);
        if (!dstDir.isDirectory()) {
            throw new FileNotFoundException("目标不是目录：" + targetRel);
        }

        String name = uniqueName(dstDir, baseRel(rel));
        File dst = new File(dstDir, name);
        try {
            copyNode(rel, dst, 0);
        } catch (IOException e) {
            deleteRecursive(dst);
            throw new FileNotFoundException("复制失败：" + e.getMessage());
        }
        return encodeId(targetRel.isEmpty() ? name : targetRel + "/" + name);
    }

    private static String uniqueName(File dir, String name) {
        if (!lexists(new File(dir, name))) return name;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            String cand = base + " (" + i + ")" + ext;
            if (!lexists(new File(dir, cand))) return cand;
        }
        return base + " " + System.currentTimeMillis() + ext;
    }

    /**
     * 按 chroot 语义递归复制。每一层都走 resolve(rel)，所以绝对符号链接
     * （/etc/alternatives/awk -> /usr/bin/mawk）也会落在 rootfs 内正确的位置，
     * 而不是按宿主根解析。深度上限防链接环。
     */
    private void copyNode(String srcRel, File dst, int depth) throws IOException {
        if (depth > 48) throw new IOException("目录层级过深（可能有符号链接环）");
        File src = resolve(srcRel);
        if (src.isDirectory()) {
            if (!dst.mkdirs() && !dst.isDirectory()) {
                throw new IOException("无法创建目录：" + dst.getName());
            }
            File[] children = src.listFiles();
            if (children == null) return;
            String prefix = srcRel.isEmpty() ? "" : srcRel + "/";
            for (File c : children) {
                String n = c.getName();
                if (n.isEmpty() || n.equals(".") || n.equals("..")) continue;
                copyNode(prefix + n, new File(dst, n), depth + 1);
            }
        } else if (src.isFile()) {
            File parent = dst.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("无法创建目录：" + parent.getName());
            }
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            long lm = src.lastModified();
            if (lm > 0) dst.setLastModified(lm);
        } else {
            throw new IOException("不支持的文档类型：" + srcRel);
        }
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        try {
            String parent = decodeId(parentDocumentId);
            String child = decodeId(documentId);
            if (parent.isEmpty()) return true;
            return child.startsWith(parent + "/");
        } catch (FileNotFoundException e) {
            return false;
        }
    }
}
