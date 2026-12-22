#!/usr/bin/env bash
set -euo pipefail

# One-click ADB installer / upgrader for unified LotusSuite.apk.
# Works seamlessly on BOTH the new unified boot base (/sbin/lotus_keyd.sh) and legacy boot images.
#
# Usage:
#   ./scripts/install.sh                    # Auto-detect USB ADB device (or use .env.local)
#   ./scripts/install.sh --wifi             # Upgrade over Wi-Fi ADB (LOTUS_WIFI_SERIAL)
#   ./scripts/install.sh --serial=XXXX      # Explicit ADB serial
#   ./scripts/install.sh --apk=path/to.apk  # Explicit LotusSuite.apk path

export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL="*"

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
[[ -f "$ROOT_DIR/.env.local" ]] && source "$ROOT_DIR/.env.local"

SERIAL=""
USE_WIFI=0
APK_PATH="$ROOT_DIR/dist/LotusSuite.apk"

for arg in "$@"; do
  case "$arg" in
    --wifi) USE_WIFI=1 ;;
    --serial=*) SERIAL="${arg#*=}" ;;
    --apk=*) APK_PATH="${arg#*=}" ;;
    -h|--help)
      echo "Usage: $0 [--wifi] [--serial=SERIAL] [--apk=PATH]"
      exit 0
      ;;
  esac
done

if [[ ! -f "$APK_PATH" ]]; then
  echo "Error: $APK_PATH not found. Run ./scripts/build.sh first or download LotusSuite.apk from Releases." >&2
  exit 1
fi

if [[ -z "$SERIAL" ]]; then
  if [[ "$USE_WIFI" == "1" ]]; then
    SERIAL="${LOTUS_WIFI_SERIAL:-}"
  elif [[ -n "${LOTUS_ADB_SERIAL:-}" ]]; then
    SERIAL="$LOTUS_ADB_SERIAL"
  else
    # Auto-detect first USB ADB device (excluding TCP IP:port entries)
    SERIAL="$(adb devices | tr -d '\r' | awk 'NR>1 && $2=="device" && $1 !~ /:/ {print $1; exit}')"
    if [[ -z "$SERIAL" ]]; then
      SERIAL="$(adb devices | tr -d '\r' | awk 'NR>1 && $2=="device" {print $1; exit}')"
    fi
  fi
fi

if [[ -z "$SERIAL" ]]; then
  echo "Error: No ADB device found. Connect Lotus SE via USB or pass --serial=SERIAL / --wifi." >&2
  exit 1
fi

if [[ "$SERIAL" == *:* ]]; then
  adb connect "$SERIAL" >/dev/null || true
fi

echo "==> Target device: $SERIAL"
echo "==> Installing unified APK: $APK_PATH"
adb -s "$SERIAL" shell 'stop lotus_keyd 2>/dev/null || true; stop lotus_xiaozhi 2>/dev/null || true'
adb -s "$SERIAL" install -r -d "$APK_PATH"

echo "==> Configuring permissions, Launcher, EspBluFi & stock service disable..."
adb -s "$SERIAL" shell '
mkdir -p /data/local/lotus-ai/sounds /data/local/lotus-ai/libs

# Non-destructive disable of stock China Mobile / Rokid bloatware (idempotent)
if [ ! -f /data/local/lotus-ai/.stock_disabled ]; then
    pm disable com.cmcc.loudspeaker 2>/dev/null || true
    pm disable com.waterworld.mobiledm 2>/dev/null || true
    pm disable com.rokid.cloudengine 2>/dev/null || true
    pm disable com.rokid.cloudappclient 2>/dev/null || true
    locksettings set-disabled true 2>/dev/null || true
    touch /data/local/lotus-ai/.stock_disabled
fi

pm grant com.lotus.home android.permission.ACCESS_COARSE_LOCATION 2>/dev/null || true
pm grant com.lotus.home android.permission.ACCESS_FINE_LOCATION 2>/dev/null || true
dumpsys deviceidle whitelist +com.lotus.home >/dev/null 2>&1 || true
cmd package set-home-activity com.lotus.home/.MainActivity 2>/dev/null || true

APK_INSTALLED="$(ls -1t /data/app/com.lotus.home-*/base.apk 2>/dev/null | head -n 1)"
LIB_DIR="$(dirname "$APK_INSTALLED")/lib/arm"
echo "Installed base.apk=$APK_INSTALLED lib_dir=$LIB_DIR"

if [ -f /sbin/lotus_keyd.sh ]; then
    # Unified boot base: symlink /data/local/lotus-ai/lotus_keyd for convenient CLI testing
    rm -f /data/local/lotus-ai/lotus_keyd
    ln -sf "$LIB_DIR/liblotus_keyd.so" /data/local/lotus-ai/lotus_keyd
else
    # Backward compatibility with older boot_planB_v2.img: mirror keyd & dex into /data/local/lotus-ai/
    echo "(Detected legacy boot image — syncing keyd/libs/apk compatibility bridge)"
    cp "$LIB_DIR/liblotus_keyd.so" /data/local/lotus-ai/lotus_keyd
    chmod 755 /data/local/lotus-ai/lotus_keyd
    cp "$LIB_DIR/libc++_shared.so" "$LIB_DIR/libopus.so" "$LIB_DIR/libapp.so" /data/local/lotus-ai/libs/
    cp "$APK_INSTALLED" /data/local/lotus-ai/lotus_xiaozhi.dex
    chmod 644 /data/local/lotus-ai/lotus_xiaozhi.dex
fi

rm -rf /data/local/lotus-ai/oat/*
: > /data/local/lotus-ai/xiaozhi.log
am start-foreground-service -n com.lotus.home/.BleConfigService >/dev/null 2>&1 || true
start lotus_xiaozhi
start lotus_keyd
'

sleep 5
echo "==> Verification:"
adb -s "$SERIAL" shell '
echo "lotus_xiaozhi=$(getprop init.svc.lotus_xiaozhi) lotus_keyd=$(getprop init.svc.lotus_keyd) bt_mute=$(getprop persist.sys.bt.is.mute)"
tail -n 20 /data/local/lotus-ai/xiaozhi.log
'
