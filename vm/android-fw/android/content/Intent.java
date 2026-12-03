package android.content;

import java.util.LinkedHashMap;
import java.util.Map;

public class Intent {
    public static final String ACTION_MAIN = "android.intent.action.MAIN";
    public static final String CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER";

    private String action;
    private String componentClass;
    private final Map<String, Object> extras = new LinkedHashMap<>();

    public Intent() {}
    public Intent(String action) { this.action = action; }
    public Intent(Context packageContext, Class<?> cls) {
        if (cls != null) this.componentClass = cls.getName();
    }

    public String getAction() { return action; }
    public Intent setAction(String action) { this.action = action; return this; }
    public String getComponentClassName() { return componentClass; }

    public Intent putExtra(String name, String value) { extras.put(name, value); return this; }
    public Intent putExtra(String name, int value) { extras.put(name, value); return this; }
    public Intent putExtra(String name, boolean value) { extras.put(name, value); return this; }
    public String getStringExtra(String name) {
        Object v = extras.get(name);
        return v instanceof String ? (String) v : null;
    }
    public int getIntExtra(String name, int def) {
        Object v = extras.get(name);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }
    public boolean getBooleanExtra(String name, boolean def) {
        Object v = extras.get(name);
        return v instanceof Boolean ? (Boolean) v : def;
    }
}
