package android.content;

public class Intent {
    public static final String ACTION_BATTERY_CHANGED = "android.intent.action.BATTERY_CHANGED";
    public static final String ACTION_MAIN = "android.intent.action.MAIN";
    public static final String CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER";
    public static final int FLAG_ACTIVITY_NEW_TASK = 0x10000000;

    private String pkg, cls;
    private int flags;

    public Intent() {}

    public Intent(String action) {}

    public int getIntExtra(String name, int def) { return def; }

    public Intent setClassName(String packageName, String className) {
        pkg = packageName;
        cls = className;
        return this;
    }

    public Intent addCategory(String category) { return this; }

    public Intent addFlags(int f) { flags |= f; return this; }

    public String getClassName() { return cls; }
}
