#!/system/bin/sh
export PATH=/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin

# Copy optional pre-provisioned ADB public key if embedded by patch_boot.sh --adb-key
if [ -f /adb_keys ]; then
    cp /adb_keys /data/misc/adb/adb_keys 2>/dev/null
    chown system:shell /data/misc/adb/adb_keys 2>/dev/null
    chmod 0640 /data/misc/adb/adb_keys 2>/dev/null
fi

rm -rf /cache/lotus_diag.txt /cache/init_stage.txt /data/tombstones/* /data/anr/* 2>/dev/null

# Prevent runaway stock LogCatSave from filling /data to 100%
if [ -d /data/media/0/LogCatSave ]; then
    rm -rf /data/media/0/LogCatSave
fi
if [ ! -f /data/media/0/LogCatSave ]; then
    touch /data/media/0/LogCatSave
fi
chown root:root /data/media/0/LogCatSave 2>/dev/null
chmod 000 /data/media/0/LogCatSave 2>/dev/null

# Keep MT6739 mtk-kpd matrix keypad enabled during Linux Deep Sleep (allows MENU/MUTE/VOL keys to wake SoC)
echo 2 > /sys/bus/platform/drivers/mtk-kpd/kpd_call_state 2>/dev/null
