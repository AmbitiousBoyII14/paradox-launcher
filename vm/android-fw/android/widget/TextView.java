package android.widget;

import android.content.Context;
import android.graphics.Typeface;
import android.view.View;

public class TextView extends View {
    public String paradoxText = "";
    public String paradoxHint = "";
    public int paradoxTextColor = 0xFF0F1E28;
    public boolean paradoxHasTextColor = false;
    public float paradoxTextSize = 15f;
    public int paradoxGravity = 0;
    public Typeface paradoxTypeface = Typeface.DEFAULT;

    public TextView(Context context) { super(context); }

    public void setText(CharSequence text) { this.paradoxText = text != null ? text.toString() : ""; }
    public void setText(int resid) { this.paradoxText = "res#0x" + Integer.toHexString(resid); }
    public CharSequence getText() { return paradoxText; }
    public void setHint(CharSequence hint) { this.paradoxHint = hint != null ? hint.toString() : ""; }
    public CharSequence getHint() { return paradoxHint; }
    public void setTextColor(int color) { this.paradoxTextColor = color; this.paradoxHasTextColor = true; }
    public void setTextSize(float size) { this.paradoxTextSize = size; }
    public void setTextSize(int unit, float size) { this.paradoxTextSize = size; }
    public void setGravity(int gravity) { this.paradoxGravity = gravity; }
    public void setTypeface(Typeface tf) { if (tf != null) this.paradoxTypeface = tf; }
    public void setTypeface(Typeface tf, int style) { this.paradoxTypeface = Typeface.create(tf, style); }
    public void setSingleLine(boolean singleLine) {}
}
