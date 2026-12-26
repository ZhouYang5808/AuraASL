package android.util;

import java.util.HashMap;
import java.util.Map;

public class SparseArray<E> {
    private final Map<Integer, E> map = new HashMap<>();

    public void put(int key, E value) { map.put(key, value); }
    public E get(int key) { return map.get(key); }
    public void remove(int key) { map.remove(key); }
    public void clear() { map.clear(); }
    public int size() { return map.size(); }
    public E valueAt(int i) { return new java.util.ArrayList<>(map.values()).get(i); }
}
