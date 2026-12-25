package android.os;

public final class Message {
    public int what;
    public int arg1;
    public int arg2;
    public Object obj;
    public Messenger replyTo;

    public static Message obtain() { return new Message(); }
    public static Message obtain(Handler h, int what) { return new Message(); }
    public void setData(Bundle data) {}
    public Bundle getData() { return null; }
}
