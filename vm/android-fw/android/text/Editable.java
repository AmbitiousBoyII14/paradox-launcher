package android.text;

public interface Editable extends CharSequence, Appendable {
    Editable append(CharSequence text);
    Editable append(char text);
    void clear();
    String toString();
}
