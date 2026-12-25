package android.os;

public final class Bundle {
    public Bundle() {}
    public void putString(String key, String value) {}
    public String getString(String key) { return null; }
    public String getString(String key, String defaultValue) { return defaultValue; }
    public void putInt(String key, int value) {}
    public int getInt(String key) { return 0; }
    public void putBoolean(String key, boolean value) {}
    public boolean getBoolean(String key, boolean defaultValue) { return defaultValue; }
}
