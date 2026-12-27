package com.AuraASL.browser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 内置示例扩展（assets 动态打包为 ZIP）：演示 MV3 内容脚本、后台 service worker、
 * chrome.storage、runtime 消息通道与 DNR 响应头规则。可在扩展管理页一键安装用于验收。
 */
public final class SampleExtension {
    private SampleExtension() {}

    public static final String MANIFEST = "{"
            + "\"manifest_version\":3,"
            + "\"name\":\"AuraASL 示例扩展\","
            + "\"version\":\"1.0\","
            + "\"description\":\"演示内容脚本、后台 service worker、storage 与消息通道\","
            + "\"permissions\":[\"storage\",\"declarativeNetRequest\"],"
            + "\"host_permissions\":[\"https://example.com/*\"],"
            + "\"background\":{\"service_worker\":\"sw.js\"},"
            + "\"action\":{\"default_title\":\"AuraASL 示例\"},"
            + "\"declarative_net_request\":{\"rule_resources\":[{\"id\":\"sample\",\"enabled\":true,\"path\":\"rules.json\"}]},"
            + "\"content_scripts\":[{"
            + "\"matches\":[\"https://example.com/*\"],"
            + "\"js\":[\"content.js\"],"
            + "\"css\":[\"content.css\"],"
            + "\"run_at\":\"document_end\""
            + "}]"
            + "}";

    public static final String CONTENT_JS = "(function () {\n"
            + "  var box = document.createElement('div');\n"
            + "  box.id = 'auraasl-sample-badge';\n"
            + "  box.textContent = 'AuraASL 示例扩展已注入 · 正在联系后台…';\n"
            + "  document.body.appendChild(box);\n"
            + "  chrome.storage.local.set({ lastVisit: Date.now() });\n"
            + "  chrome.runtime.sendMessage({ type: 'ping' }, function (reply) {\n"
            + "    if (chrome.runtime.lastError) {\n"
            + "      box.textContent = 'AuraASL 示例扩展已注入 · 后台未响应';\n"
            + "      return;\n"
            + "    }\n"
            + "    box.textContent = 'AuraASL 示例扩展已注入 · 后台回复 ' + (reply && reply.pong ? 'pong' : 'ok');\n"
            + "  });\n"
            + "})();\n";

    public static final String CONTENT_CSS = "#auraasl-sample-badge{position:fixed;right:14px;bottom:14px;z-index:2147483647;"
            + "background:#1b2a44;color:#cfe4ff;border:1px solid #3b6fb8;border-radius:10px;padding:8px 12px;"
            + "font:13px/1.4 sans-serif;box-shadow:0 4px 16px rgba(0,0,0,.35)}\n";

    public static final String BACKGROUND_JS = "chrome.runtime.onInstalled.addListener(function (details) {\n"
            + "  chrome.storage.local.set({ installedReason: (details && details.reason) || 'install' });\n"
            + "});\n"
            + "chrome.runtime.onMessage.addListener(function (message, sender, sendResponse) {\n"
            + "  if (message && message.type === 'ping') {\n"
            + "    sendResponse({ pong: true, from: 'AuraASL sample', at: Date.now() });\n"
            + "  }\n"
            + "  return false;\n"
            + "});\n";

    public static final String RULES_JSON = "[{"
            + "\"id\":1,\"priority\":1,"
            + "\"action\":{\"type\":\"modifyHeaders\",\"responseHeaders\":[{\"header\":\"X-Aura-Sample\",\"operation\":\"set\",\"value\":\"1\"}]},"
            + "\"condition\":{\"urlFilter\":\"||example.com^\",\"resourceTypes\":[\"main_frame\"]}"
            + "}]";

    public static byte[] buildZip() {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(bos)) {
                put(zos, "manifest.json", MANIFEST);
                put(zos, "sw.js", BACKGROUND_JS);
                put(zos, "content.js", CONTENT_JS);
                put(zos, "content.css", CONTENT_CSS);
                put(zos, "rules.json", RULES_JSON);
            }
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void put(ZipOutputStream zos, String name, String text) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(text.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
