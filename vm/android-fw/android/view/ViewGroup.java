package android.view;

import android.content.Context;
import java.util.ArrayList;
import java.util.List;

public class ViewGroup extends View {
    public static class LayoutParams {
        public static final int MATCH_PARENT = -1;
        public static final int WRAP_CONTENT = -2;
        public int width;
        public int height;
        public LayoutParams(int width, int height) { this.width = width; this.height = height; }
    }

    public static class MarginLayoutParams extends LayoutParams {
        public int leftMargin, topMargin, rightMargin, bottomMargin;
        public MarginLayoutParams(int width, int height) { super(width, height); }
        public void setMargins(int l, int t, int r, int b) {
            this.leftMargin = l; this.topMargin = t; this.rightMargin = r; this.bottomMargin = b;
        }
    }

    public final List<View> paradoxChildren = new ArrayList<>();

    public ViewGroup(Context context) { super(context); }

    public void addView(View child) {
        if (child != null) paradoxChildren.add(child);
    }
    public void addView(View child, LayoutParams params) {
        if (child != null) {
            child.setLayoutParams(params);
            paradoxChildren.add(child);
        }
    }
    public void removeAllViews() { paradoxChildren.clear(); }
    public int getChildCount() { return paradoxChildren.size(); }
    public View getChildAt(int index) { return paradoxChildren.get(index); }

    @Override
    public View findViewById(int id) {
        if (this.paradoxId == id && id != -1) return this;
        for (View c : paradoxChildren) {
            View found = c.findViewById(id);
            if (found != null) return found;
        }
        return null;
    }
}
