#!/usr/bin/env bash
# From the Ashes' content the way the app gets it: GitHub's archive of the recipe's exact commit,
# unpacked by the app's own helper. Writes fta-content and fta.env (REVISION) beside the inputs.
set -euo pipefail
target=$1
revision=$(python3 -c 'import json; print(json.load(open("config/server-recipes/fta.json"))["source"]["commit"])')
curl -fsSL --retry 3 -o "$target/fta-source.zip" "https://github.com/Russianranger/fta_server_android/archive/$revision.zip"
python3 - "$revision" > "$target/fta-recipe.json" <<'PY'
import json, sys
print(json.dumps(dict(formatVersion=1, scope='azerrothmulti-server-selection', serverRevision=sys.argv[1],
                      recipe=json.load(open('config/server-recipes/fta.json')))))
PY
docker run --rm --network none -v "$GITHUB_WORKSPACE:/app:ro" -v "$target:/in" azm-server-runtime \
  /usr/bin/python3 -B /app/runtime/esteria_server.py content --recipe /in/fta-recipe.json --source /in/fta-source.zip --output /in/fta-content
sudo du -sh "$target/fta-content"
rm "$target/fta-source.zip"
echo "REVISION=$revision" > "$target/fta.env"
