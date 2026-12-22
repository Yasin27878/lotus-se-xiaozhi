#!/usr/bin/env bash
set -euo pipefail

export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL="*"

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
[[ -f "$ROOT_DIR/.env.local" ]] && source "$ROOT_DIR/.env.local"
SERIAL="${LOTUS_ADB_SERIAL:-}"
if [[ "${1:-}" == "--wifi" ]]; then
  SERIAL="${LOTUS_WIFI_SERIAL:-}"
  [[ -n "$SERIAL" ]] && adb connect "$SERIAL" >/dev/null || true
elif [[ "${1:-}" == --serial=* ]]; then
  SERIAL="${1#*=}"
fi

if [[ -z "$SERIAL" ]]; then
  SERIAL="$(adb devices | tr -d '\r' | awk 'NR>1 && $2=="device" && $1 !~ /:/ {print $1; exit}')"
  [[ -z "$SERIAL" ]] && SERIAL="$(adb devices | tr -d '\r' | awk 'NR>1 && $2=="device" {print $1; exit}')"
fi

if [[ -z "$SERIAL" ]]; then
  echo "Error: No ADB device found. Connect via USB, set .env.local, or pass --serial=..." >&2
  exit 1
fi

# Wake virtual screen before attaching and keep awake while scrcpy window is open (-w)
adb -s "$SERIAL" shell input keyevent 224 >/dev/null 2>&1 || true
exec scrcpy -s "$SERIAL" -w --window-title "Lotus SE"
