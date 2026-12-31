package com.AuraASL.desktop;

import com.auraasl.core.IAuraDisplay;
import com.auraasl.core.IAuraInputCallback;

/**
 * IAuraDisplay 的桌面实现（AuraASL 显示服务）：核心注册后，外部客户程序
 * （rootfs 内的窗口协议客户端，或同签名的 Android 应用）通过它让桌面创建真实窗口。
 * 渲染全部在本机 DesktopView 里完成；输入 / 关闭事件经 IAuraInputCallback 回传。
 */
public final class DesktopDisplay extends IAuraDisplay.Stub {
    private final DesktopView view;

    DesktopDisplay(DesktopView view) {
        this.view = view;
    }

    @Override
    public int createWindow(String client, String title, int width, int height, int kind,
                            final IAuraInputCallback input) {
        ExternalInput sink = new ExternalInput() {
            @Override
            public void onInput(int windowId, int type, int x, int y, String text) {
                if (input == null) return;
                try {
                    input.onInput(windowId, type, x, y, text == null ? "" : text);
                } catch (Throwable ignored) {
                    /* 客户端已退出 / 核心重启：回调失败忽略，窗口留在桌面上等关闭 */
                }
            }

            @Override
            public void onClosed(int windowId) {
                if (input == null) return;
                try {
                    input.onClosed(windowId);
                } catch (Throwable ignored) {
                }
            }
        };
        return view.extCreateWindow(client, title, width, height, kind, sink);
    }

    @Override
    public void setTitle(int id, String title) {
        view.extSetTitle(id, title);
    }

    @Override
    public void setText(int id, String text) {
        view.extSetText(id, text);
    }

    @Override
    public void setPixels(int id, int width, int height, byte[] rgba) {
        view.extSetPixels(id, width, height, rgba);
    }

    @Override
    public void setPixelsRect(int id, int x, int y, int width, int height, byte[] rgba) {
        view.extSetPixelsRect(id, x, y, width, height, rgba);
    }

    @Override
    public void closeWindow(int id) {
        view.extCloseWindow(id);
    }

    @Override
    public void closeAll() {
        view.extCloseAll();
    }

    /** 核心断开：所有外部窗口已经没有可回传的客户端，直接清掉（不回调） */
    void onCoreLost() {
        view.extCloseAll();
    }
}
