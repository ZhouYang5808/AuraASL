package com.auraasl.core;
import android.content.Context;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class GuestFilesHostTest {
    static int fails;
    static void check(boolean ok, String m) { if (!ok) { fails++; System.out.println("FAIL: " + m); } }
    public static void main(String[] a) throws Exception {
        File base = new File("/tmp/auraasl_guestftest/work");
        delete(base);
        File root = new File(base, "rootfs");
        new File(root, "root/Desktop").mkdirs();
        new File(root, "root/.bashrc").mkdirs();
        new File(root, "etc").mkdirs();
        new File(root, "mnt/phone").mkdirs();
        new File(root, "sdcard").mkdirs();
        Files.write(new File(root, "root/README.txt").toPath(), "hello rootfs\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(root, "etc/os-release").toPath(), "Ubuntu 24.04\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(root, "bin.dat").toPath(), new byte[]{1,0,2,3});
        Files.write(new File(root, "root/weird\tname.txt").toPath(), "x".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(new File(root, "root/evil").toPath(), Paths.get("/etc"));
        File share = new File(base, "ext/AuraASL");
        share.mkdirs();
        Files.write(new File(share, "aura-note.txt").toPath(), "from phone\n".getBytes(StandardCharsets.UTF_8));
        new File(base, "ext/DCIM").mkdirs();
        new File(base, "ext/AuraASL/相机").mkdirs();
        SharedFolders.ext = new File(base, "ext");

        GuestFiles gf = new GuestFiles(new Context(3f), root);
        String l = gf.list("/root");
        check(l.startsWith("OK\n"), "list root OK: " + l);
        check(l.contains("d\tDesktop\t0\n"), "根目录含 Desktop: " + l);
        check(l.contains("d\t共享文件夹\t0\n"), "根目录虚拟含共享文件夹: " + l);
        check(!new File(root, "root/共享文件夹").exists(), "rootfs 里不放共享文件夹符号链接");
        check(l.contains("f\tREADME.txt\t13\n"), "README 大小: " + l);
        check(l.contains("f\tweird\\tname.txt\t1\n"), "名称转义: " + l);
        check(l.contains("\t.bashrc\t"), ".bashrc 照常列出由界面决定隐藏");
        // 共享文件夹经符号链接映射到手机目录
        String sh = gf.list("/root/共享文件夹");
        check(sh.startsWith("OK\n") && sh.contains("f\taura-note.txt\t11\n") && sh.contains("d\t相机\t0\n"), "共享文件夹映射: " + sh);
        String mp = gf.list("/mnt/phone");
        check(mp.contains("aura-note.txt"), "/mnt/phone 映射: " + mp);
        String sd = gf.list("/sdcard");
        check(sd.contains("d\tAuraASL\t0\n") && sd.contains("d\tDCIM\t0\n"), "/sdcard 映射: " + sd);
        // 越界符号链接与非法路径
        check(gf.list("/root/evil").startsWith("ERR\t"), "绝对符号链接越界拒绝: " + gf.list("/root/evil"));
        check(gf.read("/root/evil/passwd", 100).startsWith("ERR\t"), "越界读拒绝");
        check(gf.list("/root/../../etc").startsWith("OK\n"), "词法 .. 收敛到 rootfs/etc（仍是 rootfs 内）");
        check(gf.list("/root/x\0y").startsWith("ERR\t"), "NUL 拒绝");
        check(gf.list("/root/不存在").startsWith("ERR\t目录不存在"), "目录不存在");
        check(gf.list("/root/README.txt").startsWith("ERR\t不是目录"), "对文件列目录报错");
        // 读
        String r = gf.read("/root/README.txt", 1024);
        check(r.equals("OK\t13\tT\t0\nhello rootfs\n"), "读文本: [" + r + "]");
        String rt = gf.read("/root/README.txt", 6);
        check(rt.startsWith("OK\t13\tT\t1\n") && rt.endsWith("hello "), "读截断: [" + rt + "]");
        String rb = gf.read("/bin.dat", 100);
        check(rb.startsWith("OK\t4\tB\t0\n"), "二进制: [" + rb + "]");
        String rh = gf.read("/root/共享文件夹/aura-note.txt", 100);
        check(rh.endsWith("from phone\n"), "读共享文件: [" + rh + "]");
        // 写
        String w = gf.write("/root/README.txt", "新内容\n");
        check(w.startsWith("OK\t") && new String(Files.readAllBytes(new File(root, "root/README.txt").toPath()), StandardCharsets.UTF_8).equals("新内容\n"), "写文件: " + w);
        check(gf.write("/root", "x").startsWith("ERR\t"), "不能写根目录");
        check(gf.write("/root/Desktop", "x").startsWith("ERR\t"), "不能写目录");
        check(gf.write("/root/evil/x", "bad").startsWith("ERR\t"), "越界写拒绝");
        String ws = gf.write("/root/共享文件夹/aura-note.txt", "phone updated");
        check(ws.startsWith("OK\t") && new String(Files.readAllBytes(new File(share, "aura-note.txt").toPath()), StandardCharsets.UTF_8).equals("phone updated"), "写共享文件: " + ws);
        check(gf.list("/root/共享文件夹").equals("OK\nf\taura-note.txt\t12\n") || gf.list("/root/共享文件夹").contains("aura-note.txt"), "虚拟入口列共享目录");
        // 新建文件（在共享目录）
        check(gf.write("/mnt/phone/new.txt", "abc").startsWith("OK\t"), "共享目录新建文件");
        check(gf.list("/root/共享文件夹").contains("f\tnew.txt\t3\n"), "新文件可见");
        System.out.println(fails == 0 ? "GuestFilesHostTest OK" : "GuestFilesHostTest FAILED " + fails);
        if (fails > 0) System.exit(1);
    }
    static void delete(File f) { if (f.isDirectory()) { File[] l = f.listFiles(); if (l != null) for (File c : l) delete(c); } f.delete(); }
}
