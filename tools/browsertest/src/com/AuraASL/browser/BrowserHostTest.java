package com.AuraASL.browser;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;

/** 浏览器宿主端单测：规则解析、压缩/正文改写、本地代理请求/响应改写与 CONNECT 隧道。 */
public class BrowserHostTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        passed++;
    }

    private static void checkEq(String expected, String actual, String msg) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " | expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testRuleEngine();
        testRewrite();
        testProxy();
        System.out.println("BrowserHostTest OK (" + passed + " checks)");
    }

    // ------------------------------------------------------------ 规则引擎

    private static void testRuleEngine() throws Exception {
        String rules = ""
                + "# comment\n"
                + "rule first\n"
                + "  match *://example.com/*\n"
                + "  request X-Aura = one\n"
                + "  response X-Resp = a\n"
                + "  replace foo => bar\n"
                + "end\n"
                + "rule second\n"
                + "  match *://example.com/path*\n"
                + "  request X-Aura = two\n"
                + "  response X-Orig =\n"
                + "  status 404\n"
                + "end\n"
                + "rule ads\n"
                + "  match *://ads.example.net/*\n"
                + "  block\n"
                + "end\n";
        RuleEngine engine = RuleEngine.parse(rules);
        check(engine.rules().size() == 3, "parse 3 rules");
        RuleEngine.Plan p = engine.match("https://example.com/path/x");
        check(p != null, "path match");
        checkEq("two", p.requestHeaders.get("X-Aura"), "later rule overrides request header");
        checkEq("a", p.responseHeaders.get("X-Resp"), "response header merged");
        checkEq("", p.responseHeaders.get("X-Orig"), "empty value means remove");
        check(p.replacements.size() == 1 && "foo".equals(p.replacements.get(0).find), "replace merged");
        checkEq("bar", p.replacements.get(0).replace, "replace value");
        check(p.status == 404, "status merged");
        check(!p.block, "not blocked");

        RuleEngine.Plan b = engine.match("http://ads.example.net/x");
        check(b != null && b.block, "block rule matched");
        check(engine.match("https://other.com/") == null, "no rule -> null");

        TreeMap<String, String> h = RuleEngine.caseInsensitiveMap();
        h.put("x-aura", "old");
        h.put("Remove-Me", "1");
        RuleEngine.applyHeaderRules(h, p.requestHeaders);
        checkEq("two", h.get("X-Aura"), "case-insensitive overwrite");
        Map<String, String> rem = new LinkedHashMap<>();
        rem.put("remove-me", "");
        RuleEngine.applyHeaderRules(h, rem);
        check(!h.containsKey("Remove-Me"), "empty value removes header");

        boolean thrown = false;
        try {
            RuleEngine.parse("rule bad\n request X = 1\nend\n");
        } catch (IllegalArgumentException e) {
            thrown = true;
            check(e.getMessage().contains("match"), "missing match error: " + e.getMessage());
        }
        check(thrown, "rule without match rejected");

        thrown = false;
        try {
            RuleEngine.parse("rule bad\n match *\n replace onlyfind\nend\n");
        } catch (IllegalArgumentException e) {
            thrown = true;
            check(e.getMessage().contains("replace"), "bad replace error: " + e.getMessage());
        }
        check(thrown, "replace without => rejected");

        String def = new String(Files.readAllBytes(
                Paths.get("browser/src/main/assets/default_rules.txt")), StandardCharsets.UTF_8);
        RuleEngine de = RuleEngine.parse(def);
        check(de.rules().size() >= 2, "default rules parse: " + de.rules().size());
        RuleEngine.Plan dp = de.match("https://httpbin.org/html");
        check(dp != null, "default rule matches httpbin");
        checkEq("AuraASL-Browser", dp.requestHeaders.get("X-Aura-Client"), "default request header");
        check(dp.replacements.size() == 1, "default body replacement");
    }

    // ------------------------------------------------------------ 压缩与正文

    private static void testRewrite() throws Exception {
        String html = "<h1>Hello Herman Melville</h1>";
        byte[] gz = gzip(html.getBytes(StandardCharsets.UTF_8));
        byte[] plain = HttpRewrite.decode(gz, "gzip");
        checkEq(html, new String(plain, StandardCharsets.UTF_8), "gzip decode");
        check(HttpRewrite.decode(new byte[]{1, 2, 3}, "br") == null, "br unsupported returns null");
        check(HttpRewrite.decode(new byte[]{1, 2, 3}, "") != null, "identity passthrough");

        List<RuleEngine.Replacement> reps = Collections.singletonList(
                new RuleEngine.Replacement("Herman Melville", "AuraASL Browser"));
        byte[] rewritten = HttpRewrite.rewriteText(plain, "text/html; charset=utf-8", reps);
        checkEq("<h1>Hello AuraASL Browser</h1>", new String(rewritten, StandardCharsets.UTF_8), "text rewrite");
        check(HttpRewrite.charsetOf("text/html; charset=\"UTF-8\"").equalsIgnoreCase("utf-8"), "charset parse");
        checkEq("text/html", HttpRewrite.mimeOf("text/html; charset=UTF-8"), "mime parse");
        check(!HttpRewrite.isTextual("image/png"), "image not textual");
        check(HttpRewrite.isTextual("application/javascript"), "javascript textual");

        byte[] bin = new byte[]{0, 1, 2, 3};
        check(HttpRewrite.rewriteText(bin, "image/png", reps) == bin, "binary body untouched");
    }

    // ------------------------------------------------------------ 本地代理

    private static void testProxy() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", ex -> {
            String body = readAll(ex.getRequestBody());
            String ua = ex.getRequestHeaders().getFirst("User-Agent");
            String resp = "method=" + ex.getRequestMethod()
                    + "\nx-aura=" + ex.getRequestHeaders().getFirst("X-Aura-Test")
                    + "\nua=" + ua
                    + "\nquery=" + ex.getRequestURI().getRawQuery()
                    + "\nbody=" + body + "\n";
            ex.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            ex.getResponseHeaders().add("X-Orig", "yes");
            send(ex, 200, resp.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/html", ex -> {
            byte[] raw = "<h1>Hello Herman Melville</h1>".getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream gz = new ByteArrayOutputStream();
            try (GZIPOutputStream g = new GZIPOutputStream(gz)) {
                g.write(raw);
            }
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.getResponseHeaders().add("Content-Encoding", "gzip");
            ex.getResponseHeaders().add("X-Orig", "keep");
            send(ex, 200, gz.toByteArray());
        });
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "browsertest-http");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        int srvPort = server.getAddress().getPort();

        String rules = ""
                + "rule inject\n"
                + "  match *://127.0.0.1:*/*\n"
                + "  request X-Aura-Test = from-rule\n"
                + "  response X-Aura-Resp = rewritten\n"
                + "end\n"
                + "rule html\n"
                + "  match *://127.0.0.1:*/html\n"
                + "  replace Herman Melville => AuraASL Browser\n"
                + "  response X-Aura-Body = yes\n"
                + "end\n"
                + "rule statusrule\n"
                + "  match *://127.0.0.1:*/echo?status=1*\n"
                + "  status 418\n"
                + "end\n"
                + "rule strip\n"
                + "  match *://127.0.0.1:*/echo?strip=1*\n"
                + "  request User-Agent =\n"
                + "  response X-Orig =\n"
                + "end\n"
                + "rule blocked\n"
                + "  match *://127.0.0.1:*/blocked\n"
                + "  block\n"
                + "end\n"
                + "rule conblock\n"
                + "  match *://blocked.test/*\n"
                + "  block\n"
                + "end\n";

        LocalProxy proxy = new LocalProxy(RuleEngine.parse(rules));
        int pport = proxy.start();
        try {
            Map<String, String> host = headers("Host", "127.0.0.1:" + srvPort);

            // 1) GET：注入请求头 + 响应头
            String r1 = proxyRequest(pport, "GET", "http://127.0.0.1:" + srvPort + "/echo?x=1", host, null);
            check(r1.startsWith("HTTP/1.1 200"), "GET status: " + firstLine(r1));
            check(r1.contains("x-aura=from-rule"), "GET request header injected: " + r1);
            check(r1.contains("X-Aura-Resp: rewritten"), "GET response header injected: " + r1);
            check(r1.contains("query=x=1"), "GET query preserved");

            // 2) POST：请求体透传 + 请求头改写
            byte[] postBody = "hello=world".getBytes(StandardCharsets.UTF_8);
            Map<String, String> ph = headers("Host", "127.0.0.1:" + srvPort,
                    "Content-Type", "application/x-www-form-urlencoded");
            String r2 = proxyRequest(pport, "POST", "http://127.0.0.1:" + srvPort + "/echo?post=1", ph, postBody);
            check(r2.startsWith("HTTP/1.1 200"), "POST status");
            check(r2.contains("method=POST"), "POST method forwarded");
            check(r2.contains("body=hello=world"), "POST body forwarded: " + r2);
            check(r2.contains("x-aura=from-rule"), "POST request header injected");

            // 3) gzip 响应：解码、替换正文、去掉 Content-Encoding、重算长度
            String r3 = proxyRequest(pport, "GET", "http://127.0.0.1:" + srvPort + "/html", host, null);
            check(r3.startsWith("HTTP/1.1 200"), "html status: " + firstLine(r3));
            check(!r3.toLowerCase().contains("content-encoding"), "gzip Content-Encoding removed: " + r3);
            check(r3.contains("<h1>Hello AuraASL Browser</h1>"), "gzip body replaced: " + r3);
            check(r3.contains("X-Aura-Body: yes"), "html rule response header");
            check(r3.contains("X-Aura-Resp: rewritten"), "global response header merged");
            String body3 = r3.substring(r3.indexOf("\r\n\r\n") + 4);
            check(body3.equals("<h1>Hello AuraASL Browser</h1>"), "html body exact: " + body3);
            check(r3.contains("Content-Length: " + body3.getBytes(StandardCharsets.UTF_8).length),
                    "content-length recalculated: " + r3);

            // 4) status 改写（非压缩路径也缓冲后重写）
            String r4 = proxyRequest(pport, "GET", "http://127.0.0.1:" + srvPort + "/echo?status=1", host, null);
            check(r4.startsWith("HTTP/1.1 418"), "status override: " + firstLine(r4));
            check(r4.contains("method=GET"), "status override keeps body");

            // 5) 删除请求头 / 响应头
            Map<String, String> sh = headers("Host", "127.0.0.1:" + srvPort, "User-Agent", "old-agent");
            String r5 = proxyRequest(pport, "GET", "http://127.0.0.1:" + srvPort + "/echo?strip=1", sh, null);
            check(r5.contains("ua=null"), "User-Agent removed: " + r5);
            check(!r5.contains("X-Orig"), "X-Orig removed: " + r5);
            check(r5.contains("X-Aura-Resp: rewritten"), "other response header kept");

            // 6) block -> 403
            String r6 = proxyRequest(pport, "GET", "http://127.0.0.1:" + srvPort + "/blocked", host, null);
            check(r6.startsWith("HTTP/1.1 403"), "block 403: " + firstLine(r6));
            check(r6.contains("Blocked by AuraASL"), "block body");

            // 7) CONNECT 隧道透传（不改写内部请求）
            String tunnel = connectAndGet(pport, srvPort, "/echo?tunnel=1");
            check(tunnel.startsWith("HTTP/1.1 200"), "tunnel inner status: " + firstLine(tunnel));
            check(tunnel.contains("query=tunnel=1"), "tunnel content");
            check(tunnel.contains("x-aura=null"), "tunnel does not inject inner header: " + tunnel);

            // 7a) CONNECT 头与首段隧道数据同包到达：缓冲里的字节不能丢
            String early = connectPipelined(pport, "127.0.0.1", srvPort, "/echo?early=1");
            check(early.startsWith("HTTP/1.1 200"), "pipelined tunnel status: " + firstLine(early));
            check(early.contains("query=early=1"), "pipelined tunnel content: " + early);

            // 7b) 域名多地址解析：IPv4 优先 + 逐地址重试（localhost 可能同时有 ::1 与 127.0.0.1）
            String multi = connectAndGetHost(pport, "localhost", srvPort, "/echo?multi=1");
            check(multi.startsWith("HTTP/1.1 200"), "multi-addr tunnel status: " + firstLine(multi));
            check(multi.contains("query=multi=1"), "multi-addr tunnel content: " + multi);

            // 8) CONNECT block -> 403（不解析、不连接目标）
            try (Socket s = new Socket("127.0.0.1", pport)) {
                s.setSoTimeout(5000);
                OutputStream out = s.getOutputStream();
                out.write(("CONNECT blocked.test:443 HTTP/1.1\r\nHost: blocked.test:443\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                String blocked = readAll(s.getInputStream());
                check(blocked.startsWith("HTTP/1.1 403"), "CONNECT block 403: " + firstLine(blocked));
            }

            check(proxy.rewrittenCount.get() >= 1, "rewrite counter");
            check(proxy.blockedCount.get() >= 2, "block counter: " + proxy.blockedCount.get());
        } finally {
            proxy.close();
            server.stop(0);
        }
    }

    private static void send(HttpExchange ex, int code, byte[] body) throws IOException {
        try {
            ex.sendResponseHeaders(code, body.length);
            ex.getResponseBody().write(body);
        } finally {
            ex.close();
        }
    }

    private static Map<String, String> headers(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static String proxyRequest(int proxyPort, String method, String url,
                                       Map<String, String> headers, byte[] body) throws IOException {
        try (Socket s = new Socket("127.0.0.1", proxyPort)) {
            s.setSoTimeout(8000);
            OutputStream out = s.getOutputStream();
            StringBuilder sb = new StringBuilder();
            sb.append(method).append(' ').append(url).append(" HTTP/1.1\r\n");
            boolean hasConn = false;
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                if (e.getKey().equalsIgnoreCase("Connection")) hasConn = true;
            }
            if (!hasConn) sb.append("Connection: close\r\n");
            if (body != null) sb.append("Content-Length: ").append(body.length).append("\r\n");
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body != null) out.write(body);
            out.flush();
            return readAll(s.getInputStream());
        }
    }

    private static String connectAndGet(int proxyPort, int targetPort, String path) throws IOException {
        return connectAndGetHost(proxyPort, "127.0.0.1", targetPort, path);
    }

    private static String connectAndGetHost(int proxyPort, String targetHost, int targetPort, String path)
            throws IOException {
        try (Socket s = new Socket("127.0.0.1", proxyPort)) {
            s.setSoTimeout(8000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(("CONNECT " + targetHost + ":" + targetPort + " HTTP/1.1\r\nHost: "
                    + targetHost + ":" + targetPort + "\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String status = readLine(in);
            if (status == null || !status.startsWith("HTTP/1.1 200")) {
                return String.valueOf(status);
            }
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                // skip tunnel response headers
            }
            out.write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return readAll(in);
        }
    }

    /** 把 CONNECT 与隧道内首个请求拼在同一次 write 里发出去，验证代理不丢已读入缓冲的字节。 */
    private static String connectPipelined(int proxyPort, String targetHost, int targetPort, String path)
            throws IOException {
        try (Socket s = new Socket("127.0.0.1", proxyPort)) {
            s.setSoTimeout(8000);
            String req = "CONNECT " + targetHost + ":" + targetPort + " HTTP/1.1\r\nHost: "
                    + targetHost + ":" + targetPort + "\r\n\r\n"
                    + "GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n";
            s.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            InputStream in = s.getInputStream();
            String status = readLine(in);
            if (status == null || !status.startsWith("HTTP/1.1 200")) {
                return String.valueOf(status);
            }
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                // skip tunnel response headers
            }
            return readAll(in);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        if (b < 0 && bos.size() == 0) return null;
        return new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static String firstLine(String s) {
        int idx = s.indexOf('\n');
        return (idx >= 0 ? s.substring(0, idx) : s).trim();
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(raw);
        }
        return bos.toByteArray();
    }
}
