#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

APP_NAME="7-Segment Clock"
APP_SRC="dist/mac-arm64/${APP_NAME}.app"
APP_DEST="/Applications/${APP_NAME}.app"

npm run package:mac

if [ ! -d "$APP_SRC" ]; then
  echo "Built app not found at ${APP_SRC}" >&2
  exit 1
fi

if pgrep -x "$APP_NAME" >/dev/null 2>&1; then
  echo "Quitting running ${APP_NAME}..."
  osascript -e "tell application \"${APP_NAME}\" to quit" >/dev/null 2>&1 || true
  for _ in 1 2 3 4 5; do
    pgrep -x "$APP_NAME" >/dev/null 2>&1 || break
    sleep 1
  done
fi

rm -rf "$APP_DEST"
ditto "$APP_SRC" "$APP_DEST"

echo "Installed ${APP_DEST}"
