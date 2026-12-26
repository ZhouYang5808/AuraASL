package android.content;

import android.content.res.Resources;

public class Context {
    private final Resources res;

    public Context(float density) { res = new Resources(density); }

    public Resources getResources() { return res; }

    public Intent registerReceiver(Object receiver, IntentFilter filter) { return null; }
}
