#!/usr/bin/env bash
set -euo pipefail

# Build the unified all-in-one LotusSuite.apk from app/:
#   - classes.dex: LotusHome (Launcher + Lotus BLE + EspBluFi v1.3) + LotusXiaozhi (AI + 4-mic TDM + Wake-word + BT + LED + Music)
#   - lib/armeabi-v7a/liblotus_keyd.so: Go ARMv7 keypad daemon (executed directly by init)
#   - lib/armeabi-v7a/{libopus.so,libapp.so,libc++_shared.so}: native Opus codec libraries
#
# Automatically uses bundled tools/ if present, otherwise falls back to system PATH / ANDROID_HOME.

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APP_DIR="$ROOT_DIR/app"
BUILD_DIR="$ROOT_DIR/work/suite_build"
DIST_DIR="$ROOT_DIR/dist"
KEYSTORE="${LOTUS_KEYSTORE:-$APP_DIR/debug.keystore}"

resolve_go() {
  if [[ -x "$ROOT_DIR/tools/go/bin/go" ]]; then echo "$ROOT_DIR/tools/go/bin/go"; return; fi
  command -v go || { echo "Error: go not found in tools/ or PATH" >&2; exit 1; }
}

resolve_jdk_bin() {
  if [[ -x "$ROOT_DIR/tools/jdk17/Contents/Home/bin/javac" ]]; then echo "$ROOT_DIR/tools/jdk17/Contents/Home/bin"; return; fi
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then echo "$JAVA_HOME/bin"; return; fi
  local jc
  jc="$(command -v javac || true)"
  [[ -n "$jc" ]] && { dirname "$jc"; return; }
  echo "Error: javac (JDK 11/17) not found in tools/, JAVA_HOME, or PATH" >&2; exit 1
}

resolve_aapt2() {
  if [[ -x "$ROOT_DIR/tools/aapt2" ]]; then echo "$ROOT_DIR/tools/aapt2"; return; fi
  if command -v aapt2 >/dev/null 2>&1; then command -v aapt2; return; fi
  if [[ -n "${ANDROID_HOME:-}" ]]; then
    local found
    found="$(ls -1t "$ANDROID_HOME"/build-tools/*/aapt2 2>/dev/null | head -n 1 || true)"
    [[ -n "$found" ]] && { echo "$found"; return; }
  fi
  echo "Error: aapt2 not found in tools/, PATH, or ANDROID_HOME/build-tools" >&2; exit 1
}

resolve_android_res() {
  if [[ -f "$ROOT_DIR/tools/framework-res.apk" ]]; then echo "$ROOT_DIR/tools/framework-res.apk"; return; fi
  if [[ -n "${ANDROID_HOME:-}" ]]; then
    local found
    found="$(ls -1t "$ANDROID_HOME"/platforms/android-*/android.jar 2>/dev/null | head -n 1 || true)"
    [[ -n "$found" ]] && { echo "$found"; return; }
  fi
  echo "Error: tools/framework-res.apk or ANDROID_HOME/platforms/android-*/android.jar not found" >&2; exit 1
}

run_d8() {
  local out_dir="$1"; shift
  if [[ -f "$ROOT_DIR/tools/r8.jar" ]]; then
    "$JDK_BIN/java" -cp "$ROOT_DIR/tools/r8.jar" com.android.tools.r8.D8 --min-api 26 --output "$out_dir" "$@"
  elif command -v d8 >/dev/null 2>&1; then
    d8 --min-api 26 --output "$out_dir" "$@"
  elif [[ -n "${ANDROID_HOME:-}" ]]; then
    local d8_bin
    d8_bin="$(ls -1t "$ANDROID_HOME"/build-tools/*/d8 2>/dev/null | head -n 1 || true)"
    [[ -n "$d8_bin" ]] || { echo "Error: d8 / tools/r8.jar not found" >&2; exit 1; }
    "$d8_bin" --min-api 26 --output "$out_dir" "$@"
  else
    echo "Error: tools/r8.jar or d8 not found" >&2; exit 1
  fi
}

GO_BIN="$(resolve_go)"
JDK_BIN="$(resolve_jdk_bin)"
AAPT2="$(resolve_aapt2)"
FW_RES="$(resolve_android_res)"

LIBS_DIR="${LOTUS_LIBS_DIR:-$APP_DIR/libs}"
for req_lib in libc++_shared.so libopus.so libapp.so; do
  if [[ ! -f "$LIBS_DIR/$req_lib" ]]; then
    echo "Error: Missing $LIBS_DIR/$req_lib (place armeabi-v7a Opus libs in app/libs/ or set LOTUS_LIBS_DIR)" >&2
    exit 1
  fi
done

echo "==> [1/5] Building lotus_keyd (linux/arm GOARM=7 -> liblotus_keyd.so)..."
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/stubs_cls" "$BUILD_DIR/app_cls" "$BUILD_DIR/dex" \
         "$BUILD_DIR/apk_stage/lib/armeabi-v7a" "$DIST_DIR"

GOOS=linux GOARCH=arm GOARM=7 "$GO_BIN" build -ldflags="-s -w" \
  -o "$BUILD_DIR/apk_stage/lib/armeabi-v7a/liblotus_keyd.so" "$APP_DIR/keyd/lotus_keyd.go"

echo "==> [2/5] Compiling app/java (LotusHome + EspBluFi + LotusXiaozhi)..."
find "$APP_DIR/stubs" -name '*.java' | sort > "$BUILD_DIR/stubs.list"
find "$APP_DIR/java" -name '*.java' | sort > "$BUILD_DIR/src.list"
"$JDK_BIN/javac" --release 8 -d "$BUILD_DIR/stubs_cls" @"$BUILD_DIR/stubs.list"
"$JDK_BIN/javac" --release 8 -cp "$BUILD_DIR/stubs_cls" -d "$BUILD_DIR/app_cls" @"$BUILD_DIR/src.list"

echo "==> [3/5] Converting bytecode to classes.dex (D8 min-api 26)..."
run_d8 "$BUILD_DIR/dex" $(find "$BUILD_DIR/app_cls" -name '*.class')

echo "==> [4/5] Packaging unified LotusSuite.apk..."
"$AAPT2" link \
  -I "$FW_RES" \
  --manifest "$APP_DIR/AndroidManifest.xml" \
  --min-sdk-version 26 \
  --target-sdk-version 27 \
  -o "$BUILD_DIR/unsigned.apk"

cp "$BUILD_DIR/dex/classes.dex" "$BUILD_DIR/apk_stage/classes.dex"
cp "$LIBS_DIR/libc++_shared.so" "$BUILD_DIR/apk_stage/lib/armeabi-v7a/"
cp "$LIBS_DIR/libopus.so" "$BUILD_DIR/apk_stage/lib/armeabi-v7a/"
cp "$LIBS_DIR/libapp.so" "$BUILD_DIR/apk_stage/lib/armeabi-v7a/"

(cd "$BUILD_DIR/apk_stage" && zip -q -r "$BUILD_DIR/unsigned.apk" classes.dex lib/)

echo "==> [5/5] Signing LotusSuite.apk..."
if [[ ! -f "$KEYSTORE" ]]; then
  echo "    Generating local debug keystore: $KEYSTORE"
  "$JDK_BIN/keytool" -genkeypair -v -keystore "$KEYSTORE" \
    -storepass android -alias lotusdebug -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=LotusSuite,O=LotusSE,C=CN" >/dev/null 2>&1
fi

cp "$BUILD_DIR/unsigned.apk" "$DIST_DIR/LotusSuite.apk"
"$JDK_BIN/jarsigner" -sigalg SHA1withRSA -digestalg SHA1 \
  -keystore "$KEYSTORE" -storepass android -keypass android \
  "$DIST_DIR/LotusSuite.apk" lotusdebug >/dev/null

ls -lh "$DIST_DIR/LotusSuite.apk"
echo "==> Done! Unified APK ready at: $DIST_DIR/LotusSuite.apk"
