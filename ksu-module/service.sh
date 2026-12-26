#!/system/bin/sh
# OnePlus Pad 2 Pro (24926) / OPPO Pad 4 Pro (24924) HyperOS Pencil Fix v1.2.12
# Features:
#   - Full BLE GATT wakeup (2c390101 + 2c90010101) without requiring HID Uniq
#   - Double-tap / single-click / long-press notify subscription (18093398 / 180938ac)
#   - Slide up/down enable (2c960101) + active BluetoothProfile.HID_HOST (HOGP) connect
#   - Native /dev/uinput gesture bridge (TouchFilm 195/196/197 + wheel-only ROTARY_ENCODER scroll)
#   - Fixes /proc/touchpanel/pencil_connected 2s spam (node reads back boolean 1)
#   - Kills stale PencilBond serve helpers before spawning/cleanup
#   - Dynamic 120Hz sfModeId switching and clean -1 restore

set -u
cd / 2>/dev/null || true

# Escape app cgroup/freezer when hot-reloaded from KernelSU Manager
for _cg in /sys/fs/cgroup/cgroup.procs /dev/cpuctl/cgroup.procs /dev/cpuset/cgroup.procs /dev/blkio/cgroup.procs; do
    [ -w "$_cg" ] && printf '%s\n' "$$" > "$_cg" 2>/dev/null || true
done

IN_SUBSHELL=0
MODDIR=${MODDIR:-}
[ -n "$MODDIR" ] || MODDIR=${0%/*}
[ -f "$MODDIR/module.prop" ] || MODDIR=/data/adb/modules/opd2413_hyperos_pencil

PRESENT=/sys/class/oplus_wireless/pencil/present
BLE_MAC=/sys/class/oplus_wireless/pencil/ble_mac_addr
TX_CURRENT=/sys/class/oplus_wireless/pencil/tx_current
RX_SOC=/sys/class/oplus_wireless/pencil/rx_soc
PEN_MODE=/proc/touchpanel/pencil_connected
INPUTS=/proc/bus/input/devices

STATE=/data/local/tmp/opd2413_pencil
LOG=$STATE/service.log
GESTURE_LOG=$STATE/gesture.log
STATUS=$STATE/status
FIFO=$STATE/events.fifo
BAT_FILE=$STATE/battery
BRIDGE_BIN=$STATE/pencil_input_bridge
LAST_MAC=$MODDIR/last_mac
FORCE_MODE=$STATE/force_mode
SD_LOG=/sdcard/Download/opd2413_pencil.log
OLD_MOD=/data/adb/modules/oppo_pad4pro_pencil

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

while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done

mkdir -p "$STATE" 2>/dev/null || exit 1
chmod 0755 "$STATE" 2>/dev/null

log_line() {
    printf '%s %s\n' "$(date '+%m-%d %H:%M:%S')" "$*" >> "$LOG"
}

klog() {
    log -t OPD2413Pencil "$*" 2>/dev/null
    log_line "$*"
}

if [ ! -c /dev/mipp_pen0 ]; then
    rm -f /dev/mipp_pen0 2>/dev/null
    mknod -m 0666 /dev/mipp_pen0 c 1 3 2>/dev/null
fi
chown 0:0 /dev/mipp_pen0 2>/dev/null
chmod 0666 /dev/mipp_pen0 2>/dev/null
chcon u:object_r:null_device:s0 /dev/mipp_pen0 2>/dev/null
klog "mipp_pen0: $(ls -laZ /dev/mipp_pen0 2>&1)"

ensure_mi_ext_cust() {
    local cmd='if [ ! -f /mi_ext/product/etc/cust_features/device_features.xml ] && [ -d /product/etc/cust_features ] && [ -d /mi_ext ]; then mount -t tmpfs -o mode=0755,size=1m tmpfs /mi_ext 2>/dev/null || true; chcon u:object_r:system_file:s0 /mi_ext 2>/dev/null || true; mkdir -p /mi_ext/product/etc/cust_features 2>/dev/null || true; chmod 0755 /mi_ext/product /mi_ext/product/etc /mi_ext/product/etc/cust_features 2>/dev/null || true; chcon -R u:object_r:system_file:s0 /mi_ext 2>/dev/null || true; mount -o bind /product/etc/cust_features /mi_ext/product/etc/cust_features 2>/dev/null || true; if [ -d /product/opcust ]; then mkdir -p /mi_ext/product/opcust 2>/dev/null || true; chmod 0755 /mi_ext/product/opcust 2>/dev/null || true; chcon u:object_r:system_file:s0 /mi_ext/product/opcust 2>/dev/null || true; mount -o bind /product/opcust /mi_ext/product/opcust 2>/dev/null || true; fi; fi'
    if command -v nsenter >/dev/null 2>&1; then
        nsenter -t 1 -m sh -c "$cmd" 2>/dev/null || sh -c "$cmd" 2>/dev/null || true
    else
        sh -c "$cmd" 2>/dev/null || true
    fi
}
ensure_mi_ext_cust
klog "mi_ext_cust: $(ls -laZ /mi_ext/product/etc/cust_features/device_features.xml 2>&1)"

trim_log() {
    if [ -f "$LOG" ] && [ "$(wc -c < "$LOG" 2>/dev/null || echo 0)" -gt 131072 ]; then
        mv -f "$LOG" "$LOG.old"
        : > "$LOG"
        chmod 0644 "$LOG" 2>/dev/null
    fi
}

sync_sd_log() {
    if [ -d /sdcard/Download ] && [ -w /sdcard/Download ]; then
        {
            printf '=== STATUS (%s) ===\n' "$(date '+%m-%d %H:%M:%S')"
            cat "$STATUS" 2>/dev/null
            printf '\n=== GESTURE LOG (last 40 lines) ===\n'
            tail -n 40 "$GESTURE_LOG" 2>/dev/null
            printf '\n=== SERVICE LOG (last 80 lines) ===\n'
            tail -n 80 "$LOG" 2>/dev/null
        } > "$SD_LOG.tmp" 2>/dev/null && mv -f "$SD_LOG.tmp" "$SD_LOG" 2>/dev/null
    fi
}

marker=$STATE/dock
ready=$STATE/ready
jar=$STATE/pencil-bond.jar

pkill -f "MiuiStylusBleHelper:D" 2>/dev/null || true
pkill -f "PencilBond serve" 2>/dev/null || true
pkill -f "pencil_input_bridge" 2>/dev/null || true

cp -f "$MODDIR/pencil-bond.jar" "$jar" || exit 1
chmod 0644 "$jar"

cp -f "$MODDIR/bin/pencil_input_bridge" "$BRIDGE_BIN" || exit 1
chmod 0755 "$BRIDGE_BIN"

[ -p "$FIFO" ] || { rm -f "$FIFO" 2>/dev/null; mkfifo -m 0666 "$FIFO" 2>/dev/null || true; }
chmod 0666 "$FIFO" 2>/dev/null || true

printf '0\n' > "$ready"
chown 2000:2000 "$ready" 2>/dev/null
chmod 0644 "$ready"
printf '0\n' > "$marker"
chmod 0644 "$marker"
: >> "$LOG"
chmod 0644 "$LOG" 2>/dev/null
: >> "$GESTURE_LOG"
chmod 0644 "$GESTURE_LOG" 2>/dev/null
if [ ! -e "$BAT_FILE" ]; then
    : > "$BAT_FILE"
fi
chmod 0644 "$BAT_FILE" 2>/dev/null
restorecon -R "$STATE" 2>/dev/null

if [ -d "$OLD_MOD" ] && [ ! -e "$OLD_MOD/disable" ] && [ ! -e "$OLD_MOD/remove" ]; then
    klog "WARNING: old module $OLD_MOD is still enabled; disable/remove it to avoid conflicts"
fi

# Output: 1|<name>|<uniq> if found (uniq may be empty), else 0||
find_hid_pencil() {
    awk 'BEGIN { RS = ""; FS = "\n"; found = 0; name = ""; addr = "" }
         {
             hit = 0; n = ""; u = ""
             for (i = 1; i <= NF; i++) {
                 if ($i ~ /^N: Name=/) {
                     val = $i
                     sub(/^N: Name="/, "", val)
                     sub(/"$/, "", val)
                     low = tolower(val)
                     if (low ~ /pencil|stylus|opn/ && val != "Xiaomi Focus Pen Pro" && val != "Xiaomi Stylus TouchFilm" && val != "OnePlus Pencil Scroll") {
                         hit = 1
                         n = val
                     }
                 }
                 if ($i ~ /^U: Uniq=/) {
                     u = $i
                     sub(/^U: Uniq=/, "", u)
                 }
             }
             if (hit) {
                 found = 1
                 name = n
                 addr = u
                 exit
             }
         }
         END {
             if (found) {
                 print "1|" name "|" addr
             } else {
                 print "0||"
             }
         }' "$INPUTS" 2>/dev/null
}

read_dock_mac() {
    local mac
    mac=$(sed -n 's/^0[xX]\([[:xdigit:]]\{1,12\}\)_.*/\1/p' "$BLE_MAC" 2>/dev/null | head -n 1 | tr 'A-F' 'a-f')
    case "$mac" in
        ''|ffffffffffff) return 1 ;;
        *[1-9a-f]*)
            printf '%s\n' "$mac"
            return 0
            ;;
        *) return 1 ;;
    esac
}

bt_adapter_enabled() {
    dumpsys bluetooth_manager 2>/dev/null | grep -Eq '^[[:space:]]*(enabled: true|State:[[:space:]]+ON$)'
}

bt_is_on() {
    local st
    st=$(settings get global bluetooth_on 2>/dev/null)
    if [ "$st" = "1" ]; then
        return 0
    fi
    bt_adapter_enabled
}

has_bonded_pencil() {
    local hit
    hit=$(dumpsys bluetooth_manager 2>/dev/null | awk '
        /Bonded devices:/ { in_b = 1; next }
        in_b && /^[[:space:]]*$/ { in_b = 0 }
        in_b {
            if (tolower($0) ~ /pencil|stylus|focus pen/) {
                print 1
                found = 1
                exit
            }
        }
        END {
            if (!found) print 0
        }
    ')
    printf '%s\n' "${hit:-0}"
}

find_120hz_sf_mode() {
    local id
    id=$(dumpsys display 2>/dev/null | sed -n 's/.*sfModeId=\([0-9][0-9]*\),.*fps=120\..*/\1/p' | head -n 1)
    case "$id" in
        ''|*[!0-9]*) printf '0\n' ;;
        *) printf '%s\n' "$id" ;;
    esac
}

set_sf_mode() {
    local result
    result=$(service call SurfaceFlinger 1035 i32 "$1" 2>/dev/null) || return 1
    [ "$result" = 'Result: Parcel(NULL)' ]
}

ensure_hyperos_stylus_settings() {
    local ver dc sl tfc sfc
    ver=$(settings get secure setting_stylus_version 2>/dev/null)
    if [ "$ver" != "8" ]; then
        settings put secure setting_stylus_version 8 2>/dev/null || true
        klog "set secure setting_stylus_version=8 (was ${ver:-null})"
    fi
    tfc=$(settings get system touch_film_stylus_first_connect 2>/dev/null)
    if [ "$tfc" != "1" ]; then
        settings put system touch_film_stylus_first_connect 1 2>/dev/null || true
        klog "set system touch_film_stylus_first_connect=1 (was ${tfc:-null})"
    fi
    sfc=$(settings get system stylus_first_connect 2>/dev/null)
    if [ "$sfc" != "1" ]; then
        settings put system stylus_first_connect 1 2>/dev/null || true
        klog "set system stylus_first_connect=1 (was ${sfc:-null})"
    fi
    dc=$(settings get system stylus_double_click_status 2>/dev/null)
    case "$dc" in
        ''|null)
            settings put system stylus_double_click_status 1 2>/dev/null || true
            klog "set system stylus_double_click_status=1 (was ${dc:-null})"
            ;;
    esac
    sl=$(settings get system stylus_slide_option 2>/dev/null)
    case "$sl" in
        ''|null)
            settings put system stylus_slide_option 1 2>/dev/null || true
            klog "set system stylus_slide_option=1 (was ${sl:-null})"
            ;;
    esac
}

send_stylus_card() {
    local bat=$1 st=$2 conn=$3
    case "$bat" in
        ''|*[!0-9]*) return 1 ;;
    esac
    if [ "$bat" -lt 0 ] || [ "$bat" -gt 100 ]; then
        return 1
    fi
    klog "card: STYLUS_STATE_SOC battery=$bat state=$st connect=$conn"
    (
        IN_SUBSHELL=1; trap - EXIT TERM INT HUP
        settings put secure setting_stylus_version 8 2>/dev/null || true
        am broadcast -a com.android.settings.stylus.STYLUS_STATE_SOC \
            -p com.miui.securitycore -f 0x10000000 \
            --ei battery "$bat" --ei state "$st" --ei connect "$conn" >/dev/null 2>&1
    ) &
}

send_stylus_battery_notify() {
    local bat=$1 st=$2
    case "$bat" in
        ''|*[!0-9]*) return 1 ;;
    esac
    if [ "$bat" -lt 0 ] || [ "$bat" -gt 100 ]; then
        return 1
    fi
    klog "battery-notify: battery=$bat state=$st"
    (
        IN_SUBSHELL=1; trap - EXIT TERM INT HUP
        am broadcast -a com.android.settings.stylus.STYLUS_BATTERY_NOTIFY \
            -p com.miui.securitycore -f 0x10000000 \
            --ei battery "$bat" --ei state "$st" >/dev/null 2>&1
    ) &
}

sync_slide_option() {
    local force=${1:-}
    local raw sl
    raw=$(settings get system stylus_slide_option 2>/dev/null)
    if [ "$raw" = "0" ]; then
        sl=0
    else
        sl=1
    fi
    if [ "$sl" != "$last_slide_opt" ] || [ "$force" = "force" ]; then
        last_slide_opt=$sl
        if [ -p "$FIFO" ]; then
            (
                IN_SUBSHELL=1; trap - EXIT TERM INT HUP
                printf 'SLIDE_ENABLE %s\n' "$sl" > "$FIFO" 2>/dev/null
            ) &
        fi
        klog "slide option synced: $sl"
    fi
}

read_cached_battery() {
    local v=
    if [ -r "$BAT_FILE" ]; then
        v=$(tr -d ' \t\r\n' < "$BAT_FILE" 2>/dev/null)
        case "$v" in
            ''|*[!0-9]*) v= ;;
            *)
                if [ "$v" -lt 0 ] || [ "$v" -gt 100 ]; then
                    v=
                fi
                ;;
        esac
    fi
    printf '%s' "$v"
}

write_cached_battery() {
    local bval=$1
    case "$bval" in
        ''|*[!0-9]*) return 1 ;;
    esac
    if [ "$bval" -lt 0 ] || [ "$bval" -gt 100 ]; then
        return 1
    fi
    printf '%s\n' "$bval" > "$BAT_FILE.new" 2>/dev/null &&
        chmod 0644 "$BAT_FILE.new" 2>/dev/null &&
        mv -f "$BAT_FILE.new" "$BAT_FILE" 2>/dev/null
}

start_bridge() {
    if [ -n "$bridge_pid" ] && kill -0 "$bridge_pid" 2>/dev/null; then
        return 0
    fi
    [ -p "$FIFO" ] || { rm -f "$FIFO" 2>/dev/null; mkfifo -m 0666 "$FIFO" 2>/dev/null || true; }
    chmod 0666 "$FIFO" 2>/dev/null || true
    "$BRIDGE_BIN" >/dev/null 2>&1 &
    bridge_pid=$!
    klog "bridge start (pid=$bridge_pid)"
    sleep 0.3
    sync_slide_option force
}

cancel_battery_toast() {
    if [ -n "$battery_marker" ]; then
        rm -f "$battery_marker" 2>/dev/null
        battery_marker=
    fi
}

ensure_jar() {
    if [ ! -s "$jar" ]; then
        cp -f "$MODDIR/pencil-bond.jar" "$jar" 2>/dev/null || return 1
        chmod 0644 "$jar" 2>/dev/null
        restorecon "$jar" 2>/dev/null
    fi
}

stop_helper() {
    local i=0
    pkill -f "MiuiStylusBleHelper:D" 2>/dev/null || true
    pkill -f "PencilBond serve" 2>/dev/null || true
    if [ -n "$helper" ]; then
        kill "$helper" 2>/dev/null || true
        while kill -0 "$helper" 2>/dev/null && [ "$i" -lt 10 ]; do
            sleep 0.2
            i=$((i + 1))
        done
        if kill -0 "$helper" 2>/dev/null; then
            pkill -9 -f "MiuiStylusBleHelper:D" 2>/dev/null || true
            pkill -9 -f "PencilBond serve" 2>/dev/null || true
            kill -9 "$helper" 2>/dev/null || true
        fi
        wait "$helper" 2>/dev/null || :
    fi
    helper=
    helper_command=
    helper_address=
}

cleanup() {
    [ "${IN_SUBSHELL:-0}" = "0" ] || return 0
    cancel_battery_toast
    stop_helper
    if [ -n "$pair_pid" ]; then
        kill "$pair_pid" 2>/dev/null
        pair_pid=
    fi
    if [ -n "$bridge_pid" ]; then
        kill "$bridge_pid" 2>/dev/null
        bridge_pid=
    fi
    pkill -f "pencil_input_bridge" 2>/dev/null || true
    if [ "$scan_enabled" = "1" ]; then
        printf '0\n' > "$PEN_MODE" 2>/dev/null
        scan_enabled=0
    fi
    if [ "$sf_overridden" = "1" ]; then
        set_sf_mode -1 2>/dev/null
        sf_overridden=0
    fi
    rm -f "$marker" "$ready" "$STATUS.new" 2>/dev/null
}
trap cleanup EXIT
trap 'exit 0' TERM INT HUP

mode_120=$(find_120hz_sf_mode)
bridge_pid=
helper=
helper_command=
helper_address=
pair_pid=
pair_address=
paired_mac=
next_pair=0
next_connect=0
backoff=5
scan_enabled=0
pen_mode=
sf_overridden=0
chg_hits=0
idle_since=0
pen_active=0
stylus_settings_applied=0
prev_charging_dock=0
prev_active=0
prev_present=
prev_hid_found=0
prev_dock_mac=
bt_on=0
has_bonded=0
last_bt_check=0
last_disp_check=0
last_settings_check=0
battery_marker=
last_state_sig=
loop_tick=0
connect_card_shown=0
last_notified_bat=
last_slide_opt=1
bt_off_dock_prompted=0
bt_off_dock_ts=0

klog "start v1.2.12 project=$project hyperos=$hyperos_version mode_120=$mode_120 present=$(cat "$PRESENT" 2>/dev/null) cgroup=$(grep '^0::' "/proc/$$/cgroup" 2>/dev/null)"
ensure_hyperos_stylus_settings
start_bridge

while [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]; do
    trim_log
    loop_tick=$((loop_tick + 1))
    now=$(awk '{ print int($1) }' /proc/uptime 2>/dev/null || echo 0)

    # Keep input bridge running
    start_bridge

    # 1. Read HID, wireless dock, saved MAC, BT state
    hid_line=$(find_hid_pencil)
    hid_found=0
    hid_name=
    hid_addr=
    IFS='|' read -r hid_found hid_name hid_addr <<EOF
$hid_line
EOF
    hid_addr=$(printf '%s' "$hid_addr" | tr -d ':' | tr 'A-F' 'a-f')
    case "$hid_addr" in
        ''|*[!0-9a-f]*) hid_addr= ;;
    esac
    [ "$hid_found" = "1" ] || hid_found=0

    hid_just_connected=0
    if [ "$hid_found" = "1" ] && [ "$prev_hid_found" = "0" ]; then
        hid_just_connected=1
    fi

    oppo_hid=0
    if [ "$hid_name" = "OPPO Pencil 2" ]; then
        oppo_hid=1
    fi

    present=$(cat "$PRESENT" 2>/dev/null)
    tx_current=$(cat "$TX_CURRENT" 2>/dev/null)

    dock_mac=$(read_dock_mac 2>/dev/null || true)
    if [ -n "$dock_mac" ]; then
        if [ ! -f "$LAST_MAC" ] || [ "$(cat "$LAST_MAC" 2>/dev/null)" != "$dock_mac" ]; then
            printf '%s\n' "$dock_mac" > "$LAST_MAC" 2>/dev/null
            chmod 0644 "$LAST_MAC" 2>/dev/null
            klog "saved dock MAC: $dock_mac"
        fi
    fi

    saved_mac=
    if [ -r "$LAST_MAC" ]; then
        saved_mac=$(tr -d ' \t\r\n' < "$LAST_MAC" 2>/dev/null | tr 'A-F' 'a-f')
        case "$saved_mac" in
            ''|ffffffffffff|*[!0-9a-f]*) saved_mac= ;;
        esac
    fi

    if [ "$loop_tick" -eq 1 ] || [ "$hid_found" != "$prev_hid_found" ] || \
       [ "$dock_mac" != "$prev_dock_mac" ] || [ "$present" != "$prev_present" ] || \
       [ "$bt_off_dock_prompted" != "0" ] || [ "$((now - last_bt_check))" -ge 3 ]; then
        bt_on=0
        if bt_is_on; then
            bt_on=1
        fi
        has_bonded=$(has_bonded_pencil)
        last_bt_check=$now
    fi

    # Immediate backoff reset on meaningful hardware/input transitions
    if [ "$hid_found" = "1" ] && [ "$prev_hid_found" = "0" ]; then
        next_connect=0
        backoff=5
    fi
    if [ -n "$dock_mac" ] && [ -z "$prev_dock_mac" ]; then
        next_connect=0
        backoff=5
    fi
    if [ -n "$prev_present" ] && [ "$present" != "$prev_present" ]; then
        next_connect=0
        backoff=5
    fi
    prev_hid_found=$hid_found
    prev_dock_mac=$dock_mac
    prev_present=$present

    # 2. Charging dock detection
    charging_dock=0
    if [ "$oppo_hid" = "1" ]; then
        if [ "$present" = "1" ]; then
            charging_dock=1
        fi
        chg_hits=0
    else
        is_charging_sample=0
        if [ "$present" = "1" ]; then
            case "$tx_current" in
                ''|*[!0-9-]*) ;;
                *)
                    if [ "$tx_current" -gt 0 ] 2>/dev/null; then
                        is_charging_sample=1
                    fi
                    ;;
            esac
        fi
        if [ "$is_charging_sample" = "1" ]; then
            chg_hits=$((chg_hits + 1))
        else
            chg_hits=0
        fi
        if [ "$chg_hits" -ge 2 ]; then
            charging_dock=1
        fi
    fi

    # 3. Read GATT ready flag & firmware
    ready_flag=0
    fw=
    if [ -r "$ready" ]; then
        read -r ready_flag fw < "$ready" 2>/dev/null || :
    fi
    [ "$ready_flag" = "1" ] || ready_flag=0

    # 4. Determine marker (docked) and pen_active
    if [ "$charging_dock" = "1" ]; then
        docked=1
        pen_active=0
        idle_since=0
        cancel_battery_toast
    elif [ "$hid_found" = "1" ] || [ "$ready_flag" = "1" ]; then
        docked=0
        pen_active=1
        idle_since=0
        cancel_battery_toast
    else
        docked=0
        if [ "$idle_since" -eq 0 ]; then
            idle_since=$now
        fi
        if [ "$((now - idle_since))" -ge 10 ]; then
            pen_active=0
        fi
    fi

    # 5. Atomically write marker for PencilBond
    printf '%s\n' "$docked" > "$marker.new" 2>/dev/null &&
        chmod 0644 "$marker.new" 2>/dev/null &&
        mv -f "$marker.new" "$marker" 2>/dev/null

    # 5b. Native HyperOS dock card: BT-off tap-to-connect prompt or charging card
    if [ "$prev_charging_dock" = "0" ] && [ "$charging_dock" = "1" ]; then
        bt_on=0
        if bt_is_on; then
            bt_on=1
        fi
        has_bonded=$(has_bonded_pencil)
        last_bt_check=$now

        if [ "$bt_on" = "0" ]; then
            bt_off_dock_prompted=1
            bt_off_dock_ts=$now
            (
                IN_SUBSHELL=1; trap - EXIT TERM INT HUP
                bat=
                rv=$(tr -d ' \t\r\n' < "$RX_SOC" 2>/dev/null)
                case "$rv" in
                    ''|*[!0-9]*) ;;
                    *)
                        if [ "$rv" -ge 1 ] && [ "$rv" -le 100 ]; then
                            bat=$rv
                        fi
                        ;;
                esac
                if [ -z "$bat" ]; then
                    bat=$(read_cached_battery)
                fi
                if [ -z "$bat" ]; then
                    bat=100
                fi
                klog "bt-off dock: showing native tap-to-connect card (bat=$bat)"
                send_stylus_card "$bat" 4 0
            ) &
        elif [ "$prev_active" = "1" ]; then
            toast_addr=
            if [ -n "$hid_addr" ]; then
                toast_addr=$hid_addr
            elif [ -n "$saved_mac" ]; then
                toast_addr=$saved_mac
            fi
            (
                IN_SUBSHELL=1; trap - EXIT TERM INT HUP
                bat=
                rv=$(tr -d ' \t\r\n' < "$RX_SOC" 2>/dev/null)
                case "$rv" in
                    ''|*[!0-9]*) ;;
                    *)
                        if [ "$rv" -ge 1 ] && [ "$rv" -le 100 ]; then
                            bat=$rv
                        fi
                        ;;
                esac
                if [ -z "$bat" ]; then
                    bat=$(read_cached_battery)
                fi
                if [ -z "$bat" ]; then
                    for _try in 1 2; do
                        sleep 0.5
                        rv=$(tr -d ' \t\r\n' < "$RX_SOC" 2>/dev/null)
                        case "$rv" in
                            ''|*[!0-9]*) ;;
                            *)
                                if [ "$rv" -ge 1 ] && [ "$rv" -le 100 ]; then
                                    bat=$rv
                                    break
                                fi
                                ;;
                        esac
                    done
                fi
                if [ -z "$bat" ] && [ "$bt_on" = "1" ]; then
                    case "$toast_addr" in
                        ''|*[!0-9a-fA-F:]*) ;;
                        *[1-9a-fA-F]*)
                            ensure_jar || true
                            out=$(su -Z u:r:shell:s0 2000 -c "cd / && CLASSPATH='$jar' exec app_process /system/bin PencilBond battery-read '$toast_addr'" 2>/dev/null)
                            br=$(printf '%s\n' "$out" | sed -n 's/^BATTERY \([0-9][0-9]*\)$/\1/p' | tail -n 1)
                            case "$br" in
                                ''|*[!0-9]*) ;;
                                *)
                                    if [ "$br" -ge 0 ] && [ "$br" -le 100 ]; then
                                        bat=$br
                                    fi
                                    ;;
                            esac
                            ;;
                    esac
                fi
                if [ -n "$bat" ] && write_cached_battery "$bat"; then
                    klog "battery: docked charging card ${bat}%"
                    send_stylus_card "$bat" 4 2
                    send_stylus_battery_notify "$bat" 4
                else
                    klog "battery: docked transition but battery level unavailable"
                fi
            ) &
        fi
    fi
    prev_charging_dock=$charging_dock
    prev_active=$pen_active

    # 5c. Follow up after user taps "点击连接" (or turns BT on) while still docked
    if [ "$charging_dock" = "0" ]; then
        bt_off_dock_prompted=0
    elif [ "$bt_off_dock_prompted" = "1" ] && [ "$bt_on" = "1" ]; then
        if bt_adapter_enabled; then
            if [ "$has_bonded" = "0" ] || { [ -n "$dock_mac" ] && [ -n "$paired_mac" ] && [ "$dock_mac" != "$paired_mac" ]; }; then
                bt_off_dock_prompted=2
                next_pair=0
            else
                bt_off_dock_prompted=0
                toast_addr=
                if [ -n "$dock_mac" ]; then
                    toast_addr=$dock_mac
                elif [ -n "$saved_mac" ]; then
                    toast_addr=$saved_mac
                fi
                (
                    IN_SUBSHELL=1; trap - EXIT TERM INT HUP
                    bat=
                    real_bat=0
                    rv=$(tr -d ' \t\r\n' < "$RX_SOC" 2>/dev/null)
                    case "$rv" in
                        ''|*[!0-9]*) ;;
                        *)
                            if [ "$rv" -ge 1 ] && [ "$rv" -le 100 ]; then
                                bat=$rv
                                real_bat=1
                            fi
                            ;;
                    esac
                    if [ -z "$bat" ]; then
                        bat=$(read_cached_battery)
                        [ -n "$bat" ] && real_bat=1
                    fi
                    if [ -z "$bat" ]; then
                        for _try in 1 2; do
                            sleep 0.5
                            rv=$(tr -d ' \t\r\n' < "$RX_SOC" 2>/dev/null)
                            case "$rv" in
                                ''|*[!0-9]*) ;;
                                *)
                                    if [ "$rv" -ge 1 ] && [ "$rv" -le 100 ]; then
                                        bat=$rv
                                        real_bat=1
                                        break
                                    fi
                                    ;;
                            esac
                        done
                    fi
                    if [ -z "$bat" ]; then
                        case "$toast_addr" in
                            ''|*[!0-9a-fA-F:]*) ;;
                            *[1-9a-fA-F]*)
                                ensure_jar || true
                                out=$(su -Z u:r:shell:s0 2000 -c "cd / && CLASSPATH='$jar' exec app_process /system/bin PencilBond battery-read '$toast_addr'" 2>/dev/null)
                                br=$(printf '%s\n' "$out" | sed -n 's/^BATTERY \([0-9][0-9]*\)$/\1/p' | tail -n 1)
                                case "$br" in
                                    ''|*[!0-9]*) ;;
                                    *)
                                        if [ "$br" -ge 0 ] && [ "$br" -le 100 ]; then
                                            bat=$br
                                            real_bat=1
                                        fi
                                        ;;
                                esac
                                ;;
                        esac
                    fi
                    if [ -z "$bat" ]; then
                        bat=100
                    elif [ "$real_bat" = "1" ]; then
                        write_cached_battery "$bat" || true
                    fi
                    klog "bt-off dock: BT enabled, transitioning card to charging (${bat}%)"
                    send_stylus_card "$bat" 4 2
                    send_stylus_battery_notify "$bat" 4
                ) &
            fi
        fi
    fi

    # 6. Check pair_pid completion & initiate pairing only when needed
    if [ -n "$pair_pid" ]; then
        if ! kill -0 "$pair_pid" 2>/dev/null; then
            if wait "$pair_pid"; then
                paired_mac=$pair_address
                klog "pair: BLE pairing confirmed ($pair_address)"
                if [ -n "$pair_address" ]; then
                    printf '%s\n' "$pair_address" > "$LAST_MAC" 2>/dev/null
                    chmod 0644 "$LAST_MAC" 2>/dev/null
                fi
                has_bonded=1
                next_connect=0
                backoff=5
                if [ "$bt_off_dock_prompted" = "2" ] && [ "$charging_dock" = "1" ]; then
                    bt_off_dock_prompted=0
                    toast_addr=$pair_address
                    (
                        IN_SUBSHELL=1; trap - EXIT TERM INT HUP
                        bat=
                        real_bat=0
                        rv=$(tr -d ' \t\r\n' < "$RX_SOC" 2>/dev/null)
                        case "$rv" in
                            ''|*[!0-9]*) ;;
                            *)
                                if [ "$rv" -ge 1 ] && [ "$rv" -le 100 ]; then
                                    bat=$rv
                                    real_bat=1
                                fi
                                ;;
                        esac
                        if [ -z "$bat" ]; then
                            bat=$(read_cached_battery)
                            [ -n "$bat" ] && real_bat=1
                        fi
                        if [ -z "$bat" ]; then
                            case "$toast_addr" in
                                ''|*[!0-9a-fA-F:]*) ;;
                                *[1-9a-fA-F]*)
                                    ensure_jar || true
                                    out=$(su -Z u:r:shell:s0 2000 -c "cd / && CLASSPATH='$jar' exec app_process /system/bin PencilBond battery-read '$toast_addr'" 2>/dev/null)
                                    br=$(printf '%s\n' "$out" | sed -n 's/^BATTERY \([0-9][0-9]*\)$/\1/p' | tail -n 1)
                                    case "$br" in
                                        ''|*[!0-9]*) ;;
                                        *)
                                            if [ "$br" -ge 0 ] && [ "$br" -le 100 ]; then
                                                bat=$br
                                                real_bat=1
                                            fi
                                            ;;
                                    esac
                                    ;;
                            esac
                        fi
                        if [ -z "$bat" ]; then
                            bat=100
                        elif [ "$real_bat" = "1" ]; then
                            write_cached_battery "$bat" || true
                        fi
                        klog "bt-off dock: bond succeeded, transitioning card to charging (${bat}%)"
                        send_stylus_card "$bat" 4 2
                        send_stylus_battery_notify "$bat" 4
                    ) &
                fi
            else
                klog "pair: BLE pairing failed ($pair_address)"
                if [ "$bt_off_dock_prompted" = "2" ]; then
                    bt_off_dock_prompted=0
                    if [ "$charging_dock" = "1" ]; then
                        send_stylus_card 100 4 4
                    fi
                fi
            fi
            pair_pid=
            next_pair=$((now + 20))
        fi
    fi

    if [ "$bt_on" = "1" ] && [ "$present" = "1" ] && [ -n "$dock_mac" ] && \
       [ -z "$helper" ] && [ -z "$pair_pid" ] && [ "$now" -ge "$next_pair" ] && \
       { [ "$bt_off_dock_prompted" != "1" ] || bt_adapter_enabled; }; then
        if [ "$has_bonded" = "0" ] || [ "$dock_mac" != "$paired_mac" ]; then
            if [ "$has_bonded" = "1" ] && [ -n "$saved_mac" ] && [ "$dock_mac" = "$saved_mac" ]; then
                paired_mac=$dock_mac
            else
                pair_address=$dock_mac
                ensure_jar || true
                klog "pair: requesting BLE pairing for $pair_address"
                su -Z u:r:shell:s0 2000 -c "cd / && CLASSPATH='$jar' exec app_process /system/bin PencilBond bond '$pair_address'" \
                    >> "$LOG" 2>&1 &
                pair_pid=$!
            fi
        fi
    fi

    # 7. Manage GATT helper process (prevent duplicate PencilBond serve instances)
    target_addr=
    if [ -n "$hid_addr" ]; then
        target_addr=$hid_addr
    elif [ -n "$saved_mac" ]; then
        target_addr=$saved_mac
    elif [ "$has_bonded" = "1" ]; then
        target_addr="-"
    fi

    helper_cmd=
    if [ "$oppo_hid" = "1" ]; then
        if [ "$scan_enabled" = "1" ] && [ "$bt_on" = "1" ]; then
            helper_cmd="serve $marker"
        fi
    elif [ "$bt_on" = "1" ] && [ "$charging_dock" = "0" ] && [ -n "$target_addr" ]; then
        helper_cmd="serve-oneplus $marker $ready $target_addr"
    fi

    if [ -n "$helper" ]; then
        if ! kill -0 "$helper" 2>/dev/null; then
            wait "$helper" 2>/dev/null || :
            helper=
            helper_command=
            helper_address=
            if [ "$hid_found" = "1" ]; then
                backoff=5
            else
                next_connect=$((now + backoff))
                klog "helper exited; next retry in ${backoff}s"
                if [ "$backoff" -lt 15 ]; then
                    backoff=$((backoff + 5))
                fi
                continue
            fi
            next_connect=$((now + backoff))
        elif [ "$helper_cmd" != "$helper_command" ] || [ "$target_addr" != "$helper_address" ]; then
            stop_helper
            next_connect=$((now + 5))
        fi
    fi

    if [ -n "$helper_cmd" ] && [ -z "$helper" ] && [ -z "$pair_pid" ] && [ "$now" -ge "$next_connect" ]; then
        ensure_jar || true
        pkill -f "MiuiStylusBleHelper:D" 2>/dev/null || true
        pkill -f "PencilBond serve" 2>/dev/null || true
        printf '0\n' > "$ready"
        chown 2000:2000 "$ready" 2>/dev/null
        chmod 0644 "$ready" 2>/dev/null
        (
            IN_SUBSHELL=1; trap - EXIT TERM INT HUP
            vib_ts=$(date '+%m-%d %H:%M:%S.000')
            (
                IN_SUBSHELL=1; trap - EXIT TERM INT HUP
                logcat -b system -T "$vib_ts" -v raw -s MiuiStylusBleHelper:D 2>/dev/null |
                    while IFS= read -r vline; do
                        case "$vline" in
                            *'cmd:3002, value:'*)
                                vrest=${vline#*cmd:3002, value:}
                                vtype=${vrest%%,*}
                                vstr=${vrest##*extend value:}
                                vtype=$(printf '%s' "$vtype" | tr -dc '0-9')
                                vstr=$(printf '%s' "$vstr" | tr -dc '0-9')
                                if [ -n "$vtype" ] && [ -n "$vstr" ]; then
                                    printf 'VIB %s %s\n' "$vtype" "$vstr"
                                fi
                                ;;
                        esac
                    done
            ) | su -Z u:r:shell:s0 2000 -c "cd / && CLASSPATH=$jar exec app_process /system/bin PencilBond $helper_cmd" 2>&1 |
                {
                    while IFS= read -r line; do
                        case "$line" in
                            EVENT\ *)
                                ev=${line#EVENT }
                                klog "event: $ev"
                                if [ -p "$FIFO" ]; then
                                    (
                                        IN_SUBSHELL=1; trap - EXIT TERM INT HUP
                                        printf '%s\n' "$ev" > "$FIFO" 2>/dev/null
                                    ) &
                                fi
                                ;;
                            BATTERY\ *)
                                bval=${line#BATTERY }
                                bval=$(printf '%s' "$bval" | tr -d ' \t\r\n')
                                if write_cached_battery "$bval"; then
                                    klog "battery: gatt=${bval}%"
                                fi
                                ;;
                            *)
                                klog "helper: $line"
                                ;;
                        esac
                    done
                    pkill -f "MiuiStylusBleHelper:D" 2>/dev/null || true
                }
        ) &
        helper=$!
        helper_command=$helper_cmd
        helper_address=$target_addr
        klog "helper start (pid=$helper): $helper_cmd"
    elif [ -z "$helper_cmd" ] && [ -n "$helper" ]; then
        sleep 0.4
        stop_helper
        printf '0\n' > "$ready"
        chown 2000:2000 "$ready" 2>/dev/null
        chmod 0644 "$ready" 2>/dev/null
    fi

    # 8. HyperOS stylus settings + 120Hz + /proc/touchpanel/pencil_connected
    want_mode=
    if [ -r "$FORCE_MODE" ]; then
        fm=$(tr -d ' \t\r\n' < "$FORCE_MODE" 2>/dev/null)
        case "$fm" in
            [1-9]) want_mode=$fm ;;
        esac
    fi
    if [ -z "$want_mode" ]; then
        case "$fw" in
            4d4503*) want_mode=3 ;;
            4d4504*) want_mode=5 ;;
            4d4505*) want_mode=6 ;;
            4857*)   want_mode=1 ;;
            535701*) want_mode=4 ;;
            4d45*)   want_mode=2 ;;
            *)       want_mode=5 ;;
        esac
    fi

    last_battery=$(read_cached_battery)

    if [ "$pen_active" = "1" ]; then
        if [ "$stylus_settings_applied" = "0" ] || [ "$hid_just_connected" = "1" ] || \
           [ "$((now - last_settings_check))" -ge 10 ]; then
            ensure_hyperos_stylus_settings
            sync_slide_option
            stylus_settings_applied=1
            last_settings_check=$now
        fi
        if [ "$scan_enabled" = "0" ] || [ "$pen_mode" != "$want_mode" ] || \
           [ "$hid_just_connected" = "1" ] || [ "$((now - last_disp_check))" -ge 2 ]; then
            last_disp_check=$now
            active_disp=$(cmd display get-active-mode 0 2>/dev/null)
            case "$active_disp" in
                *'120.00 Hz'*)
                    # NOTE: /proc/touchpanel/pencil_connected reads back boolean "1" (not 2/5) on OPD2413!
                    cur_pen=$(cat "$PEN_MODE" 2>/dev/null)
                    if [ "$scan_enabled" = "0" ] || [ "$pen_mode" != "$want_mode" ] || \
                       [ -z "$cur_pen" ] || [ "$cur_pen" = "0" ]; then
                        if printf '%s\n' "$want_mode" > "$PEN_MODE" 2>/dev/null; then
                            scan_enabled=1
                            pen_mode=$want_mode
                            klog "pen mode $want_mode ON (fw=${fw:-unknown} hid=$hid_found addr=${target_addr:-none})"
                        fi
                    fi
                    ;;
                *)
                    mode_120=$(find_120hz_sf_mode)
                    if set_sf_mode "$mode_120"; then
                        sf_overridden=1
                        klog "switched display to 120Hz (sfModeId=$mode_120)"
                    fi
                    ;;
            esac
        fi
    else
        stylus_settings_applied=0
        if [ "$scan_enabled" = "1" ]; then
            printf '0\n' > "$PEN_MODE" 2>/dev/null
            scan_enabled=0
            pen_mode=
            klog "pen mode OFF (chg=$charging_dock hid=$hid_found ready=$ready_flag)"
        fi
        if [ "$sf_overridden" = "1" ]; then
            if set_sf_mode -1; then
                sf_overridden=0
                klog "restored dynamic refresh rate (sfModeId=-1)"
            fi
        fi
    fi

    # 8b. Native HyperOS floating Focus Pen Pro card & battery notifications
    if [ "$pen_active" = "1" ] && [ "$charging_dock" = "0" ]; then
        if [ "$connect_card_shown" = "0" ] && [ -n "$last_battery" ]; then
            send_stylus_card "$last_battery" 0 2
            send_stylus_battery_notify "$last_battery" 0
            connect_card_shown=1
            last_notified_bat=$last_battery
        elif [ -n "$last_battery" ] && [ "$last_battery" != "$last_notified_bat" ]; then
            send_stylus_battery_notify "$last_battery" 0
            last_notified_bat=$last_battery
        fi
    else
        connect_card_shown=0
    fi

    # 10. Status file (world-readable) + SD card sync on state changes
    penread=$(cat "$PEN_MODE" 2>/dev/null)
    status_line="active=$pen_active docked=$docked chg=$charging_dock hid=$hid_found addr=${target_addr:-none} bonded=$has_bonded ready=$ready_flag fw=${fw:-unknown} mode=${pen_mode:-none} scan=$scan_enabled present=$present tx=$tx_current penread=$penread bat=${last_battery:-none} slide=${last_slide_opt:-1} helper_pid=${helper:-none} bridge_pid=${bridge_pid:-none}"
    printf '%s\n' "$status_line" > "$STATUS.new" 2>/dev/null &&
        chmod 0644 "$STATUS.new" 2>/dev/null &&
        mv -f "$STATUS.new" "$STATUS" 2>/dev/null

    state_sig="$pen_active|$docked|$charging_dock|$hid_found|$has_bonded|$ready_flag|$fw|$scan_enabled|$penread|$sf_overridden|${target_addr:-none}|${bridge_pid:-none}|${last_battery:-none}|${last_slide_opt:-1}"
    if [ "$state_sig" != "$last_state_sig" ]; then
        last_state_sig=$state_sig
        sync_sd_log
    fi

    if [ "$chg_hits" -eq 1 ] && [ "$charging_dock" = "0" ]; then
        sleep 0.25
    elif [ "$pen_active" = "1" ]; then
        sleep 0.5
    else
        sleep 1
    fi
done
