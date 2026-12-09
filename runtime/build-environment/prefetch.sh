#!/bin/sh
# Fills apt's archive cache with exactly the packages the pinned snapshot's indexes select for
# "dist-upgrade" and "install PACKAGES...". The snapshot service is slow and often answers 503, so
# each file is fetched from the first of these that has that exact file:
#   1. the live Ubuntu ports mirror (fast; old versions leave it once superseded),
#   2. Launchpad's librarian, which keeps every file ever published in the primary archive,
#   3. the snapshot itself.
# Every file is checked against the hash in the snapshot's own index while it is fetched (apt-helper),
# and apt checks it again when it installs, so a mirror cannot change what is installed; it only
# saves time. Usage: prefetch.sh CA-FILE PACKAGES...
set -eu
ca=$1
shift
cache=/var/cache/apt/archives
mkdir -p "$cache/partial"
list=$(mktemp)
{
    apt-get -qq -o Acquire::https::CaInfo="$ca" --print-uris -y --no-install-recommends dist-upgrade
    apt-get -qq -o Acquire::https::CaInfo="$ca" --print-uris -y --no-install-recommends install "$@"
} | LC_ALL=C sort -u > "$list"
total=$(wc -l < "$list")
echo "prefetch: $total packages selected by the snapshot's indexes"
live=0 librarian=0 snapshot=0 live_misses=0
fetch() { # url target hash retries
    /usr/lib/apt/apt-helper -o Acquire::Retries="$4" -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 \
        -o Acquire::https::CaInfo="$ca" download-file "$1" "$2" "$3" > "$cache/partial/helper.log" 2>&1
}
# Each line: 'URL' FILE SIZE HASH-TYPE:HASH
while read -r url file size hash; do
    url=${url#\'}
    url=${url%\'}
    case $url in https://snapshot.ubuntu.com/ubuntu/*/pool/*) ;; *) echo "prefetch: unexpected package source: $url" >&2; exit 1 ;; esac
    [ -f "$cache/$file" ] && continue
    target=$cache/partial/$file
    # Stop asking the live mirror once it keeps missing (its old versions are gone).
    if [ "$live_misses" -lt 6 ] && fetch "http://ports.ubuntu.com/ubuntu-ports/pool/${url#*/pool/}" "$target" "$hash" 0; then
        live=$((live + 1))
        live_misses=0
    else
        [ "$live_misses" -ge 6 ] || live_misses=$((live_misses + 1))
        rm -f "$target"
        # The pool file name (the cache name may carry an escaped epoch).
        if fetch "https://launchpad.net/ubuntu/+archive/primary/+files/${url##*/}" "$target" "$hash" 2; then
            librarian=$((librarian + 1))
        else
            echo "prefetch: $file from the snapshot ($(tail -n 1 "$cache/partial/helper.log"))"
            rm -f "$target"
            fetch "$url" "$target" "$hash" 10 || { cat "$cache/partial/helper.log" >&2; exit 1; }
            snapshot=$((snapshot + 1))
        fi
    fi
    mv "$target" "$cache/$file"
done < "$list"
rm -f "$list" "$cache/partial/helper.log"
echo "prefetch: $total packages, $live from the live ports mirror, $librarian from Launchpad, $snapshot from the snapshot;" \
     "every file matched the snapshot index's hash"
