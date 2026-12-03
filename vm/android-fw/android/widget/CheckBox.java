package android.widget;

import android.content.Context;

public class CheckBox extends Button {
    public interface OnCheckedChangeListener {
        void onCheckedChanged(CheckBox buttonView, boolean isChecked);
    }

    public boolean paradoxChecked = false;
    private OnCheckedChangeListener checkedListener;

    public CheckBox(Context context) {
        super(context);
        this.paradoxHasBgColor = false;
        this.paradoxTextColor = 0xFF0F1E28;
    }

    public boolean isChecked() { return paradoxChecked; }
    public void setChecked(boolean checked) {
        this.paradoxChecked = checked;
        if (checkedListener != null) checkedListener.onCheckedChanged(this, checked);
    }
    public void setOnCheckedChangeListener(OnCheckedChangeListener l) { this.checkedListener = l; }

    @Override
    public boolean performClick() {
        setChecked(!paradoxChecked);
        super.performClick();
        return true;
    }
}
