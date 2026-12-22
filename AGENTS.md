# Esteria Android development

Read STATUS.md, HANDOFF.md, ANDROID-PORT-PLAN.md, BUILDING.md and ASSET-REQUIREMENTS.md before changing implementation. This repository owns Android/integration only; reusable reconstructed-client changes belong on Russianranger/wowdecomp_esteria `non-custom` when a real reusable client change is required. Server adaptations are reproducible patches here against sources.lock.json, never server-repository commits.

- Work on `non-custom`; do not merge defaults or force-push. Preserve unrelated work.
- User authorizes autonomous branch pushes, workflows, builds and routine implementation. Do not ask again for these. PR creation is not a stopping gate.
- Keep private keys, runtime credentials, game assets, databases and generated APK/EXE binaries out of Git. Preserve original licenses and dependency notices.
- Exact source revisions must be recorded in every application build. Never use a floating branch to select an engine or server build input.
- Keep imported immutable assets, replaceable runtime generations and mutable saves/configuration separate. Never initialize or reseed over live saves. Shutdown failure must remain visible; forced termination is not a successful save.
- Preserve 25 quest slots / 254 containers / 32 client class capacity. Validate generated layouts against pinned server; compile success does not qualify protocol/gameplay.
- Use real functionality, bounded memory, interruptible/resumable imports, and actual readiness checks. No silent essential-feature stubs. Disabled optional graphics vendors must have explicit platform reasons.
- Run focused host tests plus relevant build/lint jobs. Record host vs native ARM64 vs Android emulator vs Thor evidence separately. Do not claim runtime success from mocks/fixtures/headers or an APK that only opens the launcher.
- Do not ask user to install preliminary startup probes. Main stock candidate targets local login, a Human Warrior in a stock starting area, movement/camera, persistence and offline relaunch. Bot AI and custom content are deferred. Continue independent work when assets are missing.
- Update records and push meaningful checkpoints before ending. State truthfully whether any real execution mechanism remains running.

## AzeRRothMulti branch

Branch `azerrothmulti` builds the separate AzeRRothMulti app (package `io.github.russianranger.azerrothmulti`, label `AzeRRothMulti`, both from `app/identity.json`). Read AZERROTHMULTI.md first. AzeRRothMulti work goes on `azerrothmulti`; `multi-profile` stays the working Esteria app, so carry shared fixes across by cherry-pick, never by merging either branch into the other. Sign only with `azerrothmulti-signing.yml` (the persistent key, checked against the certificate pinned in `app/azerrothmulti-signing.lock.json`); advance the azerrothmulti versionCode in `android-local-game-profile.yml` for each delivered build. Before signing, every job of `azerrothmulti-android.yml` (`tests=all`, the installed APK on Android) must have passed on that package. Do not publish releases. Server builds happen on the device from pinned, hashed sources; CI builds are comparisons only. Owner decision (2026-12-16): for a server repository the owner controls (From the Ashes, `Russianranger/fta_server_android`), a profile may pin a commit that already carries its adaptations or apply patches from this repository; either way the commit is exact and the patches are recorded. Other server repositories stay patches-only. The stock client's published corresponding source carries copies of `tools/fetch_sources.py` and the other `tools/stock_renderer_provider.py` HELPERS: leave them byte-identical, or packaging fails its reproduction check on every branch.

## Non-custom branch

Default content profile is `stock-3.3.5a`; package `io.github.russianranger.esteria.stock`. Preserve `main`, `android/client-server`, custom branches and existing releases. Custom MPQs/catalogues/races/HD/Retail/Forever content are not stock acceptance gates. Keep Blizzard patch archives and signed stock UI checks. Work from the selected exact client/server pins; do not substitute x86 Wow.exe. Never promote component fixtures to world-entry evidence.
