#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

SVG="../web/icon.svg"
OUT_DIR="build"
ICNS="${OUT_DIR}/icon.icns"

for tool in rsvg-convert iconutil; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "error: ${tool} not found (macOS with librsvg is required to build the app icon)" >&2
    exit 1
  fi
done

if [ ! -f "$SVG" ]; then
  echo "error: icon source not found at ${SVG}" >&2
  exit 1
fi

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/app-icon.XXXXXX")"
ICONSET_DIR="${WORK_DIR}/icon.iconset"
BG_SVG="${WORK_DIR}/icon-with-background.svg"
mkdir -p "$ICONSET_DIR"
trap 'rm -rf "$WORK_DIR"' EXIT

# macOS-style rounded black square behind the glyph from web/icon.svg.
awk '
  { print }
  !done && /<svg[ >]/ {
    print "  <rect x=\"100\" y=\"100\" width=\"824\" height=\"824\" rx=\"185\" fill=\"#000000\"/>"
    done = 1
  }
' "$SVG" > "$BG_SVG"

render() {
  local size="$1" name="$2"
  rsvg-convert -w "$size" -h "$size" -o "${ICONSET_DIR}/${name}" "$BG_SVG"
}

render 16 icon_16x16.png
render 32 icon_16x16@2x.png
render 32 icon_32x32.png
render 64 icon_32x32@2x.png
render 128 icon_128x128.png
render 256 icon_128x128@2x.png
render 256 icon_256x256.png
render 512 icon_256x256@2x.png
render 512 icon_512x512.png
render 1024 icon_512x512@2x.png

mkdir -p "$OUT_DIR"
iconutil -c icns "$ICONSET_DIR" -o "$ICNS"
echo "Generated ${ICNS} from ${SVG}"
