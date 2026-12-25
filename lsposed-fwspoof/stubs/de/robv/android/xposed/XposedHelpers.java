package de.robv.android.xposed;

public final class XposedHelpers {
    public static Class<?> findClass(String className, ClassLoader classLoader) {
        return null;
    }

    public static XC_MethodHook.Unhook findAndHookMethod(String className, ClassLoader classLoader, String methodName, Object... parameterTypesAndCallback) {
        return null;
    }

    public static XC_MethodHook.Unhook findAndHookMethod(Class<?> clazz, String methodName, Object... parameterTypesAndCallback) {
        return null;
    }

    public static boolean getBooleanField(Object obj, String fieldName) {
        return false;
    }

    public static int getIntField(Object obj, String fieldName) {
        return 0;
    }

    public static Object getObjectField(Object obj, String fieldName) {
        return null;
    }
}
