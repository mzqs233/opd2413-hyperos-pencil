#!/system/bin/sh
# OnePlus Pad 2 Pro HyperOS Pencil Fix v1.2.5 diagnostics (KernelSU/Magisk Action button)

STATE=/data/local/tmp/opd2413_pencil
LOG=$STATE/service.log
GESTURE_LOG=$STATE/gesture.log
STATUS=$STATE/status
PEN_MODE=/proc/touchpanel/pencil_connected
INPUTS=/proc/bus/input/devices
SD_LOG=/sdcard/Download/opd2413_pencil.log

echo "=== OPD2413 HyperOS Pencil Fix v1.2.5 Status ==="
if [ -r "$STATUS" ]; then
    cat "$STATUS"
else
    echo "(status file not found: $STATUS)"
fi
if [ -r "$STATE/battery" ]; then
    echo "cached_battery=$(cat "$STATE/battery" 2>/dev/null)%"
fi

echo ""
echo "=== HyperOS Stylus Settings ==="
echo "secure setting_stylus_version=$(settings get secure setting_stylus_version 2>&1)"
echo "system stylus_double_click_status=$(settings get system stylus_double_click_status 2>&1)"
echo "system stylus_slide_option=$(settings get system stylus_slide_option 2>&1)"

echo ""
echo "=== Active Display Mode ==="
cmd display get-active-mode 0 2>&1

echo ""
echo "=== Touchpanel pencil_connected ==="
cat "$PEN_MODE" 2>&1

echo ""
echo "=== /dev/mipp_pen0 (HOGP unblocker) ==="
if [ ! -c /dev/mipp_pen0 ]; then
    rm -f /dev/mipp_pen0 2>/dev/null
    mknod -m 0666 /dev/mipp_pen0 c 1 3 2>/dev/null
fi
chown 0:0 /dev/mipp_pen0 2>/dev/null
chmod 0666 /dev/mipp_pen0 2>/dev/null
chcon u:object_r:null_device:s0 /dev/mipp_pen0 2>/dev/null
ls -laZ /dev/mipp_pen0 2>&1
if [ -r "$STATE/post_fs_data.log" ]; then
    echo "--- post_fs_data.log ---"
    cat "$STATE/post_fs_data.log"
fi

echo ""
echo "=== BT HidHostService (HOGP State) ==="
dumpsys bluetooth_manager 2>/dev/null | grep -A 8 'Profile: HidHostService'

echo ""
echo "=== Input Devices (pencil/stylus/opn) ==="
awk 'BEGIN { RS = ""; FS = "\n" }
     {
         low = tolower($0)
         if (low ~ /pencil|stylus|opn/) {
             print $0
             print "---"
         }
     }' "$INPUTS" 2>&1

echo ""
echo "=== Gesture Log (last 30 lines) ==="
if [ -r "$GESTURE_LOG" ]; then
    tail -n 30 "$GESTURE_LOG"
else
    echo "(gesture log not found: $GESTURE_LOG)"
fi

echo ""
echo "=== Service Log (last 30 lines) ==="
if [ -r "$LOG" ]; then
    tail -n 30 "$LOG"
else
    echo "(log file not found: $LOG)"
fi

if [ -d /sdcard/Download ] && [ -w /sdcard/Download ]; then
    {
        echo "=== OPD2413 HyperOS Pencil v1.2.5 Diagnostics ($(date '+%Y-%m-%d %H:%M:%S')) ==="
        echo "ro.boot.prjname=$(getprop ro.boot.prjname)"
        echo "ro.mi.os.version.name=$(getprop ro.mi.os.version.name)"
        echo ""
        echo "=== STATUS ==="
        cat "$STATUS" 2>&1
        echo ""
        echo "=== HYPEROS STYLUS SETTINGS ==="
        echo "secure setting_stylus_version=$(settings get secure setting_stylus_version 2>&1)"
        echo "system stylus_double_click_status=$(settings get system stylus_double_click_status 2>&1)"
        echo "system stylus_slide_option=$(settings get system stylus_slide_option 2>&1)"
        echo ""
        echo "=== DISPLAY MODE ==="
        cmd display get-active-mode 0 2>&1
        echo ""
        echo "=== PEN_MODE ($PEN_MODE) ==="
        cat "$PEN_MODE" 2>&1
        echo ""
        echo "=== OPLUS WIRELESS PENCIL ==="
        for f in present ble_mac_addr tx_current tx_status rx_soc fw_version; do
            echo "$f=$(cat "/sys/class/oplus_wireless/pencil/$f" 2>&1)"
        done
        echo ""
        echo "=== /dev/mipp_pen0 (HOGP unblocker) ==="
        ls -laZ /dev/mipp_pen0 2>&1
        if [ -r "$STATE/post_fs_data.log" ]; then
            echo "--- post_fs_data.log ---"
            cat "$STATE/post_fs_data.log"
        fi
        echo ""
        echo "=== BT HID HOST SERVICE ==="
        dumpsys bluetooth_manager 2>/dev/null | grep -A 10 'Profile: HidHostService'
        echo ""
        echo "=== BONDED BLUETOOTH ==="
        dumpsys bluetooth_manager 2>/dev/null | awk '
            /Bonded devices:/ { in_b = 1; print; next }
            in_b && /^[[:space:]]*$/ { in_b = 0 }
            in_b { print }
        '
        echo ""
        echo "=== /proc/bus/input/devices ==="
        cat "$INPUTS" 2>&1
        echo ""
        echo "=== GESTURE LOG (last 50 lines) ==="
        tail -n 50 "$GESTURE_LOG" 2>&1
        echo ""
        echo "=== SERVICE LOG (last 50 lines) ==="
        tail -n 50 "$LOG" 2>&1
    } > "$SD_LOG" 2>/dev/null
    echo ""
    echo "Saved full diagnostics to $SD_LOG"
fi
