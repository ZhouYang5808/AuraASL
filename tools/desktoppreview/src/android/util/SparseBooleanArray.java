package android.util;

import java.util.HashMap;
import java.util.Map;

public class SparseBooleanArray {
    private final Map<Integer, Boolean> map = new HashMap<>();

    public void put(int key, boolean value) { map.put(key, value); }
    public boolean get(int key) { return Boolean.TRUE.equals(map.get(key)); }
    public void delete(int key) { map.remove(key); }
    public void clear() { map.clear(); }
}
