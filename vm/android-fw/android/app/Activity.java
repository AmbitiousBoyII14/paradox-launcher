package android.app;

import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

public class Activity extends ContextWrapper {
    public String paradoxTitle = "Android App";
    public View paradoxContentView;
    public boolean paradoxFinished = false;
    public Intent paradoxIntent = new Intent(Intent.ACTION_MAIN);
    public Intent paradoxNextActivityIntent = null;

    protected void onCreate(Bundle savedInstanceState) {}
    protected void onStart() {}
    protected void onResume() {}
    protected void onPause() {}
    protected void onStop() {}
    protected void onDestroy() {}

    public void paradoxDispatchCreate(Bundle savedInstanceState) { onCreate(savedInstanceState); }
    public void paradoxDispatchStart() { onStart(); }
    public void paradoxDispatchResume() { onResume(); }
    public void paradoxDispatchPause() { onPause(); }
    public void paradoxDispatchDestroy() { onDestroy(); }

    public void setTitle(CharSequence title) {
        this.paradoxTitle = title != null ? title.toString() : "";
    }
    public CharSequence getTitle() { return paradoxTitle; }

    public void setContentView(View view) {
        this.paradoxContentView = view;
    }

    public void setContentView(int layoutResID) {
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(this);
        tv.setText("XML Layout Resource #0x" + Integer.toHexString(layoutResID));
        ll.addView(tv);
        this.paradoxContentView = ll;
    }

    public View findViewById(int id) {
        return paradoxContentView != null ? paradoxContentView.findViewById(id) : null;
    }

    public Intent getIntent() { return paradoxIntent; }
    public void setIntent(Intent newIntent) { if (newIntent != null) this.paradoxIntent = newIntent; }

    @Override
    public void startActivity(Intent intent) {
        this.paradoxNextActivityIntent = intent;
    }

    public void finish() { this.paradoxFinished = true; }
    public boolean isFinishing() { return paradoxFinished; }

    public void runOnUiThread(Runnable action) {
        if (action != null) action.run();
    }
}
