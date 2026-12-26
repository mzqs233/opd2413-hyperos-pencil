#!/system/bin/sh
# OnePlus Pad 2 Pro HyperOS Pencil Fix v1.2.12 installer

PRJ=$(getprop ro.boot.prjname)
case "$PRJ" in
    24924|24926)
        ui_print "- Detected supported project: $PRJ"
        ;;
    *)
        ui_print "! Warning: ro.boot.prjname=$PRJ (expected 24924 or 24926)"
        ui_print "! Installing anyway, scripts will skip unsupported hardware."
        ;;
esac

OLD_MOD=/data/adb/modules/oppo_pad4pro_pencil
if [ -d "$OLD_MOD" ] && [ ! -e "$OLD_MOD/disable" ] && [ ! -e "$OLD_MOD/remove" ]; then
    ui_print "********************************************************"
    ui_print "! Warning: Old module 'oppo_pad4pro_pencil' is enabled!"
    ui_print "! Please disable or remove it in KernelSU/Magisk"
    ui_print "! to avoid conflicts with this module."
    ui_print "********************************************************"
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/bin/pencil_input_bridge" 0 0 0755

HYPEROS_VER=$(getprop ro.mi.os.version.name)
[ -n "$HYPEROS_VER" ] || HYPEROS_VER=$(getprop ro.build.version.incremental)
case "$HYPEROS_VER" in
    OS*)
        if [ ! -c /dev/mipp_pen0 ]; then
            rm -f /dev/mipp_pen0 2>/dev/null
            mknod -m 0666 /dev/mipp_pen0 c 1 3 2>/dev/null
        fi
        chown 0:0 /dev/mipp_pen0 2>/dev/null
        chmod 0666 /dev/mipp_pen0 2>/dev/null
        chcon u:object_r:null_device:s0 /dev/mipp_pen0 2>/dev/null
        ui_print "- Created /dev/mipp_pen0: $(ls -laZ /dev/mipp_pen0 2>&1)"
        MI_EXT_CMD='if [ ! -f /mi_ext/product/etc/cust_features/device_features.xml ] && [ -d /product/etc/cust_features ] && [ -d /mi_ext ]; then mount -t tmpfs -o mode=0755,size=1m tmpfs /mi_ext 2>/dev/null || true; chcon u:object_r:system_file:s0 /mi_ext 2>/dev/null || true; mkdir -p /mi_ext/product/etc/cust_features 2>/dev/null || true; chmod 0755 /mi_ext/product /mi_ext/product/etc /mi_ext/product/etc/cust_features 2>/dev/null || true; chcon -R u:object_r:system_file:s0 /mi_ext 2>/dev/null || true; mount -o bind /product/etc/cust_features /mi_ext/product/etc/cust_features 2>/dev/null || true; fi'
        if command -v nsenter >/dev/null 2>&1; then
            nsenter -t 1 -m sh -c "$MI_EXT_CMD" 2>/dev/null || sh -c "$MI_EXT_CMD" 2>/dev/null || true
        else
            sh -c "$MI_EXT_CMD" 2>/dev/null || true
        fi
        PE_CHECK=$(service call HyperOSCustFeatureResolve 2 s16 support_pencil_engine i32 0 2>/dev/null | tr '\n' ' ')
        ui_print "- Mounted /mi_ext/product/etc/cust_features (support_pencil_engine: $PE_CHECK)"
        am force-stop com.xiaomi.touchservice 2>/dev/null || true
        am force-stop com.miui.notes 2>/dev/null || true
        am force-stop com.freenotes.freenotes 2>/dev/null || true
        ui_print "- Restarted TouchService & note apps to rebind PencilEngine (no reboot needed)"
        ;;
    *)
        ui_print "- Non-HyperOS ROM ($HYPEROS_VER); skipped creating /dev/mipp_pen0"
        ;;
esac

ui_print "- Installed OnePlus Pad 2 Pro HyperOS Pencil Fix v1.2.12"
ui_print "- BT-off dock: shows native HyperOS 'tap to connect' card and escapes app cgroup freezer on hot-reload"
ui_print "- Alias: auto-renames Bluetooth display alias to 'Xiaomi Focus Pen Pro' (keeps raw getName)"
ui_print "- Pressure: matches ColorOS 17 mapping (4D45.03 -> mode 3 on pencil_connected)"
ui_print "- Fix: bind-mounts /mi_ext/product/etc/cust_features so PencilEngine works in Mi Notes & 3rd-party note apps"
ui_print "- Haptics: mirrors Xiaomi official TouchFilmManager/BleHelper (cmd:3002) policy for double-tap & slide"
ui_print "- Keeps cd / hot-reload fix & mksh subshell cleanup trap fix"
ui_print "- Reliable double-tap + haptic vibration (2c92) + native floating battery & charging cards"
ui_print "- Deep Focus Pen Pro (P81C, 0x0022:0x5081, v8) Settings UI spoofing (no LSPosed)"
ui_print "- Cursor-free ROTARY_ENCODER scroll + 196/197 TouchFilm slide bridge"
ui_print "- Diagnostics: run Action button or check /sdcard/Download/opd2413_pencil.log"

case "$HYPEROS_VER" in
    OS*)
        LIVE_MOD=/data/adb/modules/opd2413_hyperos_pencil
        if [ -d "$LIVE_MOD" ] && [ ! -e "$LIVE_MOD/disable" ] && [ ! -e "$LIVE_MOD/remove" ]; then
            ui_print "- Live hot-reloading running v1.2.12 service (no reboot needed)..."
            mkdir -p "$LIVE_MOD/bin" 2>/dev/null
            if [ "$MODPATH" != "$LIVE_MOD" ]; then
                cp -f "$MODPATH/module.prop" "$LIVE_MOD/module.prop" 2>/dev/null
                cp -f "$MODPATH/post-fs-data.sh" "$LIVE_MOD/post-fs-data.sh" 2>/dev/null
                cp -f "$MODPATH/service.sh" "$LIVE_MOD/service.sh" 2>/dev/null
                cp -f "$MODPATH/action.sh" "$LIVE_MOD/action.sh" 2>/dev/null
                cp -f "$MODPATH/pencil-bond.jar" "$LIVE_MOD/pencil-bond.jar" 2>/dev/null
                cp -f "$MODPATH/bin/pencil_input_bridge" "$LIVE_MOD/bin/pencil_input_bridge" 2>/dev/null
            fi
            chmod 0644 "$LIVE_MOD/module.prop" "$LIVE_MOD/pencil-bond.jar" 2>/dev/null
            chmod 0755 "$LIVE_MOD/post-fs-data.sh" "$LIVE_MOD/service.sh" "$LIVE_MOD/action.sh" "$LIVE_MOD/bin/pencil_input_bridge" 2>/dev/null
            pkill -f "opd2413_hyperos_pencil/service.sh" 2>/dev/null || true
            pkill -f "MiuiStylusBleHelper:D" 2>/dev/null || true
            pkill -f "PencilBond serve" 2>/dev/null || true
            pkill -f "pencil_input_bridge" 2>/dev/null || true
            sleep 0.2
            pkill -9 -f "opd2413_hyperos_pencil/service.sh" 2>/dev/null || true
            pkill -9 -f "pencil_input_bridge" 2>/dev/null || true
            (
                exec 0</dev/null 1>/dev/null 2>&1 3>&- 4>&- 5>&- 6>&- 7>&- 8>&- 9>&-
                cd / 2>/dev/null || true
                for _cg in /sys/fs/cgroup/cgroup.procs /dev/cpuctl/cgroup.procs /dev/cpuset/cgroup.procs /dev/blkio/cgroup.procs; do
                    [ -w "$_cg" ] && printf '%s\n' "$$" > "$_cg" 2>/dev/null || true
                done
                sleep 1
                exec /system/bin/sh "$LIVE_MOD/service.sh"
            ) &
            ui_print "- Hot-reload triggered! Wait ~3s before testing."
        fi
        ;;
esac
