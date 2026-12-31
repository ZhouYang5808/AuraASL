package com.AuraASL.browser;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/** 浏览器下载核心宿主单测：文件名解析 / 清洗 / 重名 / HTTP 下载与重定向 / data: URL / 错误。 */
public class DownloadHostTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        passed++;
    }

    private static void checkEq(String expected, String actual, String msg) {
        if (!(expected == null ? actual == null : expected.equals(actual))) {
            throw new AssertionError(msg + " | expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testNames();
        testHttp();
        testDataUrl();
        System.out.println("DownloadHostTest OK (" + passed + " checks)");
    }

    private static void testNames() {
        checkEq("code_arm64.deb",
                DownloadCore.filenameFromContentDisposition("attachment; filename=\"code_arm64.deb\""),
                "quoted filename");
        checkEq("plain.txt",
                DownloadCore.filenameFromContentDisposition("attachment; filename=plain.txt"),
                "unquoted filename");
        checkEq("a;b.txt",
                DownloadCore.filenameFromContentDisposition("inline; filename=\"a;b.txt\""),
                "quoted semicolon");
        checkEq("中文 文件.zip",
                DownloadCore.filenameFromContentDisposition(
                        "attachment; filename=\"fallback.zip\"; filename*=UTF-8''%E4%B8%AD%E6%96%87%20%E6%96%87%E4%BB%B6.zip"),
                "filename* takes precedence");
        check(DownloadCore.filenameFromContentDisposition("inline") == null, "no filename -> null");
        check(DownloadCore.filenameFromContentDisposition(null) == null, "null cd -> null");

        checkEq("code_arm64.deb",
                DownloadCore.filenameFromUrl("https://example.com/a/b/code_arm64.deb?x=1#f"),
                "url path name");
        checkEq("我的 书.pdf",
                DownloadCore.filenameFromUrl("https://example.com/%E6%88%91%E7%9A%84%20%E4%B9%A6.pdf"),
                "url percent decoded");
        check(DownloadCore.filenameFromUrl("https://example.com/") == null, "url dir -> null");

        checkEq("download", DownloadCore.sanitizeFileName(""), "empty -> download");
        checkEq("download", DownloadCore.sanitizeFileName("..."), "dots -> download");
        String bad = DownloadCore.sanitizeFileName("../..\\evil/na?me.txt");
        check(!bad.contains("/") && !bad.contains("\\") && !bad.contains("?"), "illegal chars removed: " + bad);
        check(bad.endsWith(".txt"), "extension kept: " + bad);
        check(DownloadCore.sanitizeFileName("a".repeat(300) + ".bin").length() <= 120, "name length capped");
        check(DownloadCore.sanitizeFileName("\"quoted.txt\"").equals("quoted.txt"), "quotes stripped");

        try {
            File dir = Files.createTempDirectory("dl-names").toFile();
            File first = DownloadCore.uniqueFile(dir, "a.deb");
            checkEq("a.deb", first.getName(), "first name");
            check(first.createNewFile(), "create first");
            File second = DownloadCore.uniqueFile(dir, "a.deb");
            checkEq("a (1).deb", second.getName(), "second gets suffix");
            check(second.createNewFile(), "create second");
            checkEq("a (2).deb", DownloadCore.uniqueFile(dir, "a.deb").getName(), "third gets suffix");
            File noExt = new File(dir, "README");
            check(noExt.createNewFile(), "create no-ext");
            checkEq("README (1)", DownloadCore.uniqueFile(dir, "README").getName(), "suffix without ext");
            dir.delete();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void testHttp() throws Exception {
        final byte[] payload = new byte[300 * 1024 + 17];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31 + 7);
        final AtomicReference<String> seenCookie = new AtomicReference<>();
        final AtomicReference<String> seenUa = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/file", ex -> {
            seenCookie.set(ex.getRequestHeaders().getFirst("Cookie"));
            seenUa.set(ex.getRequestHeaders().getFirst("User-Agent"));
            ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
            ex.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"code_arm64.deb\"");
            send(ex, 200, payload);
        });
        server.createContext("/redirect", ex -> {
            ex.getResponseHeaders().add("Location", "/file?from=redirect");
            send(ex, 302, new byte[0]);
        });
        server.createContext("/pkg/tool-1.0.zip", ex -> {
            ex.getResponseHeaders().add("Content-Type", "application/zip");
            send(ex, 200, "ZIPDATA".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/missing", ex -> send(ex, 404, "nope".getBytes(StandardCharsets.UTF_8)));
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "downloadtest-http");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        int port = server.getAddress().getPort();
        File dir = Files.createTempDirectory("dl-http").toFile();
        try {
            // 1) 正常下载 + Content-Disposition 文件名 + Cookie / UA 透传 + 进度回调
            final List<String> events = new ArrayList<>();
            File f = DownloadCore.download("http://127.0.0.1:" + port + "/file",
                    "AuraTestUA/1.0", "sid=abc; theme=dark", null, dir,
                    new DownloadCore.Listener() {
                        @Override
                        public void onStart(String fileName, long totalBytes) {
                            events.add("start:" + fileName + ":" + totalBytes);
                        }

                        @Override
                        public void onProgress(long done, long totalBytes) {
                            events.add("progress:" + done + "/" + totalBytes);
                        }
                    });
            checkEq("code_arm64.deb", f.getName(), "response cd filename used");
            check(Arrays.equals(payload, Files.readAllBytes(f.toPath())), "content exact");
            checkEq("sid=abc; theme=dark", seenCookie.get(), "cookie forwarded");
            checkEq("AuraTestUA/1.0", seenUa.get(), "ua forwarded");
            check(!events.isEmpty() && events.get(0).equals("start:code_arm64.deb:" + payload.length),
                    "onStart filename/total: " + events);
            check(events.get(events.size() - 1).equals("progress:" + payload.length + "/" + payload.length),
                    "final progress: " + events.get(events.size() - 1));
            check(!new File(dir, "code_arm64.deb.part").exists(), "part file cleaned");

            // 2) 重定向后按最后一跳的 Content-Disposition 命名
            File f2 = DownloadCore.download("http://127.0.0.1:" + port + "/redirect",
                    null, null, null, dir, null);
            checkEq("code_arm64 (1).deb", f2.getName(), "redirect + duplicate name suffix");
            check(Arrays.equals(payload, Files.readAllBytes(f2.toPath())), "redirect content exact");

            // 3) 无 Content-Disposition 时用 URL 路径末段
            File f3 = DownloadCore.download("http://127.0.0.1:" + port + "/pkg/tool-1.0.zip",
                    null, null, null, dir, null);
            checkEq("tool-1.0.zip", f3.getName(), "url path fallback name");
            checkEq("ZIPDATA", new String(Files.readAllBytes(f3.toPath()), StandardCharsets.UTF_8), "url fallback content");

            // 4) 监听器给的 Content-Disposition 兜底（响应里没有时）
            File f4 = DownloadCore.download("http://127.0.0.1:" + port + "/pkg/tool-1.0.zip",
                    null, null, "attachment; filename=\"suggested.bin\"", dir, null);
            checkEq("suggested.bin", f4.getName(), "suggested cd fallback");

            // 5) 404 -> 抛错且不留文件
            boolean threw = false;
            try {
                DownloadCore.download("http://127.0.0.1:" + port + "/missing", null, null, null, dir, null);
            } catch (IOException e) {
                threw = e.getMessage() != null && e.getMessage().contains("404");
            }
            check(threw, "404 throws with status");
            check(!new File(dir, "missing").exists() && !new File(dir, "missing.part").exists(), "404 leaves no file");
        } finally {
            server.stop(0);
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    private static void testDataUrl() throws Exception {
        File dir = Files.createTempDirectory("dl-data").toFile();
        try {
            File f1 = DownloadCore.download("data:text/plain;base64,aGVsbG8=",
                    null, null, null, dir, null);
            checkEq("hello", new String(Files.readAllBytes(f1.toPath()), StandardCharsets.UTF_8), "base64 data url");
            check(f1.getName().endsWith(".txt"), "mime -> extension: " + f1.getName());

            File f2 = DownloadCore.download("data:,A%20B%2BC", null, null, null, dir, null);
            checkEq("A B+C", new String(Files.readAllBytes(f2.toPath()), StandardCharsets.UTF_8), "plain data url");

            File f3 = DownloadCore.download("data:text/plain;base64,aGk=", null, null,
                    "attachment; filename=\"note.md\"", dir, null);
            checkEq("note.md", f3.getName(), "data url + suggested name");

            boolean threw = false;
            try {
                DownloadCore.download("blob:https://example.com/abc", null, null, null, dir, null);
            } catch (IOException e) {
                threw = true;
            }
            check(threw, "blob url rejected with message");
        } finally {
            File[] fs = dir.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            dir.delete();
        }
    }

    private static void send(HttpExchange ex, int code, byte[] body) throws IOException {
        try {
            ex.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
            if (body.length > 0) ex.getResponseBody().write(body);
        } finally {
            ex.close();
        }
    }
}
