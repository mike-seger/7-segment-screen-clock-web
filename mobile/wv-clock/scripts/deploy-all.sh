#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
DEVICES_FILE="${DEVICES_FILE:-${PROJECT_DIR}/devices.txt}"
ADB_PORT="${ADB_PORT:-5555}"
CONNECT_TIMEOUT_SEC="${CONNECT_TIMEOUT_SEC:-15}"

if ! command -v adb >/dev/null 2>&1; then
  echo "error: adb not found in PATH" >&2
  exit 1
fi

if [[ ! -f "$DEVICES_FILE" ]]; then
  echo "error: devices file not found: ${DEVICES_FILE}" >&2
  echo "Create it with one device short name per line (e.g. samsung-t220)." >&2
  exit 1
fi

devices=()
while IFS= read -r line; do
  line="${line%%#*}"
  line="$(printf '%s' "$line" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')"
  [[ -z "$line" ]] && continue
  if [[ "$line" == *:* ]]; then
    devices+=("$line")
  else
    devices+=("${line}:${ADB_PORT}")
  fi
done < "$DEVICES_FILE"

if [[ ${#devices[@]} -eq 0 ]]; then
  echo "error: no devices listed in ${DEVICES_FILE}" >&2
  exit 1
fi

reachable_count=0
for serial in "${devices[@]}"; do
  echo "Connecting ${serial}..."
  adb connect "$serial" >/dev/null 2>&1 || true
  reachable=0
  deadline=$((SECONDS + CONNECT_TIMEOUT_SEC))
  while true; do
    if [[ "$(adb -s "$serial" get-state 2>/dev/null || true)" == "device" ]]; then
      reachable=1
      break
    fi
    if (( SECONDS >= deadline )); then
      break
    fi
    sleep 1
  done
  if [[ $reachable -eq 1 ]]; then
    echo "  connected: ${serial}"
    reachable_count=$((reachable_count + 1))
  else
    echo "  not reachable: ${serial}" >&2
  fi
done

adb_online="$(adb devices | awk 'NR>1 && $2 == "device" { n++ } END { print n+0 }')"
if [[ "$adb_online" -eq 0 ]]; then
  echo "error: no adb devices online" >&2
  exit 1
fi

echo "Devices online: ${adb_online} (reachable from devices.txt: ${reachable_count}/${#devices[@]})"

cd "$PROJECT_DIR"
exec "${GRADLEW:-./gradlew}" deployToDevice -Pdevice=- -PdeployFailOnAnyError=true "$@"
