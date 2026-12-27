package com.AuraASL.browser;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 扩展兼容层宿主单测：MiniJson / manifest / 扩展包 / 仓库 / DNR 规则 / 本地代理接入。 */
public class ExtensionHostTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        passed++;
    }

    private static void checkEq(String expected, String actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " | expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testJson();
        testManifest();
        testPackage();
        testStore();
        testNetwork();
        testStorageHelpers();
        testSampleExtension();
        testProxyWithExtensions();
        System.out.println("ExtensionHostTest OK (" + passed + " checks)");
    }

    // ------------------------------------------------------------ JSON

    private static void testJson() {
        Object v = MiniJson.parse("{\"a\":[1,2.5,true,null,\"x\\n\\u4e2d\\u6587\"],\"b\":{\"c\":-3}}");
        Map<String, Object> m = MiniJson.asMap(v);
        check(m != null, "parse object");
        List<Object> a = MiniJson.asList(m.get("a"));
        check(a != null && a.size() == 5, "parse array");
        check(Long.valueOf(1).equals(a.get(0)), "int value");
        check(a.get(1) instanceof Double && Math.abs((Double) a.get(1) - 2.5) < 1e-9, "double value");
        check(Boolean.TRUE.equals(a.get(2)), "bool value");
        check(a.get(3) == null, "null value");
        checkEq("x\n中文", (String) a.get(4), "escape + unicode");
        check(Long.valueOf(-3).equals(MiniJson.asMap(m.get("b")).get("c")), "negative int");

        String again = MiniJson.stringify(m);
        Map<String, Object> round = MiniJson.asMap(MiniJson.parse(again));
        check(round != null && MiniJson.stringify(round).equals(again), "roundtrip stringify");

        boolean thrown = false;
        try {
            MiniJson.parse("{\"a\":}");
        } catch (IllegalArgumentException e) {
            thrown = true;
        }
        check(thrown, "invalid json rejected");
        thrown = false;
        try {
            MiniJson.parse("[1,2] trailing");
        } catch (IllegalArgumentException e) {
            thrown = true;
        }
        check(thrown, "trailing content rejected");
        checkEq("{\"s\":\"a\\\"b\\\\c\"}", MiniJson.stringify(Collections.singletonMap("s", "a\"b\\c")),
                "string escaping");
    }

    // ------------------------------------------------------------ manifest

    private static final String MV3_MANIFEST = ""
            + "{\n"
            + "  \"manifest_version\": 3,\n"
            + "  \"name\": \"__MSG_extName__\",\n"
            + "  \"version\": \"1.2.3\",\n"
            + "  \"description\": \"Demo ext\",\n"
            + "  \"default_locale\": \"zh_CN\",\n"
            + "  \"permissions\": [\"storage\", \"scripting\", \"https://api.example.com/*\"],\n"
            + "  \"host_permissions\": [\"*://*.example.com/*\"],\n"
            + "  \"background\": {\"service_worker\": \"sw.js\"},\n"
            + "  \"action\": {\"default_popup\": \"popup.html\", \"default_title\": \"__MSG_actionTitle__\"},\n"
            + "  \"content_scripts\": [\n"
            + "    {\"matches\": [\"*://*.example.com/*\"], \"exclude_matches\": [\"*://admin.example.com/*\"],\n"
            + "     \"js\": [\"cs.js\"], \"css\": [\"cs.css\"], \"run_at\": \"document_end\", \"all_frames\": true},\n"
            + "    {\"matches\": [\"<all_urls>\"], \"js\": [\"all.js\"]}\n"
            + "  ],\n"
            + "  \"declarative_net_request\": {\"rule_resources\": [\n"
            + "    {\"id\": \"r1\", \"enabled\": true, \"path\": \"rules.json\"},\n"
            + "    {\"id\": \"r2\", \"enabled\": false, \"path\": \"rules2.json\"}\n"
            + "  ]}\n"
            + "}";

    private static final String MV3_MESSAGES = "{\"extName\":{\"message\":\"示例扩展\"},"
            + "\"actionTitle\":{\"message\":\"点我\"}}";

    private static Map<String, byte[]> mv3Files() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("manifest.json", utf8(MV3_MANIFEST));
        files.put("_locales/zh_CN/messages.json", utf8(MV3_MESSAGES));
        files.put("sw.js", utf8("console.log('bg');"));
        files.put("cs.js", utf8("console.log('cs');"));
        files.put("cs.css", utf8("body{color:red}"));
        files.put("all.js", utf8("console.log('all');"));
        files.put("rules.json", utf8("[]"));
        files.put("rules2.json", utf8("[]"));
        files.put("popup.html", utf8("<h1>popup</h1>"));
        return files;
    }

    private static void testManifest() {
        Map<String, byte[]> files = mv3Files();
        Map<String, String> msgs = ExtensionPackage.messagesForEntries(files, "zh_CN");
        ExtensionManifest m = ExtensionManifest.parse(MV3_MANIFEST, msgs, null);
        check(m.id.matches("[a-p]{32}"), "id format: " + m.id);
        checkEq("示例扩展", m.name, "localized name");
        checkEq("点我", m.action.title, "localized action title");
        checkEq("1.2.3", m.version, "version");
        check(m.manifestVersion == 3, "mv3");
        check(m.permissions.contains("storage") && m.permissions.contains("scripting"), "api permissions");
        check(m.permissions.size() == 2, "host pattern moved out of permissions: " + m.permissions);
        check(m.hostPermissions.contains("https://api.example.com/*")
                && m.hostPermissions.contains("*://*.example.com/*"), "host permissions merged");
        check(m.background != null && "sw.js".equals(m.background.serviceWorker)
                && "sw.js".equals(m.background.entry()), "service worker");
        check(m.action != null && "popup.html".equals(m.action.popup), "action popup");
        check(m.contentScripts.size() == 2, "content script count");
        check(m.ruleResources.size() == 2 && m.ruleResources.get(0).enabled
                && !m.ruleResources.get(1).enabled, "rule resources enabled flags");

        List<ExtensionManifest.ContentScript> top = m.contentScriptsFor("https://sub.example.com/p", true);
        check(top.size() == 2, "both scripts match top frame");
        ExtensionManifest.ContentScript cs = m.contentScriptsFor("https://sub.example.com/p", true).get(0);
        checkEq("document_end", cs.runAt, "run_at");
        check(cs.allFrames && cs.css.contains("cs.css"), "all_frames + css");
        check(m.contentScriptsFor("https://sub.example.com/p", false).size() == 1,
                "only all_frames script in iframe");
        List<ExtensionManifest.ContentScript> admin = m.contentScriptsFor("https://admin.example.com/x", true);
        check(admin.size() == 1 && admin.get(0).js.contains("all.js"), "exclude_matches works");
        check(m.contentScriptsFor("https://other.org/", true).size() == 1, "<all_urls> matches any site");
        check(m.permitsHost("https://api.example.com/v1")
                && m.permitsHost("http://a.example.com/") && !m.permitsHost("https://evil.org/"),
                "host permission check");

        check(ExtensionManifest.matchPattern("*://*.example.com/*", "https://example.com/a"), "bare domain sub");
        check(ExtensionManifest.matchPattern("*://*.example.com/*", "https://sub.example.com/a"), "subdomain");
        check(ExtensionManifest.matchPattern("*://*.example.com/*", "http://example.com:8080/a?b=1"), "http + port");
        check(!ExtensionManifest.matchPattern("*://*.example.com/*", "https://notexample.com/a"), "no suffix confusion");
        check(!ExtensionManifest.matchPattern("https://example.com/*", "http://example.com/"), "scheme strict");
        check(ExtensionManifest.matchPattern("https://*.example.com/page/*", "https://a.example.com/page/1"),
                "host + path glob");
        check(!ExtensionManifest.matchPattern("https://*.example.com/page/*", "https://a.example.com/other/1"),
                "path mismatch");
        check(ExtensionManifest.matchPattern("<all_urls>", "http://x.test/a"), "<all_urls> http");
        check(ExtensionManifest.matchPattern("<all_urls>", "https://x.test/a"), "<all_urls> https");
        check(!ExtensionManifest.matchPattern("<all_urls>", "ftp://x.test/a"), "<all_urls> excludes ftp");
        checkEq("sub.example.com", ExtensionManifest.hostOf("https://user@sub.example.com:8443/a?b=1#c"), "hostOf");
        checkEq("https", ExtensionManifest.schemeOf("HTTPS://example.com"), "schemeOf");
        checkEq("::1", ExtensionManifest.hostOf("https://[::1]:8080/"), "hostOf ipv6");

        // MV2
        String v2 = "{\"manifest_version\":2,\"name\":\"Legacy Ext\",\"version\":\"0.1\","
                + "\"permissions\":[\"storage\",\"tabs\",\"http://*/*\"],"
                + "\"background\":{\"scripts\":[\"bg1.js\",\"bg2.js\"],\"persistent\":false},"
                + "\"browser_action\":{\"default_popup\":\"popup.html\",\"default_title\":\"Legacy\"},"
                + "\"content_scripts\":[{\"matches\":[\"http://*/*\"],\"js\":[\"cs.js\"]}],"
                + "\"web_accessible_resources\":[\"img.png\"]}";
        ExtensionManifest l = ExtensionManifest.parse(v2);
        check(l.manifestVersion == 2 && "Legacy Ext".equals(l.name), "mv2 parse");
        check(l.permissions.contains("storage") && l.permissions.contains("tabs"), "mv2 permissions");
        check(l.hostPermissions.contains("http://*/*"), "mv2 host pattern from permissions");
        check(l.background.scripts.size() == 2 && "bg1.js".equals(l.background.entry()), "mv2 background scripts");
        check(l.action != null && "popup.html".equals(l.action.popup), "browser_action mapped");
        check(l.contentScriptsFor("http://foo.test/x", true).size() == 1, "mv2 content script");

        // 错误用例
        boolean thrown = false;
        try {
            ExtensionManifest.parse("{\"manifest_version\":4,\"name\":\"x\",\"version\":\"1\"}");
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage().contains("manifest_version");
        }
        check(thrown, "unsupported manifest_version rejected");
        thrown = false;
        try {
            ExtensionManifest.parse("{\"manifest_version\":3,\"version\":\"1\"}");
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage().contains("name");
        }
        check(thrown, "missing name rejected");
        thrown = false;
        try {
            ExtensionManifest.parse("{\"manifest_version\":3,\"name\":\"x\",\"version\":\"1\","
                    + "\"content_scripts\":[{\"js\":[\"a.js\"]}]}");
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage().contains("matches");
        }
        check(thrown, "content script without matches rejected");
        thrown = false;
        try {
            ExtensionManifest.parse("{\"manifest_version\":3,");
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage().contains("JSON");
        }
        check(thrown, "bad manifest json rejected");

        Map<String, String> parsedMsgs = ExtensionManifest.parseMessages(
                "{\"Hello\":{\"message\":\"你好\"},\"bad\":\"x\",\"n\":{\"message\":\"N\"}}");
        checkEq("你好", parsedMsgs.get("hello"), "messages key lowercased");
        check(!parsedMsgs.containsKey("bad"), "invalid message entry skipped");
        checkEq("你好 好", ExtensionManifest.localize("__MSG_hello__ 好", parsedMsgs), "localize mixed");
        checkEq("__MSG_missing__ 好", ExtensionManifest.localize("__MSG_missing__ 好", parsedMsgs),
                "unknown message key kept");
    }

    // ------------------------------------------------------------ package

    private static void testPackage() throws Exception {
        ExtensionPackage pkg = ExtensionPackage.parse(zip(mv3Files()));
        checkEq("示例扩展", pkg.manifest.name, "package localized name");
        check(pkg.files.containsKey("manifest.json") && pkg.files.containsKey("cs.js"), "package files");

        // 压缩包内套一层目录
        Map<String, byte[]> wrapped = new LinkedHashMap<>();
        wrapped.put("myext/manifest.json", utf8("{\"manifest_version\":3,\"name\":\"Wrap\",\"version\":\"1\"}"));
        wrapped.put("myext/cs.js", utf8("1"));
        ExtensionPackage wp = ExtensionPackage.parse(zip(wrapped));
        checkEq("Wrap", wp.manifest.name, "wrapper folder stripped");
        check(wp.files.containsKey("cs.js") && !wp.files.containsKey("myext/cs.js"), "wrapper keys stripped");

        // CRX3 / CRX2 头
        byte[] plainZip = zip(Collections.singletonMap("manifest.json",
                utf8("{\"manifest_version\":3,\"name\":\"Crx\",\"version\":\"1\"}")));
        byte[] crx3 = crxWrap(plainZip, 3);
        check(ExtensionPackage.zipStartOf(crx3) == 12 + 24, "crx3 zip offset: " + ExtensionPackage.zipStartOf(crx3));
        checkEq("Crx", ExtensionPackage.parse(crx3).manifest.name, "crx3 parsed");
        byte[] crx2 = crxWrap(plainZip, 2);
        checkEq("Crx", ExtensionPackage.parse(crx2).manifest.name, "crx2 parsed");

        // 不安全路径
        Map<String, byte[]> slip = new LinkedHashMap<>();
        slip.put("manifest.json", utf8("{\"manifest_version\":3,\"name\":\"Bad\",\"version\":\"1\"}"));
        slip.put("a/../../evil.js", utf8("x"));
        boolean thrown = false;
        try {
            ExtensionPackage.parse(zip(slip));
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage().contains("不安全路径");
        }
        check(thrown, "zip slip rejected");
        Map<String, byte[]> abs = new LinkedHashMap<>();
        abs.put("manifest.json", utf8("{\"manifest_version\":3,\"name\":\"Bad\",\"version\":\"1\"}"));
        abs.put("/etc/passwd", utf8("x"));
        thrown = false;
        try {
            ExtensionPackage.parse(zip(abs));
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage().contains("不安全路径");
        }
        check(thrown, "absolute entry rejected");
        thrown = false;
        try {
            ExtensionPackage.parse(zip(Collections.singletonMap("readme.txt", utf8("no manifest"))));
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage().contains("manifest.json");
        }
        check(thrown, "missing manifest rejected");
        thrown = false;
        try {
            ExtensionPackage.parse("not a zip".getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage().contains("ZIP");
        }
        check(thrown, "garbage rejected");

        // 从目录读取 manifest（加载时用）
        File dir = Files.createTempDirectory("aura-ext-pkg").toFile();
        try {
            Map<String, byte[]> files = mv3Files();
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                File f = new File(dir, e.getKey());
                f.getParentFile().mkdirs();
                Files.write(f.toPath(), e.getValue());
            }
            ExtensionManifest dm = ExtensionPackage.loadManifestFromDir(dir, null);
            checkEq("示例扩展", dm.name, "manifest from dir");
            ExtensionManifest forced = ExtensionPackage.loadManifestFromDir(dir, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
            checkEq("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", forced.id, "forced id for stable runtime id");
            boolean readThrown = false;
            try {
                ExtensionPackage.readFile(dir, "../secret");
            } catch (IOException e) {
                readThrown = true;
            }
            check(readThrown, "readFile path escape rejected");
            checkEq("console.log('cs');", new String(ExtensionPackage.readFile(dir, "cs.js"),
                    StandardCharsets.UTF_8), "readFile");
        } finally {
            ExtensionStore.deleteRecursively(dir);
        }
    }

    private static byte[] crxWrap(byte[] zip, int version) {
        int zipStart;
        if (version == 3) {
            byte[] header = new byte[24];
            zipStart = 12 + header.length;
            byte[] out = new byte[zipStart + zip.length];
            out[0] = 'C'; out[1] = 'r'; out[2] = '2'; out[3] = '4';
            putLe32(out, 4, 3);
            putLe32(out, 8, header.length);
            System.arraycopy(zip, 0, out, zipStart, zip.length);
            return out;
        } else {
            byte[] pub = new byte[7];
            byte[] sig = new byte[5];
            zipStart = 16 + pub.length + sig.length;
            byte[] out = new byte[zipStart + zip.length];
            out[0] = 'C'; out[1] = 'r'; out[2] = '2'; out[3] = '4';
            putLe32(out, 4, 2);
            putLe32(out, 8, pub.length);
            putLe32(out, 12, sig.length);
            System.arraycopy(zip, 0, out, zipStart, zip.length);
            return out;
        }
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    // ------------------------------------------------------------ store

    private static void testStore() throws Exception {
        File root = Files.createTempDirectory("aura-ext-store").toFile();
        try {
            ExtensionStore store = new ExtensionStore(root);
            ExtensionPackage pkg = ExtensionPackage.parse(zip(mv3Files()));
            ExtensionStore.Installed installed = store.install(pkg);
            check(installed.enabled, "new install enabled");
            checkEq(pkg.manifest.id, installed.id, "installed id");
            check(new File(installed.dir, "manifest.json").isFile(), "files written");
            check(store.list().size() == 1, "list after install");
            check(store.find(installed.id) != null, "find by id");
            check(store.find("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") == null, "unknown id null");

            store.writeStorage(installed.id, "{\"count\":1,\"name\":\"中文\"}");
            checkEq("{\"count\":1,\"name\":\"中文\"}", store.readStorage(installed.id), "storage roundtrip");
            boolean badStorage = false;
            try {
                store.writeStorage(installed.id, "[1,2]");
            } catch (IOException e) {
                badStorage = true;
            }
            check(badStorage, "storage must be object");

            check(store.setEnabled(installed.id, false), "disable");
            check(!store.find(installed.id).enabled, "disabled loaded");

            // 同名同版本或升级：ID 不变、保留禁用状态
            String v2 = MV3_MANIFEST.replace("\"version\": \"1.2.3\"", "\"version\": \"2.0.0\"");
            Map<String, byte[]> files2 = mv3Files();
            files2.put("manifest.json", utf8(v2));
            ExtensionStore.Installed updated = store.install(ExtensionPackage.parse(zip(files2)));
            checkEq(installed.id, updated.id, "update keeps id");
            checkEq("2.0.0", store.find(installed.id).manifest.version, "updated version");
            check(!store.find(installed.id).enabled, "update preserves disabled");
            check(store.list().size() == 1, "update not duplicate");

            // 重启仓库仍能读取
            ExtensionStore reopened = new ExtensionStore(root);
            check(reopened.list().size() == 1 && !reopened.list().get(0).enabled, "state persisted");
            checkEq("{\"count\":1,\"name\":\"中文\"}", reopened.readStorage(installed.id), "storage persisted");

            check(store.uninstall(installed.id), "uninstall");
            check(store.list().isEmpty(), "list empty after uninstall");
            check(!store.dirOf(installed.id).exists(), "dir removed");
            checkEq("{}", store.readStorage(installed.id), "storage removed");
            check(!store.setEnabled(installed.id, true), "setEnabled missing false");
        } finally {
            ExtensionStore.deleteRecursively(root);
        }
    }

    // ------------------------------------------------------------ network

    private static final String DNR_RULES = "["
            + "{\"id\":1,\"priority\":1,\"action\":{\"type\":\"block\"},"
            + "\"condition\":{\"urlFilter\":\"||ads.example.com^\",\"resourceTypes\":[\"script\",\"image\"]}},"
            + "{\"id\":2,\"priority\":2,\"action\":{\"type\":\"allow\"},"
            + "\"condition\":{\"urlFilter\":\"||ads.example.com/ok.js\",\"resourceTypes\":[\"script\"]}},"
            + "{\"id\":3,\"priority\":1,\"action\":{\"type\":\"redirect\",\"redirect\":{\"url\":\"https://new.example.com/x\"}},"
            + "\"condition\":{\"urlFilter\":\"||old.example.com/\",\"resourceTypes\":[\"main_frame\"]}},"
            + "{\"id\":4,\"priority\":3,\"action\":{\"type\":\"modifyHeaders\","
            + "\"requestHeaders\":[{\"header\":\"X-Aura\",\"operation\":\"set\",\"value\":\"1\"},"
            + "{\"header\":\"Cookie\",\"operation\":\"remove\"}],"
            + "\"responseHeaders\":[{\"header\":\"X-Injected\",\"operation\":\"append\",\"value\":\"a\"},"
            + "{\"header\":\"Server\",\"operation\":\"remove\"}]},"
            + "\"condition\":{\"requestDomains\":[\"hdr.example.com\"]}},"
            + "{\"id\":5,\"priority\":5,\"action\":{\"type\":\"allow\"},"
            + "\"condition\":{\"requestDomains\":[\"allowed.example.com\"]}},"
            + "{\"id\":6,\"action\":{\"type\":\"block\"},"
            + "\"condition\":{\"regexFilter\":\"^https://regex\\\\.example\\\\.com/ads/\\\\d+\","
            + "\"resourceTypes\":[\"xmlhttprequest\"]}},"
            + "{\"id\":7,\"priority\":2,\"action\":{\"type\":\"redirect\","
            + "\"redirect\":{\"regexSubstitution\":\"https://cdn.example.com/\\\\2\"}},"
            + "\"condition\":{\"regexFilter\":\"^https://img\\\\.example\\\\.com/(pic)/(\\\\w+)\\\\.jpg\","
            + "\"resourceTypes\":[\"image\"]}},"
            + "{\"id\":8,\"action\":{\"type\":\"block\"},"
            + "\"condition\":{\"requestDomains\":[\"site.test\"],\"initiatorDomains\":[\"bad.test\"],"
            + "\"resourceTypes\":[\"script\"]}},"
            + "{\"id\":9,\"action\":{\"type\":\"redirect\",\"redirect\":{\"extensionPath\":\"/blocked.html\"}},"
            + "\"condition\":{\"urlFilter\":\"||extredir.test/\",\"resourceTypes\":[\"main_frame\"]}},"
            + "{\"id\":10,\"action\":{\"type\":\"modifyHeaders\","
            + "\"requestHeaders\":[{\"header\":\"Host\",\"operation\":\"set\",\"value\":\"evil\"}]},"
            + "\"condition\":{\"requestDomains\":[\"badsyntax.test\"]}}"
            + "]";

    private static void testNetwork() {
        ExtensionNetwork net = ExtensionNetwork.parse("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                Collections.singletonList(DNR_RULES));
        checkEq("9", String.valueOf(net.ruleCount()), "invalid protected-header rule skipped");

        check(net.match("https://ads.example.com/a.js", "script", "GET", null).blocked, "block script");
        ExtensionNetwork.Result img = net.match("https://ads.example.com/a.png", "image", "GET", null);
        check(img.blocked, "block image");
        ExtensionNetwork.Result css = net.match("https://ads.example.com/a.css", "stylesheet", "GET", null);
        check(!css.matched, "stylesheet not blocked");
        ExtensionNetwork.Result ok = net.match("https://ads.example.com/ok.js", "script", "GET", null);
        check(ok.matched && ok.allowed && !ok.blocked, "higher priority allow wins");
        check(!net.match("https://ads.example.com/", "main_frame", "GET", null).blocked,
                "main_frame not in resourceTypes");

        ExtensionNetwork.Result redir = net.match("https://old.example.com/page", "main_frame", "GET", null);
        checkEq("https://new.example.com/x", redir.redirectUrl, "redirect url");
        check(!net.match("https://old.example.com/page", "script", "GET", null).matched,
                "redirect resource type filtered");

        ExtensionNetwork.Result hdr = net.match("https://hdr.example.com/a", "xmlhttprequest", "POST", null);
        check(hdr.matched && hdr.requestHeaders.size() == 2 && hdr.responseHeaders.size() == 2,
                "modifyHeaders ops");
        check(ExtensionNetwork.HeaderOp.SET.equals(hdr.requestHeaders.get(0).operation)
                && ExtensionNetwork.HeaderOp.REMOVE.equals(hdr.requestHeaders.get(1).operation),
                "modifyHeaders op types");

        ExtensionNetwork.Result allowed = net.match("https://allowed.example.com/x", "script", "GET", null);
        check(allowed.allowed, "allow rule priority 5");

        check(net.match("https://regex.example.com/ads/123", "xmlhttprequest", "GET", null).blocked,
                "regexFilter block");
        check(!net.match("https://regex.example.com/ads/abc", "xmlhttprequest", "GET", null).blocked,
                "regexFilter digits only");
        ExtensionNetwork.Result rxRedir = net.match("https://img.example.com/pic/cat.jpg", "image", "GET", null);
        checkEq("https://cdn.example.com/cat", rxRedir.redirectUrl, "regexSubstitution backref");

        check(net.match("https://site.test/a.js", "script", "GET", "bad.test").blocked, "initiatorDomains hit");
        check(!net.match("https://site.test/a.js", "script", "GET", null).matched, "initiator missing no match");
        check(!net.match("https://site.test/a.js", "script", "GET", "good.test").matched, "initiator mismatch");
        check(!net.match("https://site.test/", "main_frame", "GET", "bad.test").matched, "initiator type filter");

        ExtensionNetwork.Result extRedir = net.match("https://extredir.test/a", "main_frame", "GET", null);
        checkEq("/blocked.html", extRedir.redirectPath, "extensionPath redirect");

        // urlFilter 语义
        ExtensionNetwork domainAnchor = ExtensionNetwork.parse("x",
                Collections.singletonList("[{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"||example.com^\"}}]"));
        check(domainAnchor.match("https://example.com/a", "other", "GET", null).blocked, "domain anchor exact");
        check(domainAnchor.match("https://sub.example.com/a", "other", "GET", null).blocked, "domain anchor sub");
        check(domainAnchor.match("https://example.com:8443/a", "other", "GET", null).blocked, "domain anchor port");
        check(!domainAnchor.match("https://example.com.evil.org/a", "other", "GET", null).matched,
                "domain anchor avoids suffix trick");
        check(!domainAnchor.match("https://badexample.com/a", "other", "GET", null).matched, "no substring host");
        ExtensionNetwork pathAnchor = ExtensionNetwork.parse("x", Collections.singletonList(
                "[{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"|https://start.test/path\"}},"
                        + "{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"end.js|\"}},"
                        + "{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"Foo*Bar\"}}]"));
        check(pathAnchor.match("https://start.test/path/x", "other", "GET", null).blocked, "start anchor");
        check(!pathAnchor.match("https://x.test/?u=https://start.test/path", "other", "GET", null).matched,
                "start anchor not mid-url");
        check(pathAnchor.match("https://x.test/a/end.js", "other", "GET", null).blocked, "end anchor");
        check(!pathAnchor.match("https://x.test/a/end.js?v=1", "other", "GET", null).matched,
                "end anchor not before query");
        check(pathAnchor.match("https://x.test/foo/123/bar", "other", "GET", null).blocked,
                "wildcard + case insensitive");

        ExtensionNetwork caseCs = ExtensionNetwork.parse("x", Collections.singletonList(
                "[{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"CasePath\","
                        + "\"isUrlFilterCaseSensitive\":true}}]"));
        check(!caseCs.match("https://x.test/casepath", "other", "GET", null).matched, "case sensitive no hit");
        check(caseCs.match("https://x.test/CasePath", "other", "GET", null).blocked, "case sensitive hit");

        ExtensionNetwork excluded = ExtensionNetwork.parse("x", Collections.singletonList(
                "[{\"action\":{\"type\":\"block\"},\"condition\":{\"requestDomains\":[\"x.test\"],"
                        + "\"excludedRequestDomains\":[\"ok.x.test\"],"
                        + "\"excludedResourceTypes\":[\"image\"],"
                        + "\"excludedRequestMethods\":[\"post\"],"
                        + "\"domainType\":\"thirdParty\"}}]"));
        check(excluded.match("https://x.test/a", "script", "GET", "other.test").blocked, "thirdParty hit");
        check(!excluded.match("https://x.test/a", "script", "GET", "x.test").matched, "firstParty excluded");
        check(!excluded.match("https://ok.x.test/a", "script", "GET", "other.test").matched,
                "excludedRequestDomains");
        check(!excluded.match("https://x.test/a", "image", "GET", "other.test").matched,
                "excludedResourceTypes");
        check(!excluded.match("https://x.test/a", "script", "POST", "other.test").matched,
                "excludedRequestMethods");

        ExtensionNetwork allowAll = ExtensionNetwork.parse("x", Collections.singletonList(
                "[{\"priority\":2,\"action\":{\"type\":\"allowAllRequests\"},\"condition\":{\"urlFilter\":\"allowall\"}},"
                        + "{\"priority\":1,\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"allowall\"}}]"));
        ExtensionNetwork.Result aa = allowAll.match("https://x.test/allowall", "main_frame", "GET", null);
        check(aa.allowed && !aa.blocked, "allowAllRequests precedence");

        // modifyHeaders 应用
        TreeMap<String, String> req = RuleEngine.caseInsensitiveMap();
        req.put("User-Agent", "old");
        req.put("Cookie", "a=b");
        List<ExtensionNetwork.HeaderOp> reqOps = Arrays.asList(
                new ExtensionNetwork.HeaderOp("X-Test", "set", "v1"),
                new ExtensionNetwork.HeaderOp("X-Test", "append", "v2"),
                new ExtensionNetwork.HeaderOp("cookie", "remove", null),
                new ExtensionNetwork.HeaderOp("Host", "set", "evil"),
                new ExtensionNetwork.HeaderOp("User-Agent", "append", "more"));
        ExtensionNetwork.applyRequestOps(req, reqOps);
        checkEq("v1, v2", req.get("X-Test"), "request set+append");
        check(!req.containsKey("Cookie"), "request remove case-insensitive");
        check(!req.containsKey("Host"), "request protected header skipped");
        check(req.containsKey("User-Agent"), "append on existing header");

        List<String[]> resp = new ArrayList<>();
        resp.add(new String[]{"Server", "nginx"});
        resp.add(new String[]{"X-Keep", "1"});
        List<ExtensionNetwork.HeaderOp> respOps = Arrays.asList(
                new ExtensionNetwork.HeaderOp("X-Add", "set", "one"),
                new ExtensionNetwork.HeaderOp("X-Add", "append", "two"),
                new ExtensionNetwork.HeaderOp("server", "remove", null),
                new ExtensionNetwork.HeaderOp("Content-Encoding", "remove", null),
                new ExtensionNetwork.HeaderOp("Content-Length", "set", "0"));
        ExtensionNetwork.applyResponseOps(resp, respOps);
        boolean serverGone = true;
        boolean addSet = false;
        boolean addAppend = false;
        boolean keepFound = false;
        for (String[] h : resp) {
            if (h[0].equalsIgnoreCase("Server")) serverGone = false;
            if (h[0].equals("X-Add") && h[1].equals("one")) addSet = true;
            if (h[0].equals("X-Add") && h[1].equals("two")) addAppend = true;
            if (h[0].equals("X-Keep") && h[1].equals("1")) keepFound = true;
        }
        check(serverGone && addSet && addAppend && keepFound, "response header ops");
        check(resp.size() == 3, "protected response headers untouched: " + resp.size());

        // 资源类型推断
        TreeMap<String, String> h = RuleEngine.caseInsensitiveMap();
        h.put("Sec-Fetch-Dest", "script");
        checkEq("script", ExtensionNetwork.guessResourceType("GET", "https://x/pic.png", h, false),
                "Sec-Fetch-Dest wins over extension");
        h.clear();
        h.put("Sec-Fetch-Dest", "empty");
        checkEq("xmlhttprequest", ExtensionNetwork.guessResourceType("POST", "https://x/api", h, false),
                "empty dest -> xhr");
        h.clear();
        h.put("Accept", "text/html,application/xhtml+xml");
        checkEq("main_frame", ExtensionNetwork.guessResourceType("GET", "https://x/", h, true), "html nav");
        h.clear();
        checkEq("image", ExtensionNetwork.guessResourceType("GET", "https://x/a.PNG", h, false), "ext image");
        checkEq("font", ExtensionNetwork.guessResourceType("GET", "https://x/f.woff2", h, false), "ext font");
        checkEq("other", ExtensionNetwork.guessResourceType("GET", "https://x/", h, false), "fallback other");

        // 多扩展合并
        ExtensionNetwork n1 = ExtensionNetwork.parse("n1", Collections.singletonList(
                "[{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"merge.test\"}}]"));
        ExtensionNetwork n2 = ExtensionNetwork.parse("n2", Collections.singletonList(
                "[{\"action\":{\"type\":\"modifyHeaders\",\"requestHeaders\":"
                        + "[{\"header\":\"X-M\",\"operation\":\"set\",\"value\":\"1\"}]},"
                        + "\"condition\":{\"urlFilter\":\"merge.test\"}}]"));
        ExtensionNetwork.Combined c = ExtensionNetwork.evaluateAll(Arrays.asList(n1, n2),
                "https://merge.test/x", "other", "GET", null);
        check(c.anyMatched && c.blocked && c.requestHeaders.size() == 1, "merge block + headers");
        ExtensionNetwork.Combined none = ExtensionNetwork.evaluateAll(Arrays.asList(n1, n2),
                "https://other.test/", "other", "GET", null);
        check(!none.anyMatched && !none.modifies(), "no rules matched");
    }

    // ------------------------------------------------------------ storage 与示例扩展

    private static void testStorageHelpers() {
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("a", 1);
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("x", "y");
        items.put("b", nested);
        String s1 = ExtensionStorage.set("{}", items);
        Map<String, Object> all = MiniJson.asMap(MiniJson.parse(ExtensionStorage.get(s1, null)));
        check(all != null && all.size() == 2, "storage set + get all");
        Map<String, Object> only = MiniJson.asMap(MiniJson.parse(ExtensionStorage.get(s1, "a")));
        check(only != null && only.size() == 1 && Long.valueOf(1).equals(only.get("a")), "storage get string key");
        Map<String, Object> arr = MiniJson.asMap(MiniJson.parse(
                ExtensionStorage.get(s1, Arrays.asList("a", "missing"))));
        check(arr != null && arr.size() == 1 && arr.containsKey("a"), "storage get array keys");
        Map<String, Object> defaults = MiniJson.asMap(MiniJson.parse(
                ExtensionStorage.get(s1, Collections.singletonMap("missing", "def"))));
        check(defaults != null && "def".equals(defaults.get("missing")), "storage get default value");
        String s2 = ExtensionStorage.set(s1, Collections.singletonMap("a", 2));
        String diff = ExtensionStorage.diff(s1, s2);
        Map<String, Object> ch = MiniJson.asMap(MiniJson.parse(diff));
        Map<String, Object> ca = MiniJson.asMap(ch.get("a"));
        check(ca != null && Long.valueOf(1).equals(ca.get("oldValue")) && Long.valueOf(2).equals(ca.get("newValue")),
                "storage diff changed value");
        String s3 = ExtensionStorage.remove(s2, "a");
        Map<String, Object> removed = MiniJson.asMap(MiniJson.parse(ExtensionStorage.get(s3, null)));
        check(removed != null && !removed.containsKey("a") && removed.containsKey("b"), "storage remove");
        checkEq("{}", ExtensionStorage.clear(), "storage clear");
        boolean thrown = false;
        try {
            ExtensionStorage.set("{}", "not-an-object");
        } catch (IllegalArgumentException e) {
            thrown = true;
        }
        check(thrown, "storage set requires object");
    }

    private static void testSampleExtension() throws Exception {
        byte[] zip = SampleExtension.buildZip();
        ExtensionPackage pkg = ExtensionPackage.parse(zip);
        check(pkg.manifest.manifestVersion == 3, "sample mv3");
        checkEq("AuraASL 示例扩展", pkg.manifest.name, "sample name");
        checkEq("1.0", pkg.manifest.version, "sample version");
        check(pkg.manifest.permissions.contains("storage")
                && pkg.manifest.permissions.contains("declarativeNetRequest"), "sample permissions");
        check(pkg.manifest.hostPermissions.contains("https://example.com/*"), "sample host permission");
        check(pkg.manifest.background != null && "sw.js".equals(pkg.manifest.background.serviceWorker),
                "sample service worker");
        check(pkg.manifest.contentScripts.size() == 1, "sample content script entry");
        List<ExtensionManifest.ContentScript> cs =
                pkg.manifest.contentScriptsFor("https://example.com/page", true);
        check(cs.size() == 1 && "document_end".equals(cs.get(0).runAt)
                && cs.get(0).js.contains("content.js") && cs.get(0).css.contains("content.css"),
                "sample content script match");
        check(pkg.manifest.contentScriptsFor("https://other.test/", true).isEmpty(),
                "sample content script restricted to example.com");
        check(pkg.manifest.ruleResources.size() == 1 && pkg.manifest.ruleResources.get(0).enabled
                && "rules.json".equals(pkg.manifest.ruleResources.get(0).path), "sample rule resource");
        checkEq(SampleExtension.RULES_JSON, new String(pkg.files.get("rules.json"), StandardCharsets.UTF_8),
                "sample rules content");
        check(SampleExtension.CONTENT_JS.contains("chrome.runtime.sendMessage"), "sample content uses runtime");
        check(SampleExtension.BACKGROUND_JS.contains("onMessage.addListener"), "sample background listens");

        ExtensionNetwork net = ExtensionNetwork.parse(pkg.manifest.id,
                Collections.singletonList(new String(pkg.files.get("rules.json"), StandardCharsets.UTF_8)));
        ExtensionNetwork.Result r = net.match("https://example.com/", "main_frame", "GET", null);
        check(r.matched && !r.blocked && r.redirectUrl == null, "sample DNR matches example.com");
        boolean found = false;
        for (ExtensionNetwork.HeaderOp op : r.responseHeaders) {
            if ("X-Aura-Sample".equalsIgnoreCase(op.header) && HeaderOpSet(op, "1")) found = true;
        }
        check(found, "sample DNR response header op");
        check(!net.match("https://example.com/x.js", "script", "GET", null).matched,
                "sample DNR resource type filter");

        File root = Files.createTempDirectory("aura-sample-store").toFile();
        try {
            ExtensionStore store = new ExtensionStore(root);
            ExtensionStore.Installed inst = store.install(pkg);
            check(inst.enabled, "sample installed enabled");
            ExtensionStore.Installed foundInst = store.find(pkg.manifest.id);
            check(foundInst != null && "AuraASL 示例扩展".equals(foundInst.manifest.name), "sample found in store");
            check(new File(root, pkg.manifest.id + "/content.js").isFile(), "sample file extracted");
            store.writeStorage(pkg.manifest.id, "{\"k\":1}");
            Map<String, Object> stored = MiniJson.asMap(MiniJson.parse(store.readStorage(pkg.manifest.id)));
            check(stored != null && Long.valueOf(1).equals(stored.get("k")), "sample storage roundtrip");
        } finally {
            ExtensionStore.deleteRecursively(root);
        }
    }

    private static boolean HeaderOpSet(ExtensionNetwork.HeaderOp op, String value) {
        return "set".equals(op.operation) && value.equals(op.value);
    }

    // ------------------------------------------------------------ proxy integration

    private static void testProxyWithExtensions() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", ex -> {
            String body = "ext=" + ex.getRequestHeaders().getFirst("X-Ext-Req")
                    + "\nua=" + ex.getRequestHeaders().getFirst("User-Agent")
                    + "\nrule=" + ex.getRequestHeaders().getFirst("X-Aura-Test") + "\n";
            ex.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            ex.getResponseHeaders().add("X-Orig", "yes");
            send(ex, 200, body.getBytes(StandardCharsets.UTF_8));
        });
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "ext-proxy-test");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        int srvPort = server.getAddress().getPort();

        String dnr = "["
                + "{\"action\":{\"type\":\"modifyHeaders\","
                + "\"requestHeaders\":[{\"header\":\"X-Ext-Req\",\"operation\":\"set\",\"value\":\"yes\"}],"
                + "\"responseHeaders\":[{\"header\":\"X-Ext-Resp\",\"operation\":\"append\",\"value\":\"1\"}]},"
                + "\"condition\":{\"urlFilter\":\"ext-hdr\"}},"
                + "{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"ext-blocked\"}},"
                + "{\"action\":{\"type\":\"redirect\",\"redirect\":{\"url\":\"https://redirected.example/\"}},"
                + "\"condition\":{\"urlFilter\":\"ext-redirect\"}},"
                + "{\"action\":{\"type\":\"allow\"},\"condition\":{\"urlFilter\":\"ext-allow-blocked\"}},"
                + "{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"ext-allow-blocked\"}},"
                + "{\"action\":{\"type\":\"block\"},\"condition\":{\"urlFilter\":\"||blocked-ext.test^\","
                + "\"resourceTypes\":[\"main_frame\"]}}"
                + "]";
        final List<ExtensionNetwork> networks = Collections.singletonList(
                ExtensionNetwork.parse("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", Collections.singletonList(dnr)));
        ExtensionPolicy policy = new ExtensionPolicy() {
            @Override
            public ExtensionNetwork.Combined check(String url, String resourceType, String method,
                                                   String initiatorHost, boolean navigation) {
                ExtensionNetwork.Combined c = ExtensionNetwork.evaluateAll(networks, url, resourceType,
                        method, initiatorHost);
                return c.anyMatched ? c : null;
            }

            @Override
            public String extensionResourceUrl(String extensionId, String path) {
                return "https://ext.invalid/ext/" + extensionId + path;
            }
        };

        LocalProxy proxy = new LocalProxy(RuleEngine.parse(
                "rule r\n match *://127.0.0.1:*/*\n request X-Aura-Test = from-rule\nend\n"));
        proxy.setExtensionPolicy(policy);
        int pport = proxy.start();
        try {
            Map<String, String> host = new LinkedHashMap<>();
            host.put("Host", "127.0.0.1:" + srvPort);
            Map<String, String> hdrHeaders = new LinkedHashMap<>(host);
            hdrHeaders.put("User-Agent", "test-agent");

            String r1 = proxyRequest(pport, "GET",
                    "http://127.0.0.1:" + srvPort + "/echo?ext-hdr=1", hdrHeaders, null);
            check(r1.startsWith("HTTP/1.1 200"), "ext header status: " + firstLine(r1));
            check(r1.contains("ext=yes"), "extension request header injected: " + r1);
            check(r1.contains("rule=from-rule"), "rule engine header still applied");
            check(r1.contains("ua=test-agent"), "existing headers kept");
            check(r1.contains("X-Ext-Resp: 1"), "extension response header appended: " + r1);

            String r2 = proxyRequest(pport, "GET",
                    "http://127.0.0.1:" + srvPort + "/echo?ext-blocked=1", host, null);
            check(r2.startsWith("HTTP/1.1 403"), "ext block 403: " + firstLine(r2));
            check(r2.contains("Blocked by extension"), "ext block body");

            String r3 = proxyRequest(pport, "GET",
                    "http://127.0.0.1:" + srvPort + "/echo?ext-redirect=1", host, null);
            check(r3.startsWith("HTTP/1.1 302"), "ext redirect 302: " + firstLine(r3));
            check(r3.contains("Location: https://redirected.example/"), "redirect Location");

            // allow 优先级高于同优先级 block：不拦截（正常回源）
            String r4 = proxyRequest(pport, "GET",
                    "http://127.0.0.1:" + srvPort + "/echo?ext-allow-blocked=1", host, null);
            check(r4.startsWith("HTTP/1.1 200"), "allow overrides block: " + firstLine(r4));

            // CONNECT 主文档域名拦截（不解析、不连接目标）
            try (Socket s = new Socket("127.0.0.1", pport)) {
                s.setSoTimeout(5000);
                OutputStream out = s.getOutputStream();
                out.write("CONNECT blocked-ext.test:443 HTTP/1.1\r\nHost: blocked-ext.test:443\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                String resp = readAll(s.getInputStream());
                check(resp.startsWith("HTTP/1.1 403"), "CONNECT ext block 403: " + firstLine(resp));
            }

            // 不命中任何扩展规则：照常透传
            String r5 = proxyRequest(pport, "GET",
                    "http://127.0.0.1:" + srvPort + "/echo?plain=1", host, null);
            check(r5.startsWith("HTTP/1.1 200") && r5.contains("ext=null"), "no match passthrough");

            check(proxy.rewrittenCount.get() >= 1, "extension rewrites counted");
            check(proxy.blockedCount.get() >= 2, "extension blocks counted: " + proxy.blockedCount.get());
        } finally {
            proxy.close();
            server.stop(0);
        }
    }

    // ------------------------------------------------------------ helpers

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] zip(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private static void send(HttpExchange ex, int code, byte[] body) throws IOException {
        try {
            ex.sendResponseHeaders(code, body.length);
            ex.getResponseBody().write(body);
        } finally {
            ex.close();
        }
    }

    private static String proxyRequest(int proxyPort, String method, String url,
                                       Map<String, String> headers, byte[] body) throws IOException {
        try (Socket s = new Socket("127.0.0.1", proxyPort)) {
            s.setSoTimeout(8000);
            OutputStream out = s.getOutputStream();
            StringBuilder sb = new StringBuilder();
            sb.append(method).append(' ').append(url).append(" HTTP/1.1\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            sb.append("Connection: close\r\n");
            if (body != null) sb.append("Content-Length: ").append(body.length).append("\r\n");
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body != null) out.write(body);
            out.flush();
            return readAll(s.getInputStream());
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String firstLine(String s) {
        int idx = s.indexOf('\n');
        return (idx >= 0 ? s.substring(0, idx) : s).trim();
    }
}
