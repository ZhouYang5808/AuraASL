package com.AuraASL.browser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 扩展 declarativeNetRequest 规则子集（纯 Java，可宿主单测）。
 *
 * 支持：block / allow / allowAllRequests / redirect（url、extensionPath、regexSubstitution）/ modifyHeaders；
 * 条件：urlFilter（*、|、||、^）、regexFilter、requestDomains、initiatorDomains、resourceTypes、
 * requestMethods 及对应 excluded*；priority 与 allow 优先。不支持：queryTransform、upgradeScheme、tabIds。
 */
public final class ExtensionNetwork {
    public static final class HeaderOp {
        public static final String SET = "set";
        public static final String APPEND = "append";
        public static final String REMOVE = "remove";
        public final String header;
        public final String operation;
        public final String value;

        HeaderOp(String header, String operation, String value) {
            this.header = header;
            this.operation = operation;
            this.value = value;
        }
    }

    public static final class Result {
        public boolean matched;
        public boolean allowed;
        public boolean blocked;
        public String redirectUrl;
        public String redirectPath;
        public String matchedExtensionId;
        public final List<HeaderOp> requestHeaders = new ArrayList<>();
        public final List<HeaderOp> responseHeaders = new ArrayList<>();
    }

    private static final class Rule {
        int priority = 1;
        String actionType;
        String redirectUrl;
        String redirectPath;
        String regexSubstitution;
        final List<HeaderOp> requestHeaders = new ArrayList<>();
        final List<HeaderOp> responseHeaders = new ArrayList<>();

        Pattern filterRegex;
        Pattern regexFilter;
        List<String> requestDomains;
        List<String> excludedRequestDomains;
        List<String> initiatorDomains;
        List<String> excludedInitiatorDomains;
        Set<String> resourceTypes;
        Set<String> excludedResourceTypes;
        Set<String> requestMethods;
        Set<String> excludedRequestMethods;
        String domainType;

        boolean matches(String url, String host, String type, String method, String initiatorHost) {
            if (resourceTypes != null && !resourceTypes.contains(type)) return false;
            if (excludedResourceTypes != null && excludedResourceTypes.contains(type)) return false;
            if (requestMethods != null && (method == null || !requestMethods.contains(method.toLowerCase(Locale.ROOT)))) {
                return false;
            }
            if (excludedRequestMethods != null && method != null
                    && excludedRequestMethods.contains(method.toLowerCase(Locale.ROOT))) return false;
            if (requestDomains != null && !domainMatches(requestDomains, host)) return false;
            if (excludedRequestDomains != null && domainMatches(excludedRequestDomains, host)) return false;
            if (initiatorDomains != null) {
                if (initiatorHost == null || !domainMatches(initiatorDomains, initiatorHost)) return false;
            }
            if (excludedInitiatorDomains != null && initiatorHost != null
                    && domainMatches(excludedInitiatorDomains, initiatorHost)) return false;
            if (domainType != null) {
                if (initiatorHost == null || host == null) return false;
                boolean same = host.equals(initiatorHost) || host.endsWith("." + initiatorHost)
                        || initiatorHost.endsWith("." + host);
                if (domainType.equals("firstParty") && !same) return false;
                if (domainType.equals("thirdParty") && same) return false;
            }
            if (regexFilter != null) return regexFilter.matcher(url).find();
            if (filterRegex != null) return filterRegex.matcher(url).find();
            return true;
        }
    }

    private final String extensionId;
    private final List<Rule> rules;

    private ExtensionNetwork(String extensionId, List<Rule> rules) {
        this.extensionId = extensionId;
        this.rules = Collections.unmodifiableList(rules);
    }

    public String extensionId() {
        return extensionId;
    }

    public int ruleCount() {
        return rules.size();
    }

    /** 解析若干规则集 JSON 文件（每个文件是规则数组，或 {"rules":[...]}）。非法规则跳过。 */
    public static ExtensionNetwork parse(String extensionId, List<String> rulesetJsons) {
        List<Rule> all = new ArrayList<>();
        if (rulesetJsons != null) {
            for (String json : rulesetJsons) {
                List<Object> arr = null;
                try {
                    Object root = MiniJson.parse(json);
                    if (root instanceof List) arr = MiniJson.asList(root);
                    else if (MiniJson.asMap(root) != null) arr = MiniJson.asList(MiniJson.asMap(root).get("rules"));
                } catch (RuntimeException ignored) {
                    continue;
                }
                if (arr == null) continue;
                for (Object o : arr) {
                    Map<String, Object> m = MiniJson.asMap(o);
                    if (m == null) continue;
                    Rule r = parseRule(m);
                    if (r != null) all.add(r);
                }
            }
        }
        return new ExtensionNetwork(extensionId, all);
    }

    private static Rule parseRule(Map<String, Object> m) {
        Map<String, Object> action = MiniJson.asMap(m.get("action"));
        if (action == null) return null;
        String type = MiniJson.str(action, "type", null);
        if (type == null) return null;
        Rule r = new Rule();
        r.priority = MiniJson.integer(m.get("priority"), 1);
        r.actionType = type;
        if (type.equals("allow") || type.equals("allowAllRequests") || type.equals("block")) {
            // 无额外动作字段
        } else if (type.equals("redirect")) {
            Map<String, Object> redirect = MiniJson.asMap(action.get("redirect"));
            if (redirect == null) return null;
            String url = MiniJson.str(redirect, "url", null);
            String extPath = MiniJson.str(redirect, "extensionPath", null);
            String regexSub = MiniJson.str(redirect, "regexSubstitution", null);
            if (url != null) {
                if (!isValidRedirectUrl(url)) return null;
                r.redirectUrl = url;
            } else if (extPath != null) {
                if (!extPath.startsWith("/")) return null;
                r.redirectPath = extPath;
            } else if (regexSub == null) {
                return null;
            }
            r.regexSubstitution = regexSub;
        } else if (type.equals("modifyHeaders")) {
            List<HeaderOp> req = parseOps(MiniJson.asList(action.get("requestHeaders")));
            List<HeaderOp> resp = parseOps(MiniJson.asList(action.get("responseHeaders")));
            if (req == null || resp == null) return null;
            if (req.isEmpty() && resp.isEmpty()) return null;
            r.requestHeaders.addAll(req);
            r.responseHeaders.addAll(resp);
        } else {
            return null; // upgradeScheme 等其它动作不支持
        }

        Map<String, Object> cond = MiniJson.asMap(m.get("condition"));
        if (cond != null) {
            boolean caseSensitive = MiniJson.bool(cond, "isUrlFilterCaseSensitive", false);
            String regex = MiniJson.str(cond, "regexFilter", null);
            String urlFilter = MiniJson.str(cond, "urlFilter", null);
            if (regex != null) {
                if (regex.isEmpty() || regex.length() > 2048) return null;
                try {
                    r.regexFilter = Pattern.compile(regex,
                            caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
                } catch (PatternSyntaxException e) {
                    return null;
                }
            } else if (urlFilter != null) {
                if (urlFilter.length() > 2048) return null;
                if (!urlFilter.isEmpty()) {
                    try {
                        r.filterRegex = Pattern.compile(urlFilterToRegex(urlFilter),
                                caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
                    } catch (PatternSyntaxException e) {
                        return null;
                    }
                }
            }
            // regexSubstitution 只能配合 regexFilter
            if (r.regexSubstitution != null && r.regexFilter == null) return null;

            List<String> domains = lowerList(cond.get("requestDomains"));
            if (domains != null && !domains.isEmpty()) r.requestDomains = domains;
            List<String> exDomains = lowerList(cond.get("excludedRequestDomains"));
            if (exDomains != null && !exDomains.isEmpty()) r.excludedRequestDomains = exDomains;
            List<String> initDomains = lowerList(cond.get("initiatorDomains"));
            if (initDomains != null && !initDomains.isEmpty()) r.initiatorDomains = initDomains;
            List<String> exInit = lowerList(cond.get("excludedInitiatorDomains"));
            if (exInit != null && !exInit.isEmpty()) r.excludedInitiatorDomains = exInit;
            List<String> types = lowerList(cond.get("resourceTypes"));
            if (types != null && !types.isEmpty()) r.resourceTypes = new HashSet<>(types);
            List<String> exTypes = lowerList(cond.get("excludedResourceTypes"));
            if (exTypes != null && !exTypes.isEmpty()) r.excludedResourceTypes = new HashSet<>(exTypes);
            List<String> methods = lowerList(cond.get("requestMethods"));
            if (methods != null && !methods.isEmpty()) r.requestMethods = new HashSet<>(methods);
            List<String> exMethods = lowerList(cond.get("excludedRequestMethods"));
            if (exMethods != null && !exMethods.isEmpty()) r.excludedRequestMethods = new HashSet<>(exMethods);
            String dt = MiniJson.str(cond, "domainType", null);
            if ("firstParty".equals(dt) || "thirdParty".equals(dt)) r.domainType = dt;
        }
        return r;
    }

    private static boolean isValidRedirectUrl(String url) {
        if (url == null || url.length() > 4096) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    /** 解析 modifyHeaders 头列表；含非法头 / 操作时返回 null（整条规则作废）。 */
    private static List<HeaderOp> parseOps(List<Object> arr) {
        List<HeaderOp> out = new ArrayList<>();
        if (arr == null) return out;
        for (Object o : arr) {
            Map<String, Object> h = MiniJson.asMap(o);
            if (h == null) return null;
            String name = MiniJson.str(h, "header", null);
            String op = MiniJson.str(h, "operation", null);
            if (name == null || op == null || !isValidHeaderName(name)) return null;
            if (isProtectedHeader(name)) return null;
            String value = MiniJson.str(h, "value", null);
            if (op.equals("remove")) {
                out.add(new HeaderOp(name, HeaderOp.REMOVE, null));
            } else if (op.equals("set") || op.equals("append")) {
                if (value == null || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0
                        || value.indexOf('\0') >= 0) return null;
                out.add(new HeaderOp(name, op, value));
            } else {
                return null;
            }
        }
        return out;
    }

    private static boolean isValidHeaderName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isProtectedHeader(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.equals("host") || n.equals("content-length") || n.equals("connection")
                || n.equals("transfer-encoding") || n.equals("keep-alive") || n.equals("upgrade")
                || n.equals("proxy-connection") || n.equals("expect");
    }

    private static List<String> lowerList(Object v) {
        List<Object> raw = MiniJson.asList(v);
        if (raw == null) return null;
        List<String> out = new ArrayList<>();
        for (Object o : raw) {
            if (o instanceof String && !((String) o).isEmpty()) {
                out.add(((String) o).toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    /** DNR urlFilter → Java 正则（不处理 queryTransform 等）。 */
    static String urlFilterToRegex(String f) {
        StringBuilder sb = new StringBuilder();
        int n = f.length();
        for (int i = 0; i < n; i++) {
            char c = f.charAt(i);
            if (c == '|' && i + 1 < n && f.charAt(i + 1) == '|') {
                // 域名锚：协议之后，可选子域名前缀（必须以 . 分隔，避免 badexample.com 命中）
                sb.append("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#]*\\.)?");
                i++;
            } else if (c == '|') {
                if (i == 0) sb.append('^');
                else if (i == n - 1) sb.append('$');
                else sb.append("\\|");
            } else if (c == '*') {
                sb.append(".*");
            } else if (c == '^') {
                // 分隔符：除字母、数字、_、-、.、% 以外的任意字符，或 URL 结尾
                sb.append("(?:[^A-Za-z0-9_\\-.%]|$)");
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return sb.toString();
    }

    private static boolean domainMatches(List<String> domains, String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        for (String d : domains) {
            if (h.equals(d) || h.endsWith("." + d)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------ 匹配与合并

    /** 对单个 URL 求值：最高 priority 的一组规则里，allow > allowAllRequests > block > redirect > modifyHeaders。 */
    public Result match(String url, String resourceType, String method, String initiatorHost) {
        Result empty = new Result();
        if (url == null) return empty;
        String type = resourceType == null || resourceType.isEmpty() ? "other" : resourceType;
        String host = ExtensionManifest.hostOf(url);
        int maxPriority = Integer.MIN_VALUE;
        List<Rule> hits = new ArrayList<>();
        for (Rule r : rules) {
            if (!r.matches(url, host, type, method, initiatorHost)) continue;
            if (r.priority > maxPriority) {
                maxPriority = r.priority;
                hits.clear();
                hits.add(r);
            } else if (r.priority == maxPriority) {
                hits.add(r);
            }
        }
        if (hits.isEmpty()) return empty;
        empty.matched = true;
        empty.matchedExtensionId = extensionId;

        int bestRank = -1;
        Rule winner = null;
        for (Rule r : hits) {
            int rank = rankOf(r.actionType);
            if (rank > bestRank) {
                bestRank = rank;
                winner = r;
            }
        }
        if (winner == null) return empty;
        switch (winner.actionType) {
            case "allow":
            case "allowAllRequests":
                empty.allowed = true;
                break;
            case "block":
                empty.blocked = true;
                break;
            case "redirect":
                expandRedirect(winner, url, empty);
                break;
            case "modifyHeaders":
                for (Rule r : hits) {
                    if (r.priority != maxPriority || !"modifyHeaders".equals(r.actionType)) continue;
                    empty.requestHeaders.addAll(r.requestHeaders);
                    empty.responseHeaders.addAll(r.responseHeaders);
                }
                break;
            default:
                break;
        }
        return empty;
    }

    private static int rankOf(String actionType) {
        switch (actionType) {
            case "allow":
            case "allowAllRequests":
                return 5;
            case "block":
                return 4;
            case "redirect":
                return 3;
            case "modifyHeaders":
                return 2;
            default:
                return 0;
        }
    }

    private void expandRedirect(Rule r, String url, Result out) {
        String sub = null;
        if (r.regexSubstitution != null && r.regexFilter != null) {
            Matcher m = r.regexFilter.matcher(url);
            if (!m.find()) return;
            StringBuilder sb = new StringBuilder();
            String t = r.regexSubstitution;
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (c == '\\' && i + 1 < t.length() && Character.isDigit(t.charAt(i + 1))) {
                    int g = t.charAt(i + 1) - '0';
                    String val = "";
                    if (g <= m.groupCount()) {
                        String got = m.group(g);
                        val = got == null ? "" : got;
                    }
                    sb.append(val);
                    i++;
                } else {
                    sb.append(c);
                }
            }
            sub = sb.toString();
        }
        if (r.redirectPath != null) {
            out.redirectPath = sub != null ? sub : r.redirectPath;
            if (!out.redirectPath.startsWith("/")) out.redirectPath = "/" + out.redirectPath;
        } else {
            String target = sub != null ? sub : r.redirectUrl;
            if (isValidRedirectUrl(target)) out.redirectUrl = target;
        }
    }

    // ------------------------------------------------------------ 头应用

    public static void applyRequestOps(Map<String, String> headers, List<HeaderOp> ops) {
        if (headers == null || ops == null) return;
        for (HeaderOp op : ops) {
            if (isProtectedHeader(op.header)) continue;
            if (HeaderOp.REMOVE.equals(op.operation)) {
                headers.remove(op.header);
            } else if (HeaderOp.SET.equals(op.operation)) {
                headers.put(op.header, op.value);
            } else if (HeaderOp.APPEND.equals(op.operation)) {
                String old = lookup(headers, op.header);
                headers.put(op.header, old == null || old.isEmpty() ? op.value : old + ", " + op.value);
            }
        }
    }

    public static void applyResponseOps(List<String[]> headers, List<HeaderOp> ops) {
        if (headers == null || ops == null) return;
        for (HeaderOp op : ops) {
            if (isProtectedHeader(op.header) || op.header.equalsIgnoreCase("content-encoding")) continue;
            if (HeaderOp.REMOVE.equals(op.operation)) {
                String h = op.header;
                headers.removeIf(x -> x[0].equalsIgnoreCase(h));
            } else if (HeaderOp.SET.equals(op.operation)) {
                String h = op.header;
                headers.removeIf(x -> x[0].equalsIgnoreCase(h));
                headers.add(new String[]{op.header, op.value});
            } else if (HeaderOp.APPEND.equals(op.operation)) {
                headers.add(new String[]{op.header, op.value});
            }
        }
    }

    /** 大小写不敏感查头（Map 不要求是 TreeMap）。 */
    public static String lookup(Map<String, String> headers, String name) {
        if (headers == null) return null;
        String direct = headers.get(name);
        if (direct != null) return direct;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    /** 依据 Sec-Fetch-Dest / Accept / URL 后缀估计 DNR resourceType。 */
    public static String guessResourceType(String method, String url, Map<String, String> headers,
                                           boolean navigation) {
        String dest = lookup(headers, "Sec-Fetch-Dest");
        if (dest != null) {
            switch (dest.toLowerCase(Locale.ROOT)) {
                case "document": return navigation ? "main_frame" : "sub_frame";
                case "iframe":
                case "frame": return "sub_frame";
                case "script":
                case "worker":
                case "sharedworker":
                case "serviceworker": return "script";
                case "style": return "stylesheet";
                case "img":
                case "image": return "image";
                case "font": return "font";
                case "audio":
                case "video":
                case "track": return "media";
                case "object":
                case "embed": return "object";
                case "empty": return "xmlhttprequest";
                case "manifest": return "other";
                default: return "other";
            }
        }
        String accept = lookup(headers, "Accept");
        if (navigation && accept != null && accept.contains("text/html")) return "main_frame";
        if (accept != null) {
            if (accept.startsWith("image/")) return "image";
            if (accept.startsWith("text/css")) return "stylesheet";
            if (accept.contains("text/html")) return "main_frame";
            if (accept.startsWith("font/")) return "font";
        }
        String path = url;
        int q = path == null ? -1 : path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "script";
        if (lower.endsWith(".css")) return "stylesheet";
        if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".svg")
                || lower.endsWith(".ico") || lower.endsWith(".avif")) return "image";
        if (lower.endsWith(".woff") || lower.endsWith(".woff2") || lower.endsWith(".ttf")
                || lower.endsWith(".otf")) return "font";
        if (lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mp3")
                || lower.endsWith(".ogg") || lower.endsWith(".m4a")) return "media";
        if ("GET".equalsIgnoreCase(method) && navigation) return "main_frame";
        if ("XHR".equalsIgnoreCase(method)) return "xmlhttprequest";
        return "other";
    }

    /** 合并多个扩展的命中的网络动作。 */
    public static final class Combined {
        public boolean anyMatched;
        public boolean allowed;
        public boolean blocked;
        public String redirectUrl;
        public String redirectPath;
        public String redirectExtensionId;
        public final List<HeaderOp> requestHeaders = new ArrayList<>();
        public final List<HeaderOp> responseHeaders = new ArrayList<>();

        public boolean modifies() {
            return blocked || redirectUrl != null || redirectPath != null
                    || !requestHeaders.isEmpty() || !responseHeaders.isEmpty();
        }
    }

    public static Combined evaluateAll(List<ExtensionNetwork> networks, String url, String resourceType,
                                       String method, String initiatorHost) {
        Combined out = new Combined();
        if (networks == null || networks.isEmpty()) return out;
        for (ExtensionNetwork n : networks) {
            if (n == null) continue;
            Result r = n.match(url, resourceType, method, initiatorHost);
            if (!r.matched) continue;
            out.anyMatched = true;
            if (r.allowed) {
                out.allowed = true;
                continue;
            }
            if (r.blocked) out.blocked = true;
            if (r.redirectUrl != null && out.redirectUrl == null && out.redirectPath == null) {
                out.redirectUrl = r.redirectUrl;
            } else if (r.redirectPath != null && out.redirectUrl == null && out.redirectPath == null) {
                out.redirectPath = r.redirectPath;
                out.redirectExtensionId = r.matchedExtensionId;
            }
            out.requestHeaders.addAll(r.requestHeaders);
            out.responseHeaders.addAll(r.responseHeaders);
        }
        return out;
    }

    /** 把 modifyHeaders 的响应操作应用到 TreeMap（供按 name→value 合并的场景，如 WebView 重发）。 */
    public static void applyResponseOpsToMap(TreeMap<String, String> headers, List<HeaderOp> ops) {
        if (headers == null || ops == null) return;
        for (HeaderOp op : ops) {
            if (isProtectedHeader(op.header) || op.header.equalsIgnoreCase("content-encoding")) continue;
            if (HeaderOp.REMOVE.equals(op.operation)) {
                headers.remove(op.header);
            } else if (HeaderOp.SET.equals(op.operation)) {
                headers.put(op.header, op.value);
            } else if (HeaderOp.APPEND.equals(op.operation)) {
                String old = headers.get(op.header);
                headers.put(op.header, old == null || old.isEmpty() ? op.value : old + ", " + op.value);
            }
        }
    }
}
