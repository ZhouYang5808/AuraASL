package android.content;

import java.util.HashMap;

public class SharedPreferences {
    private final HashMap<String, Object> map = new HashMap<>();

    public boolean getBoolean(String key, boolean def) {
        Object v = map.get(key);
        return v instanceof Boolean ? (Boolean) v : def;
    }

    public float getFloat(String key, float def) {
        Object v = map.get(key);
        return v instanceof Float ? (Float) v : def;
    }

    public Editor edit() { return new Editor(this); }

    public static class Editor {
        private final SharedPreferences sp;
        Editor(SharedPreferences sp) { this.sp = sp; }
        public Editor putBoolean(String k, boolean v) { sp.map.put(k, v); return this; }
        public Editor putFloat(String k, float v) { sp.map.put(k, v); return this; }
        public void apply() {}
    }
}
