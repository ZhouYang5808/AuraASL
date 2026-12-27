package com.AuraASL.browser;

/**
 * 扩展网络策略出口：Android 侧由扩展运行时实现（汇总已启用扩展的 DNR 规则），
 * 宿主单测可直接给 LocalProxy 注入假实现。纯 Java 接口。
 */
public interface ExtensionPolicy {
    /**
     * @param navigation 是否为顶层页面导航（主文档）
     * @return 命中的合并动作；没有规则命中时返回 null
     */
    ExtensionNetwork.Combined check(String url, String resourceType, String method,
                                    String initiatorHost, boolean navigation);

    /** 把扩展内路径（以 / 开头）解析为 WebView 可访问的虚拟地址；无运行时返回 null。 */
    String extensionResourceUrl(String extensionId, String path);
}
