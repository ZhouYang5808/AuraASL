package android.content;

import android.content.pm.PackageManager;
import android.content.res.Resources;
import java.util.HashMap;

public class Context {
    public static final int MODE_PRIVATE = 0;
    public static final String CLIPBOARD_SERVICE = "clipboard";

    private final Resources res;
    private final HashMap<String, SharedPreferences> prefs = new HashMap<>();
    private final ClipboardManager clipboard = new ClipboardManager();
    private final PackageManager pm = new PackageManager();
    public String lastLaunched;

    public PackageManager getPackageManager() { return pm; }

    public void startActivity(Intent intent) { lastLaunched = intent == null ? null : intent.getClassName(); }

    public Context(float density) { res = new Resources(density); }

    public Resources getResources() { return res; }

    public Context getApplicationContext() { return this; }

    public SharedPreferences getSharedPreferences(String name, int mode) {
        SharedPreferences sp = prefs.get(name);
        if (sp == null) {
            sp = new SharedPreferences();
            prefs.put(name, sp);
        }
        return sp;
    }

    public Intent registerReceiver(Object receiver, IntentFilter filter) { return null; }

    public Object getSystemService(String name) {
        if (CLIPBOARD_SERVICE.equals(name)) return clipboard;
        return null;
    }

    /** 预览机用：拿剪贴板内容核对复制结果 */
    public ClipboardManager shimClipboard() { return clipboard; }
}
