#!/usr/bin/env bash
set -euo pipefail

export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL="*"

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
[[ -f "$ROOT_DIR/.env.local" ]] && source "$ROOT_DIR/.env.local"
SERIAL="${LOTUS_ADB_SERIAL:-}"
FOLLOW=0

for arg in "$@"; do
  case "$arg" in
    --wifi) SERIAL="${LOTUS_WIFI_SERIAL:-}" ;;
    -f|--follow) FOLLOW=1 ;;
    --serial=*) SERIAL="${arg#*=}" ;;
  esac
done

if [[ -z "$SERIAL" ]]; then
  SERIAL="$(adb devices | tr -d '\r' | awk 'NR>1 && $2=="device" && $1 !~ /:/ {print $1; exit}')"
  [[ -z "$SERIAL" ]] && SERIAL="$(adb devices | tr -d '\r' | awk 'NR>1 && $2=="device" {print $1; exit}')"
fi

if [[ -z "$SERIAL" ]]; then
  echo "Error: No ADB device found. Connect via USB, set .env.local, or pass --serial=..." >&2
  exit 1
fi

if [[ "$SERIAL" == *:* ]]; then
  adb connect "$SERIAL" >/dev/null || true
fi

if [[ "$FOLLOW" == "1" ]]; then
  adb -s "$SERIAL" shell 'tail -f /data/local/lotus-ai/xiaozhi.log'
else
  adb -s "$SERIAL" shell '
echo "=== Services ==="
echo "lotus_xiaozhi=$(getprop init.svc.lotus_xiaozhi) lotus_keyd=$(getprop init.svc.lotus_keyd) bt_mute=$(getprop persist.sys.bt.is.mute)"
echo "=== Battery ==="
echo "capacity=$(cat /sys/class/power_supply/battery/capacity 2>/dev/null)% status=$(cat /sys/class/power_supply/battery/status 2>/dev/null)"
echo "=== Bluetooth ==="
dumpsys bluetooth_manager | grep -E "enabled:|state:|mCurrentDevice|StateMachine" | head -n 10
echo "=== Storage (/data) ==="
df -h /data
echo "=== Recent Xiaozhi Log ==="
tail -n 30 /data/local/lotus-ai/xiaozhi.log
'
fi
