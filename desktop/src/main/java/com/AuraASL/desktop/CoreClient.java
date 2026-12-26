package com.AuraASL.desktop;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;

import com.auraasl.core.IAuraCore;

/** 绑定远端「AuraASL 核心」服务 */
public final class CoreClient {

    public static final String CORE_PKG = "com.auraasl.core";
    public static final String CORE_SVC = "com.auraasl.core.CoreService";

    public interface Listener {
        void onConnected(IAuraCore core);

        void onDisconnected(String reason);
    }

    private final Context ctx;
    private IAuraCore core;
    private boolean bound;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            core = IAuraCore.Stub.asInterface(service);
            if (listener != null) listener.onConnected(core);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            core = null;
            bound = false;
            if (listener != null) listener.onDisconnected("核心服务已断开");
        }
    };

    private Listener listener;

    public CoreClient(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public IAuraCore core() {
        return core;
    }

    public boolean bind(Listener l) {
        listener = l;
        Intent i = new Intent();
        i.setComponent(new ComponentName(CORE_PKG, CORE_SVC));
        try {
            bound = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
            if (!bound && l != null) l.onDisconnected("无法绑定核心服务，请确认已安装「AuraASL 核心」");
        } catch (Exception e) {
            if (l != null) l.onDisconnected("绑定失败：" + e.getMessage());
        }
        return bound;
    }

    public void unbind() {
        if (!bound) return;
        try {
            ctx.unbindService(conn);
        } catch (Exception ignored) {
        }
        bound = false;
        core = null;
    }
}
