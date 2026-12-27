package com.AuraASL.desktop;

import android.net.Uri;
import android.webkit.WebResourceResponse;

import com.AuraASL.browser.BrowserCore;
import com.AuraASL.browser.ExtensionManifest;
import com.AuraASL.browser.ExtensionRuntime;
import com.AuraASL.browser.ExtensionStore;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 桌面内嵌浏览器的内置页面：aura.internal 下的扩展管理 / 规则编辑（不联网，由 WebView 拦截返回）。 */
final class BrowserInternalPages {
    static final String HOST = "aura.internal";
    static final String ORIGIN = "https://" + HOST;

    private BrowserInternalPages() {}

    static boolean isInternal(Uri uri) {
        return uri != null && "https".equalsIgnoreCase(uri.getScheme()) && HOST.equalsIgnoreCase(uri.getHost());
    }

    static boolean isAction(Uri uri) {
        return isInternal(uri) && "/action".equals(uri.getPath());
    }

    private static final String CSS =
            "*{box-sizing:border-box}body{margin:0;background:#202124;color:#e8eaed;"
                    + "font-family:system-ui,-apple-system,Roboto,'Noto Sans SC',sans-serif;padding:18px 22px 26px}"
                    + "a{color:#8ab4f8;text-decoration:none}a:hover{text-decoration:underline}"
                    + "h1{font-size:22px;font-weight:600;margin:0 0 4px;display:flex;align-items:center;gap:10px}"
                    + ".sub{color:#9aa0a6;font-size:12.5px;margin:0 0 16px;line-height:1.55;white-space:pre-line}"
                    + ".msg{background:#1e3a2f;border:1px solid #2e7d5b;color:#b7f4d6;padding:9px 12px;border-radius:8px;"
                    + "font-size:12.5px;margin-bottom:14px;white-space:pre-wrap;word-break:break-word}"
                    + ".msg.err{background:#3a1e1e;border-color:#7d2e2e;color:#ffc9c9}"
                    + ".row{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:14px}"
                    + ".btn{display:inline-block;padding:7px 14px;border-radius:16px;font-size:12.5px;background:#3c4043;"
                    + "color:#e8eaed;border:none;cursor:pointer}.btn.primary{background:#8ab4f8;color:#202124;font-weight:600}"
                    + ".btn.danger{background:#5c2b29;color:#f6aea9}"
                    + ".card{background:#292a2d;border:1px solid #3c4043;border-radius:10px;padding:14px 16px;margin-bottom:10px}"
                    + ".card h2{font-size:15px;margin:0 0 3px;font-weight:600}"
                    + ".meta{color:#9aa0a6;font-size:11.5px;word-break:break-all;line-height:1.6}"
                    + ".detail{color:#bdc1c6;font-size:12px;line-height:1.65;margin-top:6px;white-space:pre-line}"
                    + ".empty{color:#9aa0a6;font-size:13px;line-height:1.7;padding:18px 4px}"
                    + "textarea{width:100%;height:170px;background:#17181a;color:#e8eaed;border:1px solid #3c4043;"
                    + "border-radius:8px;padding:10px 12px;font:12.5px/1.55 ui-monospace,Menlo,Consolas,monospace;"
                    + "resize:vertical;outline:none}textarea:focus{border-color:#8ab4f8}"
                    + "pre{background:#17181a;border:1px solid #3c4043;border-radius:8px;padding:10px 12px;"
                    + "font:11.5px/1.6 ui-monospace,Menlo,Consolas,monospace;color:#bdc1c6;white-space:pre-wrap;word-break:break-word}"
                    + ".top{display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:14px}"
                    + ".back{font-size:12.5px;color:#9aa0a6}"
                    + ".pill{font-size:11px;padding:2px 8px;border-radius:10px;background:#1e3a2f;color:#7ce0a3}"
                    + ".pill.off{background:#3c4043;color:#9aa0a6}";

    static WebResourceResponse confirmInstall(BrowserCore core, byte[] pending, String error) {
        StringBuilder b = new StringBuilder();
        b.append(pageStart("安装扩展"));
        b.append("<div class='top'><div class='back'>来自本地扩展包</div>"
                + "<a class='back' href='https://aura.internal/extensions'>返回扩展管理</a></div>");
        if (error != null) {
            b.append("<div class='msg err'>").append(esc(error)).append("</div>");
        }
        if (pending == null || core == null) {
            b.append("<div class='empty'>没有待安装的扩展包。</div>");
        } else {
            try {
                com.AuraASL.browser.ExtensionPackage pkg = com.AuraASL.browser.ExtensionPackage.parse(pending);
                ExtensionManifest m = pkg.manifest;
                b.append("<div class='card'><h2>").append(esc(m.name)).append("</h2>");
                b.append("<div class='meta'>版本 ").append(esc(m.version)).append(" · MV").append(m.manifestVersion)
                        .append(" · ID ").append(esc(m.id)).append("</div>");
                if (m.description != null && !m.description.isEmpty()) {
                    b.append("<div class='detail'>").append(esc(m.description)).append("</div>");
                }
                StringBuilder perm = new StringBuilder();
                if (!m.permissions.isEmpty()) perm.append(join(m.permissions));
                if (!m.hostPermissions.isEmpty()) {
                    if (perm.length() > 0) perm.append(' ');
                    perm.append(join(m.hostPermissions));
                }
                b.append("<div class='detail'>权限：").append(perm.length() == 0 ? "无" : esc(perm.toString()))
                        .append("\n内容脚本 ").append(m.contentScripts.size()).append(" 组");
                if (m.background != null && m.background.hasBackground()) {
                    b.append(" · 后台 ").append(esc(m.background.entry()));
                }
                if (!m.ruleResources.isEmpty()) b.append(" · DNR 规则集 ").append(m.ruleResources.size()).append(" 个");
                b.append("</div></div>");
                b.append("<div class='sub'>扩展会在网页隔离世界中运行脚本，并按 DNR 规则改写网络请求。请只安装你信任的来源。</div>");
                b.append("<div class='row'><a class='btn primary' href='https://aura.internal/action?op=confirmInstall'>安装</a>"
                        + "<a class='btn' href='https://aura.internal/extensions'>取消</a></div>");
            } catch (Exception e) {
                b.append("<div class='msg err'>不是有效的扩展包：").append(esc(String.valueOf(e.getMessage()))).append("</div>");
            }
        }
        b.append(pageEnd());
        return html(b.toString());
    }

    static WebResourceResponse serve(BrowserCore core, Uri uri, String message, boolean error) {
        String path = uri == null || uri.getPath() == null ? "/" : uri.getPath();
        if (path.startsWith("/rules")) return rulesPage(core, message, error);
        if (path.startsWith("/confirm-install")) return confirmInstall(core, null, message);
        return extensionsPage(core, message, error);
    }

    static WebResourceResponse extensionsPage(BrowserCore core, String message, boolean error) {
        StringBuilder b = new StringBuilder();
        b.append(pageStart("扩展"));
        b.append("<div class='top'><div><h1>扩展管理</h1>"
                + "<div class='sub'>Chrome / Firefox 扩展兼容层：MV2 / MV3 子集 · 隔离世界内容脚本 · 隐藏后台页 · DNR 静态规则</div></div>"
                + "<a class='back' href='https://aura.internal/rules'>规则编辑 →</a></div>");
        if (message != null && !message.isEmpty()) {
            b.append("<div class='msg").append(error ? " err" : "").append("'>").append(esc(message)).append("</div>");
        }
        ExtensionRuntime rt = core == null ? null : core.getExtensions();
        if (rt == null) {
            b.append("<div class='empty'>扩展运行时尚未就绪。</div>");
        } else {
            b.append("<div class='row'>"
                    + "<a class='btn primary' href='https://aura.internal/action?op=install'>选择扩展包（ZIP / CRX / XPI）</a>"
                    + "<a class='btn' href='https://aura.internal/action?op=sample'>安装示例扩展</a></div>");
            List<ExtensionStore.Installed> list = rt.allInstalled();
            if (list.isEmpty()) {
                b.append("<div class='empty'>尚未安装扩展。<br><br>可点「选择扩展包」或「安装示例扩展」；安装后访问 "
                        + "<a href='https://example.com/'>https://example.com/</a>，页面右下角会出现示例扩展徽标，"
                        + "同时请求会带上 <code>X-Aura-Sample: 1</code> 响应头。</div>");
            } else {
                for (ExtensionStore.Installed inst : list) {
                    ExtensionManifest m = inst.manifest;
                    b.append("<div class='card'><h2>").append(esc(m.name)).append(" ")
                            .append(inst.enabled ? "<span class='pill'>已启用</span>" : "<span class='pill off'>已停用</span>")
                            .append("</h2>");
                    b.append("<div class='meta'>v").append(esc(m.version)).append(" · MV").append(m.manifestVersion)
                            .append(" · ").append(esc(inst.id)).append("</div>");
                    StringBuilder d = new StringBuilder();
                    if (m.description != null && !m.description.isEmpty()) d.append(m.description).append('\n');
                    d.append("内容脚本 ").append(m.contentScripts.size()).append(" 组");
                    if (m.background != null && m.background.hasBackground()) {
                        d.append(" · 后台 ").append(m.background.entry());
                    }
                    if (!m.ruleResources.isEmpty()) d.append(" · DNR 规则集 ").append(m.ruleResources.size()).append(" 个");
                    if (!m.permissions.isEmpty()) d.append("\n声明权限：").append(join(m.permissions));
                    if (!m.hostPermissions.isEmpty()) d.append("\n站点权限：").append(join(m.hostPermissions));
                    b.append("<div class='detail'>").append(esc(d.toString())).append("</div>");
                    b.append("<div class='row' style='margin:10px 0 0'>");
                    b.append("<a class='btn' href='https://aura.internal/action?op=toggle&id=").append(esc(inst.id))
                            .append("'>").append(inst.enabled ? "停用" : "启用").append("</a>");
                    b.append("<a class='btn danger' onclick=\"return confirm('确定卸载「")
                            .append(escJs(m.name)).append("」？其存储数据也会删除。')\" href='https://aura.internal/action?op=remove&id=")
                            .append(esc(inst.id)).append("'>卸载</a></div></div>");
                }
            }
            b.append("<div class='sub' style='margin-top:14px'>").append(esc(rt.statusText())).append("</div>");
        }
        b.append(pageEnd());
        return html(b.toString());
    }

    static WebResourceResponse rulesPage(BrowserCore core, String message, boolean error) {
        String text = core == null ? "" : core.rulesText();
        String status = core == null ? "" : core.statusText();
        StringBuilder b = new StringBuilder();
        b.append(pageStart("规则"));
        b.append("<div class='top'><div><h1>改写规则</h1>"
                + "<div class='sub'>明文 HTTP 由本地代理改写；HTTPS GET / HEAD 由 WebView 拦截重发后改写（JSON 内嵌配置）。</div></div>"
                + "<a class='back' href='https://aura.internal/extensions'>扩展管理 →</a></div>");
        if (message != null && !message.isEmpty()) {
            b.append("<div class='msg").append(error ? " err" : "").append("'>").append(esc(message)).append("</div>");
        }
        b.append("<textarea id='rules' spellcheck='false'>").append(escText(text)).append("</textarea>");
        b.append("<div class='row' style='margin-top:10px'>"
                + "<a class='btn primary' onclick=\"saveRules()\" href='javascript:void(0)'>保存并立即生效</a>"
                + "<a class='btn' onclick=\"return confirm('恢复默认规则？当前自定义规则会被覆盖。')\" "
                + "href='https://aura.internal/action?op=resetRules'>恢复默认</a>"
                + "<a class='btn' onclick='location.reload()' href='javascript:void(0)'>重新载入</a></div>");
        b.append("<div class='sub' style='margin:4px 0 6px'>代理与扩展状态（只读）</div>");
        b.append("<pre>").append(esc(status)).append("</pre>");
        b.append("<div class='sub'>提示：规则里可写 <code>header</code>、<code>replace</code>、<code>status</code>、"
                + "<code>block</code> 等指令；保存前会校验语法，出错时不会生效。</div>");
        b.append("<script>function saveRules(){var t=document.getElementById('rules').value;"
                + "location.href='https://aura.internal/action?op=saveRules&text='+encodeURIComponent(t);}</script>");
        b.append(pageEnd());
        return html(b.toString());
    }

    private static String pageStart(String title) {
        return "<!doctype html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>" + esc(title) + "</title><style>" + CSS + "</style></head><body>";
    }

    private static String pageEnd() {
        return "</body></html>";
    }

    private static WebResourceResponse html(String html) {
        byte[] data = html.getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "text/html; charset=utf-8");
        headers.put("Cache-Control", "no-store");
        headers.put("X-Aura-Internal", "1");
        return new WebResourceResponse("text/html", "utf-8", 200, "OK", headers,
                new ByteArrayInputStream(data));
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String escText(String s) {
        return esc(s);
    }

    private static String escJs(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("'", "\\'")
                .replace("\n", " ").replace("\r", " ");
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
