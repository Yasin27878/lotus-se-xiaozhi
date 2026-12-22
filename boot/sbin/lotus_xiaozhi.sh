#!/system/bin/sh
export PATH=/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin

mkdir -p /data/local/lotus-ai 2>/dev/null
sleep 6

# Wait up to 35s for first-boot lotus_bootstrap to finish installing LotusSuite.apk
APK_PATH=""
i=0
while [ "$i" -lt 35 ]; do
    APK_PATH="$(ls -1t /data/app/com.lotus.home-*/base.apk 2>/dev/null | head -n 1)"
    if [ -n "$APK_PATH" ] && [ -f "$(dirname "$APK_PATH")/lib/arm/libopus.so" ]; then
        break
    fi
    if [ ! -f /sbin/LotusSuite.apk ] && [ -f /data/local/lotus-ai/lotus_xiaozhi.dex ]; then
        break
    fi
    sleep 1
    i=$((i + 1))
done

if [ -n "$APK_PATH" ] && [ -f "$(dirname "$APK_PATH")/lib/arm/libopus.so" ]; then
    LIB_DIR="$(dirname "$APK_PATH")/lib/arm"
    export CLASSPATH="$APK_PATH"
    export LOTUS_LIB_DIR="$LIB_DIR"
    exec app_process -Dlotus.lib.dir="$LIB_DIR" /system/bin lotus.LotusXiaozhi > /data/local/lotus-ai/xiaozhi.log 2>&1
fi

# Legacy fallback (standalone DEX + /data/local/lotus-ai/libs)
export CLASSPATH=/data/local/lotus-ai/lotus_xiaozhi.dex
exec app_process /system/bin lotus.LotusXiaozhi > /data/local/lotus-ai/xiaozhi.log 2>&1
