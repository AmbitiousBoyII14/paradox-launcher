package android.text;

public class SimpleEditable implements Editable {
    private final StringBuilder sb;

    public SimpleEditable(CharSequence initial) {
        this.sb = new StringBuilder(initial != null ? initial : "");
    }

    @Override public int length() { return sb.length(); }
    @Override public char charAt(int index) { return sb.charAt(index); }
    @Override public CharSequence subSequence(int start, int end) { return sb.subSequence(start, end); }
    @Override public Editable append(CharSequence text) { if (text != null) sb.append(text); return this; }
    @Override public Editable append(CharSequence csq, int start, int end) { sb.append(csq, start, end); return this; }
    @Override public Editable append(char text) { sb.append(text); return this; }
    @Override public void clear() { sb.setLength(0); }
    public void deleteLast() { if (sb.length() > 0) sb.deleteCharAt(sb.length() - 1); }
    public void set(CharSequence text) { sb.setLength(0); if (text != null) sb.append(text); }
    @Override public String toString() { return sb.toString(); }
}
