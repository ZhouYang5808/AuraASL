package com.AuraASL.browser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * chrome.storage 数据操作（纯 Java）：按 Chrome 语义处理 get(keys) / set(items) / remove(keys)。
 * 数据按扩展存放在一个 JSON 对象里（local 与 sync 共用同一份，记为兼容别名）。
 */
public final class ExtensionStorage {
    private ExtensionStorage() {}

    private static LinkedHashMap<String, Object> parseObj(String json) {
        if (json == null || json.trim().isEmpty()) return new LinkedHashMap<>();
        try {
            Map<String, Object> m = MiniJson.asMap(MiniJson.parse(json));
            if (m != null) return new LinkedHashMap<>(m);
        } catch (RuntimeException ignored) {
        }
        return new LinkedHashMap<>();
    }

    /**
     * keys 支持：null（全部）、字符串、字符串数组、对象（同时作为默认值）。
     * 返回 JSON 对象字符串。
     */
    public static String get(String storedJson, Object keys) {
        LinkedHashMap<String, Object> data = parseObj(storedJson);
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        if (keys == null) {
            out.putAll(data);
        } else if (keys instanceof String) {
            String k = (String) keys;
            if (data.containsKey(k)) out.put(k, data.get(k));
        } else if (keys instanceof List) {
            for (Object o : (List<?>) keys) {
                if (!(o instanceof String)) continue;
                String k = (String) o;
                if (data.containsKey(k)) out.put(k, data.get(k));
            }
        } else if (keys instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) keys).entrySet()) {
                if (!(e.getKey() instanceof String)) continue;
                String k = (String) e.getKey();
                out.put(k, data.containsKey(k) ? data.get(k) : e.getValue());
            }
        }
        return MiniJson.stringify(out);
    }

    /** 把 items 顶层字段合并进已有数据，返回新的 JSON 字符串。 */
    public static String set(String storedJson, Object items) {
        if (!(items instanceof Map)) throw new IllegalArgumentException("storage.set 需要对象");
        LinkedHashMap<String, Object> data = parseObj(storedJson);
        for (Map.Entry<?, ?> e : ((Map<?, ?>) items).entrySet()) {
            if (e.getKey() instanceof String) data.put((String) e.getKey(), e.getValue());
        }
        return MiniJson.stringify(data);
    }

    /** 删除指定 key（字符串或字符串数组），返回新的 JSON 字符串。 */
    public static String remove(String storedJson, Object keys) {
        LinkedHashMap<String, Object> data = parseObj(storedJson);
        if (keys instanceof String) {
            data.remove(keys);
        } else if (keys instanceof List) {
            List<String> ks = new ArrayList<>();
            for (Object o : (List<?>) keys) if (o instanceof String) ks.add((String) o);
            for (String k : ks) data.remove(k);
        }
        return MiniJson.stringify(data);
    }

    public static String clear() {
        return "{}";
    }

    /** 计算 set / remove / clear 产生的变化表（供 onChanged 使用）；无变化返回空对象字符串。 */
    public static String diff(String beforeJson, String afterJson) {
        Map<String, Object> before = parseObj(beforeJson);
        Map<String, Object> after = parseObj(afterJson);
        LinkedHashMap<String, Object> changes = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : after.entrySet()) {
            Object old = before.get(e.getKey());
            if (!String.valueOf(old).equals(String.valueOf(e.getValue())) || !before.containsKey(e.getKey())) {
                LinkedHashMap<String, Object> c = new LinkedHashMap<>();
                c.put("oldValue", old);
                c.put("newValue", e.getValue());
                changes.put(e.getKey(), c);
            }
        }
        for (String k : before.keySet()) {
            if (!after.containsKey(k)) {
                LinkedHashMap<String, Object> c = new LinkedHashMap<>();
                c.put("oldValue", before.get(k));
                changes.put(k, c); // newValue 缺省 = 删除
            }
        }
        return MiniJson.stringify(changes);
    }
}
