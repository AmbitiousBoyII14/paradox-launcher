package android.content;

import android.content.res.Resources;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

public class Context {
    public static final int MODE_PRIVATE = 0;

    protected String paradoxPackageName = "com.paradox.guest";
    protected File paradoxDataDir = new File("/data/data/com.paradox.guest");
    protected final Resources paradoxResources = new Resources();
    public String paradoxLastToast = "";
    public long paradoxLastToastTimeMs = 0L;

    public void paradoxAttach(String pkgName) {
        if (pkgName != null && !pkgName.isEmpty()) {
            this.paradoxPackageName = pkgName;
            this.paradoxDataDir = new File("/data/data/" + pkgName);
            new File(this.paradoxDataDir, "files").mkdirs();
            new File(this.paradoxDataDir, "shared_prefs").mkdirs();
            new File(this.paradoxDataDir, "cache").mkdirs();
        }
    }

    public Context getApplicationContext() { return this; }
    public String getPackageName() { return paradoxPackageName; }
    public Resources getResources() { return paradoxResources; }
    public File getFilesDir() {
        File f = new File(paradoxDataDir, "files");
        f.mkdirs();
        return f;
    }
    public File getCacheDir() {
        File f = new File(paradoxDataDir, "cache");
        f.mkdirs();
        return f;
    }
    public void startActivity(Intent intent) {}

    public SharedPreferences getSharedPreferences(String name, int mode) {
        File dir = new File(paradoxDataDir, "shared_prefs");
        dir.mkdirs();
        File file = new File(dir, (name == null || name.isEmpty() ? "default" : name) + ".properties");
        return new FileSharedPreferences(file);
    }

    static final class FileSharedPreferences implements SharedPreferences {
        private final File file;
        private final Properties props = new Properties();

        FileSharedPreferences(File file) {
            this.file = file;
            reload();
        }

        private void reload() {
            props.clear();
            if (file.isFile()) {
                try (FileInputStream fis = new FileInputStream(file)) {
                    props.load(fis);
                } catch (Exception ignored) {
                }
            }
        }

        private boolean persist() {
            try {
                File p = file.getParentFile();
                if (p != null) p.mkdirs();
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    props.store(fos, "Paradox VM SharedPreferences");
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @Override public Map<String, ?> getAll() {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String k : props.stringPropertyNames()) m.put(k, props.getProperty(k));
            return m;
        }
        @Override public String getString(String key, String def) { return props.getProperty(key, def); }
        @Override public int getInt(String key, int def) {
            try { return Integer.parseInt(props.getProperty(key, String.valueOf(def))); } catch (Exception e) { return def; }
        }
        @Override public long getLong(String key, long def) {
            try { return Long.parseLong(props.getProperty(key, String.valueOf(def))); } catch (Exception e) { return def; }
        }
        @Override public float getFloat(String key, float def) {
            try { return Float.parseFloat(props.getProperty(key, String.valueOf(def))); } catch (Exception e) { return def; }
        }
        @Override public boolean getBoolean(String key, boolean def) {
            String v = props.getProperty(key);
            return v == null ? def : Boolean.parseBoolean(v);
        }
        @Override public boolean contains(String key) { return props.containsKey(key); }

        @Override public Editor edit() {
            return new Editor() {
                @Override public Editor putString(String k, String v) { if (v == null) props.remove(k); else props.setProperty(k, v); return this; }
                @Override public Editor putInt(String k, int v) { props.setProperty(k, String.valueOf(v)); return this; }
                @Override public Editor putLong(String k, long v) { props.setProperty(k, String.valueOf(v)); return this; }
                @Override public Editor putFloat(String k, float v) { props.setProperty(k, String.valueOf(v)); return this; }
                @Override public Editor putBoolean(String k, boolean v) { props.setProperty(k, String.valueOf(v)); return this; }
                @Override public Editor remove(String k) { props.remove(k); return this; }
                @Override public Editor clear() { props.clear(); return this; }
                @Override public boolean commit() { return persist(); }
                @Override public void apply() { persist(); }
            };
        }
    }
}
