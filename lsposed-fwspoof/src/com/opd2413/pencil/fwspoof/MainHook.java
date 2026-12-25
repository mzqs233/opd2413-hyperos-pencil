package com.opd2413.pencil.fwspoof;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.os.Messenger;
import android.provider.Settings;
import android.util.Log;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.reflect.Field;

public class MainHook implements IXposedHookLoadPackage {
    private static final String TAG = "OPD2413FwSpoof";
    private static final String TARGET_PKG = "com.xiaomi.bluetooth";

    private static final String OOB_SERVICE_CLASS =
            "com.android.bluetooth.ble.app.oobhelper.MiuiBleOobHelperService";
    private static final String OTA_SERVICE_CLASS =
            "com.android.bluetooth.ble.app.mipencil.ota.StylusOtaService";

    private static final String SPOOF_PID = "20609"; // 0x5081 Xiaomi Focus Pen Pro (P81C)
    private static final String SPOOF_VID = "34";    // 0x0022 Xiaomi
    private static final String SPOOF_BATTERY = "100";
    private static final String SPOOF_VERSION = "9.9.9";
    private static final String SPOOF_DEVICE_NAME = "Xiaomi Focus Pen Pro";

    private static final int MSG_START_OTA = 200;
    private static final int MSG_REQ_FW_INFO = 300;
    private static final int MSG_REPLY_FW_INFO = 301;
    private static final int MSG_CHECK_UPDATE = 400;
    private static final int MSG_REPLY_CHECK_UPDATE = 401;
    private static final int CHECK_RESULT_LATEST = 210;

    private static void logI(String msg) {
        Log.i(TAG, msg);
        XposedBridge.log(TAG + ": " + msg);
    }

    private static void logE(String msg, Throwable t) {
        Log.e(TAG, msg, t);
        XposedBridge.log(TAG + ": " + msg);
        if (t != null) {
            XposedBridge.log(t);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        logI("loaded in " + lpparam.packageName);
        hookOobHelper(lpparam.classLoader);
        hookOtaService(lpparam.classLoader);
    }

    private void hookOobHelper(ClassLoader cl) {
        try {
            final Class<?> oobClass = XposedHelpers.findClass(OOB_SERVICE_CLASS, cl);
            Field handleField = oobClass.getDeclaredField("mMessengerHandle");
            Class<?> handlerClass = handleField.getType();
            final Field outerField = findOuterField(handlerClass, oobClass);
            if (outerField == null) {
                logI("outer field not found on " + handlerClass.getName());
                return;
            }
            outerField.setAccessible(true);

            XposedHelpers.findAndHookMethod(
                    handlerClass,
                    "handleMessage",
                    Message.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Message msg = (Message) param.args[0];
                                if (msg == null) {
                                    return;
                                }
                                if (msg.what != MSG_REQ_FW_INFO && msg.what != MSG_START_OTA) {
                                    return;
                                }
                                Object oobService = outerField.get(param.thisObject);
                                if (!shouldSpoofOob(oobService)) {
                                    return;
                                }
                                if (msg.what == MSG_START_OTA) {
                                    logI("blocked OTA start (msg 200) for spoofed stylus");
                                    param.setResult(null);
                                    return;
                                }
                                Messenger replyTo = msg.replyTo;
                                if (replyTo == null) {
                                    logI("msg 300 had null replyTo");
                                    param.setResult(null);
                                    return;
                                }
                                Message reply = Message.obtain(null, MSG_REPLY_FW_INFO);
                                Bundle b = new Bundle();
                                b.putString("pid", SPOOF_PID);
                                b.putString("vid", SPOOF_VID);
                                b.putString("battery", SPOOF_BATTERY);
                                b.putString("version", SPOOF_VERSION);
                                b.putString("deviceName", SPOOF_DEVICE_NAME);
                                b.putBoolean("needForceUpdate", false);
                                b.putString("updateState", "00");
                                reply.setData(b);
                                replyTo.send(reply);
                                logI("replied 301 version=" + SPOOF_VERSION
                                        + " vid=" + SPOOF_VID + " pid=" + SPOOF_PID
                                        + " name=" + SPOOF_DEVICE_NAME);
                                param.setResult(null);
                            } catch (Throwable t) {
                                logE("OOB hook error", t);
                            }
                        }
                    });
            logI("hooked " + handlerClass.getName() + ".handleMessage");
        } catch (Throwable t) {
            logE("failed to hook OOB helper", t);
        }
    }

    private void hookOtaService(ClassLoader cl) {
        try {
            Class<?> otaClass = XposedHelpers.findClass(OTA_SERVICE_CLASS, cl);
            Class<?> handlerClass = findHandlerSubclass(otaClass);
            if (handlerClass == null) {
                logI("Handler inner class not found on " + OTA_SERVICE_CLASS);
                return;
            }

            XposedHelpers.findAndHookMethod(
                    handlerClass,
                    "handleMessage",
                    Message.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Message msg = (Message) param.args[0];
                                if (msg == null || msg.what != MSG_CHECK_UPDATE) {
                                    return;
                                }
                                Bundle data = msg.getData();
                                String ver = data != null ? data.getString("version", "") : "";
                                if (!SPOOF_VERSION.equals(ver)) {
                                    return;
                                }
                                Messenger replyTo = msg.replyTo;
                                if (replyTo != null) {
                                    Message reply = Message.obtain(null, MSG_REPLY_CHECK_UPDATE);
                                    Bundle b = new Bundle();
                                    b.putInt("checkResult", CHECK_RESULT_LATEST);
                                    b.putString("remoteVersion", SPOOF_VERSION);
                                    reply.setData(b);
                                    replyTo.send(reply);
                                }
                                logI("replied 401 checkResult="
                                        + CHECK_RESULT_LATEST + " remoteVersion=" + SPOOF_VERSION);
                                param.setResult(null);
                            } catch (Throwable t) {
                                logE("OTA hook error", t);
                            }
                        }
                    });
            logI("hooked " + handlerClass.getName() + ".handleMessage");
        } catch (Throwable t) {
            logE("failed to hook OTA service", t);
        }
    }

    private static Field findOuterField(Class<?> innerClass, Class<?> outerClass) {
        for (Field f : innerClass.getDeclaredFields()) {
            if (f.getType() == outerClass) {
                return f;
            }
        }
        return null;
    }

    private static Class<?> findHandlerSubclass(Class<?> outerClass) {
        for (Class<?> c : outerClass.getDeclaredClasses()) {
            if (Handler.class.isAssignableFrom(c)) {
                return c;
            }
        }
        return null;
    }

    private static boolean shouldSpoofOob(Object oobService) {
        if (oobService == null) {
            return false;
        }
        if (hasGenuineXiaomiPen(oobService)) {
            return false;
        }
        try {
            if (oobService instanceof Context) {
                ContentResolver cr = ((Context) oobService).getContentResolver();
                if (cr == null) {
                    logI("shouldSpoofOob: null ContentResolver");
                    return false;
                }
                int stylusVer = Settings.Secure.getInt(cr, "setting_stylus_version", 0);
                if (stylusVer <= 0) {
                    logI("shouldSpoofOob: setting_stylus_version=" + stylusVer);
                    return false;
                }
                return true;
            }
        } catch (Throwable t) {
            logE("shouldSpoofOob error", t);
        }
        return false;
    }

    private static boolean hasGenuineXiaomiPen(Object oobService) {
        try {
            boolean connected = XposedHelpers.getBooleanField(oobService, "isConnect");
            if (!connected) {
                return false;
            }
            Object revObj = XposedHelpers.getObjectField(oobService, "mReVision");
            int vid = XposedHelpers.getIntField(oobService, "mVendorId");
            int pid = XposedHelpers.getIntField(oobService, "mPrductId");
            return (revObj instanceof String)
                    && !((String) revObj).isEmpty()
                    && vid != 0
                    && pid != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
