#!/system/bin/sh
# OnePlus Pad 2 Pro (24926) / OPPO Pad 4 Pro (24924) HyperOS Pencil Fix v1.2.8
# Creates /dev/mipp_pen0 (char 1:3, null_device) so HyperOS bta_hh_co_open()
# succeeds and opens /dev/uhid for BLE HID (HOGP) on non-Xiaomi kernels.
# Disassembly verified bta_hh_co.cc only calls open/write(report_id==0x05)/close
# on /dev/mipp_pen0 with zero ioctls; all mouse/keyboard HID reports go to /dev/uhid.

MODDIR=${0%/*}
[ -f "$MODDIR/module.prop" ] || MODDIR=/data/adb/modules/opd2413_hyperos_pencil

project=$(getprop ro.boot.prjname)
case "$project" in
    24924|24926) ;;
    *) exit 0 ;;
esac

hyperos_version=$(getprop ro.mi.os.version.name)
[ -n "$hyperos_version" ] || hyperos_version=$(getprop ro.build.version.incremental)
case "$hyperos_version" in
    OS*) ;;
    *) exit 0 ;;
esac

STATE=/data/local/tmp/opd2413_pencil
LOG=$STATE/post_fs_data.log
mkdir -p "$STATE" 2>/dev/null
chmod 0755 "$STATE" 2>/dev/null
: > "$LOG" 2>/dev/null
chmod 0644 "$LOG" 2>/dev/null

if [ ! -c /dev/mipp_pen0 ]; then
    rm -f /dev/mipp_pen0 2>/dev/null
    mknod -m 0666 /dev/mipp_pen0 c 1 3 2>> "$LOG"
fi
chown 0:0 /dev/mipp_pen0 2>/dev/null
chmod 0666 /dev/mipp_pen0 2>/dev/null
chcon u:object_r:null_device:s0 /dev/mipp_pen0 2>/dev/null
echo "mipp_pen0: $(ls -laZ /dev/mipp_pen0 2>&1)" >> "$LOG"
if [ ! -f /mi_ext/product/etc/cust_features/device_features.xml ] && [ -d /product/etc/cust_features ] && [ -d /mi_ext ]; then
    mount -t tmpfs -o mode=0755,size=1m tmpfs /mi_ext 2>> "$LOG" || true
    chcon u:object_r:system_file:s0 /mi_ext 2>/dev/null || true
    mkdir -p /mi_ext/product/etc/cust_features 2>> "$LOG" || true
    chmod 0755 /mi_ext/product /mi_ext/product/etc /mi_ext/product/etc/cust_features 2>/dev/null || true
    chcon -R u:object_r:system_file:s0 /mi_ext 2>/dev/null || true
    mount -o bind /product/etc/cust_features /mi_ext/product/etc/cust_features 2>> "$LOG" || true
    if [ -d /product/opcust ]; then
        mkdir -p /mi_ext/product/opcust 2>/dev/null || true
        chmod 0755 /mi_ext/product/opcust 2>/dev/null || true
        chcon u:object_r:system_file:s0 /mi_ext/product/opcust 2>/dev/null || true
        mount -o bind /product/opcust /mi_ext/product/opcust 2>/dev/null || true
    fi
fi
echo "mi_ext_cust: $(ls -laZ /mi_ext/product/etc/cust_features/device_features.xml 2>&1)" >> "$LOG"
chmod 0644 "$LOG" 2>/dev/null
