package android.widget;

import android.content.Context;
import android.view.ViewGroup;

public class LinearLayout extends ViewGroup {
    public static final int HORIZONTAL = 0;
    public static final int VERTICAL = 1;

    public static class LayoutParams extends ViewGroup.MarginLayoutParams {
        public float weight = 0f;
        public LayoutParams(int width, int height) { super(width, height); }
        public LayoutParams(int width, int height, float weight) {
            super(width, height);
            this.weight = weight;
        }
    }

    public int paradoxOrientation = VERTICAL;
    public int paradoxGravity = 0;

    public LinearLayout(Context context) { super(context); }
    public void setOrientation(int orientation) { this.paradoxOrientation = orientation; }
    public int getOrientation() { return paradoxOrientation; }
    public void setGravity(int gravity) { this.paradoxGravity = gravity; }
}
