# Windows-client probe

Question: can the Wine this app already ships run a server's own Windows client (a patched 32-bit
`Wow.exe`, or a 64-bit build) beside the app's ARM64 client? The packaged Wine 10.13 is built with
`arm64ec,aarch64,i386` and carries FEX 2510's two translators (`libwow64fex.dll` for 32-bit x86,
`libarm64ecfex.dll` for 64-bit x86), which nothing had exercised.

`.github/workflows/azerrothmulti-windows-client-probe.yml` runs on native ARM64 Linux with no
network inside the exact packaged filesystem (`runtime/runtime-sources.lock.json`):

- `probe_cpu.c`: the same integer, matrix and indirect-call loops as native ARM64, 32-bit x86 (SSE
  and x87) and 64-bit x86, to compare translated with native speed on one machine;
- `probe_d3d9.c`: a real Direct3D 9 window through DXVK (pinned release archives, zlib license) on
  the packaged software Vulkan driver: draws, reads the picture back, checks it, times many draws.

No game code or data is used. This does not measure the device, its Turnip driver, PRoot, heat or a
real client.
