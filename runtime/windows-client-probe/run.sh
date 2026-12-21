#!/bin/sh
# Runs inside the app's own Wine filesystem (wine-arm64.tar.gz) with no network: starts the display,
# makes a prefix, selects the packaged FEX translators and runs the probe programs. Results: /out.
set -u
export PATH=/opt/wine/bin:/usr/bin:/bin LANG=C.UTF-8 HOME=/tmp/home WINEPREFIX=/tmp/prefix WINEARCH=win64 DISPLAY=:8
export WINEDEBUG=-all,err+all WINEESYNC=0 WINEFSYNC=0 FEX_DISABLETELEMETRY=1 WINE_ANDROID_PRIVATE_PE_COPY=1
export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/lvp_icd.aarch64.json
base='winemenubuilder,mshtml,mscoree=;winepulse.drv='
export WINEDLLOVERRIDES="$base"
mkdir -p "$HOME"
Xtigervnc :8 -geometry 1280x720 -depth 24 -rfbport -1 -SecurityTypes None -nolisten tcp -ac > /out/display.log 2>&1 &
i=0; while [ ! -S /tmp/.X11-unix/X8 ] && [ $i -lt 100 ]; do sleep 0.2; i=$((i + 1)); done
timeout 300 wine wineboot.exe -u > /out/wineboot.log 2>&1; echo "wineboot exit $?"
system="$WINEPREFIX/drive_c/windows/system32"
for name in libwow64fex.dll libarm64ecfex.dll; do
  [ -e "$system/$name" ] || cp "/opt/wine/lib/wine/aarch64-windows/$name" "$system/$name"
done
timeout 60 wine reg add 'HKLM\Software\Microsoft\Wow64\x86' /ve /d libwow64fex.dll /f > /out/registry.log 2>&1; echo "x86 translator exit $?"
timeout 60 wine reg add 'HKLM\Software\Microsoft\Wow64\amd64' /ve /d libarm64ecfex.dll /f >> /out/registry.log 2>&1; echo "x64 translator exit $?"

probe() { # probe <label> <program> [VAR=value...]
  label=$1; program=$2; shift 2
  env "$@" timeout 600 wine "$program" "$label" > "/out/$label.out" 2> "/out/$label.err"; code=$?
  printf '%s exit %s: ' "$label" "$code"; tr -d '\r' < "/out/$label.out" | grep '^{' || echo '(no result)'
  [ "$code" = 0 ] || head -c 1500 "/out/$label.err"
}
/probe/cpu-native-arm64 native-arm64
probe x86-sse /probe/cpu-x86-sse.exe
probe x86-x87 /probe/cpu-x86-x87.exe
probe x86-x87-reduced /probe/cpu-x86-x87.exe FEX_X87REDUCEDPRECISION=1
probe x64 /probe/cpu-x64.exe
for version in /probe/dxvk-*; do
  name=$(basename "$version")
  probe "d3d9-x86-$name" "$version/x32/d3d9-x86.exe" "WINEDLLOVERRIDES=$base;d3d9=n" DXVK_LOG_PATH=/out
  probe "d3d9-x64-$name" "$version/x64/d3d9-x64.exe" "WINEDLLOVERRIDES=$base;d3d9=n" DXVK_LOG_PATH=/out
done
timeout 60 wineserver -k; exit 0
