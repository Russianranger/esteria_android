#!/usr/bin/env bash
# The robot player's shared inputs: the server runtime archive the APK carries (imported as a container
# image) and the public AzerothCore server data. Both are checked against their pinned hashes.
set -euo pipefail
target=$1
mkdir -p "$target"
df -h / | tail -1
read -r bytes digest < <(python3 - <<'PY'
import json
pin = json.load(open('runtime/server/android-provider.lock.json'))['archive']
print(pin['bytes'], pin['sha256'])
PY
)
archive="$RUNNER_TEMP/server-runtime-arm64.tar.gz"
curl -fsSL --retry 3 -o "$archive" "$RUNTIME_URL"
test "$(stat -c %s "$archive")" = "$bytes"
echo "$digest  $archive" | sha256sum -c -
docker import --platform linux/arm64 "$archive" azm-server-runtime > /dev/null
rm "$archive"
docker run --rm --network none azm-server-runtime /usr/bin/python3 --version
curl -fsSL --retry 3 -o "$target/Data.zip" "$DATA_URL"
echo "$DATA_SHA256  $target/Data.zip" | sha256sum -c -
