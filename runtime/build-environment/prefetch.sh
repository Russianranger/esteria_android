#!/bin/sh
# Fills apt's archive cache with exactly the packages the pinned snapshot's indexes select for
# "dist-upgrade" and "install PACKAGES...". The snapshot service is slow and often answers 503, so
# each file is fetched from the first of these that has that exact file:
#   1. the live Ubuntu ports mirror (fast; superseded versions leave it),
#   2. Launchpad, which keeps every file ever published in the primary archive,
#   3. the snapshot itself.
# Every file is checked against the hash in the snapshot's own index while it is fetched (apt-helper),
# and apt checks it again when it installs, so a mirror cannot change what is installed; it only
# saves time. Eight files are fetched at once. Usage: prefetch.sh CA-FILE PACKAGES...
set -eu
ca=$1
shift
here=$(dirname "$0")
cache=/var/cache/apt/archives
mkdir -p "$cache/partial"
list=$(mktemp)
{
    apt-get -qq -o Acquire::https::CaInfo="$ca" --print-uris -y --no-install-recommends dist-upgrade
    apt-get -qq -o Acquire::https::CaInfo="$ca" --print-uris -y --no-install-recommends install "$@"
} | LC_ALL=C sort -u | tr -d "'" > "$list"
total=$(wc -l < "$list")
echo "prefetch: $total packages selected by the snapshot's indexes"
# Each line: URL FILE SIZE HASH-TYPE:HASH
xargs -P 8 -L 1 sh "$here/fetch-one.sh" "$ca" < "$list" > "$cache/partial/sources.log"
for source in live launchpad snapshot; do
    printf 'prefetch: %s from %s\n' "$(grep -c "^$source " "$cache/partial/sources.log" || true)" "$source"
done
grep -v '^live ' "$cache/partial/sources.log" | head -n 60 || true
missing=0
while read -r url file size hash; do [ -f "$cache/$file" ] || { echo "prefetch: missing $file" >&2; missing=1; }; done < "$list"
rm -f "$list" "$cache/partial/sources.log"
[ "$missing" = 0 ]
echo "prefetch: all $total files matched the snapshot index's hash"
