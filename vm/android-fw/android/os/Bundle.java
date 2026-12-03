package android.os;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public class Bundle {
    private final Map<String, Object> map = new LinkedHashMap<>();

    public Bundle() {}

    public void putString(String key, String value) { map.put(key, value); }
    public String getString(String key) {
        Object v = map.get(key);
        return v instanceof String ? (String) v : null;
    }
    public String getString(String key, String defaultValue) {
        String s = getString(key);
        return s != null ? s : defaultValue;
    }
    public void putInt(String key, int value) { map.put(key, value); }
    public int getInt(String key, int defaultValue) {
        Object v = map.get(key);
        return v instanceof Number ? ((Number) v).intValue() : defaultValue;
    }
    public int getInt(String key) { return getInt(key, 0); }
    public void putBoolean(String key, boolean value) { map.put(key, value); }
    public boolean getBoolean(String key, boolean defaultValue) {
        Object v = map.get(key);
        return v instanceof Boolean ? (Boolean) v : defaultValue;
    }
    public boolean containsKey(String key) { return map.containsKey(key); }
    public Set<String> keySet() { return map.keySet(); }
}
