package android.widget;

import android.content.Context;
import android.view.View;

public class ProgressBar extends View {
    public int paradoxMax = 100;
    public int paradoxProgress = 50;

    public ProgressBar(Context context) { super(context); }
    public void setMax(int max) { this.paradoxMax = Math.max(1, max); }
    public int getMax() { return paradoxMax; }
    public void setProgress(int progress) { this.paradoxProgress = Math.max(0, Math.min(paradoxMax, progress)); }
    public int getProgress() { return paradoxProgress; }
}
