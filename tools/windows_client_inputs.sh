#!/usr/bin/env bash
# The app's Wine filesystem as the container image azm-wine, its Direct3D layer (layers/) and its controller
# AddOns (addons/), each from its pin, in the given folder.
set -euo pipefail
target=$1
read -r url digest < <(python3 - <<'PY'
import json
a = json.load(open('runtime/runtime-sources.lock.json'))['packages']['wine-arm64']['archive']
print(a['url'], a['sha256'])
PY
)
curl -fsSL --retry 3 -o "$target/wine-arm64.tar.gz" "$url"
echo "$digest  $target/wine-arm64.tar.gz" | sha256sum -c -
docker import --platform linux/arm64 "$target/wine-arm64.tar.gz" azm-wine > /dev/null
rm "$target/wine-arm64.tar.gz"
python3 tools/windows_client_bundle.py build --output "$target/layers"
python3 -m unittest tests.test_windows_client
python3 -I tools/esteria_controller_addons.py build --output "$target/controller-addons" > /dev/null
mkdir "$target/addons"
tar -xzf "$target/controller-addons/controller-addons.tar.gz" -C "$target/addons"
find "$target/addons" -maxdepth 3 -name '*.toc' | head -20
