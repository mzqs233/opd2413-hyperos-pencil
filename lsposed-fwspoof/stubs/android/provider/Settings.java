package android.provider;

import android.content.ContentResolver;

public final class Settings {
    public static final class Secure {
        public static int getInt(ContentResolver cr, String name, int def) {
            return def;
        }
    }
}
