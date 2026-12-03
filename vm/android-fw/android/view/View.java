package android.view;

import android.content.Context;

public class View {
    public static final int VISIBLE = 0;
    public static final int INVISIBLE = 4;
    public static final int GONE = 8;

    public interface OnClickListener {
        void onClick(View v);
    }

    protected final Context mContext;
    public int paradoxId = -1;
    public int paradoxBgColor = 0;
    public boolean paradoxHasBgColor = false;
    public int paradoxPadL = 8, paradoxPadT = 8, paradoxPadR = 8, paradoxPadB = 8;
    public int paradoxVisibility = VISIBLE;
    public boolean paradoxEnabled = true;
    public Object paradoxTag;
    public OnClickListener paradoxClickListener;
    public ViewGroup.LayoutParams paradoxLayoutParams;
    // Computed screen bounds on /dev/paradox_surface (set by GuestArtRuntime View renderer)
    public int paradoxLeft, paradoxTop, paradoxRight, paradoxBottom;

    public View(Context context) {
        this.mContext = context;
    }

    public Context getContext() { return mContext; }
    public void setId(int id) { this.paradoxId = id; }
    public int getId() { return paradoxId; }
    public void setTag(Object tag) { this.paradoxTag = tag; }
    public Object getTag() { return paradoxTag; }
    public void setBackgroundColor(int color) { this.paradoxBgColor = color; this.paradoxHasBgColor = true; }
    public void setPadding(int left, int top, int right, int bottom) {
        this.paradoxPadL = left; this.paradoxPadT = top; this.paradoxPadR = right; this.paradoxPadB = bottom;
    }
    public void setVisibility(int visibility) { this.paradoxVisibility = visibility; }
    public int getVisibility() { return paradoxVisibility; }
    public void setEnabled(boolean enabled) { this.paradoxEnabled = enabled; }
    public boolean isEnabled() { return paradoxEnabled; }
    public void setOnClickListener(OnClickListener l) { this.paradoxClickListener = l; }
    public void setLayoutParams(ViewGroup.LayoutParams params) { this.paradoxLayoutParams = params; }
    public ViewGroup.LayoutParams getLayoutParams() { return paradoxLayoutParams; }

    public boolean performClick() {
        if (paradoxEnabled && paradoxClickListener != null) {
            paradoxClickListener.onClick(this);
            return true;
        }
        return false;
    }

    public View findViewById(int id) {
        return (id != -1 && this.paradoxId == id) ? this : null;
    }
}
