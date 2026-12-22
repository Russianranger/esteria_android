#!/usr/bin/env bash
# Builds the stand-in client (runtime/windows-client-probe/standin*.c) into a client folder of its own,
# and with a second argument the 32-bit console probe beside it.
set -euo pipefail
client=$1
sudo apt-get update -qq
sudo apt-get install --no-install-recommends -y gcc-mingw-w64-i686 > /dev/null
mkdir -p "$client/Data/enUS" "$client/WTF" "$client/Interface/AddOns/AIO_Client"
cd "$(dirname "$0")/../runtime/windows-client-probe"
i686-w64-mingw32-gcc -O2 -Wall -Wextra -static -mwindows -o "$client/Wow.exe" standin.c -lws2_32 -luser32 -lm
i686-w64-mingw32-gcc -O2 -shared -static -Wl,--kill-at -o "$client/d3d9.dll" standin_d3d9.c
i686-w64-mingw32-gcc -O2 -shared -static -Wl,--kill-at -o "$client/StandinExtras.dll" standin_extras.c
if [ -n "${2:-}" ]; then i686-w64-mingw32-gcc -O2 -msse2 -mfpmath=sse -static -o "$2" probe_cpu.c; chmod a+r "$2"; fi
# The archives every 3.3.5a client has, with nothing in them: the app's own check of a client folder accepts it.
python3 - "$client/Data" <<'PY'
import pathlib, struct, sys
empty = struct.pack('<4sIIHHIIII', b'MPQ\x1a', 32, 48, 0, 3, 32, 48, 1, 0) + b'\xff' * 16
for name in ('common', 'common-2', 'expansion', 'lichking', 'patch', 'patch-2', 'patch-3', 'enUS/locale-enUS'):
    (pathlib.Path(sys.argv[1]) / f'{name}.MPQ').write_bytes(empty)
PY
printf 'set realmlist play.example.org\r\n' > "$client/Data/enUS/realmlist.wtf"
printf 'SET realmList "play.example.org"\r\n' > "$client/WTF/Config.wtf"
printf '[window]\r\nx=1\r\n' > "$client/StandinExtras.ini"
printf '## Interface: 30300\n' > "$client/Interface/AddOns/AIO_Client/AIO_Client.toc"
chmod -R a+rX "$client"
ls -laR "$client"
