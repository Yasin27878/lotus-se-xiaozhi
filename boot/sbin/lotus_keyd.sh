#!/system/bin/sh
export PATH=/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin

# Wait up to 40s for first-boot lotus_bootstrap to unpack liblotus_keyd.so from LotusSuite.apk
KEYD_BIN=""
i=0
while [ "$i" -lt 40 ]; do
    KEYD_BIN="$(ls -1t /data/app/com.lotus.home-*/lib/arm/liblotus_keyd.so 2>/dev/null | head -n 1)"
    if [ -n "$KEYD_BIN" ] && [ -x "$KEYD_BIN" ]; then
        break
    fi
    if [ ! -f /sbin/LotusSuite.apk ] && [ -x /data/local/lotus-ai/lotus_keyd ]; then
        KEYD_BIN="/data/local/lotus-ai/lotus_keyd"
        break
    fi
    sleep 1
    i=$((i + 1))
done

if [ -n "$KEYD_BIN" ] && [ -x "$KEYD_BIN" ]; then
    exec "$KEYD_BIN"
fi

if [ -x /data/local/lotus-ai/lotus_keyd ]; then
    exec /data/local/lotus-ai/lotus_keyd
fi

sleep 5
exit 1
