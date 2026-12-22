#!/usr/bin/env bash
# Prints the client test's pictures as small JPEGs (base64 between markers), the last words of Wine and of its
# Direct3D layer, and the client's own crash reports. A second argument sets the pictures' width.
set -euo pipefail
folder=$1 width=${2:-480}
sudo chown -R "$(id -u)" "$folder"
python3 -c 'import PIL' 2> /dev/null || { sudo apt-get update -qq; sudo apt-get install --no-install-recommends -y python3-pil; } > /dev/null 2>&1 || true
for picture in "$folder"/*.png; do
  [ -f "$picture" ] || continue
  echo "AZM-PICTURE $(basename "$folder")-$(basename "$picture")"
  python3 - "$picture" "$width" <<'PY' || true
import base64, io, sys
from PIL import Image
width = int(sys.argv[2]); image = Image.open(sys.argv[1]).convert('RGB'); image.thumbnail((width, width))
data = io.BytesIO(); image.save(data, 'JPEG', quality=55); print(base64.b64encode(data.getvalue()).decode())
PY
done
for log in "$folder"/wine*.log "$folder"/*_d3d9.log; do
  [ -s "$log" ] || continue
  echo "== $(basename "$log"), $(stat -c %s "$log") bytes"
  if [ "$(stat -c %s "$log")" -gt 6000 ]; then head -c 2500 "$log"; printf '\n[...]\n'; fi
  tail -c 3500 "$log"
done
for text in "$folder"/client-*.txt; do [ -s "$text" ] || continue; echo "== $(basename "$text")"; head -c 5000 "$text" | tr -d '\r'; done
for report in "$folder"/crash-*; do [ -f "$report" ] || continue; echo "== $(basename "$report")"; head -c 14000 "$report" | tr -d '\r'; done
