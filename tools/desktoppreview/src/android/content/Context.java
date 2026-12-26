package android.content;

import android.content.res.Resources;
import java.util.HashMap;

public class Context {
    public static final int MODE_PRIVATE = 0;

    private final Resources res;
    private final HashMap<String, SharedPreferences> prefs = new HashMap<>();

    public Context(float density) { res = new Resources(density); }

    public Resources getResources() { return res; }

    public SharedPreferences getSharedPreferences(String name, int mode) {
        SharedPreferences sp = prefs.get(name);
        if (sp == null) {
            sp = new SharedPreferences();
            prefs.put(name, sp);
        }
        return sp;
    }

    public Intent registerReceiver(Object receiver, IntentFilter filter) { return null; }
}
