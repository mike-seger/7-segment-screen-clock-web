#!/usr/bin/env bash
#
# pull-clock-automation-log.sh
#
# Fetches the persistent automation log from a WV-Clock tablet and writes it
# into a timestamped file under tmp/ at the repo root.
#
# Usage:
#   pull-clock-automation-log.sh <host>[:<port>] [tail=N] [since=<epoch-ms>]
#
# Examples:
#   pull-clock-automation-log.sh redmi-15c
#   pull-clock-automation-log.sh lenovo-tab-m9-1:8765
#   pull-clock-automation-log.sh redmi-15c tail=500
#   pull-clock-automation-log.sh redmi-15c since=$(($(date +%s%3N) - 3600000))
#
set -euo pipefail

host="${1:?usage: pull-clock-automation-log.sh <host[:port]> [tail=N] [since=<epoch-ms>]}"
shift || true

if [[ "$host" != *:* ]]; then
    host="$host:8765"
fi

query=""
for arg in "$@"; do
    if [[ -z "$query" ]]; then
        query="?$arg"
    else
        query="$query&$arg"
    fi
done

# Resolve repo root regardless of where the script is run from.
script_dir="$(cd "$(dirname "$0")" && pwd)"
repo_root="$(cd "$script_dir/../.." && pwd)"
out_dir="$repo_root/tmp"
mkdir -p "$out_dir"

ts="$(date +%Y%m%d-%H%M%S)"
safe_host="${host//[:.\/]/-}"
out="$out_dir/${safe_host}-${ts}-automation.log"

url="http://${host}/api/automation-log${query}"
echo "GET $url" >&2
curl -fsS "$url" -o "$out"

lines="$(wc -l < "$out" | tr -d ' ')"
bytes="$(wc -c < "$out" | tr -d ' ')"
echo "wrote $out ($lines lines, $bytes bytes)" >&2
echo "$out"
