package android.widget;
import android.content.Context;
public class Toast {
    public static final int LENGTH_LONG = 1;
    public static Toast makeText(Context context, CharSequence text, int duration) { return null; }
    public void addCallback(Callback callback) {}
    public void show() {}
    public void cancel() {}
    public abstract static class Callback {
        public void onToastShown() {}
        public void onToastHidden() {}
    }
}
