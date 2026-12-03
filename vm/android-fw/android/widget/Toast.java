package android.widget;

import android.content.Context;

public class Toast {
    public static final int LENGTH_SHORT = 0;
    public static final int LENGTH_LONG = 1;

    private final Context ctx;
    private final String text;

    private Toast(Context ctx, String text) {
        this.ctx = ctx;
        this.text = text != null ? text : "";
    }

    public static Toast makeText(Context context, CharSequence text, int duration) {
        return new Toast(context, text != null ? text.toString() : "");
    }

    public void show() {
        if (ctx != null) {
            ctx.paradoxLastToast = text;
            ctx.paradoxLastToastTimeMs = System.currentTimeMillis();
        }
        System.out.println("TOAST: " + text);
    }
}
