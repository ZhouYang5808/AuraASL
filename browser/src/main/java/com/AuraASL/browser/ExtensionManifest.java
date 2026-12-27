package com.AuraASL.browser;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 扩展 manifest（MV2 / MV3 子集）解析与匹配（纯 Java，可宿主单测）。
 * 支持：permissions / host_permissions / content_scripts / background / action / options /
 * declarative_net_request.rule_resources / default_locale / __MSG_key__ 本地化。
 */
public final class ExtensionManifest {
    public static final class ContentScript {
        public final List<String> matches;
        public final List<String> excludeMatches;
        public final List<String> js;
        public final List<String> css;
        public final String runAt;
        public final boolean allFrames;

        ContentScript(List<String> matches, List<String> excludeMatches, List<String> js, List<String> css,
                      String runAt, boolean allFrames) {
            this.matches = Collections.unmodifiableList(matches);
            this.excludeMatches = Collections.unmodifiableList(excludeMatches);
            this.js = Collections.unmodifiableList(js);
            this.css = Collections.unmodifiableList(css);
            this.runAt = runAt;
            this.allFrames = allFrames;
        }
    }

    public static final class Background {
        public final String page;
        public final List<String> scripts;
        public final String serviceWorker;
        public final boolean module;

        Background(String page, List<String> scripts, String serviceWorker, boolean module) {
            this.page = page;
            this.scripts = Collections.unmodifiableList(scripts);
            this.serviceWorker = serviceWorker;
            this.module = module;
        }

        public boolean hasBackground() {
            return (page != null && !page.isEmpty())
                    || (serviceWorker != null && !serviceWorker.isEmpty())
                    || !scripts.isEmpty();
        }

        /** 后台页入口文件（MV2 background.page 或第一步 background scripts；MV3 为 service_worker）。 */
        public String entry() {
            if (serviceWorker != null && !serviceWorker.isEmpty()) return serviceWorker;
            if (page != null && !page.isEmpty()) return page;
            return scripts.isEmpty() ? null : scripts.get(0);
        }
    }

    public static final class Action {
        public final String popup;
        public final String title;

        Action(String popup, String title) {
            this.popup = popup;
            this.title = title;
        }
    }

    public static final class RuleResource {
        public final String id;
        public final String path;
        public final boolean enabled;

        RuleResource(String id, String path, boolean enabled) {
            this.id = id;
            this.path = path;
            this.enabled = enabled;
        }
    }

    /** web_accessible_resources 条目：哪些资源可被哪些来源页面访问。 */
    public static final class WebAccessible {
        public final List<String> resources;
        public final List<String> matches;

        WebAccessible(List<String> resources, List<String> matches) {
            this.resources = Collections.unmodifiableList(resources);
            this.matches = Collections.unmodifiableList(matches);
        }
    }

    public final String id;
    public final int manifestVersion;
    public final String name;
    public final String version;
    public final String description;
    public final String defaultLocale;
    public final String rawManifestJson;
    public final Map<String, Object> raw;
    public final List<String> permissions;
    public final List<String> hostPermissions;
    public final List<ContentScript> contentScripts;
    public final Background background;
    public final Action action;
    public final String optionsPage;
    public final List<RuleResource> ruleResources;
    public final List<WebAccessible> webAccessible;
    public final Map<String, String> messages;

    private ExtensionManifest(String id, int manifestVersion, String name, String version, String description,
                              String defaultLocale, String rawManifestJson, Map<String, Object> raw,
                              List<String> permissions, List<String> hostPermissions,
                              List<ContentScript> contentScripts, Background background, Action action,
                              String optionsPage, List<RuleResource> ruleResources,
                              List<WebAccessible> webAccessible, Map<String, String> messages) {
        this.id = id;
        this.manifestVersion = manifestVersion;
        this.name = name;
        this.version = version;
        this.description = description;
        this.defaultLocale = defaultLocale;
        this.rawManifestJson = rawManifestJson;
        this.raw = raw;
        this.permissions = Collections.unmodifiableList(permissions);
        this.hostPermissions = Collections.unmodifiableList(hostPermissions);
        this.contentScripts = Collections.unmodifiableList(contentScripts);
        this.background = background;
        this.action = action;
        this.optionsPage = optionsPage;
        this.ruleResources = Collections.unmodifiableList(ruleResources);
        this.webAccessible = Collections.unmodifiableList(webAccessible);
        this.messages = Collections.unmodifiableMap(messages);
    }

    public static ExtensionManifest parse(String manifestJson) {
        return parse(manifestJson, Collections.<String, String>emptyMap(), null);
    }

    /** 解析 manifest；messages 为已加载的 _locales 默认语言消息（key 小写），id 为空时按 name/key 计算。 */
    public static ExtensionManifest parse(String manifestJson, Map<String, String> messages, String id) {
        if (manifestJson == null || manifestJson.trim().isEmpty()) {
            throw new IllegalArgumentException("manifest.json 为空");
        }
        Object root;
        try {
            root = MiniJson.parse(manifestJson);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("manifest.json 不是合法 JSON：" + e.getMessage());
        }
        Map<String, Object> m = MiniJson.asMap(root);
        if (m == null) throw new IllegalArgumentException("manifest.json 顶层必须是对象");
        Object mvObj = m.get("manifest_version");
        if (!(mvObj instanceof Number)) throw new IllegalArgumentException("manifest.json 缺少 manifest_version");
        int mv = ((Number) mvObj).intValue();
        if (mv != 2 && mv != 3) {
            throw new IllegalArgumentException("仅支持 manifest_version 2 或 3（当前 " + mv + "）");
        }
        String rawName = MiniJson.str(m, "name", "").trim();
        String version = MiniJson.str(m, "version", "").trim();
        if (rawName.isEmpty()) throw new IllegalArgumentException("manifest.json 缺少 name");
        if (version.isEmpty()) throw new IllegalArgumentException("manifest.json 缺少 version");
        Map<String, String> msgs = messages == null ? Collections.<String, String>emptyMap() : messages;
        String localizedName = localize(rawName, msgs);
        String description = localize(MiniJson.str(m, "description", ""), msgs);
        String defaultLocale = MiniJson.str(m, "default_locale", "");

        List<String> permissions = new ArrayList<>();
        List<String> hostPermissions = new ArrayList<>();
        for (String p : MiniJson.strings(m.get("permissions"))) {
            if (isHostPattern(p)) hostPermissions.add(p);
            else permissions.add(p);
        }
        for (String p : MiniJson.strings(m.get("host_permissions"))) hostPermissions.add(p);

        List<ContentScript> contentScripts = new ArrayList<>();
        List<Object> csArr = MiniJson.asList(m.get("content_scripts"));
        if (csArr != null) {
            for (Object o : csArr) {
                Map<String, Object> cs = MiniJson.asMap(o);
                if (cs == null) continue;
                List<String> matches = MiniJson.strings(cs.get("matches"));
                if (matches.isEmpty()) {
                    throw new IllegalArgumentException("content_scripts 缺少 matches");
                }
                List<String> exclude = MiniJson.strings(cs.get("exclude_matches"));
                List<String> js = MiniJson.strings(cs.get("js"));
                List<String> css = MiniJson.strings(cs.get("css"));
                if (js.isEmpty() && css.isEmpty()) continue;
                String runAt = MiniJson.str(cs, "run_at", "document_idle");
                if (!runAt.equals("document_start") && !runAt.equals("document_end")
                        && !runAt.equals("document_idle")) {
                    runAt = "document_idle";
                }
                boolean allFrames = MiniJson.bool(cs, "all_frames", false);
                contentScripts.add(new ContentScript(matches, exclude, js, css, runAt, allFrames));
            }
        }

        Background background = null;
        Map<String, Object> bg = MiniJson.asMap(m.get("background"));
        if (bg != null) {
            String page = MiniJson.str(bg, "page", null);
            List<String> scripts = MiniJson.strings(bg.get("scripts"));
            String sw = MiniJson.str(bg, "service_worker", null);
            boolean module = "module".equals(MiniJson.str(bg, "type", ""));
            Background b = new Background(page, scripts, sw, module);
            if (b.hasBackground()) background = b;
        } else if (mv == 3 && m.get("background") instanceof String) {
            // 少数扩展把 service_worker 写成字符串（不接受但宽松处理）
            Background b = new Background(null, Collections.<String>emptyList(), (String) m.get("background"), false);
            if (b.hasBackground()) background = b;
        }

        Action action = null;
        Map<String, Object> act = MiniJson.asMap(m.get("action"));
        if (act == null) act = MiniJson.asMap(m.get("browser_action"));
        if (act == null) act = MiniJson.asMap(m.get("page_action"));
        if (act != null) {
            String popup = MiniJson.str(act, "default_popup", null);
            String title = localize(MiniJson.str(act, "default_title", ""), msgs);
            action = new Action(popup, title);
        }

        String optionsPage = null;
        Map<String, Object> optionsUi = MiniJson.asMap(m.get("options_ui"));
        if (optionsUi != null) optionsPage = MiniJson.str(optionsUi, "page", null);
        if (optionsPage == null) optionsPage = MiniJson.str(m, "options_page", null);

        List<RuleResource> ruleResources = new ArrayList<>();
        Map<String, Object> dnr = MiniJson.asMap(m.get("declarative_net_request"));
        if (dnr != null) {
            List<Object> rr = MiniJson.asList(dnr.get("rule_resources"));
            if (rr != null) {
                for (Object o : rr) {
                    Map<String, Object> r = MiniJson.asMap(o);
                    if (r == null) continue;
                    String path = MiniJson.str(r, "path", null);
                    if (path == null || path.isEmpty()) continue;
                    String rid = MiniJson.str(r, "id", path);
                    boolean enabled = MiniJson.bool(r, "enabled", true);
                    ruleResources.add(new RuleResource(rid, path, enabled));
                }
            }
        }

        List<WebAccessible> webAccessible = new ArrayList<>();
        List<Object> war = MiniJson.asList(m.get("web_accessible_resources"));
        if (war != null) {
            for (Object o : war) {
                if (o instanceof String) {
                    // MV2：字符串数组，任意网页均可访问
                    String r = ((String) o).trim();
                    if (!r.isEmpty()) {
                        webAccessible.add(new WebAccessible(Collections.singletonList(r),
                                Collections.singletonList("<all_urls>")));
                    }
                    continue;
                }
                Map<String, Object> w = MiniJson.asMap(o);
                if (w == null) continue;
                List<String> resources = new ArrayList<>();
                for (String r : MiniJson.strings(w.get("resources"))) {
                    if (r != null && !r.trim().isEmpty()) resources.add(r.trim());
                }
                if (resources.isEmpty()) continue;
                List<String> matches = new ArrayList<>();
                for (String s : MiniJson.strings(w.get("matches"))) {
                    if (s != null && !s.trim().isEmpty()) matches.add(s.trim());
                }
                webAccessible.add(new WebAccessible(resources, matches));
            }
        }

        String finalId = id != null && !id.isEmpty()
                ? id
                : computeId(rawName, MiniJson.str(m, "key", null));
        return new ExtensionManifest(finalId, mv, localizedName, version, description, defaultLocale,
                manifestJson, Collections.unmodifiableMap(m), permissions, hostPermissions, contentScripts,
                background, action, optionsPage, ruleResources, webAccessible, msgs);
    }

    /** 与 Chrome 一致的 32 位 a-p 扩展 ID：有 key 时对公钥 DER 的 SHA-256 取前 16 字节；否则按未本地化名称派生。 */
    public static String computeId(String rawName, String keyBase64) {
        byte[] digest;
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] seed = null;
            if (keyBase64 != null && !keyBase64.trim().isEmpty()) {
                try {
                    seed = Base64.getDecoder().decode(keyBase64.trim());
                } catch (IllegalArgumentException ignored) {
                    seed = null;
                }
            }
            if (seed == null || seed.length == 0) {
                seed = ("AuraASL-extension:" + (rawName == null ? "" : rawName.trim()))
                        .getBytes(StandardCharsets.UTF_8);
            }
            digest = sha.digest(seed);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 16; i++) {
            int b = digest[i] & 0xFF;
            sb.append((char) ('a' + ((b >> 4) & 0xF)));
            sb.append((char) ('a' + (b & 0xF)));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 匹配

    public static boolean isHostPattern(String p) {
        return p != null && (p.equals("<all_urls>") || p.matches("^(\\*|https?|file|ftp|ws|wss)://.*"));
    }

    /** 判断 content script 是否匹配该页（isTopFrame=false 时只含 all_frames 的脚本）。 */
    public List<ContentScript> contentScriptsFor(String url, boolean isTopFrame) {
        List<ContentScript> out = new ArrayList<>();
        for (ContentScript cs : contentScripts) {
            if (!isTopFrame && !cs.allFrames) continue;
            if (matchesAny(cs.matches, url) && !matchesAny(cs.excludeMatches, url)) out.add(cs);
        }
        return out;
    }

    /** 扩展是否有该 URL 的主机权限（未声明任何主机权限时宽松放行，便于本地扩展直接工作）。 */
    public boolean permitsHost(String url) {
        if (hostPermissions.isEmpty()) return true;
        return matchesAny(hostPermissions, url);
    }

    /**
     * 外部网页是否有权读取扩展资源：路径命中 web_accessible_resources.resources，
     * 且来源页面命中该条目的 matches（MV2 视为任意网页可用）。扩展自身页面不走这里。
     */
    public boolean isWebAccessible(String path, String initiatorUrl) {
        if (path == null || path.isEmpty() || initiatorUrl == null || initiatorUrl.isEmpty()) return false;
        String rel = path.trim();
        while (rel.startsWith("/")) rel = rel.substring(1);
        if (rel.isEmpty()) return false;
        for (WebAccessible w : webAccessible) {
            boolean pathHit = false;
            for (String resource : w.resources) {
                String r = resource == null ? "" : resource.trim();
                while (r.startsWith("/")) r = r.substring(1);
                if (r.isEmpty()) continue;
                if (globMatch(r, rel, false)) {
                    pathHit = true;
                    break;
                }
            }
            if (!pathHit) continue;
            for (String match : w.matches) {
                if (matchPattern(match, initiatorUrl)) return true;
            }
        }
        return false;
    }

    private static boolean matchesAny(List<String> patterns, String url) {
        for (String p : patterns) if (matchPattern(p, url)) return true;
        return false;
    }

    /** Chrome / WebExtensions match pattern 子集：<all_urls>、*://host/path、http(s)://*.domain/path。 */
    public static boolean matchPattern(String pattern, String url) {
        if (pattern == null || url == null) return false;
        String p = pattern.trim();
        if (p.isEmpty()) return false;
        String u = url.trim();
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        if (p.equals("<all_urls>")) {
            return schemeMatches("*", schemeOf(u));
        }
        int psep = p.indexOf("://");
        if (psep <= 0) return false;
        String pscheme = p.substring(0, psep).toLowerCase(Locale.ROOT);
        String prest = p.substring(psep + 3);
        int pslash = prest.indexOf('/');
        if (pslash < 0) return false;
        String phost = prest.substring(0, pslash).toLowerCase(Locale.ROOT);
        String ppath = prest.substring(pslash);

        String uscheme = schemeOf(u);
        if (uscheme == null || !schemeMatches(pscheme, uscheme)) return false;
        String urest = u.substring(u.indexOf("://") + 3);
        int q = urest.indexOf('?');
        if (q >= 0) urest = urest.substring(0, q);
        int usar = urest.indexOf('/');
        String uhostPort = usar < 0 ? urest : urest.substring(0, usar);
        String upath = usar < 0 ? "/" : urest.substring(usar);
        int at = uhostPort.lastIndexOf('@');
        if (at >= 0) uhostPort = uhostPort.substring(at + 1);
        String uhost = stripPort(uhostPort);
        if (uhost.startsWith("[") && uhost.endsWith("]")) {
            uhost = uhost.substring(1, uhost.length() - 1);
        }
        uhost = uhost.toLowerCase(Locale.ROOT);
        if (uhost.isEmpty()) return false;

        if (phost.equals("*")) {
            // 任意主机
        } else if (phost.startsWith("*.")) {
            String base = phost.substring(2);
            if (!uhost.equals(base) && !uhost.endsWith("." + base)) return false;
        } else if (!uhost.equals(phost)) {
            return false;
        }
        return globMatch(ppath, upath, false);
    }

    private static boolean schemeMatches(String patternScheme, String urlScheme) {
        if (urlScheme == null) return false;
        if (patternScheme.equals("*")) {
            return urlScheme.equals("http") || urlScheme.equals("https"); // WebView 页面只看 http(s)
        }
        if (patternScheme.equals("http") || patternScheme.equals("https")) {
            return urlScheme.equals(patternScheme);
        }
        return urlScheme.equals(patternScheme);
    }

    public static String schemeOf(String url) {
        int idx = url == null ? -1 : url.indexOf("://");
        if (idx <= 0) return null;
        return url.substring(0, idx).toLowerCase(Locale.ROOT);
    }

    public static String hostOf(String url) {
        if (url == null) return null;
        String s = url;
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int idx = s.indexOf("://");
        if (idx <= 0) return null;
        String rest = s.substring(idx + 3);
        int slash = rest.indexOf('/');
        String hostPort = slash >= 0 ? rest.substring(0, slash) : rest;
        int q = hostPort.indexOf('?');
        if (q >= 0) hostPort = hostPort.substring(0, q);
        int at = hostPort.lastIndexOf('@');
        if (at >= 0) hostPort = hostPort.substring(at + 1);
        String host = stripPort(hostPort);
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        host = host.toLowerCase(Locale.ROOT);
        return host.isEmpty() ? null : host;
    }

    private static String stripPort(String hostPort) {
        if (hostPort.startsWith("[")) {
            int end = hostPort.indexOf(']');
            return end > 0 ? hostPort.substring(0, end + 1) : hostPort;
        }
        int c = hostPort.lastIndexOf(':');
        if (c > 0 && c == hostPort.indexOf(':') && hostPort.indexOf(':') == hostPort.lastIndexOf(':')) {
            // host:port（无 IPv6 冒号）
            boolean digits = c + 1 < hostPort.length();
            for (int i = c + 1; i < hostPort.length(); i++) {
                if (!Character.isDigit(hostPort.charAt(i))) digits = false;
            }
            if (digits) return hostPort.substring(0, c);
        }
        return hostPort;
    }

    /** 通配符 glob 匹配（默认不区分大小写）；* 匹配任意字符（含 /）。 */
    public static boolean globMatch(String glob, String text, boolean caseSensitive) {
        StringBuilder re = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') re.append(".*");
            else if ("\\.[]{}()+-^$|?".indexOf(c) >= 0) re.append('\\').append(c);
            else re.append(c);
        }
        re.append('$');
        int flags = caseSensitive ? 0 : Pattern.CASE_INSENSITIVE;
        return Pattern.compile(re.toString(), flags).matcher(text).matches();
    }

    // ------------------------------------------------------------ i18n

    public static String localize(String text, Map<String, String> messages) {
        if (text == null || messages == null || messages.isEmpty() || !text.contains("__MSG_")) return text;
        String out = text;
        java.util.regex.Matcher m = Pattern.compile("__MSG_(.+?)__").matcher(out);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1).toLowerCase(Locale.ROOT);
            String val = messages.get(key);
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(val == null ? m.group(0) : val));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 解析 messages.json：key 小写，值取 message 字段；非法 JSON 返回空表。 */
    public static Map<String, String> parseMessages(String json) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            Map<String, Object> root = MiniJson.asMap(MiniJson.parse(json));
            if (root == null) return out;
            for (Map.Entry<String, Object> e : root.entrySet()) {
                Map<String, Object> entry = MiniJson.asMap(e.getValue());
                if (entry == null) continue;
                String msg = MiniJson.str(entry, "message", null);
                if (msg != null) out.put(e.getKey().toLowerCase(Locale.ROOT), msg);
            }
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    /** 从扩展目录读取 _locales 消息：default_locale → en → 任意可用语言。 */
    public static Map<String, String> readMessagesFromDir(File dir, String defaultLocale) {
        if (dir == null) return Collections.emptyMap();
        File locales = new File(dir, "_locales");
        if (!locales.isDirectory()) return Collections.emptyMap();
        String[] candidates = new String[]{defaultLocale, "zh_CN", "zh", "en", "en_US"};
        for (String c : candidates) {
            if (c == null || c.isEmpty()) continue;
            File f = new File(new File(locales, c), "messages.json");
            if (f.isFile()) {
                try {
                    String js = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                    Map<String, String> m = parseMessages(js);
                    if (!m.isEmpty()) return m;
                } catch (Exception ignored) {
                }
            }
        }
        File[] dirs = locales.listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                File f = new File(d, "messages.json");
                if (f.isFile()) {
                    try {
                        String js = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                        Map<String, String> m = parseMessages(js);
                        if (!m.isEmpty()) return m;
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return Collections.emptyMap();
    }
}
