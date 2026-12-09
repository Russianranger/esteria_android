#!/bin/sh
# Fills apt's archive cache with exactly the packages the pinned snapshot's indexes select for
# "dist-upgrade" and "install PACKAGES...", fetching each one from the live Ubuntu ports mirror
# when it still carries that exact file (much faster than the snapshot service) and from the
# snapshot otherwise. Every file is checked against the hash in the snapshot's own index while it
# is fetched, and apt checks it again when it installs, so the mirror cannot change what is
# installed; it only saves time. Usage: prefetch.sh CA-FILE PACKAGES...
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
mirror=0 snapshot=0
# Each line: 'URL' FILE SIZE HASH-TYPE:HASH
while read -r url file size hash; do
    url=${url#\'}
    url=${url%\'}
    case $url in https://snapshot.ubuntu.com/ubuntu/*/pool/*) ;; *) echo "unexpected package source: $url" >&2; exit 1 ;; esac
    [ -f "$cache/$file" ] && continue
    live=http://ports.ubuntu.com/ubuntu-ports/pool/${url#*/pool/}
    if /usr/lib/apt/apt-helper -o Acquire::Retries=2 download-file "$live" "$cache/partial/$file" "$hash" >/dev/null 2>&1; then
        mirror=$((mirror + 1))
    else
        rm -f "$cache/partial/$file"
        /usr/lib/apt/apt-helper -o Acquire::Retries=8 -o Acquire::https::CaInfo="$ca" download-file "$url" "$cache/partial/$file" "$hash"
        snapshot=$((snapshot + 1))
    fi
    mv "$cache/partial/$file" "$cache/$file"
done < "$list"
echo "prefetched $total packages: $mirror from the live ports mirror, $snapshot from the snapshot (all checked against the snapshot's hashes)"
rm -f "$list"
