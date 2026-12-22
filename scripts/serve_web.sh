#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${1:-8765}"

echo "==> Serving Lotus SE Web Bluetooth Console at http://localhost:${PORT}"
echo "    Open with Chrome / Edge (macOS / Windows / Android) to connect via BLE."
echo "    Press Ctrl+C to stop."
PY_CMD="python3"
if ! "$PY_CMD" -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 7) else 1)' >/dev/null 2>&1; then
  if command -v python >/dev/null 2>&1 && python -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 7) else 1)' >/dev/null 2>&1; then
    PY_CMD="python"
  elif command -v py >/dev/null 2>&1; then
    PY_CMD="py -3"
  fi
fi
# shellcheck disable=SC2086
exec $PY_CMD -m http.server "$PORT" --bind 127.0.0.1 --directory "$ROOT_DIR/web"
