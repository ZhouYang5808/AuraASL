package com.AuraASL.browser;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 进程内本地 HTTP 代理，只绑定 127.0.0.1 随机端口。
 *
 * <ul>
 *   <li>明文 HTTP：改写请求头，按规则拦截、改状态码、改响应头、解压后替换文本正文并重算长度；</li>
 *   <li>HTTPS：WebView 发 CONNECT，这里只做域名级拦截（命中 block 规则返回 403），其余透明隧道转发；
 *       GET/HEAD 的正文改写由 WebView 拦截层完成。</li>
 * </ul>
 *
 * 纯 Java 实现，不依赖 Android，宿主 JVM 可直接跑单测。
 */
public final class LocalProxy implements Closeable {
    public interface Logger {
        void log(String line);
    }

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int CONNECT_ATTEMPT_TIMEOUT_MS = 5_000;
    private static final int DNS_TIMEOUT_MS = 6_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_BODY = 8 * 1024 * 1024;
    private static final int MAX_HEADER_LINE = 32 * 1024;

    public final AtomicLong httpCount = new AtomicLong();
    public final AtomicLong connectCount = new AtomicLong();
    public final AtomicLong rewrittenCount = new AtomicLong();
    public final AtomicLong blockedCount = new AtomicLong();

    private volatile RuleEngine engine;
    private volatile Logger logger;
    private volatile ExtensionPolicy extensionPolicy;
    private volatile ServerSocket serverSocket;
    private volatile boolean running;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "aura-proxy");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService dnsPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "aura-dns");
        t.setDaemon(true);
        return t;
    });

    public LocalProxy(RuleEngine engine) {
        this.engine = engine;
    }

    public void setEngine(RuleEngine engine) {
        this.engine = engine;
    }

    public void setLogger(Logger logger) {
        this.logger = logger;
    }

    public void setExtensionPolicy(ExtensionPolicy policy) {
        this.extensionPolicy = policy;
    }

    private ExtensionNetwork.Combined evalExtension(String url, String type, String method,
                                                     String initiator, boolean navigation) {
        ExtensionPolicy p = extensionPolicy;
        if (p == null) return null;
        try {
            return p.check(url, type, method, initiator, navigation);
        } catch (Throwable t) {
            log("extension policy error: " + t);
            return null;
        }
    }

    public synchronized int start() throws IOException {
        if (running) return serverSocket.getLocalPort();
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64);
        serverSocket = ss;
        running = true;
        pool.execute(this::acceptLoop);
        return ss.getLocalPort();
    }

    public int port() {
        ServerSocket s = serverSocket;
        return s == null ? -1 : s.getLocalPort();
    }

    @Override
    public void close() {
        running = false;
        ServerSocket s = serverSocket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        pool.shutdownNow();
        dnsPool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                client.setSoTimeout(READ_TIMEOUT_MS);
                client.setTcpNoDelay(true);
                pool.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (!running) return;
            }
        }
    }

    private void log(String s) {
        Logger l = logger;
        if (l != null) l.log(s);
    }

    private void handleClient(Socket client) {
        try (Socket c = client) {
            InputStream in = new BufferedInputStream(c.getInputStream());
            OutputStream out = new BufferedOutputStream(c.getOutputStream());
            String requestLine = readLine(in, MAX_HEADER_LINE);
            if (requestLine == null || requestLine.trim().isEmpty()) return;
            String[] parts = requestLine.trim().split("\\s+");
            if (parts.length < 3) {
                sendError(out, 400, "Bad Request");
                return;
            }
            String method = parts[0];
            String target = parts[1];
            String version = parts[2];
            TreeMap<String, String> headers = readRequestHeaders(in);
            if (headers == null) {
                sendError(out, 400, "Bad Request");
                return;
            }
            if (method.equalsIgnoreCase("CONNECT")) {
                connectCount.incrementAndGet();
                handleConnect(c, in, target, out);
            } else {
                httpCount.incrementAndGet();
                handleHttp(method, target, version, headers, in, out);
            }
        } catch (IOException ignored) {
        } catch (RuntimeException e) {
            log("proxy error: " + e);
        }
    }

    // ---------------------------------------------------------------- CONNECT

    private void handleConnect(Socket client, InputStream clientIn, String target,
                               OutputStream clientOut) throws IOException {
        String host;
        int port;
        if (target.startsWith("[")) {
            int end = target.indexOf(']');
            if (end < 0) {
                sendError(clientOut, 400, "Bad CONNECT");
                return;
            }
            host = target.substring(1, end);
            port = target.length() > end + 2 ? parsePort(target.substring(end + 2)) : 443;
        } else {
            int idx = target.lastIndexOf(':');
            host = idx > 0 ? target.substring(0, idx) : target;
            port = idx > 0 ? parsePort(target.substring(idx + 1)) : 443;
        }
        if (host.isEmpty() || port <= 0) {
            sendError(clientOut, 400, "Bad CONNECT");
            return;
        }
        RuleEngine.Plan plan = engine.match("https://" + host + "/");
        if (plan != null && plan.block) {
            blockedCount.incrementAndGet();
            log("CONNECT blocked " + host);
            sendError(clientOut, 403, "Blocked by AuraASL");
            return;
        }
        ExtensionNetwork.Combined ext = evalExtension("https://" + host + "/", "main_frame",
                "CONNECT", null, true);
        if (ext != null && ext.blocked && !ext.allowed) {
            blockedCount.incrementAndGet();
            log("CONNECT blocked by extension " + host);
            sendError(clientOut, 403, "Blocked by extension");
            return;
        }
        Socket upstream = null;
        try {
            upstream = connectUpstream(host, port);
            upstream.setSoTimeout(0);
            client.setSoTimeout(0);
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            clientOut.flush();
            final Socket up = upstream;
            final InputStream upIn = up.getInputStream();
            final OutputStream upOut = up.getOutputStream();
            pool.execute(() -> pipe(upIn, clientOut));
            // clientIn 是带缓冲的请求头读取流：客户端若把首段隧道数据与 CONNECT
            // 一起发来（例如 TLS ClientHello 提前到达），缓冲里的字节必须继续转发，
            // 不能改用 client.getInputStream() 把已读进缓冲的数据丢掉。
            pipe(clientIn, upOut);
        } catch (IOException e) {
            closeQuietly(upstream);
            try {
                sendError(clientOut, 502, "Bad Gateway");
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 解析主机并连接：IPv4 优先，逐地址尝试，单地址 5 秒、总共不超过 15 秒。
     *
     * 旧实现直接 new InetSocketAddress(host, port)，只取系统返回的第一个地址并死等 15 秒：
     * 手机上同一域名常同时有 A / AAAA 记录，先拿到 IPv6 但网络 IPv6 不通时会卡满 15 秒
     * 才失败（表现为页面超时）；改为按地址逐个重试后，坏地址失败会立即换下一个。
     */
    private Socket connectUpstream(String host, int port) throws IOException {
        List<InetAddress> addrs = resolveAll(host);
        IOException last = null;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS);
        for (InetAddress a : addrs) {
            long remainMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (remainMs <= 0) break;
            int timeout = (int) Math.max(1L, Math.min(CONNECT_ATTEMPT_TIMEOUT_MS, remainMs));
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(a, port), timeout);
                s.setTcpNoDelay(true);
                return s;
            } catch (IOException e) {
                last = e;
                closeQuietly(s);
                log("connect " + host + " -> " + a.getHostAddress() + ":" + port + " 失败: " + e.getMessage());
            }
        }
        if (last != null) throw last;
        throw new IOException("无法连接 " + host + ":" + port);
    }

    private List<InetAddress> resolveAll(String host) throws IOException {
        FutureTask<InetAddress[]> task = new FutureTask<>(() -> InetAddress.getAllByName(host));
        dnsPool.execute(task);
        try {
            InetAddress[] all = task.get(DNS_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            List<InetAddress> list = new ArrayList<>(Arrays.asList(all));
            list.sort((a, b) -> Boolean.compare(b instanceof Inet4Address, a instanceof Inet4Address));
            if (list.isEmpty()) throw new IOException("域名没有解析结果: " + host);
            return list;
        } catch (TimeoutException e) {
            task.cancel(true);
            throw new IOException("DNS 解析超时: " + host);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("DNS 解析被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw new IOException("DNS 解析失败: " + host
                    + (cause == null || cause.getMessage() == null ? "" : " (" + cause.getMessage() + ")"));
        }
    }

    /** 单向转发直到 EOF / 出错；任一端结束时关闭流入流出两边，让另一个方向也退出。 */
    private static void pipe(InputStream in, OutputStream out) {
        try {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    // ---------------------------------------------------------------- HTTP

    private void handleHttp(String method, String target, String version,
                            TreeMap<String, String> headers, InputStream clientIn,
                            OutputStream clientOut) throws IOException {
        URI uri;
        try {
            if (target.startsWith("http://") || target.startsWith("https://")) {
                uri = URI.create(target);
            } else {
                String host = headers.get("Host");
                if (host == null) {
                    sendError(clientOut, 400, "Missing Host");
                    return;
                }
                uri = URI.create("http://" + host + target);
            }
        } catch (IllegalArgumentException e) {
            sendError(clientOut, 400, "Bad URL");
            return;
        }
        if (!"http".equalsIgnoreCase(uri.getScheme())) {
            sendError(clientOut, 501, "Only http is proxied");
            return;
        }
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 80;
        if (host == null) {
            sendError(clientOut, 400, "Bad URL");
            return;
        }
        RuleEngine.Plan plan = engine.match(uri.toString());
        if (plan != null && plan.block) {
            blockedCount.incrementAndGet();
            log("HTTP blocked " + uri);
            sendError(clientOut, 403, "Blocked by AuraASL");
            return;
        }

        headers.remove("Proxy-Connection");
        headers.remove("Proxy-Authorization");
        if (!headers.containsKey("Host")) headers.put("Host", uri.getRawAuthority());
        headers.put("Connection", "close");
        if (plan != null) RuleEngine.applyHeaderRules(headers, plan.requestHeaders);

        // 扩展 DNR 规则（block / redirect / modifyHeaders）：先于请求体读取与上游连接
        ExtensionNetwork.Combined ext = evalExtension(uri.toString(),
                ExtensionNetwork.guessResourceType(method, uri.toString(), headers, false),
                method, null, false);
        if (ext != null && ext.blocked && !ext.allowed) {
            blockedCount.incrementAndGet();
            log("HTTP blocked by extension " + uri);
            sendError(clientOut, 403, "Blocked by extension");
            return;
        }
        String extRedirect = null;
        if (ext != null && !ext.allowed) {
            extRedirect = resolveExtensionRedirect(ext);
        }
        if (extRedirect != null) {
            rewrittenCount.incrementAndGet();
            log("HTTP redirected by extension " + uri + " -> " + extRedirect);
            sendRedirect(clientOut, extRedirect);
            return;
        }
        if (ext != null && !ext.requestHeaders.isEmpty()) {
            ExtensionNetwork.applyRequestOps(headers, ext.requestHeaders);
            rewrittenCount.incrementAndGet();
        }

        byte[] body = readRequestBody(clientIn, headers);
        if (body == null) {
            sendError(clientOut, 413, "Request too large");
            return;
        }
        // chunked 请求也统一按解出的长度重发；即使请求体为空也要清掉 Transfer-Encoding，
        // 否则上游会一直等一个永远不会出现的结束块。
        if (body.length > 0 || headers.containsKey("Transfer-Encoding")
                || headers.containsKey("Content-Length")) {
            headers.put("Content-Length", String.valueOf(body.length));
            headers.remove("Transfer-Encoding");
        }

        Socket upstream = null;
        boolean headerSent = false;
        try {
            upstream = connectUpstream(host, port);
            upstream.setSoTimeout(READ_TIMEOUT_MS);
            OutputStream upOut = new BufferedOutputStream(upstream.getOutputStream());
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
            StringBuilder sb = new StringBuilder();
            sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            sb.append("\r\n");
            upOut.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body.length > 0) upOut.write(body);
            upOut.flush();

            InputStream upIn = new BufferedInputStream(upstream.getInputStream());
            String statusLine = readLine(upIn, MAX_HEADER_LINE);
            if (statusLine == null) {
                sendError(clientOut, 502, "Empty upstream response");
                return;
            }
            int origCode = 502;
            String reason = "Bad Gateway";
            String[] sp = statusLine.trim().split("\\s+", 3);
            if (sp.length >= 2) {
                try {
                    origCode = Integer.parseInt(sp[1]);
                } catch (NumberFormatException ignored) {
                }
                reason = sp.length >= 3 ? sp[2] : "";
            }
            List<String[]> respHeaders = readResponseHeaders(upIn);
            TreeMap<String, String> respMap = toHeaderMap(respHeaders);

            boolean bodyReplace = plan != null && !plan.replacements.isEmpty();
            int outCode = (plan != null && plan.status != 0) ? plan.status : origCode;
            String outReason = (plan != null && plan.status != 0) ? reasonFor(outCode) : reason;
            boolean buffer = bodyReplace || outCode != origCode;

            if (buffer) {
                byte[] rawBody = readResponseBody(upIn, respMap, MAX_BODY);
                if (rawBody == null) {
                    sendError(clientOut, 502, "Response too large to rewrite");
                    return;
                }
                String ct = respMap.get("Content-Type");
                String enc = respMap.get("Content-Encoding");
                byte[] outBody = rawBody;
                boolean decoded = false;
                if (bodyReplace) {
                    byte[] plain = HttpRewrite.decode(rawBody, enc);
                    if (plain != null && HttpRewrite.isTextual(ct)) {
                        outBody = HttpRewrite.rewriteText(plain, ct, plan.replacements);
                        decoded = true;
                        if (!Arrays.equals(outBody, plain)) rewrittenCount.incrementAndGet();
                    }
                }
                List<String[]> outHeaders = new ArrayList<>();
                for (String[] h : respHeaders) {
                    String lower = h[0].toLowerCase(Locale.ROOT);
                    if (lower.equals("content-length") || lower.equals("transfer-encoding")
                            || lower.equals("connection")) continue;
                    if (decoded && lower.equals("content-encoding")) continue;
                    outHeaders.add(new String[]{h[0], h[1]});
                }
                outHeaders.add(new String[]{"Content-Length", String.valueOf(outBody.length)});
                outHeaders = applyResponseRules(outHeaders, plan == null ? null : plan.responseHeaders);
                if (ext != null && !ext.allowed) {
                    ExtensionNetwork.applyResponseOps(outHeaders, ext.responseHeaders);
                }
                writeResponseHead(clientOut, outCode, outReason, outHeaders);
                headerSent = true;
                clientOut.write(outBody);
                clientOut.flush();
            } else {
                List<String[]> outHeaders = new ArrayList<>();
                for (String[] h : respHeaders) {
                    if (h[0].equalsIgnoreCase("connection")) continue;
                    outHeaders.add(h);
                }
                outHeaders = applyResponseRules(outHeaders, plan == null ? null : plan.responseHeaders);
                if (ext != null && !ext.allowed) {
                    ExtensionNetwork.applyResponseOps(outHeaders, ext.responseHeaders);
                }
                writeResponseHead(clientOut, outCode, outReason, outHeaders);
                headerSent = true;
                streamResponseBody(upIn, clientOut, respMap);
                clientOut.flush();
            }
        } catch (IOException e) {
            if (!headerSent) {
                try {
                    sendError(clientOut, 502, "Bad Gateway");
                } catch (IOException ignored) {
                }
            }
        } finally {
            closeQuietly(upstream);
        }
    }

    private static List<String[]> applyResponseRules(List<String[]> headers, Map<String, String> rules) {
        List<String[]> out = new ArrayList<>(headers);
        if (rules != null) {
            for (Map.Entry<String, String> e : rules.entrySet()) {
                String name = e.getKey();
                String value = e.getValue();
                out.removeIf(h -> h[0].equalsIgnoreCase(name));
                if (value != null && !value.isEmpty()) {
                    out.add(new String[]{name, value});
                }
            }
        }
        out.removeIf(h -> h[0].equalsIgnoreCase("Connection"));
        out.add(new String[]{"Connection", "close"});
        return out;
    }

    private static void writeResponseHead(OutputStream out, int code, String reason,
                                          List<String[]> headers) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason == null ? "" : reason).append("\r\n");
        for (String[] h : headers) {
            sb.append(h[0]).append(": ").append(h[1]).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String reasonFor(int code) {
        switch (code) {
            case 200: return "OK";
            case 201: return "Created";
            case 204: return "No Content";
            case 301: return "Moved Permanently";
            case 302: return "Found";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            default: return "Status";
        }
    }

    private static void sendError(OutputStream out, int code, String message) throws IOException {
        String body = "<!doctype html><meta charset=\"utf-8\"><title>" + code + " " + escapeHtml(message) + "</title>"
                + "<body style=\"background:#0f1319;color:#e6edf3;font-family:sans-serif;padding:40px\">"
                + "<h2>" + code + " " + escapeHtml(message) + "</h2>"
                + "<p style=\"color:#8b949e\">AuraASL 浏览器本地代理</p></body>";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + message + "\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** 把扩展 DNR 的 redirect 解析为可发送的绝对地址；不合法则返回 null（请求照常继续）。 */
    private String resolveExtensionRedirect(ExtensionNetwork.Combined ext) {
        String target = ext.redirectUrl;
        if (target == null && ext.redirectPath != null) {
            ExtensionPolicy p = extensionPolicy;
            if (p != null && ext.redirectExtensionId != null) {
                try {
                    target = p.extensionResourceUrl(ext.redirectExtensionId, ext.redirectPath);
                } catch (Throwable ignored) {
                    target = null;
                }
            }
        }
        if (target == null) return null;
        if (!target.startsWith("http://") && !target.startsWith("https://")) return null;
        if (target.length() > 4096) return null;
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c <= 0x20 || c == 0x7f) return null;
        }
        return target;
    }

    private static void sendRedirect(OutputStream out, String location) throws IOException {
        String head = "HTTP/1.1 302 Found\r\n"
                + "Location: " + location + "\r\n"
                + "Content-Length: 0\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    // ---------------------------------------------------------------- body framing

    private static byte[] readRequestBody(InputStream in, TreeMap<String, String> headers) throws IOException {
        String te = headers.get("Transfer-Encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            return readChunked(in, MAX_BODY);
        }
        String cl = headers.get("Content-Length");
        if (cl == null) return new byte[0];
        long len = parseLong(cl.trim(), -1);
        if (len <= 0) return new byte[0];
        if (len > MAX_BODY) return null;
        byte[] buf = new byte[(int) len];
        readFully(in, buf, 0, buf.length);
        return buf;
    }

    private static byte[] readResponseBody(InputStream in, TreeMap<String, String> headers, int limit) throws IOException {
        String te = headers.get("Transfer-Encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            return readChunked(in, limit);
        }
        String cl = headers.get("Content-Length");
        if (cl != null) {
            long len = parseLong(cl.trim(), -1);
            if (len > limit) return null;
            if (len >= 0) {
                byte[] buf = new byte[(int) len];
                readFully(in, buf, 0, buf.length);
                return buf;
            }
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (bos.size() + n > limit) return null;
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static byte[] readChunked(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        while (true) {
            String line = readLine(in, 1024);
            if (line == null) throw new EOFException("chunked truncated");
            int semi = line.indexOf(';');
            String hex = (semi >= 0 ? line.substring(0, semi) : line).trim();
            if (hex.isEmpty()) continue;
            long size;
            try {
                size = Long.parseLong(hex, 16);
            } catch (NumberFormatException e) {
                throw new IOException("bad chunk size");
            }
            if (size == 0) {
                String t;
                while ((t = readLine(in, MAX_HEADER_LINE)) != null && !t.isEmpty()) {
                    // trailers ignored
                }
                break;
            }
            if (size < 0 || bos.size() + size > limit) return null;
            byte[] chunk = new byte[(int) size];
            readFully(in, chunk, 0, chunk.length);
            bos.write(chunk);
            readLine(in, 16);
        }
        return bos.toByteArray();
    }

    private static void streamResponseBody(InputStream in, OutputStream out,
                                           TreeMap<String, String> headers) throws IOException {
        String te = headers.get("Transfer-Encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            copyChunked(in, out);
            return;
        }
        String cl = headers.get("Content-Length");
        if (cl != null) {
            long len = parseLong(cl.trim(), -1);
            if (len >= 0) {
                copyFixed(in, out, len);
                return;
            }
        }
        copyUntilEof(in, out);
    }

    private static void copyChunked(InputStream in, OutputStream out) throws IOException {
        while (true) {
            String line = readLine(in, 1024);
            if (line == null) return;
            out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            int semi = line.indexOf(';');
            String hex = (semi >= 0 ? line.substring(0, semi) : line).trim();
            if (hex.isEmpty()) continue;
            long size;
            try {
                size = Long.parseLong(hex, 16);
            } catch (NumberFormatException e) {
                throw new IOException("bad chunk size");
            }
            if (size == 0) {
                String t;
                while ((t = readLine(in, MAX_HEADER_LINE)) != null) {
                    out.write((t + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    if (t.isEmpty()) break;
                }
                out.flush();
                return;
            }
            copyFixed(in, out, size);
            byte[] crlf = new byte[2];
            readFully(in, crlf, 0, 2);
            out.write(crlf);
        }
    }

    private static void copyFixed(InputStream in, OutputStream out, long len) throws IOException {
        byte[] buf = new byte[16 * 1024];
        long left = len;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) break;
            out.write(buf, 0, n);
            left -= n;
        }
    }

    private static void copyUntilEof(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
        }
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, off + got, len - got);
            if (n < 0) throw new EOFException("unexpected end of stream");
            got += n;
        }
    }

    // ---------------------------------------------------------------- header parsing

    private static TreeMap<String, String> readRequestHeaders(InputStream in) throws IOException {
        TreeMap<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        while (true) {
            String line = readLine(in, MAX_HEADER_LINE);
            if (line == null) return null;
            if (line.isEmpty()) return headers;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            String old = headers.get(name);
            headers.put(name, old == null ? value : old + ", " + value);
        }
    }

    private static List<String[]> readResponseHeaders(InputStream in) throws IOException {
        List<String[]> headers = new ArrayList<>();
        while (true) {
            String line = readLine(in, MAX_HEADER_LINE);
            if (line == null || line.isEmpty()) return headers;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            headers.add(new String[]{line.substring(0, colon).trim(), line.substring(colon + 1).trim()});
        }
    }

    private static TreeMap<String, String> toHeaderMap(List<String[]> headers) {
        TreeMap<String, String> map = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String[] h : headers) {
            String old = map.get(h[0]);
            map.put(h[0], old == null ? h[1] : old + ", " + h[1]);
        }
        return map;
    }

    private static String readLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (bos.size() == 0) return null;
                break;
            }
            if (b == '\n') break;
            if (bos.size() >= max) throw new IOException("header line too long");
            bos.write(b);
        }
        byte[] bytes = bos.toByteArray();
        int len = bytes.length;
        if (len > 0 && bytes[len - 1] == '\r') len--;
        return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
    }

    private static int parsePort(String s) {
        int p = (int) parseLong(s.trim(), -1);
        return p > 0 && p <= 65535 ? p : -1;
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s);
        } catch (Exception e) {
            return def;
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }
}
