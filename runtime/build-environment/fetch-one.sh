#!/bin/sh
# One package for prefetch.sh: CA-FILE URL FILE SIZE HASH. Prints "<source> <file> [reason]".
set -u
ca=$1 url=$2 file=$3 hash=$5
cache=/var/cache/apt/archives
target=$cache/partial/$file
log=$cache/partial/$file.log
case $url in https://snapshot.ubuntu.com/ubuntu/*/pool/*) ;; *) echo "unexpected package source: $url" >&2; exit 1 ;; esac
[ -f "$cache/$file" ] && { echo "cached $file"; exit 0; }
fetch() { # url retries
    rm -f "$target"
    /usr/lib/apt/apt-helper -o Acquire::Retries="$2" -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 \
        -o Acquire::https::CaInfo="$ca" download-file "$1" "$target" "$hash" > "$log" 2>&1
}
why() { grep -E '^(E|W|Err):' "$log" | tail -n 1 | cut -c1-160; }
if fetch "http://ports.ubuntu.com/ubuntu-ports/pool/${url#*/pool/}" 0; then
    source=live reason=
else
    reason="live: $(why)"
    # The pool file name (the cache name may carry an escaped epoch).
    if fetch "https://launchpad.net/ubuntu/+archive/primary/+files/${url##*/}" 1; then
        source=launchpad
    else
        reason="$reason; launchpad: $(why)"
        fetch "$url" 12 || { echo "failed $file $reason; snapshot: $(why)" >&2; cat "$log" >&2; rm -f "$log"; exit 1; }
        source=snapshot
    fi
fi
mv "$target" "$cache/$file"
rm -f "$log"
echo "$source $file $reason"
