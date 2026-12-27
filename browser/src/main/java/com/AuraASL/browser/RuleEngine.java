package com.AuraASL.browser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 纯 Java 规则引擎：解析可读文本规则，按 URL 通配匹配并合并请求头 / 响应头 / 正文替换指令。
 * 不依赖 Android，宿主 JVM 可直接单测。
 *
 * <pre>
 * rule 名称
 *   match *://example.com/*
 *   request X-Aura = 1
 *   response X-Aura-Resp = 1
 *   replace old => new
 *   status 404
 *   block
 * end
 * </pre>
 */
public final class RuleEngine {
    public static final class Replacement {
        public final String find;
        public final String replace;

        public Replacement(String find, String replace) {
            this.find = find;
            this.replace = replace;
        }
    }

    public static final class Rule {
        public String id = "";
        public String match = "";
        public boolean block;
        public int status;
        public boolean enabled = true;
        public final LinkedHashMap<String, String> requestHeaders = new LinkedHashMap<>();
        public final LinkedHashMap<String, String> responseHeaders = new LinkedHashMap<>();
        public final List<Replacement> replacements = new ArrayList<>();
        private Pattern pattern;

        public boolean matches(String url) {
            return pattern != null && url != null && pattern.matcher(url).matches();
        }
    }

    /** 所有命中规则按出现顺序合并后的结果；后出现的规则覆盖同名头。 */
    public static final class Plan {
        public boolean block;
        public int status;
        public final LinkedHashMap<String, String> requestHeaders = new LinkedHashMap<>();
        public final LinkedHashMap<String, String> responseHeaders = new LinkedHashMap<>();
        public final List<Replacement> replacements = new ArrayList<>();

        public boolean needsFetch() {
            return block || status != 0 || !requestHeaders.isEmpty()
                    || !responseHeaders.isEmpty() || !replacements.isEmpty();
        }
    }

    private final List<Rule> rules;

    private RuleEngine(List<Rule> rules) {
        this.rules = Collections.unmodifiableList(rules);
    }

    public List<Rule> rules() {
        return rules;
    }

    public Plan match(String url) {
        Plan plan = new Plan();
        boolean any = false;
        for (Rule r : rules) {
            if (!r.enabled || !r.matches(url)) continue;
            any = true;
            if (r.block) plan.block = true;
            if (r.status != 0) plan.status = r.status;
            plan.requestHeaders.putAll(r.requestHeaders);
            plan.responseHeaders.putAll(r.responseHeaders);
            plan.replacements.addAll(r.replacements);
        }
        return any ? plan : null;
    }

    public static RuleEngine parse(String text) {
        List<Rule> rules = new ArrayList<>();
        Rule cur = null;
        String[] lines = (text == null ? "" : text).replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int ln = i + 1;
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String lower = line.toLowerCase();
            if (lower.equals("rule") || lower.startsWith("rule ") || lower.startsWith("rule\t")) {
                if (cur != null) rules.add(finish(cur, ln));
                cur = new Rule();
                cur.id = line.length() > 4 ? line.substring(4).trim() : "";
                continue;
            }
            if (cur == null) {
                throw new IllegalArgumentException("第 " + ln + " 行：规则字段必须写在 rule 之后");
            }
            if (lower.equals("end")) {
                rules.add(finish(cur, ln));
                cur = null;
            } else if (lower.equals("block")) {
                cur.block = true;
            } else if (lower.startsWith("match ")) {
                cur.match = line.substring(6).trim();
            } else if (lower.startsWith("status ")) {
                try {
                    cur.status = Integer.parseInt(line.substring(7).trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("第 " + ln + " 行：status 需要数字");
                }
                if (cur.status < 100 || cur.status > 599) {
                    throw new IllegalArgumentException("第 " + ln + " 行：status 超出范围");
                }
            } else if (lower.startsWith("request ") || lower.startsWith("response ")) {
                boolean req = lower.startsWith("request ");
                String rest = line.substring(req ? 8 : 9).trim();
                int eq = rest.indexOf('=');
                if (eq <= 0) {
                    throw new IllegalArgumentException("第 " + ln + " 行：请求/响应头格式应为 Name = Value");
                }
                String name = rest.substring(0, eq).trim();
                String value = rest.substring(eq + 1).trim();
                if (name.isEmpty()) {
                    throw new IllegalArgumentException("第 " + ln + " 行：缺少头名称");
                }
                (req ? cur.requestHeaders : cur.responseHeaders).put(name, value);
            } else if (lower.startsWith("replace ")) {
                String rest = line.substring(8).trim();
                int arrow = rest.indexOf("=>");
                if (arrow < 0) {
                    throw new IllegalArgumentException("第 " + ln + " 行：replace 格式应为 find => replace");
                }
                String find = unescape(rest.substring(0, arrow).trim());
                String rep = unescape(rest.substring(arrow + 2).trim());
                if (find.isEmpty()) {
                    throw new IllegalArgumentException("第 " + ln + " 行：replace 的查找内容不能为空");
                }
                cur.replacements.add(new Replacement(find, rep));
            } else {
                throw new IllegalArgumentException("第 " + ln + " 行：无法识别的指令「" + line + "」");
            }
        }
        if (cur != null) rules.add(finish(cur, lines.length));
        return new RuleEngine(rules);
    }

    private static Rule finish(Rule r, int ln) {
        if (r.match == null || r.match.trim().isEmpty()) {
            throw new IllegalArgumentException("第 " + ln + " 行：规则缺少 match");
        }
        r.pattern = Pattern.compile(wildcardToRegex(r.match.trim()), Pattern.CASE_INSENSITIVE);
        if (r.id == null || r.id.isEmpty()) r.id = r.match;
        return r;
    }

    private static String wildcardToRegex(String glob) {
        StringBuilder sb = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                sb.append(".*");
            } else if ("\\.[]{}()+-^$|?".indexOf(c) >= 0) {
                sb.append('\\').append(c);
            } else {
                sb.append(c);
            }
        }
        return sb.append('$').toString();
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                if (n == 'n') { sb.append('\n'); i++; continue; }
                if (n == 't') { sb.append('\t'); i++; continue; }
                if (n == '\\') { sb.append('\\'); i++; continue; }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 应用规则头：空值表示删除；其余按不区分大小写覆盖。
     * target 应使用 {@link #caseInsensitiveMap()} 创建（或至少按键忽略大小写查找的 Map）。
     */
    public static void applyHeaderRules(Map<String, String> target, Map<String, String> rules) {
        if (rules == null || rules.isEmpty()) return;
        for (Map.Entry<String, String> e : rules.entrySet()) {
            String name = e.getKey();
            String value = e.getValue();
            target.remove(name);
            if (value != null && !value.isEmpty()) target.put(name, value);
        }
    }

    public static TreeMap<String, String> caseInsensitiveMap() {
        return new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    }
}
