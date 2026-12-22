#!/usr/bin/env bash
# Prints the robot player's report and, when it failed, the server logs' last words. The logs come from
# a test server on a CI machine; the database credentials in them are redacted all the same.
set -euo pipefail
folder=$1
sudo chown -R "$(id -u)" "$folder" 2>/dev/null || true
echo "AZM-ROBOT-REPORT-BEGIN"; cat "$folder/report.json" 2>/dev/null || echo "no report"; echo "AZM-ROBOT-REPORT-END"
if [ -d "$folder/logs" ]; then
  sed -i -E 's/esteria;[^;"]+;/esteria;<redacted>;/g' "$folder"/logs/* || true
  if ! grep -q '"succeeded": true' "$folder/report.json" 2>/dev/null; then
    for log in "$folder"/logs/*; do echo "== $log"; tail -n 60 "$log" | cut -c1-400; done
  fi
fi
