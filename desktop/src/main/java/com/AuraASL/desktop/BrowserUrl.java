package com.AuraASL.desktop;

import java.net.URLEncoder;

/** 地址栏输入归一化（纯 Java，可宿主单测）。 */
final class BrowserUrl {
    private BrowserUrl() {}

    static String normalize(String raw) {
        String input = raw == null ? "" : raw.trim();
        if (input.isEmpty()) return null;
        if (input.startsWith("http://") || input.startsWith("https://")) return input;
        if (input.startsWith("about:") || input.startsWith("aura-start:")) return input;
        if (input.startsWith("https://aura.internal")) return input;
        if (input.contains(" ") || !input.contains(".")) {
            return "https://cn.bing.com/search?q=" + encode(input);
        }
        return "https://" + input;
    }

    static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s.replace(" ", "%20");
        }
    }
}
