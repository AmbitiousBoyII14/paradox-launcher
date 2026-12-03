package android.widget;

import android.content.Context;
import android.text.Editable;
import android.text.SimpleEditable;

public class EditText extends TextView {
    public final SimpleEditable paradoxEditable = new SimpleEditable("");

    public EditText(Context context) {
        super(context);
        this.paradoxBgColor = 0xFFFFFFFF;
        this.paradoxHasBgColor = true;
        this.paradoxTextColor = 0xFF0F1E28;
        this.paradoxHasTextColor = true;
    }

    @Override
    public void setText(CharSequence text) {
        super.setText(text);
        paradoxEditable.set(text);
    }

    @Override
    public Editable getText() {
        return paradoxEditable;
    }

    public void paradoxHandleChar(int ch) {
        if (ch == 8 || ch == 127) {
            paradoxEditable.deleteLast();
        } else if (ch >= 32 && ch <= 126 && paradoxEditable.length() < 96) {
            paradoxEditable.append((char) ch);
        }
        this.paradoxText = paradoxEditable.toString();
    }
}
