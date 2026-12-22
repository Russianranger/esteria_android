#!/usr/bin/env bash
# Prints the client test's pictures as small JPEGs (base64 between markers) and Wine's last words.
set -euo pipefail
folder=$1
sudo chown -R "$(id -u)" "$folder"
sudo apt-get install --no-install-recommends -y python3-pil > /dev/null 2>&1 || true
for picture in "$folder"/*.png; do
  [ -f "$picture" ] || continue
  echo "AZM-PICTURE $(basename "$picture")"
  python3 - "$picture" <<'PY' || true
import base64, io, sys
from PIL import Image
image = Image.open(sys.argv[1]).convert('RGB'); image.thumbnail((480, 360))
data = io.BytesIO(); image.save(data, 'JPEG', quality=55); print(base64.b64encode(data.getvalue()).decode())
PY
done
tail -c 3000 "$folder/wine.log" 2>/dev/null || true
