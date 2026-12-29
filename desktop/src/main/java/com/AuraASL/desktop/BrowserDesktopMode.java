package com.AuraASL.desktop;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 桌面内嵌浏览器的「电脑网页」模式（1.8）：
 * WebView 默认 User-Agent 是手机版（Linux; Android …; Mobile Safari），站点会返回手机网页；
 * 这里统一换成桌面 Linux Chrome 的 UA（沿用它内核实际的 Chrome 版本号），
 * 配合 WebView 的宽视口（useWideViewPort）与整页缩放（loadWithOverviewMode），
 * 页面按约 980px 的电脑版宽度排版后在窗口内等比显示。
 * 纯 Java，可在宿主单测里验证。
 */
final class BrowserDesktopMode {
    static final String FALLBACK_CHROME_VERSION = "120.0.0.0";
    private static final Pattern CHROME_VERSION = Pattern.compile("Chrome/([0-9]+(?:\\.[0-9]+)*)");

    /** 文档开始前执行：让 JS 里的 UA 客户端提示与平台也表现为桌面（防个别站点用 navigator.userAgentData.mobile 判手机）。 */
    static final String DESKTOP_JS =
            "(function(){"
            + "try{if(navigator.userAgentData&&navigator.userAgentData.mobile===true){"
            + "Object.defineProperty(navigator.userAgentData,'mobile',{get:function(){return false;}});}}catch(e){}"
            + "try{if(navigator.userAgentData&&navigator.userAgentData.platform!=='Linux x86_64'){"
            + "Object.defineProperty(navigator.userAgentData,'platform',{get:function(){return 'Linux x86_64';}});}}catch(e){}"
            + "})();";

    private BrowserDesktopMode() {}

    /**
     * 由 WebView 默认 UA 生成桌面 Chrome UA：保留其中的 Chrome 主版本，
     * 去掉 Android / Mobile 标记；解析不到版本时用固定回退版本。
     */
    static String desktopUserAgent(String defaultUa) {
        String version = FALLBACK_CHROME_VERSION;
        if (defaultUa != null) {
            Matcher m = CHROME_VERSION.matcher(defaultUa);
            if (m.find()) version = m.group(1);
        }
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                + version + " Safari/537.36";
    }
}
