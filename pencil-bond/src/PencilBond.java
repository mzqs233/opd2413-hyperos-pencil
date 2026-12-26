import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PencilBond {
    private static final UUID DEVICE_INFO = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    private static final UUID FIRMWARE_REVISION = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb");
    private static final UUID SOFTWARE_REVISION = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb");

    private static final UUID PENCIL_CONTROL = UUID.fromString("18092dbc-2a69-11ec-8d3d-0242ac130003");
    private static final UUID PENCIL_COMMAND = UUID.fromString("18093046-2a69-11ec-8d3d-0242ac130003");

    private static final UUID DOUBLE_CLICK_SERVICE = UUID.fromString("18093398-2a69-11ec-8d3d-0242ac130003");
    private static final UUID DOUBLE_CLICK_NOTIFY = UUID.fromString("180938ac-2a69-11ec-8d3d-0242ac130003");

    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_SERVICE = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_LEVEL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");

    private static final byte[] QUERY_VERSION = {0x2C, 0x06, 0x01, 0x05};
    private static final byte[] ENABLE_PENCIL = {0x2C, (byte) 0x90, 0x01, 0x01, 0x01};
    private static final byte[] LASER_DISABLE = {0x2C, (byte) 0x95, 0x01, 0x00};
    private static final byte[] LASER_MODE_0 = {0x2C, (byte) 0x93, 0x01, 0x00};
    private static final byte[] ENABLE_SCROLL = {0x2C, (byte) 0x96, 0x01, 0x01};
    private static final byte[] CLICK_SENSITIVITY = {0x2C, (byte) 0x9A, 0x03};
    private static final byte[] VIBRATE_CLICK = {0x2C, (byte) 0x92, 0x01, 0x02, (byte) 0xFF, 0x02};
    private static final byte[] HALL_DOCKED = {0x2C, 0x38, 0x01, 0x01};
    private static final byte[] HALL_UNDOCKED = {0x2C, 0x39, 0x01, 0x01};

    private static final Set<String> STD_GATT_SERVICES = Set.of(
            "00001800-0000-1000-8000-00805f9b34fb",
            "00001801-0000-1000-8000-00805f9b34fb",
            "0000180a-0000-1000-8000-00805f9b34fb",
            "0000180f-0000-1000-8000-00805f9b34fb",
            "00001812-0000-1000-8000-00805f9b34fb"
    );

    private static final Path PRESENT = Path.of("/sys/class/oplus_wireless/pencil/present");
    private static final Path BLE_MAC = Path.of("/sys/class/oplus_wireless/pencil/ble_mac_addr");

    private static final String SPOOF_BT_ALIAS = "Xiaomi Focus Pen Pro";
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static volatile boolean sHidConnected = false;

    private PencilBond() {}

    private static void log(String msg) {
        System.out.println(msg);
        System.out.flush();
    }

    private static String toHex(byte[] data, int off, int len) {
        if (data == null || len <= 0) return "";
        char[] out = new char[len * 2];
        for (int i = 0; i < len; i++) {
            int v = data[off + i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private static String toHex(byte[] data) {
        return data == null ? "" : toHex(data, 0, data.length);
    }

    static boolean isPencilName(String name) {
        if (name == null) return false;
        String low = name.toLowerCase(Locale.ROOT);
        return low.contains("pencil") || low.contains("focus pen");
    }

    private static String getDeviceAlias(BluetoothDevice dev) {
        try {
            Method m = BluetoothDevice.class.getMethod("getAlias");
            Object res = m.invoke(dev);
            return res instanceof String ? (String) res : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int ensureStylusAlias(BluetoothDevice dev, String customAlias) {
        String target = (customAlias != null && !customAlias.isEmpty()) ? customAlias : SPOOF_BT_ALIAS;
        String rawName = dev.getName();
        String curAlias = getDeviceAlias(dev);
        if (target.equals(curAlias)) {
            return 0;
        }
        if (customAlias == null || customAlias.isEmpty()) {
            String lowCur = curAlias == null ? "" : curAlias.toLowerCase(Locale.ROOT);
            boolean shouldAutoRename = curAlias == null || curAlias.isEmpty()
                    || curAlias.equals(rawName)
                    || lowCur.contains("oneplus")
                    || lowCur.contains("oppo");
            if (!shouldAutoRename) {
                return 0;
            }
        }
        try {
            Method m = BluetoothDevice.class.getMethod("setAlias", String.class);
            Object resObj = m.invoke(dev, target);
            int res = (resObj instanceof Integer) ? (Integer) resObj : 0;
            log("BT alias set: " + target + " (prev=" + curAlias + ", res=" + res + ")");
            return res;
        } catch (Throwable t) {
            log("BT alias set failed: " + t);
            return -1;
        }
    }

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static int run(String[] args) throws Exception {
        String cmd = args.length == 0 ? "bond" : args[0];
        Context ctx = shellContext();
        BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm.getAdapter();

        if ("battery-toast".equals(cmd)) {
            Path marker = Path.of(args[1]);
            String addr = args[2];
            return showBattery(ctx, adapter, marker, addr);
        }

        if ("battery-read".equals(cmd)) {
            if (!adapter.isEnabled()) {
                return 2;
            }
            String addr = args[1];
            BluetoothDevice dev = addressedDevice(adapter, addr);
            if (!isPencilName(dev.getName()) || dev.getBondState() != BluetoothDevice.BOND_BONDED) {
                return 6;
            }
            int level = readBattery(ctx, dev);
            if (level >= 0 && level <= 100) {
                log("BATTERY " + level);
                return 0;
            }
            return 8;
        }

        if ("set-alias".equals(cmd)) {
            if (!adapter.isEnabled()) {
                log("Bluetooth is off.");
                return 2;
            }
            String addr = args.length > 1 ? args[1] : "-";
            String aliasArg = args.length > 2 ? args[2] : null;
            BluetoothDevice dev = "-".equals(addr) ? findBondedPencilAny(adapter) : addressedDevice(adapter, addr);
            if (dev == null) {
                log("No bonded pencil found.");
                return 6;
            }
            attributeToShell(dev);
            if (dev.getBondState() != BluetoothDevice.BOND_BONDED) {
                log("Pencil is not bonded: " + dev.getBondState());
                return 6;
            }
            int res = ensureStylusAlias(dev, aliasArg);
            log("getAlias()=" + getDeviceAlias(dev) + " getName()=" + dev.getName());
            return res == 0 ? 0 : 1;
        }

        if ("serve-oneplus".equals(cmd)) {
            Path marker = Path.of(args[1]);
            Path ready = Path.of(args[2]);
            String addr = args[3];
            return runWithMainLooper(() -> serveOnePlus(ctx, adapter, marker, ready, addr));
        }

        if ("bond".equals(cmd)) {
            if (!adapter.isEnabled()) {
                log("Bluetooth is off. Turn it on before pairing.");
                return 2;
            }
            String addr = args.length > 1 ? args[1] : null;
            if (addr == null) {
                Matcher m = Pattern.compile("^0x([a-fA-F0-9]{1,12})_").matcher(Files.readString(BLE_MAC));
                if (m.find()) {
                    addr = m.group(1);
                }
            }
            if (addr == null || addr.isEmpty()) {
                log("No pencil BLE address. Dock the pencil first.");
                return 2;
            }
            BluetoothDevice dev = addressedDevice(adapter, addr);
            return bond(dev, null);
        }

        BluetoothDevice dev = findBondedPencilAny(adapter);
        if (dev == null) {
            log("No bonded OPPO Pencil 2.");
            return 6;
        }
        attributeToShell(dev);
        if (dev.getBondState() != BluetoothDevice.BOND_BONDED || !isPencilName(dev.getName())) {
            log("Expected a bonded OPPO Pencil 2.");
            return 6;
        }
        Path marker = "serve".equals(cmd) ? Path.of(args[1]) : null;
        boolean enable = "enable".equals(cmd) || marker != null;
        if ("serve".equals(cmd)) {
            return runWithMainLooper(() -> probe(ctx, adapter, dev, enable, marker, null));
        }
        return probe(ctx, adapter, dev, enable, marker, null);
    }

    @FunctionalInterface
    private interface IntCallable {
        int call() throws Exception;
    }

    private static int runWithMainLooper(IntCallable task) {
        Thread worker = new Thread(() -> {
            int rc = 1;
        try {
                rc = task.call();
            } catch (Throwable t) {
                t.printStackTrace();
            } finally {
                final int exitCode = rc;
        try {
                    Looper main = Looper.getMainLooper();
                    if (main != null) {
                        main.quitSafely();
                    }
                } catch (Throwable ignored) {}
                System.exit(exitCode);
            }
        }, "pencil-worker");
        worker.setDaemon(true);
        worker.start();
        Looper.loop();
        return 0;
    }

    private static Context shellContext() throws Exception {
        Looper.prepareMainLooper();
        Class<?> atCls = Class.forName("android.app.ActivityThread");
        Method sysMain = atCls.getMethod("systemMain");
        Object at = sysMain.invoke(null);
        Method getSysCtx = atCls.getMethod("getSystemContext");
        Context sysCtx = (Context) getSysCtx.invoke(at);

        Class<?> bfiCls = Class.forName("android.bluetooth.BluetoothFrameworkInitializer");
        Class<?> bsmCls = Class.forName("android.os.BluetoothServiceManager");
        Method getBsm = bfiCls.getMethod("getBluetoothServiceManager");
        if (getBsm.invoke(null) == null) {
            Method setBsm = bfiCls.getMethod("setBluetoothServiceManager", bsmCls);
            Object bsm = bsmCls.getConstructor().newInstance();
            setBsm.invoke(null, bsm);
        }
        return sysCtx.createPackageContext("com.android.shell", 0);
    }

    private static BluetoothDevice addressedDevice(BluetoothAdapter adapter, String rawAddr) {
        String clean = rawAddr.replace(":", "").replace("0x", "").replace("0X", "").trim();
        long val = Long.parseUnsignedLong(clean, 16);
        if (val == 0L || val > 0xFFFFFFFFFFFFL) {
            throw new IllegalArgumentException("Invalid docked pencil address");
        }
        String formatted = String.format(Locale.ROOT, "%012X", val).replaceAll("(.{2})(?!$)", "$1:");
        BluetoothDevice dev = adapter.getRemoteDevice(formatted);
        attributeToShell(dev);
        return dev;
    }

    private static void attributeToShell(BluetoothDevice dev) {
        try {
            AttributionSource src = new AttributionSource.Builder(Process.myUid())
                    .setPackageName("com.android.shell")
                    .build();
            Method m = BluetoothDevice.class.getMethod("setAttributionSource", AttributionSource.class);
            m.invoke(dev, src);
        } catch (Throwable ignored) {}
    }

    private static BluetoothDevice findBondedPencilAny(BluetoothAdapter adapter) {
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        if (bonded == null) return null;
        for (BluetoothDevice d : bonded) {
            if (isPencilName(d.getName())) {
                return d;
            }
        }
        return null;
    }

    private static int bond(BluetoothDevice dev, Path marker) throws Exception {
        int state = dev.getBondState();
        log("Initial bond state=" + state);
        if (state == BluetoothDevice.BOND_BONDED) {
            ensureStylusAlias(dev, null);
            return 0;
        }
        if (state != BluetoothDevice.BOND_BONDING) {
            Method m = BluetoothDevice.class.getMethod("createBond", int.class);
            boolean ok = (Boolean) m.invoke(dev, BluetoothDevice.TRANSPORT_LE);
            log("BLE bond request accepted=" + ok);
            if (!ok) {
                return 3;
            }
        }
        for (int i = 0; i < 32; i++) {
            if (marker != null && !Files.exists(marker)) {
                return 0;
            }
            Thread.sleep(1000);
            int cur = dev.getBondState();
            if (cur != state) {
                log("Bond state=" + cur);
                state = cur;
            }
            if (state == BluetoothDevice.BOND_BONDED) {
                log("Pencil bonded. Device name=" + dev.getName());
                ensureStylusAlias(dev, null);
                return 0;
            }
            if (state == BluetoothDevice.BOND_NONE && i >= 3) {
                return 4;
            }
        }
        return 5;
    }

    private static void tryConnectHid(Context ctx, BluetoothAdapter adapter, BluetoothDevice dev) {
        try {
            BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    log("HID proxy connected profile=" + profile);
        try {
                        int st = -1;
        try {
                            Method getSt = proxy.getClass().getMethod("getConnectionState", BluetoothDevice.class);
                            Object stObj = getSt.invoke(proxy, dev);
                            if (stObj instanceof Integer) {
                                st = (Integer) stObj;
                            }
                            log("HID getConnectionState(" + dev.getAddress() + ")=" + st);
                        } catch (Throwable t) {
                            log("HID getConnectionState err=" + t);
                        }
                        if (st == 2) {
                            sHidConnected = true;
                        } else {
        try {
                                Method setPol = proxy.getClass().getMethod("setConnectionPolicy", BluetoothDevice.class, int.class);
                                Object r = setPol.invoke(proxy, dev, 100);
                                log("HID setConnectionPolicy(100)=" + r);
                            } catch (Throwable t) {
                                log("HID setConnectionPolicy err=" + t);
                            }
                            boolean connOk = false;
        try {
                                Method conn = proxy.getClass().getMethod("connect", BluetoothDevice.class);
                                Object ok = conn.invoke(proxy, dev);
                                log("HID connect(" + dev.getAddress() + ")=" + ok);
                                connOk = Boolean.TRUE.equals(ok);
                            } catch (Throwable t) {
                                log("HID connect err=" + t);
                            }
                            if (connOk) {
                                sHidConnected = true;
                            } else {
        try {
                                    Method devConn = BluetoothDevice.class.getMethod("connect");
                                    Object ok = devConn.invoke(dev);
                                    log("BluetoothDevice.connect(" + dev.getAddress() + ")=" + ok);
                                    if (Boolean.TRUE.equals(ok)) {
                                        sHidConnected = true;
                                    }
                                } catch (Throwable t) {
                                    log("BluetoothDevice.connect err=" + t);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        log("HID onServiceConnected err=" + t);
                    }
                    new Thread(() -> {
        try {
                            Thread.sleep(2500);
                        } catch (InterruptedException ignored) {}
        try {
                            adapter.closeProfileProxy(profile, proxy);
                        } catch (Throwable ignored) {}
                    }).start();
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    log("HID proxy disconnected profile=" + profile);
                }
            };
            new Handler(Looper.getMainLooper()).post(() -> {
        try {
                    boolean req = adapter.getProfileProxy(ctx, listener, BluetoothProfile.HID_HOST);
                    log("HID getProfileProxy requested=" + req);
                } catch (Throwable t) {
                    log("HID getProfileProxy post err=" + t);
                }
            });
        } catch (Throwable t) {
            log("tryConnectHid err=" + t);
        }
    }

    private static int serveOnePlus(Context ctx, BluetoothAdapter adapter, Path marker, Path ready, String addr) throws Exception {
        if (!adapter.isEnabled() || !Files.exists(marker)) {
            return 2;
        }
        BluetoothDevice dev;
        if ("-".equals(addr)) {
            dev = findBondedPencilAny(adapter);
            if (dev == null) return 6;
            attributeToShell(dev);
        } else {
            dev = addressedDevice(adapter, addr);
            String name = dev.getName();
            if (!isPencilName(name)) {
                log("Dock address belongs to a different Bluetooth device: " + name);
                return 6;
            }
            int br = bond(dev, marker);
            if (br != 0) return br;
            if (!Files.exists(marker)) return 1;
        }
        if (dev.getBondState() != BluetoothDevice.BOND_BONDED || !isPencilName(dev.getName())) {
            log("Expected a bonded pencil, got " + dev.getName());
            return 6;
        }
        ensureStylusAlias(dev, null);
        log("Pencil ready for GATT. Device name=" + dev.getName());
        return probe(ctx, adapter, dev, true, marker, ready);
    }

    private static int probe(Context ctx, BluetoothAdapter adapter, BluetoothDevice dev, boolean enable, Path marker, Path ready) throws Exception {
        String fwPrefix = ready == null ? "4d4504" : "4d45";
        VersionProbe cb = new VersionProbe(enable, fwPrefix);
        BluetoothGatt gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE);
        if (gatt == null) return 7;
        final AtomicBoolean probeDone = new AtomicBoolean(false);
        try {
            boolean done = cb.done.await(25, TimeUnit.SECONDS);
            if (!done || !cb.readVersion || (enable && !cb.enabled)) {
                return 8;
            }
            if (!enable) {
                return 0;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(75);
            int prev = -1;
            boolean needResume = false;
            boolean hidRequested = false;
            boolean hidRetried = false;
            boolean postHidClickResubscribed = false;
            long lastHidAttemptMs = 0L;
            if (ready != null) {
                Thread vibThread = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                        String line;
                        while (!probeDone.get() && (line = br.readLine()) != null) {
                            if (probeDone.get()) break;
                            line = line.trim();
                            if (!line.startsWith("VIB ")) continue;
                            String[] parts = line.split("\\s+");
                            if (parts.length >= 3) {
        try {
                                    int vtype = Integer.parseInt(parts[1]);
                                    int vstr = Integer.parseInt(parts[2]);
                                    if ((vtype == 3 || vtype == 4) && vstr > 0) {
                                        cb.triggerVibration(gatt, vtype, vstr);
                                    }
                                } catch (NumberFormatException ignored) {}
                            }
                        }
                    } catch (Throwable ignored) {}
                }, "VibBridge");
                vibThread.setDaemon(true);
                vibThread.start();
            }

            while (!cb.disconnected && (marker != null ? Files.exists(marker) : System.nanoTime() < deadline)) {
                Path p = marker != null ? marker : PRESENT;
                String s = Files.readString(p).trim();
                int state = "0".equals(s) ? 0 : ("1".equals(s) ? 1 : -1);

                if (state != -1 && state != prev) {
                    if (ready == null) {
                        if (cb.sendHall(gatt, state == 1)) {
                            needResume = (prev == 1 && state == 0);
                            prev = state;
                        }
                    } else {
                        Files.writeString(ready, "0\n");
                        byte[] hall = state == 1 ? HALL_DOCKED : HALL_UNDOCKED;
                        if (!cb.writeAndWait(gatt, hall)) {
                            return 8;
                        }
                        if (state == 1) {
                            cb.undocked = false;
                            hidRequested = false;
                            hidRetried = false;
                            postHidClickResubscribed = false;
                            sHidConnected = false;
                            lastHidAttemptMs = 0L;
                            cb.lastBatteryReadMs = 0L;
                        } else if (state == 0) {
                            cb.lastBatteryReadMs = 0L;
                            if (prev != 0) {
                                if (!cb.writeAndWait(gatt, ENABLE_PENCIL)) {
                                    return 8;
                                }
                                boolean ldOk = cb.writeAndWait(gatt, LASER_DISABLE);
                                log("LASER_DISABLE (2c950100) ok=" + ldOk);
                                boolean lmOk = cb.writeAndWait(gatt, LASER_MODE_0);
                                log("LASER_MODE_0 (2c930100) ok=" + lmOk);
                                boolean scrOk = cb.writeAndWait(gatt, ENABLE_SCROLL);
                                log("ENABLE_SCROLL (2c960101) ok=" + scrOk);
                                boolean sensOk = cb.writeAndWait(gatt, CLICK_SENSITIVITY);
                                log("CLICK_SENSITIVITY (2c9a03) ok=" + sensOk);
                                if (cb.clickChar != null && cb.clickCccd != null) {
                                    boolean wakeCccdOk = cb.writeDescriptorAndWait(
                                            gatt, cb.clickChar, cb.clickCccd,
                                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                                    log("POST_WAKE_CLICK_CCCD ok=" + wakeCccdOk);
                                }
                            }
                            if (cb.disconnected || !Files.exists(marker)) {
                                return 8;
                            }
                            if (!hidRequested) {
                                hidRequested = true;
                                hidRetried = false;
                                postHidClickResubscribed = false;
                                sHidConnected = false;
                                lastHidAttemptMs = System.currentTimeMillis();
                                tryConnectHid(ctx, adapter, dev);
                            }
                            Files.writeString(ready, "1 " + cb.firmware() + "\n");
                            cb.undocked = true;
                            log("Pencil GATT ready, firmware=" + cb.firmware());
                        }
                        prev = state;
                    }
                } else if (ready != null && state == 0 && sHidConnected && !postHidClickResubscribed) {
                    postHidClickResubscribed = true;
                    Thread.sleep(300);
                    if (!cb.disconnected && cb.clickChar != null && cb.clickCccd != null) {
                        boolean hidCccdOk = cb.writeDescriptorAndWait(
                                gatt, cb.clickChar, cb.clickCccd,
                                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        log("POST_HID_CLICK_CCCD ok=" + hidCccdOk);
                    }
                } else if (ready != null && state == 0 && hidRequested && !hidRetried && !sHidConnected
                        && lastHidAttemptMs > 0L && (System.currentTimeMillis() - lastHidAttemptMs) >= 8000L) {
                    hidRetried = true;
                    lastHidAttemptMs = System.currentTimeMillis();
                    log("Retrying HID connect (not yet connected after 8s)");
                    tryConnectHid(ctx, adapter, dev);
                } else if (ready == null && state == 0 && needResume) {
                    if (cb.resume(gatt)) {
                        needResume = false;
                    }
                }
                if (ready != null && state == 0 && prev == 0 && cb.batteryChar != null) {
                    long nowMs = System.currentTimeMillis();
                    long intervalMs = cb.lastBattery < 0 ? 3000L : 180000L;
                    if (nowMs - cb.lastBatteryReadMs >= intervalMs) {
                        cb.requestBatteryRead(gatt);
                    }
                }
                Thread.sleep(150);
            }
            return 0;
        } catch (NoSuchFileException e) {
            if (marker != null && !Files.exists(marker)) {
                return 0;
            }
            throw e;
        } finally {
            probeDone.set(true);
            cb.undocked = false;
            if (ready != null) {
        try { Files.writeString(ready, "0\n"); } catch (Throwable ignored) {}
            }
        try { gatt.close(); } catch (Throwable ignored) {}
        }
    }

    private static int readBattery(Context ctx, BluetoothDevice dev) throws Exception {
        BatteryProbe bp = new BatteryProbe();
        BluetoothGatt gatt = dev.connectGatt(ctx, false, bp, BluetoothDevice.TRANSPORT_LE);
        if (gatt == null) return -1;
        try {
            if (bp.done.await(6, TimeUnit.SECONDS)) {
                return bp.level;
            }
            return -1;
        } finally {
        try { gatt.close(); } catch (Throwable ignored) {}
        }
    }

    private static int showBattery(Context ctx, BluetoothAdapter adapter, Path marker, String addr) throws Exception {
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        if (!adapter.isEnabled() || !pm.isInteractive()) {
            return 0;
        }
        BluetoothDevice dev = addressedDevice(adapter, addr);
        for (int i = 0; i < 16 && Files.exists(marker); i++) {
            String name = dev.getName();
            if (!isPencilName(name)) {
                return 6;
            }
            if (name != null && dev.getBondState() == BluetoothDevice.BOND_BONDED) {
                int level = readBattery(ctx, dev);
                if (level < 0) {
                    log("Pencil battery level unavailable");
                    return 8;
                }
                String msg = name + " \u00b7 " + level + "%";
                return showBatteryToast(ctx, msg);
            }
            Thread.sleep(1000);
        }
        return 0;
    }

    private static int showBatteryToast(Context ctx, String msg) {
        Looper looper = Looper.myLooper();
        Context wrapped = new ContextWrapper(ctx) {
            @Override
            public String getOpPackageName() {
                return getPackageName();
            }
        };
        Toast toast = Toast.makeText(wrapped, msg, Toast.LENGTH_LONG);
        boolean[] shown = {false};
        toast.addCallback(new Toast.Callback() {
            @Override
            public void onToastShown() {
                shown[0] = true;
                log("Battery popup shown: " + msg);
            }

            @Override
            public void onToastHidden() {
                System.exit(shown[0] ? 0 : 9);
            }
        });
        Handler h = new Handler(looper);
        h.postDelayed(() -> {
            toast.cancel();
            System.exit(shown[0] ? 0 : 9);
        }, 7000);
        toast.show();
        Looper.loop();
        return 9;
    }

    private static final class BatteryProbe extends BluetoothGattCallback {
        final CountDownLatch done = new CountDownLatch(1);
        volatile int level = -1;

        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (status == 0 && newState == 2 && gatt.discoverServices()) {
                return;
            }
            done.countDown();
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (status == 0) {
                BluetoothGattService svc = gatt.getService(BATTERY_SERVICE);
                BluetoothGattCharacteristic ch = svc == null ? null : svc.getCharacteristic(BATTERY_LEVEL);
                if (ch != null && gatt.readCharacteristic(ch)) {
                    return;
                }
            }
            done.countDown();
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] val, int status) {
            if (status == 0 && BATTERY_LEVEL.equals(ch.getUuid()) && val != null && val.length >= 1) {
                int v = val[0] & 0xFF;
                if (v <= 100) level = v;
            }
            done.countDown();
        }
    }

    private static final class CccdEntry {
        final BluetoothGattCharacteristic ch;
        final BluetoothGattDescriptor desc;
        final byte[] val;

        CccdEntry(BluetoothGattCharacteristic ch, BluetoothGattDescriptor desc, byte[] val) {
            this.ch = ch;
            this.desc = desc;
            this.val = val;
        }
    }

    private static final class VersionProbe extends BluetoothGattCallback {
        final CountDownLatch done = new CountDownLatch(1);
        final boolean enable;
        final String firmwarePrefix;

        volatile BluetoothGattCharacteristic command;
        volatile BluetoothGattCharacteristic clickChar;
        volatile BluetoothGattDescriptor clickCccd;
        volatile BluetoothGattCharacteristic batteryChar;
        volatile int lastBattery = -1;
        volatile long lastBatteryReadMs = 0L;

        final List<CccdEntry> cccdQueue = new ArrayList<>();
        int cccdIdx = 0;
        final Map<String, Long> lastOtherNotifyMs = new HashMap<>();
        final Map<String, String> lastOtherNotifyHex = new HashMap<>();
        volatile boolean got3ArgNotify = false;

        volatile boolean disconnected;
        volatile boolean undocked = false;
        private long lastVibMs = 0L;
        volatile boolean readVersion;
        volatile boolean queryWritten;
        volatile boolean enabled;
        volatile String firmware;
        volatile String lastReply;
        volatile byte[] pending;
        volatile CountDownLatch writeComplete;
        volatile boolean writeSucceeded;
        volatile CountDownLatch descWriteComplete;
        volatile boolean descWriteSucceeded;
        volatile String descWriteUuid;

        VersionProbe(boolean enable, String firmwarePrefix) {
            this.enable = enable;
            this.firmwarePrefix = firmwarePrefix;
        }

        String firmware() {
            return firmware == null ? "" : firmware;
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            log(String.format(Locale.ROOT, "GATT connection status=%d state=%d", status, newState));
            if (status == 0 && newState == 2 && gatt.discoverServices()) {
                return;
            }
            disconnected = true;
            CountDownLatch wl = writeComplete;
            if (wl != null) {
                writeSucceeded = false;
                wl.countDown();
            }
            CountDownLatch dl = descWriteComplete;
            if (dl != null) {
                descWriteSucceeded = false;
                dl.countDown();
            }
            done.countDown();
        }

        private static byte[] cccdValueFor(BluetoothGattCharacteristic ch) {
            int props = ch.getProperties();
            if ((props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                return BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            }
            if ((props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                return BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
            }
            return null;
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            log("GATT discovery status=" + status);
            if (status != 0) {
                done.countDown();
                return;
            }

            List<BluetoothGattService> svcs = gatt.getServices();
            if (svcs != null) {
                for (BluetoothGattService s : svcs) {
                    log("Service " + s.getUuid());
                }
            }

            BluetoothGattService ctrl = gatt.getService(PENCIL_CONTROL);
            command = ctrl == null ? null : ctrl.getCharacteristic(PENCIL_COMMAND);

            BluetoothGattService clickSvc = gatt.getService(DOUBLE_CLICK_SERVICE);
            clickChar = clickSvc == null ? null : clickSvc.getCharacteristic(DOUBLE_CLICK_NOTIFY);
            clickCccd = clickChar == null ? null : clickChar.getDescriptor(CCCD);
            log("DOUBLE_CLICK_NOTIFY char=" + (clickChar != null) + " cccd=" + (clickCccd != null));

            BluetoothGattService batSvc = gatt.getService(BATTERY_SERVICE);
            batteryChar = batSvc == null ? null : batSvc.getCharacteristic(BATTERY_LEVEL);
            log("BATTERY_LEVEL char=" + (batteryChar != null));

            synchronized (this) {
                cccdQueue.clear();
                cccdIdx = 0;
                Set<UUID> queued = new HashSet<>();
                if (command != null) {
                    BluetoothGattDescriptor d = command.getDescriptor(CCCD);
                    byte[] val = cccdValueFor(command);
                    if (d != null && val != null) {
                        cccdQueue.add(new CccdEntry(command, d, val));
                        queued.add(command.getUuid());
                    }
                }
                if (clickChar != null && clickCccd != null && !queued.contains(clickChar.getUuid())) {
                    byte[] val = cccdValueFor(clickChar);
                    if (val == null) val = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
                    cccdQueue.add(new CccdEntry(clickChar, clickCccd, val));
                    queued.add(clickChar.getUuid());
                }
                if (batteryChar != null) {
                    BluetoothGattDescriptor bd = batteryChar.getDescriptor(CCCD);
                    byte[] bval = cccdValueFor(batteryChar);
                    if (bd != null && bval != null && !queued.contains(batteryChar.getUuid())) {
                        cccdQueue.add(new CccdEntry(batteryChar, bd, bval));
                        queued.add(batteryChar.getUuid());
                    }
                }
                log("CCCD subscribe queue size=" + cccdQueue.size());
                processNextCccd(gatt);
            }
        }

        private synchronized void processNextCccd(BluetoothGatt gatt) {
            while (cccdIdx < cccdQueue.size()) {
                CccdEntry e = cccdQueue.get(cccdIdx);
                if (!gatt.setCharacteristicNotification(e.ch, true)) {
                    log("CCCD setCharacteristicNotification failed uuid=" + e.ch.getUuid());
                    cccdIdx++;
                    continue;
                }
                int r = gatt.writeDescriptor(e.desc, e.val);
                log(String.format(Locale.ROOT, "CCCD queue[%d/%d] %s val=%s status=%d",
                        cccdIdx + 1, cccdQueue.size(), e.ch.getUuid(), toHex(e.val), r));
                if (r == 0) {
                    return;
                }
                cccdIdx++;
            }
            startQueryOrReadVersion(gatt);
        }

        private void startQueryOrReadVersion(BluetoothGatt gatt) {
            if (command != null) {
                if (writeCommand(gatt, QUERY_VERSION)) return;
            }
            BluetoothGattService dis = gatt.getService(DEVICE_INFO);
            BluetoothGattCharacteristic ch = dis == null ? null : dis.getCharacteristic(FIRMWARE_REVISION);
            if (ch == null && dis != null) {
                ch = dis.getCharacteristic(SOFTWARE_REVISION);
            }
            if (ch != null && gatt.readCharacteristic(ch)) {
                return;
            }
            done.countDown();
        }

        @Override
        public synchronized void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor d, int status) {
            if (descWriteComplete != null) {
                log(String.format(Locale.ROOT, "CCCD sync write uuid=%s status=%d",
                        descWriteUuid != null ? descWriteUuid : "null", status));
                descWriteSucceeded = (status == 0);
                descWriteUuid = null;
                CountDownLatch latch = descWriteComplete;
                descWriteComplete = null;
                latch.countDown();
                return;
            }
            log(String.format(Locale.ROOT, "CCCD queue[%d/%d] done status=%d",
                    cccdIdx + 1, cccdQueue.size(), status));
            cccdIdx++;
            processNextCccd(gatt);
        }

        boolean writeDescriptorAndWait(BluetoothGatt gatt, BluetoothGattCharacteristic ch,
                                       BluetoothGattDescriptor d, byte[] val) throws InterruptedException {
            CountDownLatch latch = new CountDownLatch(1);
            synchronized (this) {
                if (disconnected || ch == null || d == null || descWriteComplete != null) {
                    return false;
                }
                if (!gatt.setCharacteristicNotification(ch, true)) {
                    log("sync setCharacteristicNotification failed uuid=" + ch.getUuid());
                    return false;
                }
                int r = gatt.writeDescriptor(d, val);
                log(String.format(Locale.ROOT, "CCCD sync queued uuid=%s val=%s status=%d",
                        ch.getUuid(), toHex(val), r));
                if (r != 0) {
                    return false;
                }
                descWriteUuid = ch.getUuid().toString();
                descWriteComplete = latch;
            }
            boolean finished = latch.await(4, TimeUnit.SECONDS);
            if (!finished) {
                synchronized (this) {
                    if (descWriteComplete == latch) {
                        descWriteComplete = null;
                        descWriteUuid = null;
                    }
                }
                log("CCCD sync write timed out uuid=" + ch.getUuid());
                return false;
            }
            return descWriteSucceeded;
        }

        private boolean writeCommand(BluetoothGatt gatt, byte[] data) {
            if (command == null) return false;
            int wt = (command.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            int st = gatt.writeCharacteristic(command, data, wt);
            log(String.format(Locale.ROOT, "GATT queued %s status=%d writeType=%d", toHex(data), st, wt));
            if (st != 0) return false;
            pending = data;
            return true;
        }

        @Override
        @SuppressWarnings("deprecation")
        public synchronized void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
            if (got3ArgNotify || ch == null) return;
            handleCharacteristicChanged(gatt, ch, ch.getValue());
        }

        @Override
        public synchronized void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] val) {
            got3ArgNotify = true;
            handleCharacteristicChanged(gatt, ch, val);
        }

        private void reportBattery(byte[] val) {
            if (val != null && val.length >= 1) {
                int pct = val[0] & 0xFF;
                if (pct <= 100 && pct != lastBattery) {
                    lastBattery = pct;
                    log("BATTERY " + pct);
                }
            }
        }

        synchronized boolean requestBatteryRead(BluetoothGatt gatt) {
            if (disconnected || batteryChar == null || pending != null
                    || writeComplete != null || descWriteComplete != null) {
                return false;
            }
            boolean ok = gatt.readCharacteristic(batteryChar);
            if (ok) {
                lastBatteryReadMs = System.currentTimeMillis();
            }
            return ok;
        }

        synchronized boolean triggerVibration(BluetoothGatt gatt, int vibType, int strength) {
            if (disconnected || !undocked || command == null || pending != null
                    || writeComplete != null || descWriteComplete != null || strength <= 0) {
                return false;
            }
            long now = System.currentTimeMillis();
            if (now - lastVibMs < 90L) {
                return false;
            }
            lastVibMs = now;
            boolean ok = writeCommand(gatt, VIBRATE_CLICK);
            log("HAPTIC type=" + vibType + " strength=" + strength + " ok=" + ok);
            return ok;
        }

        private void handleCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] val) {
            UUID u = ch.getUuid();
            if (BATTERY_LEVEL.equals(u)) {
                reportBattery(val);
                return;
            }
            if (DOUBLE_CLICK_NOTIFY.equals(u)) {
                log("CLICK_NOTIFY hex=" + toHex(val));
                if (val == null || val.length == 0) return;
                int code = val[0] & 0xFF;
                if (code == 1) {
                    log("EVENT DOUBLE_TAP");
                } else if (code == 2) {
                    log("EVENT LONG_DOWN");
                } else if (code == 3) {
                    log("EVENT SINGLE_CLICK");
                } else if (code == 4) {
                    log("EVENT LONG_UP");
                } else {
                    log("EVENT CLICK_RAW " + toHex(val));
                }
                return;
            }
            if (!PENCIL_COMMAND.equals(u)) {
                String uuidStr = u.toString();
                String hex = toHex(val);
                long now = System.currentTimeMillis();
                Long prevTs = lastOtherNotifyMs.get(uuidStr);
                String prevHex = lastOtherNotifyHex.get(uuidStr);
                if (prevTs != null && hex.equals(prevHex) && (now - prevTs) < 100L) {
                    return;
                }
                lastOtherNotifyMs.put(uuidStr, now);
                lastOtherNotifyHex.put(uuidStr, hex);
                log("GATT_NOTIFY uuid=" + uuidStr + " hex=" + hex);
                return;
            }
            String hex = toHex(val);
            if (!hex.equals(lastReply)) {
                log("Pencil reply=" + hex);
                lastReply = hex;
            }
            if (!readVersion && val != null && val.length > 4 && val[0] == 0x2C && val[1] == 0x06) {
                int len = val[3] & 0xFF;
                if (len > 0 && len <= val.length - 4) {
                    reportVersion(val, 4, len);
                    afterQuery(gatt);
                }
            }
        }

        @Override
        public synchronized void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
            if (!PENCIL_COMMAND.equals(ch.getUuid()) || pending == null) return;
            byte[] sent = pending;
            pending = null;
            log(String.format(Locale.ROOT, "GATT completed %s status=%d", toHex(sent), status));
            boolean ok = (status == 0);
            if (writeComplete != null) {
                writeSucceeded = ok;
                writeComplete.countDown();
                writeComplete = null;
            } else if (sent == QUERY_VERSION) {
                queryWritten = ok;
                if (ok) {
                    afterQuery(gatt);
                } else {
                    done.countDown();
                }
            } else if (sent == ENABLE_PENCIL) {
                enabled = ok;
                done.countDown();
            }
        }

        private void afterQuery(BluetoothGatt gatt) {
            if (!readVersion || !queryWritten) return;
            if (enable && firmware != null && firmware.startsWith(firmwarePrefix)) {
                if (writeCommand(gatt, ENABLE_PENCIL)) return;
            }
            done.countDown();
        }

        synchronized boolean sendHall(BluetoothGatt gatt, boolean docked) {
            return pending == null && writeCommand(gatt, docked ? HALL_DOCKED : HALL_UNDOCKED);
        }

        synchronized boolean resume(BluetoothGatt gatt) {
            return pending == null && writeCommand(gatt, ENABLE_PENCIL);
        }

        boolean writeAndWait(BluetoothGatt gatt, byte[] data) throws InterruptedException {
            CountDownLatch latch = new CountDownLatch(1);
            synchronized (this) {
                if (disconnected || pending != null || !writeCommand(gatt, data)) {
                    return false;
                }
                writeComplete = latch;
            }
            return latch.await(5, TimeUnit.SECONDS) && writeSucceeded;
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] val, int status) {
            if (BATTERY_LEVEL.equals(ch.getUuid())) {
                if (status == 0) {
                    reportBattery(val);
                }
                return;
            }
            if (status == 0 && val != null) {
                reportVersion(val, 0, val.length);
            } else {
                log("GATT version read status=" + status);
            }
            done.countDown();
        }

        private void reportVersion(byte[] data, int off, int len) {
            String ascii = new String(data, off, len, StandardCharsets.US_ASCII).trim();
            log("Pen firmware version=" + ascii.replaceAll("[^ -~]", "?"));
            firmware = toHex(data, off, len);
            if (ascii.matches("[0-9A-Fa-f]{2,4}(\\.[0-9A-Fa-f]{2,4})+")) {
                firmware = ascii.replace(".", "").toLowerCase(Locale.ROOT);
            }
            log("Firmware version bytes=" + firmware);
            readVersion = true;
        }
    }
}
