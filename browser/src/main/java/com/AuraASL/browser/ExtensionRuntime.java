package com.AuraASL.browser;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.webkit.JavaScriptReplyProxy;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 扩展运行时（Android 侧协调器）：
 * - 管理已安装/启用扩展与 DNR 规则汇总（实现 ExtensionPolicy，供本地代理与 WebView 拦截使用）；
 * - 隔离世界 hello 时按 matches 下发 shim + 内容脚本 / 后台脚本；
 * - 处理 chrome.* 基础 API（storage / runtime 消息 / tabs / action / permissions）。
 */
public final class ExtensionRuntime implements ExtensionPolicy {
    private static final String TAG = "AuraExtRuntime";
    public static final String EXT_ORIGIN = "https://aura-extension.invalid";
    public static final String BG_URL = EXT_ORIGIN + "/_bg/index.html";
    private static final int MAX_BUNDLE_CHARS = 16 * 1024 * 1024;
    private static final long SEND_TIMEOUT_MS = 30_000L;
    private static final Pattern SCRIPT_TAG = Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script\\s*>");
    private static final Pattern SRC_ATTR = Pattern.compile("(?i)\\bsrc\\s*=\\s*[\"']([^\"']+)[\"']");

    /** 扩展调用 tabs.create/update 时由浏览器界面执行实际导航。 */
    public interface TabHost {
        void openUrl(String url);
    }

    public static final class ExtEntry {
        public final String id;
        public final ExtensionManifest manifest;
        public final File dir;
        public final boolean enabled;

        ExtEntry(String id, ExtensionManifest manifest, File dir, boolean enabled) {
            this.id = id;
            this.manifest = manifest;
            this.dir = dir;
            this.enabled = enabled;
        }
    }

    private static final class PendingSend {
        final String extId;
        final int reqId;
        final JavaScriptReplyProxy reply;

        PendingSend(String extId, int reqId, JavaScriptReplyProxy reply) {
            this.extId = extId;
            this.reqId = reqId;
            this.reply = reply;
        }
    }

    private final Context appContext;
    private final ExtensionStore store;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<String, ExtEntry> entries = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> pendingInstallReason = new LinkedHashMap<>();
    private final LinkedHashMap<String, PendingSend> pendingSends = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> actionState = new LinkedHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong tokenSeq = new java.util.concurrent.atomic.AtomicLong();

    private volatile List<ExtensionNetwork> networks = Collections.emptyList();
    private volatile int version = 1;
    private volatile boolean injectionUnsupported;
    private volatile JavaScriptReplyProxy backgroundProxy;
    private volatile TabHost tabHost;
    private volatile String activeUrl = "";
    private volatile String activeTitle = "";
    private volatile String shimSource;
    private final java.util.concurrent.atomic.AtomicInteger bundleCount = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger apiCount = new java.util.concurrent.atomic.AtomicInteger();

    public ExtensionRuntime(Context context) {
        this.appContext = context.getApplicationContext();
        this.store = new ExtensionStore(new File(appContext.getFilesDir(), "extensions"));
        reload();
    }

    public ExtensionStore getStore() {
        return store;
    }

    public int version() {
        return version;
    }

    public void setInjectionUnsupported() {
        injectionUnsupported = true;
    }

    public boolean isInjectionUnsupported() {
        return injectionUnsupported;
    }

    public void setTabHost(TabHost host) {
        this.tabHost = host;
    }

    public void setActiveTab(String url, String title) {
        if (url != null) activeUrl = url;
        if (title != null) activeTitle = title;
    }

    public String activeUrl() {
        return activeUrl;
    }

    public String activeTitle() {
        return activeTitle;
    }

    /** 重新读取仓库、构建启用扩展表与 DNR 规则；安装/启停/卸载后调用。 */
    public synchronized void reload() {
        entries.clear();
        List<ExtensionNetwork> nets = new ArrayList<>();
        List<ExtensionStore.Installed> all = store.list();
        for (ExtensionStore.Installed inst : all) {
            if (!inst.enabled) continue;
            ExtEntry e = new ExtEntry(inst.id, inst.manifest, inst.dir, true);
            entries.put(e.id, e);
            List<String> jsons = new ArrayList<>();
            for (ExtensionManifest.RuleResource rr : inst.manifest.ruleResources) {
                if (!rr.enabled) continue;
                try {
                    byte[] raw = ExtensionStore.readExtensionFile(inst, rr.path);
                    if (raw.length <= 4 * 1024 * 1024) jsons.add(new String(raw, StandardCharsets.UTF_8));
                } catch (Exception ex) {
                    Log.w(TAG, "读取 DNR 规则失败 " + inst.id + "/" + rr.path + ": " + ex);
                }
            }
            if (!jsons.isEmpty()) {
                nets.add(ExtensionNetwork.parse(inst.id, jsons));
            }
        }
        networks = Collections.unmodifiableList(nets);
        version++;
    }

    public List<ExtensionStore.Installed> allInstalled() {
        return store.list();
    }

    /** 已启用扩展的目录；未启用/不存在返回 null（用于扩展资源虚拟域名）。 */
    public File enabledDir(String id) {
        ExtEntry e;
        synchronized (this) {
            e = entries.get(id);
        }
        return e == null ? null : e.dir;
    }

    /** 已启用扩展的 manifest；未启用/不存在返回 null。 */
    public ExtensionManifest enabledManifest(String id) {
        if (!ExtensionStore.validId(id)) return null;
        ExtEntry e;
        synchronized (this) {
            e = entries.get(id);
        }
        return e == null ? null : e.manifest;
    }

    public synchronized ExtensionStore.Installed installPackage(byte[] data) throws IOException {
        ExtensionPackage pkg = ExtensionPackage.parse(data);
        boolean existed = store.find(pkg.manifest.id) != null;
        ExtensionStore.Installed inst = store.install(pkg);
        pendingInstallReason.put(inst.id, existed ? "update" : "install");
        reload();
        return inst;
    }

    public ExtensionStore.Installed installSample() throws IOException {
        return installPackage(SampleExtension.buildZip());
    }

    public synchronized boolean setEnabled(String id, boolean enabled) {
        boolean ok = store.setEnabled(id, enabled);
        if (!enabled) pendingInstallReason.remove(id);
        reload();
        return ok;
    }

    public synchronized boolean uninstall(String id) {
        boolean ok = store.uninstall(id);
        pendingInstallReason.remove(id);
        reload();
        return ok;
    }

    public String statusText() {
        int enabled = entries.size();
        int installed = store.list().size();
        int rules = 0;
        for (ExtensionNetwork n : networks) rules += n.ruleCount();
        StringBuilder sb = new StringBuilder();
        sb.append("隔离世界注入：").append(injectionUnsupported ? "不可用（系统 WebView 过旧，缺少 JS 隔离世界特性）" : "可用");
        sb.append("\n已启用 ").append(enabled).append(" / 已安装 ").append(installed)
                .append(" · DNR 规则 ").append(rules).append(" 条");
        sb.append("\n后台宿主：").append(backgroundProxy != null ? "已连接" : "未连接");
        sb.append("\n运行统计：注入 ").append(bundleCount.get()).append(" 次 · API ").append(apiCount.get()).append(" 次");
        return sb.toString();
    }

    // ------------------------------------------------------------ ExtensionPolicy（DNR）

    @Override
    public ExtensionNetwork.Combined check(String url, String resourceType, String method,
                                           String initiatorHost, boolean navigation) {
        List<ExtensionNetwork> nets = networks;
        if (nets == null || nets.isEmpty()) return null;
        ExtensionNetwork.Combined c = ExtensionNetwork.evaluateAll(nets, url, resourceType, method, initiatorHost);
        return c.anyMatched ? c : null;
    }

    @Override
    public String extensionResourceUrl(String extensionId, String path) {
        if (extensionId == null || !ExtensionStore.validId(extensionId)) return null;
        String p = path == null ? "" : path;
        while (p.startsWith("/")) p = p.substring(1);
        return EXT_ORIGIN + "/" + extensionId + "/" + p;
    }

    /** 把扩展重定向解析为可导航的绝对 URL；无效返回 null。 */
    public String resolveRedirectUrl(ExtensionNetwork.Combined ext) {
        if (ext == null) return null;
        String target = ext.redirectUrl;
        if (target == null && ext.redirectPath != null) target = extensionResourceUrl(ext.redirectExtensionId, ext.redirectPath);
        if (target == null || target.length() > 4096) return null;
        if (!target.startsWith("http://") && !target.startsWith("https://")) return null;
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c <= 0x20 || c == 0x7f) return null;
        }
        return target;
    }

    // ------------------------------------------------------------ 隔离世界 hello

    /** 隔离世界 runner 就绪：下发对应的 shim / 内容脚本 / 后台脚本。必须在主线程调用。 */
    public void onHello(String url, boolean isTopFrame, JavaScriptReplyProxy reply, boolean background) {
        if (url == null || reply == null) return;
        if (background) {
            if (!url.startsWith(EXT_ORIGIN)) return;
            backgroundProxy = reply;
            sendBackgroundBundles(reply);
            return;
        }
        if (url.startsWith(EXT_ORIGIN)) {
            // 扩展页面（popup/options）暂不做主世界 API 注入，只不发送内容脚本
            return;
        }
        List<ExtEntry> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(entries.values());
        }
        String shim = shimSource();
        if (shim.isEmpty()) return;
        for (ExtEntry e : snapshot) {
            List<ExtensionManifest.ContentScript> matched = e.manifest.contentScriptsFor(url, isTopFrame);
            if (matched.isEmpty()) continue;
            String code = buildContentBundle(e, matched, shim);
            if (code != null && code.length() <= MAX_BUNDLE_CHARS) {
                bundleCount.incrementAndGet();
                ExtensionBridge.sendEval(reply, "content:" + e.id, code);
            } else if (code != null) {
                Log.w(TAG, "扩展 " + e.id + " 内容脚本包过大，已跳过：" + code.length());
            }
        }
    }

    private void sendBackgroundBundles(JavaScriptReplyProxy reply) {
        List<ExtEntry> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(entries.values());
        }
        String shim = shimSource();
        if (shim.isEmpty()) return;
        for (ExtEntry e : snapshot) {
            String code = buildBackgroundBundle(e, shim);
            if (code == null) continue;
            if (code.length() > MAX_BUNDLE_CHARS) {
                Log.w(TAG, "扩展 " + e.id + " 后台脚本包过大，已跳过");
                continue;
            }
            bundleCount.incrementAndGet();
            ExtensionBridge.sendEval(reply, "background:" + e.id, code);
        }
        // 脚本同步注册监听之后，再派发 onInstalled / onStartup
        for (ExtEntry e : snapshot) {
            String reason;
            synchronized (this) {
                reason = pendingInstallReason.remove(e.id);
            }
            if (reason != null) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("reason", reason);
                ExtensionBridge.sendEvent(reply, e.id, "onInstalled", data);
            }
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("id", e.id);
            ExtensionBridge.sendEvent(reply, e.id, "onStartup", info);
        }
    }

    // ------------------------------------------------------------ 代码包构建

    private String shimSource() {
        String s = shimSource;
        if (s == null) {
            s = ExtensionBridge.readAsset(appContext, "ext_shim.js");
            shimSource = s;
        }
        return s;
    }

    private String manifestJs(ExtensionManifest m) {
        LinkedHashMap<String, Object> o = new LinkedHashMap<>();
        o.put("manifest_version", m.manifestVersion);
        o.put("id", m.id);
        o.put("name", m.name);
        o.put("version", m.version);
        o.put("description", m.description == null ? "" : m.description);
        o.put("permissions", m.permissions);
        o.put("host_permissions", m.hostPermissions);
        if (m.action != null) {
            LinkedHashMap<String, Object> a = new LinkedHashMap<>();
            a.put("default_title", m.action.title == null ? "" : m.action.title);
            if (m.action.popup != null) a.put("default_popup", m.action.popup);
            o.put("action", a);
        }
        if (m.optionsPage != null) o.put("options_page", m.optionsPage);
        return MiniJson.stringify(o);
    }

    private static String scriptHeader(String id, ExtensionManifest m) {
        return "var chrome = window.__auraExtInstall(" + MiniJson.stringify(id) + ", "
                + "{}" + ", " + MiniJson.stringify(m.messages) + ");\n"
                + "var browser = chrome;\n";
    }

    private String bundlePrologue(ExtEntry e, String shim) {
        StringBuilder sb = new StringBuilder(shim.length() + 1024);
        sb.append("(function(){\n");
        sb.append(shim).append('\n');
        sb.append("var chrome = window.__auraExtInstall(").append(MiniJson.stringify(e.id))
                .append(", ").append(manifestJs(e.manifest))
                .append(", ").append(MiniJson.stringify(e.manifest.messages)).append(");\n");
        sb.append("var browser = chrome;\n");
        sb.append("try { window.chrome = chrome; window.browser = chrome; } catch (e) {}\n");
        return sb.toString();
    }

    private String buildContentBundle(ExtEntry e, List<ExtensionManifest.ContentScript> matched, String shim) {
        StringBuilder sb = new StringBuilder(shim.length() + 4096);
        sb.append(bundlePrologue(e, shim));
        sb.append("function __auraRunAt(runAt, fn) {\n")
                .append("  if (runAt === 'document_start') { fn(); return; }\n")
                .append("  function go(){ if (runAt === 'document_idle') setTimeout(fn, 0); else fn(); }\n")
                .append("  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', go, { once: true });\n")
                .append("  else go();\n")
                .append("}\n");
        // CSS：共享 DOM，直接插 style 标签
        Set<String> cssFiles = new LinkedHashSet<>();
        for (ExtensionManifest.ContentScript cs : matched) cssFiles.addAll(cs.css);
        for (String f : cssFiles) {
            String css = readExtText(e, f);
            if (css == null || css.isEmpty()) continue;
            sb.append("__auraRunAt('document_start', function(){ var s = document.createElement('style');")
                    .append(" s.textContent = ").append(MiniJson.stringify(css)).append(";")
                    .append(" (document.head || document.documentElement).appendChild(s); });\n");
        }
        Map<String, StringBuilder> groups = new LinkedHashMap<>();
        groups.put("document_start", new StringBuilder());
        groups.put("document_end", new StringBuilder());
        groups.put("document_idle", new StringBuilder());
        for (ExtensionManifest.ContentScript cs : matched) {
            String key = normalizeRunAt(cs.runAt);
            StringBuilder g = groups.get(key);
            for (String f : cs.js) {
                String js = readExtText(e, f);
                if (js == null) continue;
                g.append("// ").append(f).append('\n').append(js)
                        .append("\n//# sourceURL=aura-ext://").append(e.id).append('/').append(f).append('\n');
            }
        }
        for (Map.Entry<String, StringBuilder> ge : groups.entrySet()) {
            if (ge.getValue().length() == 0) continue;
            sb.append("__auraRunAt('").append(ge.getKey()).append("', function(){\n")
                    .append(ge.getValue()).append("\n});\n");
        }
        sb.append("})();\n");
        return sb.toString();
    }

    private static String normalizeRunAt(String runAt) {
        if (runAt == null) return "document_idle";
        String r = runAt.trim().toLowerCase(Locale.ROOT);
        if (r.equals("document_start") || r.equals("document_end") || r.equals("document_idle")) return r;
        return "document_idle";
    }

    private String buildBackgroundBundle(ExtEntry e, String shim) {
        List<String> scripts = collectBackgroundScripts(e);
        if (scripts.isEmpty()) return null;
        StringBuilder sb = new StringBuilder(shim.length() + 2048);
        sb.append(bundlePrologue(e, shim));
        for (int i = 0; i < scripts.size(); i++) {
            sb.append("// background script ").append(i + 1).append("\n").append(scripts.get(i)).append('\n');
        }
        sb.append("})();\n");
        return sb.toString();
    }

    private List<String> collectBackgroundScripts(ExtEntry e) {
        List<String> out = new ArrayList<>();
        ExtensionManifest.Background bg = e.manifest.background;
        if (bg == null) return out;
        if (bg.serviceWorker != null && !bg.serviceWorker.isEmpty()) {
            String js = readExtText(e, bg.serviceWorker);
            if (js != null) out.add(js);
            return out;
        }
        if (bg.scripts != null && !bg.scripts.isEmpty()) {
            for (String f : bg.scripts) {
                String js = readExtText(e, f);
                if (js != null) out.add(js);
            }
            return out;
        }
        if (bg.page != null && !bg.page.isEmpty()) {
            String html = readExtText(e, bg.page);
            if (html == null) return out;
            Matcher m = SCRIPT_TAG.matcher(html);
            while (m.find()) {
                String attrs = m.group(1) == null ? "" : m.group(1);
                String body = m.group(2) == null ? "" : m.group(2).trim();
                Matcher sm = SRC_ATTR.matcher(attrs);
                if (sm.find()) {
                    String src = sm.group(1);
                    if (src == null) continue;
                    src = src.trim();
                    int q = src.indexOf('?');
                    if (q >= 0) src = src.substring(0, q);
                    if (src.startsWith("http://") || src.startsWith("https://") || src.startsWith("//")) continue;
                    while (src.startsWith("./")) src = src.substring(2);
                    while (src.startsWith("/")) src = src.substring(1);
                    String js = readExtText(e, src);
                    if (js != null) out.add(js);
                } else if (!body.isEmpty()) {
                    out.add(body);
                }
            }
        }
        return out;
    }

    private static String readExtText(ExtEntry e, String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            byte[] raw = ExtensionStore.readExtensionFile(
                    new ExtensionStore.Installed(e.id, e.manifest, true, 0L, e.dir), path);
            return new String(raw, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            Log.w(TAG, "读取扩展脚本失败 " + e.id + "/" + path + ": " + ex);
            return null;
        }
    }

    // ------------------------------------------------------------ 原生 API 处理

    /** 隔离世界发来的 API 调用（WebView 主线程回调）。 */
    public void handleApi(String extId, String method, Map<String, Object> args,
                          JavaScriptReplyProxy reply, int reqId, boolean fromBackground) {
        apiCount.incrementAndGet();
        ExtEntry e;
        synchronized (this) {
            e = entries.get(extId);
        }
        if (e == null) {
            ExtensionBridge.sendApiError(reply, reqId, "扩展未启用或不存在");
            return;
        }
        if (method == null) {
            ExtensionBridge.sendApiError(reply, reqId, "缺少方法名");
            return;
        }
        try {
            if (method.startsWith("storage.")) {
                handleStorage(e, method, args, reply, reqId);
            } else if ("runtime.sendMessage".equals(method)) {
                handleSendMessage(e, args, reply, reqId, fromBackground);
            } else if ("runtime.respond".equals(method)) {
                handleRespond(args);
                ExtensionBridge.sendApiOk(reply, reqId, null); // shim 侧的 fire-and-forget Promise，必须回收
            } else if (method.startsWith("tabs.")) {
                handleTabs(args, method, reply, reqId);
            } else if (method.startsWith("action.") || method.startsWith("browserAction.")) {
                handleAction(e, method, args, reply, reqId);
            } else if ("permissions.request".equals(method)) {
                ExtensionBridge.sendApiOk(reply, reqId, Boolean.TRUE);
            } else {
                ExtensionBridge.sendApiError(reply, reqId, "不支持的 API：" + method + "（AuraASL 扩展兼容层 1.1）");
            }
        } catch (Throwable t) {
            Log.w(TAG, "API " + method + " 失败: " + t);
            ExtensionBridge.sendApiError(reply, reqId, t.getMessage() == null ? String.valueOf(t) : t.getMessage());
        }
    }

    private void handleStorage(ExtEntry e, String method, Map<String, Object> args,
                               JavaScriptReplyProxy reply, int reqId) throws IOException {
        String before = store.readStorage(e.id);
        if ("storage.get".equals(method)) {
            String out = ExtensionStorage.get(before, args.get("keys"));
            Object parsed;
            try {
                parsed = MiniJson.parse(out);
            } catch (RuntimeException ex) {
                parsed = null;
            }
            ExtensionBridge.sendApiOk(reply, reqId, parsed == null ? new LinkedHashMap<String, Object>() : parsed);
        } else if ("storage.set".equals(method)) {
            String after = ExtensionStorage.set(before, args.get("items"));
            store.writeStorage(e.id, after);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("changes", ExtensionStorage.diff(before, after));
            ExtensionBridge.sendApiOk(reply, reqId, res);
        } else if ("storage.remove".equals(method)) {
            String after = ExtensionStorage.remove(before, args.get("keys"));
            store.writeStorage(e.id, after);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("changes", ExtensionStorage.diff(before, after));
            ExtensionBridge.sendApiOk(reply, reqId, res);
        } else if ("storage.clear".equals(method)) {
            String after = ExtensionStorage.clear();
            store.writeStorage(e.id, after);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("changes", ExtensionStorage.diff(before, after));
            ExtensionBridge.sendApiOk(reply, reqId, res);
        } else {
            ExtensionBridge.sendApiError(reply, reqId, "不支持的 storage 方法：" + method);
        }
    }

    private void handleSendMessage(ExtEntry e, Map<String, Object> args, JavaScriptReplyProxy reply, int reqId,
                                   boolean fromBackground) {
        JavaScriptReplyProxy bg = backgroundProxy;
        if (fromBackground || bg == null) {
            ExtensionBridge.sendApiError(reply, reqId,
                    "Could not establish connection. Receiving end does not exist.");
            return;
        }
        final String token = "t" + Long.toString(tokenSeq.incrementAndGet(), 36) + "_" + e.id;
        final PendingSend pending = new PendingSend(e.id, reqId, reply);
        synchronized (pendingSends) {
            pendingSends.put(token, pending);
        }
        Object sender = args.get("sender");
        ExtensionBridge.sendDeliver(bg, e.id, args.get("message"), token,
                sender instanceof Map ? sender : null);
        main.postDelayed(() -> {
            PendingSend p;
            synchronized (pendingSends) {
                p = pendingSends.remove(token);
            }
            if (p != null) {
                ExtensionBridge.sendApiError(p.reply, p.reqId,
                        "Could not establish connection. Receiving end does not exist.");
            }
        }, SEND_TIMEOUT_MS);
    }

    private void handleRespond(Map<String, Object> args) {
        String token = MiniJson.str(args, "token", "");
        boolean noReceiver = MiniJson.bool(args, "noReceiver", false);
        Object response = args.get("response");
        PendingSend p;
        synchronized (pendingSends) {
            p = pendingSends.remove(token);
        }
        if (p == null) return;
        if (noReceiver) {
            ExtensionBridge.sendApiError(p.reply, p.reqId,
                    "Could not establish connection. Receiving end does not exist.");
        } else {
            ExtensionBridge.sendApiOk(p.reply, p.reqId, response);
        }
    }

    private Map<String, Object> currentTab() {
        LinkedHashMap<String, Object> tab = new LinkedHashMap<>();
        tab.put("id", 1);
        tab.put("index", 0);
        tab.put("windowId", 1);
        tab.put("active", true);
        tab.put("highlighted", true);
        tab.put("pinned", false);
        tab.put("incognito", false);
        tab.put("url", activeUrl);
        tab.put("title", activeTitle);
        return tab;
    }

    private static boolean matchesTabUrl(Map<String, Object> query, String url) {
        Object uf = query.get("url");
        if (uf == null) return true;
        if (uf instanceof String) return ExtensionManifest.matchPattern((String) uf, url);
        List<Object> arr = MiniJson.asList(uf);
        if (arr != null) {
            for (Object o : arr) if (o instanceof String && ExtensionManifest.matchPattern((String) o, url)) return true;
            return false;
        }
        return true;
    }

    private void handleTabs(Map<String, Object> args, String method, JavaScriptReplyProxy reply, int reqId) {
        if ("tabs.query".equals(method)) {
            Map<String, Object> query = args;
            List<Object> out = new ArrayList<>();
            boolean wantActive = MiniJson.bool(query, "active", true);
            if (wantActive && matchesTabUrl(query, activeUrl)) out.add(currentTab());
            ExtensionBridge.sendApiOk(reply, reqId, out);
        } else if ("tabs.get".equals(method)) {
            int id = MiniJson.integer(args.get("id"), -1);
            if (id == 1) ExtensionBridge.sendApiOk(reply, reqId, currentTab());
            else ExtensionBridge.sendApiError(reply, reqId, "No tab with id " + id);
        } else if ("tabs.create".equals(method)) {
            String url = MiniJson.str(args, "url", null);
            if (url != null && !url.isEmpty()) {
                if (!(url.startsWith("http://") || url.startsWith("https://") || url.startsWith(EXT_ORIGIN))) {
                    ExtensionBridge.sendApiError(reply, reqId, "不支持的标签页地址：" + url);
                    return;
                }
                openUrlOnHost(url);
            }
            Map<String, Object> tab = currentTab();
            if (url != null && !url.isEmpty()) tab.put("url", url);
            ExtensionBridge.sendApiOk(reply, reqId, tab);
        } else if ("tabs.update".equals(method)) {
            int id = MiniJson.integer(args.get("id"), 1);
            if (id != 1) {
                ExtensionBridge.sendApiError(reply, reqId, "No tab with id " + id);
                return;
            }
            Map<String, Object> props = MiniJson.asMap(args.get("props"));
            if (props != null) {
                String url = MiniJson.str(props, "url", null);
                if (url != null && !url.isEmpty()) {
                    if (!(url.startsWith("http://") || url.startsWith("https://") || url.startsWith(EXT_ORIGIN))) {
                        ExtensionBridge.sendApiError(reply, reqId, "不支持的标签页地址：" + url);
                        return;
                    }
                    openUrlOnHost(url);
                }
            }
            ExtensionBridge.sendApiOk(reply, reqId, currentTab());
        } else if ("tabs.sendMessage".equals(method)) {
            ExtensionBridge.sendApiError(reply, reqId, "tabs.sendMessage 暂不支持（AuraASL 扩展兼容层 1.1）");
        } else {
            ExtensionBridge.sendApiError(reply, reqId, "不支持的 tabs 方法：" + method);
        }
    }

    private void openUrlOnHost(final String url) {
        final TabHost h = tabHost;
        if (h != null) main.post(() -> h.openUrl(url));
    }

    private void handleAction(ExtEntry e, String method, Map<String, Object> args,
                              JavaScriptReplyProxy reply, int reqId) {
        if ("action.setBadgeText".equals(method)) {
            Map<String, Object> st = actionState.computeIfAbsent(e.id, k -> new LinkedHashMap<>());
            st.put("badgeText", MiniJson.str(args, "text", ""));
        } else if ("action.setTitle".equals(method)) {
            Map<String, Object> st = actionState.computeIfAbsent(e.id, k -> new LinkedHashMap<>());
            st.put("title", MiniJson.str(args, "title", ""));
        } else if ("action.setBadgeBackgroundColor".equals(method)) {
            Map<String, Object> st = actionState.computeIfAbsent(e.id, k -> new LinkedHashMap<>());
            st.put("badgeColor", args.get("color"));
        }
        ExtensionBridge.sendApiOk(reply, reqId, null);
    }
}
