# Esteria profile server patches

Byte-identical copies of the stock profile's `patches/server` adaptations that still apply to
EsteriaWoW `ccb64f09`. Paths in `../sources.lock.json` are relative to that lock, as for the
stock lock, and each patch is pinned by SHA-256. `0006-empty-script-modules.patch` is retired
for this profile: upstream `ConfigureScripts.cmake` now skips the empty `Custom` directory.
