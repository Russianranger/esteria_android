#!/usr/bin/env bash
# A server held open for a Windows client that plays on it, in the containers of azerrothmulti-windows-client.yml.
#   serve NAME RECIPE SETTINGS OPTIONS...   the robot makes the character, then the servers stay; SETTINGS is a JSON
#                                           table of AzerothCore's own environment names, for this test only
#   play NAME CLIENT OPTIONS...             the client's visits; then the server stops, saves and reports
set -euo pipefail
action=$1 name=$2; shift 2
shared="$RUNNER_TEMP/shared-$name"
case $action in
serve)
  recipe=$1 settings=$2; shift 2
  mkdir -p "out/robot-$name" "$RUNNER_TEMP/work-$name" "$RUNNER_TEMP/world-$name" "$shared"
  python3 - "$recipe" "$settings" > "$RUNNER_TEMP/in/$name-client-test.json" <<'PY'
import json, sys
recipe = json.load(open(sys.argv[1])); recipe['configuration']['environment'] = recipe['configuration'].get('environment', {}) | json.loads(sys.argv[2])
print(json.dumps(recipe))
PY
  docker run -d --name "server-$name" --network none -v "$GITHUB_WORKSPACE:/app:ro" -v "$RUNNER_TEMP/in:/in:ro" -v "$PWD/out/robot-$name:/out" \
    -v "$RUNNER_TEMP/work-$name:/work" -v "$RUNNER_TEMP/world-$name:/esteria-world" -v "$shared:/shared" azm-server-runtime \
    /usr/bin/python3 -B /app/tools/server_robot_test.py --recipe "/in/$name-client-test.json" --mysql-version "$MYSQL_VERSION" \
    --data-zip /in/Data.zip --report /out/report.json --serve /shared --serve-seconds 18000 "$@"
  while [ ! -f "$shared/ready" ]; do
    [ "$(docker inspect -f '{{.State.Running}}' "server-$name")" = true ] || { docker logs "server-$name" | tail -40; exit 1; }
    sleep 5
  done
  docker logs "server-$name" | tail -3
  ;;
play)
  client=$1; shift
  mkdir -p "out/play-$name" "$RUNNER_TEMP/client-$name"
  # As the app starts Wine: runtime/runtime-sources.lock.json, wineEnvironment. The figures in the corner are DXVK's.
  docker run --rm --init --network "container:server-$name" --shm-size 1g -e WINE_ANDROID_PRIVATE_PE_COPY=1 -e DXVK_HUD=fps,drawcalls,pipelines,memory,compiler,version \
    -v "$GITHUB_WORKSPACE:/app:ro" -v "$client:/client-folder:ro" -v "$RUNNER_TEMP/client-$name:/work" -v "$RUNNER_TEMP/layers:/layers:ro" \
    -v "$RUNNER_TEMP/addons:/addons:ro" -v "$shared:/shared" -v "$PWD/out/play-$name:/out" azm-wine \
    /usr/bin/python3 -B /app/tools/windows_client_drive.py play --client /client-folder --work /work/windows-client --layers /layers \
    --addons /addons --shared /shared --output /out "$@" | tee "out/play-$name.log" || true
  sudo touch "$shared/stop"
  docker wait "server-$name" || true
  docker logs "server-$name" > "out/server-$name.log" 2>&1 || true
  grep -E '"client"|reached|serving' "out/server-$name.log" || true
  bash tools/robot_result.sh "out/robot-$name"
  echo "== what the server's log says about the client"
  grep -ahiE '\b(warden|kicked|kickplayer|disconnected)\b|robotest|EST[0-9A-F]{8}' "out/robot-$name"/logs/* 2> /dev/null | sed -E 's/EST[0-9A-F]{8,}/<account>/g' | tail -40 || true
  sudo chown -R "$(id -u)" out
  # A client's own messages can be endless; both ends say enough.
  for log in "out/play-$name"/*.log; do
    if [ "$(stat -c %s "$log")" -gt 4000000 ]; then { head -c 1500000 "$log"; printf '\n[...]\n'; tail -c 1500000 "$log"; } > "$log.short"; mv "$log.short" "$log"; fi
  done
  grep -q '"passed": true' "out/play-$name.log"
  ;;
esac
