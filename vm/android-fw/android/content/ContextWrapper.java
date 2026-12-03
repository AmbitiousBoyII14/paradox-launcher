package android.content;

public class ContextWrapper extends Context {
    public ContextWrapper() {}
    public ContextWrapper(Context base) {
        if (base != null) {
            this.paradoxPackageName = base.paradoxPackageName;
            this.paradoxDataDir = base.paradoxDataDir;
        }
    }
    public Context getBaseContext() { return this; }
}
