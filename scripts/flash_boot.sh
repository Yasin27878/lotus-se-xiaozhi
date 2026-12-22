#!/usr/bin/env bash
set -euo pipefail

# One-time boot base flasher for Hejia Xiaohe Lotus SE (MT6739V).
#
# Mode 1 (Default — Brand-new stock speaker via MTK Preloader / mtkclient):
#   1. Backs up your stock `boot` partition to backup/boot.img (never overwrites existing backup)
#   2. Patches backup/boot.img locally using scripts/patch_boot.sh (embedding dist/LotusSuite.apk)
#   3. Flashes work/boot_patched.img (~9 MB) to `boot` partition
#   -> On reboot, the speaker automatically finishes setup, extracts stock voice prompts,
#      installs LotusSuite.apk, and turns on Bluetooth ready for EspBluFi WeChat Mini Program!
#
# Mode 2 (--adb — Upgrade boot base on a speaker that already has Root ADB):
#   ./scripts/flash_boot.sh --adb [--wifi] [--serial=SERIAL]

export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL="*"

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
[[ -f "$ROOT_DIR/.env.local" ]] && source "$ROOT_DIR/.env.local"

MODE="mtk"
USE_WIFI=0
SERIAL=""
APK_PATH="$ROOT_DIR/dist/LotusSuite.apk"
STOCK_BOOT="$ROOT_DIR/backup/boot.img"
OUT_BOOT="$ROOT_DIR/work/boot_patched.img"
NO_APK=0

for arg in "$@"; do
  case "$arg" in
    --adb) MODE="adb" ;;
    --wifi) USE_WIFI=1 ;;
    --serial=*) SERIAL="${arg#*=}" ;;
    --apk=*) APK_PATH="${arg#*=}" ;;
    --no-apk) NO_APK=1 ;;
    -h|--help)
      echo "Usage: $0 [--adb] [--wifi] [--serial=SERIAL] [--apk=dist/LotusSuite.apk] [--no-apk]"
      exit 0
      ;;
  esac
done

mkdir -p "$ROOT_DIR/backup" "$ROOT_DIR/work"

# Locate mtkclient when in Preloader mode (macOS uses --stock --serialport=DETECT; Windows skips sudo)
run_mtk() {
  local extra_args=()
  local sudo_prefix=()
  local os_name
  os_name="$(uname -s)"
  if [[ "$os_name" == "Darwin" ]]; then
    extra_args=(--stock --serialport=DETECT)
  fi
  case "$os_name" in
    MINGW*|MSYS*|CYGWIN*) sudo_prefix=() ;;
    *) sudo_prefix=(sudo) ;;
  esac

  if [[ -x "$ROOT_DIR/venv/bin/python" && -f "$ROOT_DIR/mtkclient/mtk.py" ]]; then
    "${sudo_prefix[@]}" "$ROOT_DIR/venv/bin/python" "$ROOT_DIR/mtkclient/mtk.py" "$@" "${extra_args[@]}"
  elif [[ -x "$ROOT_DIR/venv/Scripts/python.exe" && -f "$ROOT_DIR/mtkclient/mtk.py" ]]; then
    "$ROOT_DIR/venv/Scripts/python.exe" "$ROOT_DIR/mtkclient/mtk.py" "$@" "${extra_args[@]}"
  elif command -v mtk >/dev/null 2>&1; then
    "${sudo_prefix[@]}" mtk "$@" "${extra_args[@]}"
  elif [[ -f "$ROOT_DIR/mtkclient/mtk.py" ]]; then
    "${sudo_prefix[@]}" python3 "$ROOT_DIR/mtkclient/mtk.py" "$@" "${extra_args[@]}"
  else
    echo "Error: mtkclient not found. Install https://github.com/bkerler/mtkclient (see README.md)." >&2
    exit 1
  fi
}

patch_step() {
  local patch_args=("$STOCK_BOOT" "$OUT_BOOT")
  if [[ "$NO_APK" == "1" ]]; then
    patch_args+=(--no-apk)
  else
    if [[ ! -f "$APK_PATH" ]]; then
      echo "Error: $APK_PATH not found. Run ./scripts/build.sh first or download a Release zip." >&2
      exit 1
    fi
    patch_args+=(--apk "$APK_PATH")
  fi
  "$ROOT_DIR/scripts/patch_boot.sh" "${patch_args[@]}"
}

if [[ "$MODE" == "adb" ]]; then
  if [[ -z "$SERIAL" ]]; then
    if [[ "$USE_WIFI" == "1" ]]; then
      SERIAL="${LOTUS_WIFI_SERIAL:-}"
    elif [[ -n "${LOTUS_ADB_SERIAL:-}" ]]; then
      SERIAL="$LOTUS_ADB_SERIAL"
    else
      SERIAL="$(adb devices | tr -d '\r' | awk 'NR>1 && $2=="device" && $1 !~ /:/ {print $1; exit}')"
    fi
  fi
  if [[ -z "$SERIAL" ]]; then
    echo "Error: No ADB device found for --adb mode." >&2
    exit 1
  fi
  [[ "$SERIAL" == *:* ]] && adb connect "$SERIAL" >/dev/null || true

  if [[ ! -f "$STOCK_BOOT" ]]; then
    echo "==> Dumping current boot partition to $STOCK_BOOT as backup..."
    adb -s "$SERIAL" shell 'dd if=/dev/block/platform/bootdevice/by-name/boot of=/data/local/tmp/boot_dump.img bs=4096'
    adb -s "$SERIAL" pull /data/local/tmp/boot_dump.img "$STOCK_BOOT"
    adb -s "$SERIAL" shell 'rm -f /data/local/tmp/boot_dump.img'
  fi

  patch_step
  echo "==> Pushing and flashing $OUT_BOOT to $SERIAL..."
  adb -s "$SERIAL" push "$OUT_BOOT" /data/local/tmp/boot_patched.img
  adb -s "$SERIAL" shell 'dd if=/data/local/tmp/boot_patched.img of=/dev/block/platform/bootdevice/by-name/boot bs=4096 && rm -f /data/local/tmp/boot_patched.img && sync && reboot'
  echo "==> Flashed & rebooting! Wait ~45s for first-boot auto-bootstrap."
  exit 0
fi

# ---- Preloader mode (mtkclient) ----
if [[ ! -f "$STOCK_BOOT" ]]; then
  echo "==> [Step 1/3] Backing up stock boot partition -> $STOCK_BOOT"
  echo "    Power off Lotus SE completely (or unplug/replug battery), then plug Type-C cable in (no buttons pressed)."
  run_mtk r boot "$STOCK_BOOT"
else
  echo "==> [Step 1/3] Using existing untouched stock backup: $STOCK_BOOT"
fi

echo "==> [Step 2/3] Patching boot ramdisk locally..."
patch_step

echo "==> [Step 3/3] Flashing $OUT_BOOT -> boot partition"
echo "    Power off / replug Type-C cable to trigger Preloader handshake..."
run_mtk w boot "$OUT_BOOT"

echo ""
echo "==> ALL DONE! Unplug/power on Lotus SE and wait ~45 seconds."
echo "    On first boot, the speaker automatically:"
echo "      1. Disables stock China Mobile/Rokid services (non-destructive)"
echo "      2. Installs LotusSuite.apk (LotusHome + LotusXiaozhi + keyd + Opus + EspBluFi)"
echo "      3. Extracts stock Chinese voice prompts locally from /system"
echo "      4. Enables Bluetooth — open WeChat 'EspBlufi' mini-program or web/index.html to configure Wi-Fi!"
