package android.graphics;

public class Typeface {
    public static final int NORMAL = 0;
    public static final int BOLD = 1;
    public static final int ITALIC = 2;
    public static final int BOLD_ITALIC = 3;
    public static final Typeface DEFAULT = new Typeface(NORMAL);
    public static final Typeface DEFAULT_BOLD = new Typeface(BOLD);
    public static final Typeface MONOSPACE = new Typeface(NORMAL);

    public final int style;
    private Typeface(int style) { this.style = style; }
    public static Typeface create(Typeface family, int style) { return new Typeface(style); }
}
