#!/bin/zsh
# Builds mac/Bridge.icns from icon/bridge-icon.svg (needs rsvg-convert).
set -euo pipefail
cd "$(dirname "$0")"
SET=$(mktemp -d)/Bridge.iconset; mkdir -p "$SET"
# Wrap the artwork in Apple's icon grid: 824/1024 content, centred (nested <svg>, inlined).
{
  echo '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024">'
  sed -e 's|<svg [^>]*>|<svg x="100" y="100" width="824" height="824" viewBox="0 0 120 120">|' ../icon/bridge-icon.svg
  echo '</svg>'
} > "$SET/../padded.svg"
for s in 16 32 128 256 512; do
  rsvg-convert -w $s -h $s "$SET/../padded.svg" -o "$SET/icon_${s}x${s}.png"
  rsvg-convert -w $((s*2)) -h $((s*2)) "$SET/../padded.svg" -o "$SET/icon_${s}x${s}@2x.png"
done
iconutil -c icns "$SET" -o Bridge.icns
echo "Built $(pwd)/Bridge.icns"
