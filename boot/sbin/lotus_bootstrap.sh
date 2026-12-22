#!/system/bin/sh
export PATH=/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin

BASE_DIR="/data/local/lotus-ai"
LOG_FILE="$BASE_DIR/bootstrap.log"
mkdir -p "$BASE_DIR/sounds" 2>/dev/null

log() {
    echo "[lotus_bootstrap] $1" >> "$LOG_FILE"
}

find_suite_apk() {
    ls -1t /data/app/com.lotus.home-*/base.apk 2>/dev/null | head -n 1
}

# Wait for PackageManager to be ready (up to 30s)
wait_pm() {
    i=0
    while [ "$i" -lt 30 ]; do
        if pm path android >/dev/null 2>&1; then
            return 0
        fi
        sleep 1
        i=$((i + 1))
    done
    return 1
}

sync_keyd_symlink() {
    apk="$(find_suite_apk)"
    if [ -n "$apk" ]; then
        lib_keyd="$(dirname "$apk")/lib/arm/liblotus_keyd.so"
        if [ -x "$lib_keyd" ]; then
            if [ -L "$BASE_DIR/lotus_keyd" ] || [ ! -e "$BASE_DIR/lotus_keyd" ]; then
                ln -sf "$lib_keyd" "$BASE_DIR/lotus_keyd" 2>/dev/null
            fi
        fi
    fi
}

# 1. Disable stock China Mobile / Rokid bloatware once (non-destructive, 100% reversible)
if [ ! -f "$BASE_DIR/.stock_disabled" ]; then
    if wait_pm; then
        log "First boot: disabling stock services (non-destructive)..."
        for pkg in com.cmcc.loudspeaker com.waterworld.mobiledm com.rokid.cloudengine com.rokid.cloudappclient; do
            pm disable "$pkg" >> "$LOG_FILE" 2>&1
            # Stops non-persistent processes immediately; PERSISTENT packages stop launching on next reboot
            am force-stop "$pkg" >> "$LOG_FILE" 2>&1
        done
        locksettings set-disabled true >> "$LOG_FILE" 2>&1
        touch "$BASE_DIR/.stock_disabled"
    fi
fi

# 2. Auto-install embedded /sbin/LotusSuite.apk on first boot or when boot image version changed
if [ -f /sbin/LotusSuite.apk ]; then
    BOOT_VER="v1"
    [ -f /sbin/lotus_suite.ver ] && BOOT_VER="$(cat /sbin/lotus_suite.ver)"
    CUR_VER=""
    [ -f "$BASE_DIR/.boot_suite_ver" ] && CUR_VER="$(cat "$BASE_DIR/.boot_suite_ver")"
    EXISTING_APK="$(find_suite_apk)"

    if [ -z "$EXISTING_APK" ] || [ "$BOOT_VER" != "$CUR_VER" ]; then
        if wait_pm; then
            log "Installing embedded LotusSuite.apk (ver=$BOOT_VER prev=$CUR_VER)..."
            cp /sbin/LotusSuite.apk /data/local/tmp/LotusSuite.apk
            chmod 644 /data/local/tmp/LotusSuite.apk
            pm install -r -d /data/local/tmp/LotusSuite.apk >> "$LOG_FILE" 2>&1
            rc=$?
            rm -f /data/local/tmp/LotusSuite.apk
            if [ "$rc" = "0" ]; then
                pm grant com.lotus.home android.permission.ACCESS_COARSE_LOCATION >> "$LOG_FILE" 2>&1
                pm grant com.lotus.home android.permission.ACCESS_FINE_LOCATION >> "$LOG_FILE" 2>&1
                dumpsys deviceidle whitelist +com.lotus.home >> "$LOG_FILE" 2>&1
                cmd package set-home-activity com.lotus.home/.MainActivity >> "$LOG_FILE" 2>&1
                echo "$BOOT_VER" > "$BASE_DIR/.boot_suite_ver"
                sync_keyd_symlink
                # Enable Bluetooth on first install so EspBluFi / Web Bluetooth provisioning works immediately
                if [ -z "$CUR_VER" ]; then
                    service call bluetooth_manager 6 >/dev/null 2>&1
                fi
                am start-foreground-service -n com.lotus.home/.BleConfigService >> "$LOG_FILE" 2>&1
                log "LotusSuite.apk installed OK; restarting lotus_xiaozhi & lotus_keyd"
                stop lotus_keyd 2>/dev/null
                stop lotus_xiaozhi 2>/dev/null
                sleep 1
                start lotus_xiaozhi 2>/dev/null
                start lotus_keyd 2>/dev/null
            else
                log "LotusSuite.apk install failed rc=$rc"
            fi
        fi
    else
        sync_keyd_symlink
    fi
else
    sync_keyd_symlink
fi
