# Current stock handoff

## multi-profile branch: client folders linked in place

**Esteria client port.** wowdecomp_esteria branch `android/esteria` (the owner granted push access) replays the 31 Android commits onto `Esteria` `dc9d0a5`, plus the fixes the newer Esteria sources needed. At `32a2b2e`, [run 46090774962](https://github.com/Russianranger/wowdecomp_esteria/actions/runs/46090774962) builds x64 and ARM64 and passes the native Linux ARM64 Wine qualification with this repository's harness at `0146ca89`: codec, Vulkan fixtures with engine-frame readback, client entry, offline boundaries, loopback, Grunt and FMOD PCM. This is runner evidence only, with no Android or Thor run and no server. The app still uses `non-custom` `c05a3af`; the custom profile is not started. Details: [MULTI-PROFILE.md](MULTI-PROFILE.md#custom-profile-the-synced-server-and-client).

**Custom-profile evaluation of the synced EsteriaWoW `ccb64f09` and wowdecomp `Esteria` `dc9d0a5`.** Both are custom-profile work: a paired client/server protocol (45 new opcodes) and about 30 new tables that the core needs at startup. The stock profile keeps its current pins. A custom profile needs the Android client port moved onto `Esteria`, a rebuilt server, an Esteria SQL policy and a layered map pack. Findings and order: [MULTI-PROFILE.md](MULTI-PROFILE.md#custom-profile-the-synced-server-and-client). Nothing is built yet.

**Owner Thor report on the persistent-key v30 (`562e085`), and startup speed work.** The owner started a session from the linked SD-card client, created a character and found the client fine, but the server start slow. Support bundle `f44716fa…` (speed Fast): 522 s to the client. Of that, 345 s was the first-start world-data integrity index (a 7.3 GB re-read), 52.5 s mod-playerbots' destination cache, about 41 s the server helper's checks, and about 50 s paced provider checks and the database start. The owner wants under 60 s, and under 150 s on a first start, and asked not to regenerate map data every time.

Changes on `multi-profile` (versionCode 31, details in [MULTI-PROFILE.md](MULTI-PROFILE.md#startup-speed)):

- the world server launches with `AC_AI_PLAYERBOT_RANDOM_BOT_MAPS=65535`, a launch default that owner server settings can override, so the destination cache for the disabled random bots builds empty;
- the app-side checks at Start read up to 512 MiB/s, still under the memory-pressure policy;
- the database starts before the shader and client checks, and the display starts while the servers do;
- a full preparation seals the private integrity index, so the first start admits world data by stat comparison.

Host: the session-process, settings-policy, configuration, cache-admission and playerbots Python tests pass, as do the core `ServerConfigTests`. CI at `522e112`: [package run 46078711708](https://github.com/Russianranger/esteria_android/actions/runs/46078711708) (all four jobs) and the [launcher and host checks](https://github.com/Russianranger/esteria_android/actions/runs/46078711655) pass. [Signing run 46081309480](https://github.com/Russianranger/esteria_android/actions/runs/46081309480) produced artifact `signed-multi-profile-test-arm64-522e112…` (id 15236993288): APK SHA-256 `2b70d4c7…3251`, versionCode 31, persistent stock certificate `5e6921a0…d9fa`, receipt with the persistent identity and v29 continuity verified and the contents unchanged by signing. It installs over the v30 test build. Nothing was published. The Thor has not run this build. The estimate is about 75 s to a ready server; reaching 60 s needs the server-helper changes listed in MULTI-PROFILE.md. Prepared world data is already kept across same-key updates. Reuse across server revisions, and import of PC-prepared data, are not built.

**Owner Thor report on the fresh-install v30 (`f21e9bd`).** The SD-card link and the full preparation worked from the linked folder: about 3.6 h, with world data and shaders built from the card. Two starts failed.

- **First start.** The servers reached readiness, then the client launch failed with `Invalid process specification`. With one PRoot bind per linked file, the game's argv passed the 128-argument cap that `OwnedProcess`, the JNI bridge and the native owner each enforce.
- **Second start.** About 29 s into world-server startup, before the client, Android recorded a foreground `LOW_MEMORY` kill. About 10 GB had been available shortly before. Memory was sampled only after the client started, so the bundle cannot show which process grew.

**Fixes.**

- The game process now binds the linked `Data` and `Fonts` folders, and any root `Esteria*.bin`, whole (`ProotLaunch.linkedLaunchMounts`). Its launch view still links only selected files.
- Helpers keep their exact binds.
- The argument cap is 1,280 in all three layers, with a total-size bound.
- A separate sampler records memory every 3 s from database start until the client is running, written as `stage=startup` in the live record. A kill before the client starts therefore shows up as `game.interruptedSession.memory`.

Host: all 32 core test mains pass, including the new regression in `linkedClientTest`, which needs more than 128 arguments for exact binds and fewer than 40 for the game. The native owner tests pass on x86-64. The Thor has not yet run the fix.

**Fixed build signed with the persistent identity, at the owner's choice.** [Package run 45934089572](https://github.com/Russianranger/esteria_android/actions/runs/45934089572) at `562e085` passes all four jobs: package, native ARM64, release lint and the Android 13 ARM64 retained-database job. Its launcher check passed on rerun, after Maven Central throttled the first attempt with HTTP 429. [Signing run 45936148840](https://github.com/Russianranger/esteria_android/actions/runs/45936148840) produced artifact `signed-multi-profile-test-arm64-562e085…` (id 15170736747). Its APK is SHA-256 `90630f06624a3ec7b2a3ea2442036b466f898398c45e8785f4ef3b2cc4e49ee5`, versionCode 30, with the stock certificate `5e6921a0…d9fa`. The receipt records the persistent identity verified, continuity with published v29 `0afe6b03…9f32`, and the contents unchanged by signing. Nothing was published. The one-time-key install must be uninstalled first.

**Owner request.** Read and run the client from an SD card instead of importing it, because the imported copy bloats app storage, while keeping today's import as the fallback. The work is on the `multi-profile` branch; `non-custom` and the published v29 are unchanged.

**Implementation.** **Setup → Link client folder** checks a folder in place after Android grants All files access (Android 11+). Each linked file is read once to record its SHA-256, and nothing is copied or written. The link becomes an ordinary import generation with the usual `complete` and `journal.tsv`, a `linked.tsv` record and empty mount points. Every PRoot reader binds the selected files over those mount points; Java readers use `ImportedClientView`. The stock selection becomes a filtered view, and each start or preparation first checks that the folder is present and unchanged. Removing the card stops linking, preparation or play at a safe point. Client-written folders (`WTF`, `Cache`, `Logs`, `Screenshots`, `Errors`, `realmlist.wtf`) stay out of the link, so Winlator can share the folder. Linking again after a patch reads only the changed files. Storage check and trim now include unused client copies, such as the old import after a link. Design, limits and the owner's test procedure: [MULTI-PROFILE.md](MULTI-PROFILE.md).

**CI at `f21e9bd`.** [Launcher, host tests and lint](https://github.com/Russianranger/esteria_android/actions/runs/45778761593) · [ARM64 package, versionCode 30](https://github.com/Russianranger/esteria_android/actions/runs/45778761620). Both pass, including `linkedClientTest`, debug and release lint, and the retained-database job installing the debug APK on Android 13 ARM64. The verified unsigned release is artifact `unsigned-local-game-profile-release-arm64-f21e9bdab647165e4d0b5fbdecd242b21bba25a3` (id 15097703881, 337,248,756 bytes, retained until 2026-12-26). The persistent key signed nothing and nothing was published. At the owner's request (a from-scratch install, test saves not kept), `.github/workflows/multi-profile-fresh-test-signing.yml` signs those exact verified bytes with a one-time key that is discarded after signing. [Run 45849625225](https://github.com/Russianranger/esteria_android/actions/runs/45849625225) produced artifact `fresh-install-test-signed-arm64-f21e9bdab647165e4d0b5fbdecd242b21bba25a3` (id 15134090633). Its APK is SHA-256 `0673ee5a…7a8a` (versionCode 30, nondebuggable, contents unchanged by signing), with one-time certificate SHA-256 `14ad0ca2…e39f`. The result installs only after uninstalling Esteria, and cannot update or be updated by the published identity. No linked folder has been read on an Android device, and no preparation or play from one has run.

## Stock v29 memory telemetry after a low-memory kill

**Owner v28 report.** The v28 game closed to the Android home screen while entering the world. The support ZIP contains no client or server error, and the server had reached readiness normally. Android's process-exit record for that moment is `LOW_MEMORY` at foreground importance, about 28 s after the client started. Android's low-memory killer stopped the app, and with it every process the app started.

The app's reading at client start shows 5.0 GB of memory available. Before the v27 session, which played for 411 s, it was 6.0 GB, and before v26 it was 7.0 GB. No v28 change runs during play apart from the GPU clock reads. The likeliest cause is therefore the memory that entering the world adds on top of the server stack and other apps. The bundle cannot show which process grew, because readings were stored only at a clean stop.

**Memory telemetry.** Each sample now records:

- memory available and swap;
- Android memory pressure (PSI), where readable;
- KGSL GPU page allocation;
- for each process role: resident memory (anonymous plus shared), swap and KGSL GPU memory.

Samples run every 3 s for the first two minutes after the client starts, then every 10 s. After every sample the memory readings are written synchronously to app storage. A session that ends without cleanup appears in the next support bundle as `game.interruptedSession.memory`, with the time of its last sample. A clean stop appears as `game.lastSession.memory`.

**CI at `a21e50e`.** [Launcher, host tests and lint](https://github.com/Russianranger/esteria_android/actions/runs/42902812675) · [Android 13 installer and APK update](https://github.com/Russianranger/esteria_android/actions/runs/42902812636) · [Android 13 Surface, AudioTrack and IME](https://github.com/Russianranger/esteria_android/actions/runs/42902812613) · [Native installation finish](https://github.com/Russianranger/esteria_android/actions/runs/42902812561) · [Native extractor](https://github.com/Russianranger/esteria_android/actions/runs/42902812594) · [ARM64 package, versionCode 29](https://github.com/Russianranger/esteria_android/actions/runs/42902812949). The host checks cover the memory readings on procfs/sysfs-shaped trees and the faster early sampling. The verified unsigned release is artifact `unsigned-local-game-profile-release-arm64-a21e50ea825ff2e8a10b59c99db585b33f476ab0` (id 13804367125, 337,231,864 bytes, retained until 2026-12-10). The owner confirms Lumenveil was off and only Firefox was open during the v28 attempt. No run executes the client on the Thor.

**Publication.** After the owner approved, [run 42915066871](https://github.com/Russianranger/esteria_android/actions/runs/42915066871) built `352e04d`, signed it with the persistent key and published the additive prerelease [non-custom-v0.1.0-non-custom.29](https://github.com/Russianranger/esteria_android/releases/tag/non-custom-v0.1.0-non-custom.29). The APK is 337,227,443 bytes with SHA-256 `0afe6b033e775c95433e6622c4ae1c9845cb45e974642f23b0352a5f833b9f32`, and versionCode 29. Its signing receipt continues from the published v28 APK. All five assets were downloaded anonymously and match `SHA256SUMS`. An independent host parse found v2 and v3 certificates equal to the pinned certificate, and a non-debuggable manifest with versionCode 29. `app/stock-signing.lock.json` now names v29 as last published. [Read-back](runtime/evidence/non-custom-v29-public-apk-readback.json). Pending physical checks: the v29 procedure in [NON-CUSTOM-TESTING.md](NON-CUSTOM-TESTING.md).

## Historical stock v28 server settings and GPU clock telemetry

**Owner v27 measurements.** The owner's v27 support ZIP covers 411 s at the 60 FPS cap with Lumenveil off, and the owner reports a steady 60 FPS. The PRoot tracers fell from 126.5% to 24.8% of one core, and the wineserver from 14.8% to 5.7%. The hottest readable zone was a CPU zone at 63.7 °C, against `socd` at 73.0 °C in v26. Each changed frame took 6.5 ms to capture and 1.7 ms to post, and the median interval between posted frames was 19 ms. The GPU averaged 45% busy at a fixed 401 MHz. [Measurements, Lumenveil analysis and plan](PERFORMANCE-PLAN.md).

**Server settings.** The launcher's **Play → Server settings** opens `worldserver.conf` and every module configuration in the prepared world, including Playerbots:

- **Browsing:** settings are grouped by the files' own sections, with their documented help, a search, a **Changed only** filter and an **All files** view. Each setting has a typed editor: a switch, the listed choices, a number field or a text field.
- **Saving:** choices are saved in app storage (`state/server-settings/world-settings.tsv`) and apply at the next start. The verified configuration generation stays byte-for-byte unchanged. Each session carries the choices in `world-overrides.json`, and the helper passes them to the worldserver as AzerothCore `AC_*` environment overrides, which the pinned `ConfigMgr` reads before the file value.
- **Validation:** the helper accepts only keys defined in the active generation's files and enforces [the reviewed policy](config/world-config-policy.json) again. It reports accepted and refused names, never values, in its `WORLD_SETTINGS` log line and the counts in `ready.json`.
- **Locked keys:** keys Esteria manages are shown but locked, with their values hidden. They are the database, paths, network, logging, console/RA/SOAP, update switches and the stock profile's module switches.
- **Precedence:** an owner value wins over Esteria's lighter tick (`MinWorldUpdateTime` 20, `MapUpdateInterval` 50), which the screen shows as the default.
- **Support:** the bundle records `server.settings.nextStart`.

**Playerbots.** mod-playerbots is compiled and loads (v27 worldserver log). The sealed profile allows your own characters as bots (`AllowAccountBots` 1, `MaxAddedBots` 4). Random bots, class-account bots and the bot command port are off. The settings screen can raise the bot counts and marks them as able to raise heat. Random bots have not been run on the Thor.

**Telemetry.** The thermal facts now include the KGSL clock cap (`gpu.capMinMHz`/`capMaxMHz`), the floor, the governor and the frequency steps. The client's `lumenveil` switch from `Config.wtf` is reported with the graphics settings.

**CI at `199877a`.** [Launcher, host tests and lint](https://github.com/Russianranger/esteria_android/actions/runs/42746277165) · [Android 13 installer and APK update](https://github.com/Russianranger/esteria_android/actions/runs/42746277372) · [Android 13 PRoot and glibc probe](https://github.com/Russianranger/esteria_android/actions/runs/42746352835) · [Android 13 Surface, AudioTrack and IME](https://github.com/Russianranger/esteria_android/actions/runs/42746277132) · [Native installation finish](https://github.com/Russianranger/esteria_android/actions/runs/42746277161) · [Native extractor](https://github.com/Russianranger/esteria_android/actions/runs/42746277321) · [Tooling](https://github.com/Russianranger/esteria_android/actions/runs/42746277125) · [ARM64 package, versionCode 28](https://github.com/Russianranger/esteria_android/actions/runs/42746277412). The installer run installs the session helpers with the new policy and override module. The core checks include the settings parser, policy and store tests. The verified unsigned release is artifact `unsigned-local-game-profile-release-arm64-199877ad33f17ed90589240ee5d3eecc5573646d` (id 13732346260, 337,228,928 bytes, retained until 2026-12-10). No CI run starts the worldserver with owner settings, executes the client on the Thor or measures temperature.

**Publication.** After the owner approved, [run 42752379786](https://github.com/Russianranger/esteria_android/actions/runs/42752379786) built `0beae3f`, signed it with the persistent key and published the additive prerelease [non-custom-v0.1.0-non-custom.28](https://github.com/Russianranger/esteria_android/releases/tag/non-custom-v0.1.0-non-custom.28). The APK is 337,223,347 bytes with SHA-256 `561700f9b8900ab64e78cf9c32375be6aad2fb3bad06c370f463398d53f96013`, and versionCode 28. Its signing receipt continues from the published v27 APK. All five assets were downloaded anonymously and match `SHA256SUMS`. An independent host parse found v2 and v3 certificates equal to the pinned certificate, and a non-debuggable manifest with versionCode 28. The APK carries `server-session/world-config-policy.json` and `world_config_overrides.py`. `app/stock-signing.lock.json` now names v28 as last published. [Read-back](runtime/evidence/non-custom-v28-public-apk-readback.json). Pending physical checks: the v28 procedure in [NON-CUSTOM-TESTING.md](NON-CUSTOM-TESTING.md).

## Historical stock v27 PRoot acceleration and frame pipelining

**Owner v26 measurements.** The owner's v26 support ZIP covers 128 s of play at the 60 FPS cap. The PRoot tracers used 126.5% of one core on average, more than any other role. The Wine client used 61.8%, the worldserver 54.2%, the frame helper 33.8% and Xtigervnc 24.7%. The Adreno 740 averaged 10% busy. The hottest readable zones were `socd` at 73.0 °C and CPU zones at up to 70.0 °C. Android did not apply the requested sustained performance mode. The app posted 26.1 changed frames per second. Each frame took 14.7 ms to capture and 8.3 ms to post, and the two steps ran one after the other. [Measurements and plan](PERFORMANCE-PLAN.md).

**PRoot seccomp acceleration.** Every earlier build set `PROOT_NO_SECCOMP=1`, so PRoot stopped every guest system call. V27 lets PRoot install its seccomp filter for every PRoot process it starts, including setup and repair. With the filter, only the path, socket, process and SysV IPC calls that PRoot rewrites stop in the tracer, while futex waits, reads, writes, polls, sleeps and memory mappings run directly. PRoot falls back to full tracing by itself if the kernel refuses the filter. With `TRASC_PROOT_REPORT=1`, the pinned PRoot prints `TRASC PRoot: seccomp acceleration observed` to each component's stderr log when the filter is active. The launcher's **PRoot acceleration** setting defaults to on and applies at the next start. **Off** restores the v26 full tracing. The support bundle records the selection as `runtime.prootSeccompAcceleration.nextStart`. The Android 13 emulator probe now runs 13 guest launches. It compares accelerated and full-tracing output, requires the marker only in accelerated mode, and repeats forced and graceful ownership cleanup with acceleration on.

**Frame request pipelining.** At 30 and 60 FPS, Android sends the next frame request as soon as a changed frame's pixels have arrived, before it posts that frame. The guest helper captures the next frame while Android posts. The pinned protocol, guest helper and Wine cohort are unchanged. The helper still paces captures to 30 or 60 per second. An unchanged frame returns to Android-side pacing and idle backoff. At 24 FPS Android paces every request as before. The host probe checks the order of request and post and rejects duplicate requests, unknown flags and pipelining after unchanged or truncated replies. At 60 FPS, more delivered frames also mean more capture work, so heat comparisons use 30 FPS.

**Esync and zero-copy.** The pinned Wine 10.13 ARM64EC source has no esync, fsync or ntsync backend, so a setting alone cannot enable esync. fsync and ntsync also need newer kernels than Snapdragon 8 Gen 2 devices ship. The support bundle now records `device.kernelRelease`. The zero-copy design is in [PERFORMANCE-PLAN.md](PERFORMANCE-PLAN.md): the app allocates `AHardwareBuffer`s, Turnip renders into the imported dma-bufs through a guest Vulkan layer, and the buffers are presented with `ASurfaceTransaction`. It starts with a device probe and needs a new guest-bridge cohort. The same plan covers the esync port and running the server natively outside PRoot.

**CI at `d2a3e08`.** [Launcher, host tests and lint](https://github.com/Russianranger/esteria_android/actions/runs/42719426817) · [Android 13 PRoot and glibc probe](https://github.com/Russianranger/esteria_android/actions/runs/42719560804) · [Android 13 Surface, AudioTrack and IME](https://github.com/Russianranger/esteria_android/actions/runs/42719426776) · [Android 13 installer and APK update](https://github.com/Russianranger/esteria_android/actions/runs/42719426808) · [Native installation finish](https://github.com/Russianranger/esteria_android/actions/runs/42719427415) · [Native extractor](https://github.com/Russianranger/esteria_android/actions/runs/42719426730) · [Tooling](https://github.com/Russianranger/esteria_android/actions/runs/42719426753) · [ARM64 package, versionCode 27](https://github.com/Russianranger/esteria_android/actions/runs/42719427122). The PRoot probe ran on an x86_64 Android 13 emulator. It observed the seccomp marker in all 5 accelerated launches, matched the full-tracing output, and left no survivors after forced or graceful ownership cleanup. Accelerated cleanup observation took 806 ms. The package run's verified unsigned release is artifact `unsigned-local-game-profile-release-arm64-d2a3e08bcd57014e845578fba978f540cb40f83e` (id 13721150706, 337,206,467 bytes, retained until 2026-12-09). Every push-triggered run started and passed. No run executes the client on the Thor, uses its ARM64 kernel or measures temperature.

**Publication.** After the owner approved, [run 42723804785](https://github.com/Russianranger/esteria_android/actions/runs/42723804785) built `54b995d`, signed it with the persistent key and published the additive prerelease [non-custom-v0.1.0-non-custom.27](https://github.com/Russianranger/esteria_android/releases/tag/non-custom-v0.1.0-non-custom.27). The APK is 337,198,586 bytes with SHA-256 `5e5302bc5276a47ed44c05c661c31bb825a46e331385f92efbf71f9f119ad5b4`, and versionCode 27. Its signing receipt continues from the published v26 APK. All five release assets were downloaded anonymously and match `SHA256SUMS`. An independent host parse found APK Signature Scheme v2 and v3 certificates equal to the pinned certificate, and a non-debuggable manifest for `io.github.russianranger.esteria.stock` with versionCode 27. `app/stock-signing.lock.json` now names v27 as last published. [Read-back](runtime/evidence/non-custom-v27-public-apk-readback.json). Pending physical checks: the v27 procedure in [NON-CUSTOM-TESTING.md](NON-CUSTOM-TESTING.md), at 60 and 30 FPS, with the sensor label.

## Historical stock v26 thermal update for the working Thor installation

**Owner v25 heat baseline.** The owner's v25 support ZIP from the AYN Thor (Android 13) covers 170 s of play at the 30 FPS cap. Battery temperature rose from 25.0 to 27.0 °C and Android's thermal status stayed at 0 (none), so the owner's reading above 65 °C comes from an SoC sensor the v25 bundle did not record. The world loop ran every 1 ms (`Update time diff: 1ms`). During play the auth/world wrapper used 48.8 CPU-seconds (about 29% of one core) and the database wrapper 22.5 (about 13%). The frame helper spent 10.4 ms capturing each changed frame and Android 3.6 ms posting it; 4,188 frames (15.4 GB of pixels) were posted at 24.6 per second against the 30 FPS cap. The target is below 65 °C on that sensor.

**Server tick.** The worldserver now starts with `AC_MIN_WORLD_UPDATE_TIME=20` and `AC_MAP_UPDATE_INTERVAL=50` instead of the pinned 1 ms and 10 ms defaults. A host test ports the pinned `IniKeyToEnvVarKey` algorithm and checks it against the two names the v25 worldserver already read on device. As in v25, the saved configuration and its generation are unchanged, so no configuration fallback runs. TrinityCore 3.3.5 shipped 50 ms and 100 ms.

**Display pacing and sustained clocks.** The game surface requests its frame cap with `Surface.setFrameRate(cap, FIXED_SOURCE)`. The game window prefers the slowest display mode at the current resolution that is a whole multiple of the cap and never above the current mode, for example 60 Hz for 30 FPS on a 120 Hz panel. While the game is shown, the window also requests Android's sustained performance mode when supported. The gear menu has a **Sustained performance** toggle that applies immediately and defaults to on. Leaving the game clears both requests. Android treats both as requests; the bundle records the observed refresh rate.

**Thermal telemetry.** Sampling runs every 10 s instead of 30 s. A separate `game.lastSession.thermal` field records thermal headroom, observed display refresh, CPU policy frequencies and caps, Adreno busy, clock and temperature, the hottest readable thermal zones, and per-role CPU for every process the app can see, including PRoot tracers, Wine, Xtigervnc, the frame helper, worldserver and MySQL. It also records the display and sustained-mode requests and allowlisted graphics settings that the client saved to `Config.wtf`. Sources Android denies are reported as unavailable and not retried. No PIDs, process names, arguments or paths are exported. The existing observations field is unchanged.

**Frame helper copies.** Clang already vectorizes the Android-side swizzle (8 pixels per iteration), so v26 does not change it. The guest helper change that removes two full-frame copies is prepared as `patches/guest-bridges/0001-x11-frame-fewer-copies.patch` and is not applied. The helper is part of the published Wine cohort, and the APK build rejects a changed pinned source without a new cohort. On a host Xvfb, the patched helper produced identical wire output and used 26% less CPU for changed frames and 20% less for static frames. [Host evidence](runtime/evidence/non-custom-v26-frame-helper-copies.json) · [Adoption steps](patches/guest-bridges/README.md).

**CI at `d1035d7`.** [Launcher, host tests and lint](https://github.com/Russianranger/esteria_android/actions/runs/42674411498) · [Android 13 Surface, AudioTrack and IME](https://github.com/Russianranger/esteria_android/actions/runs/42674672800) · [Android 13 installer and APK update](https://github.com/Russianranger/esteria_android/actions/runs/42674678592) · [Native installation finish](https://github.com/Russianranger/esteria_android/actions/runs/42675113095) · [Tooling](https://github.com/Russianranger/esteria_android/actions/runs/42672843620) · [ARM64 package, versionCode 26](https://github.com/Russianranger/esteria_android/actions/runs/42674687342). The package run's verified unsigned release is artifact `unsigned-local-game-profile-release-arm64-d1035d7682279ceb162e52d0262ad1c6e0970c70` (id 13700077808, 337,205,751 bytes, retained until 2026-12-09). The first push-triggered attempts of five workflows failed before creating any job, and one native-installation attempt failed during an artifact download; fresh dispatches of the same commit passed. None of these runs executes the client on Thor or measures temperature.

**Publication.** The owner added the persistent key as repository Actions secrets. [Run 42706297103](https://github.com/Russianranger/esteria_android/actions/runs/42706297103) built `2824109`, signed it with that key and published the additive prerelease [non-custom-v0.1.0-non-custom.26](https://github.com/Russianranger/esteria_android/releases/tag/non-custom-v0.1.0-non-custom.26). The APK is 337,198,586 bytes, SHA-256 `d2261b7d3a230ddaf92725bcfbafb30fe12e5587bbf277eb7f0bc1ee050e8cf5`, versionCode 26, and its signing receipt continues from the published v25 APK. Every release asset was read back anonymously, and both signature-scheme certificates match the pinned certificate. `app/stock-signing.lock.json` now names v26 as last published. [Read-back](runtime/evidence/non-custom-v26-public-apk-readback.json). Pending physical checks: the v26 heat procedure in [NON-CUSTOM-TESTING.md](NON-CUSTOM-TESTING.md), with the sensor label of the reading being compared.

## Historical stock v25 for the working Thor installation

Install the signed v25 APK over the existing Esteria Stock app. Open **Play → Start local game** and select the existing character. The verified update uses package `io.github.russianranger.esteria.stock`, versionCode 25 and the original certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`. APK SHA-256 is `cf467b6293a4ca76a95ed86011132fdbb69bdba6e700d5a36d2b428249d75284`. [Download v25](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.25/Esteria-Stock-3.3.5a-arm64.apk) · [Device steps](NON-CUSTOM-TESTING.md) · [Public readback](runtime/evidence/non-custom-v25-public-apk-readback.json).

The owner's v23 support ZIP records 309 seconds to owned server readiness and 336 seconds to client launch on a retained start. The prepared world and shaders were reused. Playerbot initialization accounted for 49.147 seconds of the 64-second native world initialization. The owner reported working gameplay and the session stopped cleanly. This report has no in-game temperature or delivered FPS measurements.

V25 verifies a matching retained configuration and its four schemas in one pass. The existing activation fallback handles a changed configuration. On the same native ARM64 database with the current connection reader, the old algorithm took 3.398 s on average across two passes and used 112 SQL queries. V25 took 1.775 s and used 72. The live ownership probe also combines four SQL requests into one. A healthy session stops polling the startup JSON after readiness. Native playerbot INFO, errors and account-bot behavior stay enabled. Turning off the per-item debug log eliminated 12,680 flushes in a 12,640-item source fixture. The packaged ARM64 worldserver accepted the override. [Native SQL gate](https://github.com/Russianranger/esteria_android/actions/runs/42565375877) · [Logging experiment](runtime/evidence/non-custom-v25-world-logging.json).

At the default 30 FPS cap and 1280×720, three five-second host comparisons of a static frame reduced median readbacks from 151 to 85 and capture-helper CPU time from 97.3 to 59.6 ms. A 30 Hz animation delivered 151 changed frames with each version. Input or a changed frame restores the selected capture cadence. Android schedules camera callbacks while the look stick is deflected. Support reports count idle readbacks and record the current Vulkan adapter when the engine emits a usable selection. [Frame comparison](runtime/evidence/non-custom-v25-idle-readback.json).

The producer is `c530de5f2c7d5512a1bf934095c5dcd34bdba1f1`. All eight provider archives and four native libraries matched public v24. On offline Android 13 ARM64, the signed v24-to-v25 replacement retained the package UID, database slot, UUID and account. The measured reopen and cleanup phase took 3.749 s. The launcher exported a 6-entry support ZIP after SQL cleanup with synthetic client/world log markers. The pending physical checks are v25 startup, a ten-minute 30 FPS session at the original resolution, and three clean offline starts with the owner's existing character, quest and position. [Signed replacement gate](https://github.com/Russianranger/esteria_android/actions/runs/42567907697) · [Qualification](runtime/evidence/non-custom-v25-qualified-update.json) · [Publication](https://github.com/Russianranger/esteria_android/actions/runs/42569891365).

## Historical stock v24 handoff

Install the [signed v24 APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.24/Esteria-Stock-3.3.5a-arm64.apk) over Esteria Stock, then choose **Play → Start local game** with the existing character. Keep enUS, Balanced, the display resolution and the prepared data. The original stock package is `io.github.russianranger.esteria.stock`, version `0.1.0-non-custom.24`, code 24. APK SHA-256 `e180d1a9014540139cf0942d21fec5a3c05fec63ddedfa25503882fbb3bb0768`. The stock certificate SHA-256 is `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`. [Public readback](runtime/evidence/non-custom-v24-public-apk-readback.json).

**Physical baseline.** The owner created a character, accepted a quest, defeated an enemy and logged out on an earlier installation of unspecified version. The subsequent Thor support ZIP identifies v23 and the owner reported that everything seemed to work. Its latest retained Start reused the existing installation with zero extraction, compilation, client copying or runtime downloads. Owned auth/world readiness arrived at 309 s and the client process started at 336 s. Worldserver reported 49.147 s in playerbot initialization out of its reported 64 s world initialization. Acknowledged client exit and clean shutdown preceded a readable 30-entry post-game export. The battery/GPU temperature and delivered FPS during play were unmeasured. [Sanitized Thor record](runtime/evidence/non-custom-v23-thor-retained-start-export.json).

**Startup.** The v24 producer is `277e2ba365e79ce53dad3891556417231eabc81c`. Within-call reuse removes an estimated 627,366,829 duplicate bytes across the healthy retained startup path, based on measured reads from the v23 provider payloads. Cross-owner, mount, receipt, tamper and filesystem checks still run. The existing realm and account now share a verification under the configuration and SQL locks. On the same offline native ARM64 four-schema database, the two old checks took 3.498 s and 157 queries together, compared with 1.743 s and 90 queries for the combined check. Restart, private receipts and clean shutdown passed. The enabled account-bot behavior and native server programs are unchanged. [Provider read measurement](runtime/evidence/non-custom-v24-retained-provider-admission.json) · [Native SQL qualification](https://github.com/Russianranger/esteria_android/actions/runs/42550299116).

**Signed installation check.** On a disposable offline Android 13 ARM64 device, public v23 and signed v24 retained the same package UID, active slot, database UUID and account. V24 reopened SQL in 3.984 s. A completed provider lookup had a three-sample median of 261.50 ms on v23 and 190.02 ms on v24. The separate byte-counted lookup read 277,916,043 and 185,277,362 bytes respectively. The visible launcher and Android DocumentsUI saved a 4,514-byte, 6-entry ZIP with 0 omitted facts from a cleanly stopped SQL session and synthetic client, world and cleanup markers. [Signed Android evidence](runtime/evidence/non-custom-v24-qualified-update.json).

**Interface and diagnostics.** V24 delivers an IME request after surface reattachment, restores controls on system dismissal, and maps touches to the endpoint pixels of a scaled game viewport. The real IME and widget passed on Android 13 x86_64 at `e913694`, with identical input and presentation sources in the v24 producer. The 24 FPS setting avoids excess readback at the original resolution. The post-stop bundle retains bounded presentation statistics, first/last/peak battery temperature where exposed, Android thermal severity and visible-wrapper process samples. The exporter caps log bytes after redaction, which fixes the 65,554-byte worldserver tail found in v23. The final package preserves reconstructed client `c05a3af9be6c204c40d65d0e3eb6ccc2442012b6`, prepared-data revision `471ee42faadf4a97a1d0a86989cf1452621f2dc5` and server `f35f04d01689f034778e3474b3c820092f51e461`. [Android IME](https://github.com/Russianranger/esteria_android/actions/runs/42549087605) · [Frame cadence](runtime/evidence/non-custom-v24-frame-cadence.json) · [Update, timing and export evidence](runtime/evidence/non-custom-v24-qualified-update.json).

**Next Thor check.** Time a normal v24 Start, compare the server-ready and client-started timestamps to v23, exercise the keyboard/gear and test the same scene at 30 FPS. Export after normal logout and clean stop. Then cold-open the same character offline three times and verify the saved quest and position. [Device steps](NON-CUSTOM-TESTING.md) · [Signed Android 13 replacement](https://github.com/Russianranger/esteria_android/actions/runs/42552996124) · [Publication](https://github.com/Russianranger/esteria_android/actions/runs/42554247702).

## Historical signed v23 launcher and fullscreen handoff

Install [Esteria Stock v23](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.23/Esteria-Stock-3.3.5a-arm64.apk) over the working installation and choose **Play → Start local game**. The working Thor installation needs no named repair. The owner has created a character, accepted a quest, defeated an enemy and logged out on the prior installation. Its support export failed with `IOException: Support bundle entry limit exceeded`. The screenshot supplies neither a version readback nor a measured temperature.

The launcher opens on Play with an original Mulgore landscape and bundled Cinzel type. Setup holds the import and preparation controls. Tools holds repair, storage and support. The game uses the full aspect-correct viewport. Tap the gear or use Android Back for settings. Dragging the gear stores its screen-relative position. Right-stick sensitivity applies immediately. The Vulkan client defaults to 30 FPS with 24 and 60 available for the next start. Resolution and prepared data identities are preserved. [Launcher screenshot](runtime/evidence/non-custom-v23-launcher.webp).

Android `0c712cd9d52e54be0b329925ed72943138cf23d5`, reconstructed client `c05a3af9be6c204c40d65d0e3eb6ccc2442012b6`, prepared-data revision `471ee42faadf4a97a1d0a86989cf1452621f2dc5`, server `f35f04d01689f034778e3474b3c820092f51e461`. Package `io.github.russianranger.esteria.stock`, versionCode 23. APK SHA-256 `fc0e04d96eb51766cdfb7dc576cdbe9d4149e9a5c0228d4eb8e0ac4670c75ff5`, original stock certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`. All 123 existing APK assets and 4 native libraries match v22, including its eight provider archives. [Package and ARM64 interface qualification](https://github.com/Russianranger/esteria_android/actions/runs/42517789979) · [Native SQL](https://github.com/Russianranger/esteria_android/actions/runs/42517789981).

The signed Android 13 ARM64 replacement gate installed v22 on a disposable offline realm, promoted its database, installed v23 in place and reopened the same slot, UUID and account. The signed launcher exported a 3,526-byte ZIP through Android DocumentsUI. The v23 process reopened the database in 4.058 seconds. The two old count guards reproduced independently on the host. The updated exporter retained all 33 possible concrete log roles and reported omitted metadata within the original byte budget. [Signed update and export](https://github.com/Russianranger/esteria_android/actions/runs/42519575216) · [Sanitized results](runtime/evidence/non-custom-v23-fullscreen-export.json) · [Publication](https://github.com/Russianranger/esteria_android/actions/runs/42521156615) · [Public readback](runtime/evidence/non-custom-v23-public-apk-readback.json).

The remaining physical checks are v23 fullscreen and gear operation, actual Thor temperatures at the selected frame limit, and three cold offline launches retaining the same saved character. [Device instructions](NON-CUSTOM-TESTING.md). Previous results follow.

### Previous signed release and evidence


**Esteria Stock v22 is published.** Install the signed update over v21, keep the existing ChromieCraft import, enUS and Balanced, and run **Repair local component → Database setup** once. After four-schema completion and a clean stop, choose **Start local game**. [APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.22/Esteria-Stock-3.3.5a-arm64.apk) · [Device instructions](NON-CUSTOM-TESTING.md).

On the physical Thor, signed v21 reused world data at 32 s and shaders at 52 s. MySQL started, the core SQL helper launched at 113 s, and the launcher observed 20 schema file completions. The last observed file was `creature_loot_template.sql` at 205 s. At 208 s the helper cleanup exception replaced the initiating error. Both abandoned slots have a clean MySQL stop receipt. Their contents remain private. The v21 export cannot identify the original exception. [Thor evidence](runtime/evidence/non-custom-v21-thor-schema-interruption.json).

V22 treats a missing, unreadable or malformed progress sample as an observation. Service ownership, cancellation, the installation deadline, source-bound result verification, four schemas and clean engine stop still govern promotion. An error that interrupts setup remains available alongside any cleanup failure. Support shows the retained UUID-bound journal phase, completed file count and pending flag. An interrupted slot remains abandoned and a completed active database is selected for reuse. [Implementation and native evidence](runtime/evidence/non-custom-v22-schema-observation.json).

On offline Android 13 ARM64, the public v21 APK reproduced the cleanup masking after a deliberate interruption during schema SQL. Android installed v22 in place under UID 10077. The same interruption preserved its original error. A separate repair observed four invalid progress samples, retained both failed slots and promoted slot `73b8e6d3d12042bf`. The next process reopened UUID `7d142b38-db9c-11f1-b438-d339a692eae0` and the same account in 3.851 s. The debug named repair also passed three cold SQL reopens. [Native signed update](https://github.com/Russianranger/esteria_android/actions/runs/42506258924/job/128810203620) · [Package and named repair](https://github.com/Russianranger/esteria_android/actions/runs/42504462662) · [Native Linux SQL](https://github.com/Russianranger/esteria_android/actions/runs/42504462595).

Branch `non-custom`, Android producer `7084421f2faaf6ebe5f4ccc44fe8c5c5f91d99bc`. The reconstructed Windows ARM64 client is `c05a3af9be6c204c40d65d0e3eb6ccc2442012b6`, prepared-data revision `471ee42faadf4a97a1d0a86989cf1452621f2dc5`, server `f35f04d01689f034778e3474b3c820092f51e461` with seven integration patches, and Eluna `58d7652138887783228b9727bd1fa4e08f00342b`. All eight provider archives, 123 APK asset entries and four native libraries matched v21. Package `io.github.russianranger.esteria.stock`, version code 22, APK SHA-256 `15f9241a643a37c7786723631cf9ef315ba657df933bc2d96c58a23207d6042b`, stock certificate SHA-256 `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`. [Anonymous readback](runtime/evidence/non-custom-v22-public-apk-readback.json) · [Publication](https://github.com/Russianranger/esteria_android/actions/runs/42507383308).

The original stock signing backup is `Esteria-Android-private-signing-backup.zip` in the owner's saved files (reference `libfile_64427ea40a948191bacdf375aeb2ada6`). Recover it privately and verify its certificate against `app/stock-signing.lock.json`. The local signer accepts two distinct owner-only password files outside the checkout. Use the exact last published stock APK and export a fresh recipe for each candidate. For v22 the backup signed the fixed APK over the exact public v21 baseline, the public recipe reproduced its bytes, the SDK verified v2/v3 and all six public assets were downloaded and verified. [Procedure](BUILDING.md) · [Release readback](runtime/evidence/non-custom-v22-public-apk-readback.json).

The independent full-data Linux ARM64 run completed successfully on November 8. The official 17,674,749,792-byte ZIP passed verification and the production build-12340 importer completed in 5,708.34 seconds. Offline generation completed 22,246 files and 7,303,166,933 bytes in 8,197.91 seconds, including maps, DBCs, cameras, assembled VMaps, MMaps and final navigation verification. Production data binding accepted that exact generation in 1.857 seconds. This run used revision `fa415132eeea2056aa731596a8d847eb47e83181`; current Android work remains on the newer `non-custom` head above. [Sanitized evidence](runtime/evidence/non-custom-full-data-world-listener.json) · [Full-data run](https://github.com/Russianranger/esteria_android/actions/runs/42491096080/job/128763430075).

In the same offline native session, MySQL authenticated at 6.122 seconds, all four schemas verified at 136.348 seconds, genuine build-12340 SRP authentication passed at 136.526 seconds and SQL completion was bound to a clean stop at 149.695 seconds. Authserver exposed its owned listener at 165.897 seconds. Worldserver exposed its owned listener at 166.023 seconds, answered its challenge at 200.073 seconds, reached owned-ready at 200.507 seconds and stopped cleanly at 201.941 seconds. The same database UUID reopened and stopped cleanly at 203.152 seconds.

The full-data run deliberately did not execute the reconstructed graphical client. It establishes complete stock data, MMaps, SQL, auth and a real world listener. It does not establish graphical login, character entry, input, saving or repeated gameplay launches. No implementation failure was observed to fix. The first remaining dependency is a retained-state signed v22 Thor run through **Database setup** and ordinary **Start local game**, followed by Human Warrior entry, controls, clean save/stop and three cold offline relaunches.

In the separate network-isolated QEMU guest, the initial MySQL process reached its 180-second initialization limit. A new disposable attempt observed initialization finish in 291.549 seconds. Reopening that retained instance ran zero initializers and reached authenticated MySQL at 138.942 seconds before entering the core installer. These are TCG measurements. [Separate Linux observation](runtime/evidence/non-custom-v21-linux-world-observation.json).

## Historical v18 handoff

The current public APK and its signer evidence are in [STATUS.md](STATUS.md). On the full stock import, the reconstructed client discarded four archive hash tables after successful short positional reads under Wine. Tracing the original executable recorded five failed WFX opens and the downstream particle crash. On the same import with complete reads, all five WFX opens succeeded and 20 effects registered. The unmodified PE rendered the animated stock front end and closed cleanly. Source fix `c05a3af9be6c204c40d65d0e3eb6ccc2442012b6` retries positive short reads. Test the rebuilt executable on the original failing transport. The installed version and inner exception from the latest physical Thor failure still require its matching support ZIP. [Short read](runtime/evidence/stock-client-positional-mpq-reads-linux-arm64.json) · [Full-source control](runtime/evidence/stock-complete-source-front-end-linux-arm64.json) · [Export procedure](NON-CUSTOM-TESTING.md).

V17 scopes Wine's first-use setup to the stock native client. On offline ARM64 Android, the reconstructed client waited for the optional Wine Mono installer during its first authentication diagnostic. With the stock override it authenticated in 30.776 seconds, compared with 311.698 seconds before. The local database, selected PE, Wine archive, shader recipe and world generation keep their v16 identities. The named **Client runtime** action handles the recognized interrupted Wine prefix under the client work lock. For a new Thor shader failure, export support before retrying and use the instructions for the installed version. [Reproduced Android startup](runtime/evidence/non-custom-v16-native-android-grunt.json) · [Device procedure](NON-CUSTOM-TESTING.md).

For an existing v16 installation with prepared shaders, install signed v18 in place and choose **Start local game**. If the last shader attempt failed, first export its support ZIP, then choose **Repair local component → Shaders** once. Keep the prepared world, import and database. The latest physical ZIP identified ten legacy terrain records on v13. The installed version and inner exception on the subsequently reported Thor failure still need a matching export. [Release identity and test results](STATUS.md).

Installed Android v16 completed strict stock shader preparation, named repair and fresh-owner admission. Signed v17 retained the four-schema database, account and configuration on update. Two launches of the real PE on disconnected Android authenticated through the packaged authserver and cleanly stopped. [Signed update and local authentication](runtime/evidence/non-custom-v17-native-android-grunt.json). Linux ARM64 Wine rendered the stock animated front end with loaded external shaders. The next server boundary is loading complete stock maps and VMaps. The complete private stock import is now available. The selected one-worker world generation sealed maps, DBCs, cameras and VMaps. Coldridge and Northshire passed both terrain and collision checks. Navigation remains resumable under its original generation. The separate full-source shader generation was verified and reopened with zero recompilations. [Full-source shader receipt and comparison](runtime/evidence/stock-complete-source-shaders.json). [Original source and import](runtime/evidence/stock-complete-source-and-import.json) · [Map phase](runtime/evidence/stock-complete-world-maps.json). Keep world entry, clean character saving and three cold offline relaunches open until exercised. [Candidate procedure and support export](NON-CUSTOM-TESTING.md).

## Historical v14 handoff

Use the signed v14 update for the v13 Thor shader failure. The release, source, checksum and verified startup boundaries are in [STATUS.md](STATUS.md). Start from the selected enUS import and the retained world generation. Use **Repair local component → Shaders** once, then **Start local game**. Follow a named database repair only if the launcher requests it. Preserve the whole support export on the first new failure. [Device steps](NON-CUSTOM-TESTING.md).

The real native Linux ARM64 compiler passed the selected ChromieCraft shader corpus. The next graphics test uses the matching external shader generation with the reconstructed PE under Wine. Stock readiness and world entry require real server/data and client evidence. Preserve the pinned helpers and selection while diagnosing the next observed boundary.

## Historical v13 handoff

# Stock v13 shader repair

[Signed v13 release](https://github.com/Russianranger/esteria_android/releases/tag/non-custom-v0.1.0-non-custom.13) · `0.1.0-non-custom.13`, version code 13 · producer `2a9daba045da516a6ae7212d7bac94262f559d59` · APK SHA-256 `9d9809d5e04b4bac5d1f0826d4fb0255a53318fe3220f5a7d19e8a077b01dbae`. All six public assets matched the staged bytes. The public APK passed SDK v2/v3 verification against the v12 stock signing certificate and package identity.

Android 13 x86_64 instrumentation passed both production receipt consumers and its same-key debug update. The separate signed-production update attempt stopped at baseline installation because the emulator supports x86_64 only. Exact-signer continuity is verified. In-place installation and saved-character persistence on the Thor remain open. [Build, test and support evidence](runtime/evidence/non-custom-v13-release-gates.json).

The November 7 Thor report from v12 reached the production shader translator. Android accepted world generation `cdf2eec23f3bea5f7036f57c307ae7c91300fd059bcc716ba65b2733bd0b3d7e`. The full verification read 7,309,202,449 bytes in the preparation helper. A named shader repair selected the same world receipt at 32 seconds and started the shader worker at 39 seconds. Both workers exited 2 on a winning delete marker in `Data/patch.MPQ`.

The v13 APK-owned shader reader treats a winning deleted BLS member as absent for that exact path. A lower shader profile or a newer live replacement can still supply the shader. The compiler, executable, client/server revisions, world-data helpers, providers and stock SQL profile retain their v12 identities. The v12 support export contains neither the private MPQ payload nor a shader receipt. First complete shader translation on that import is the next physical-device gate.

The exact packaged compiler passed on a native ARM64 Linux runner with synthetic encrypted patch archives. In a separate offline x86 Linux/QEMU test, cancellation during the first compile preserved the import. A fresh process resumed and compiled four modules. Three subsequent cold processes took 0.344, 0.343 and 0.345 seconds, invoked the compiler zero times, and preserved the receipt and every output byte and mtime. Three separate offline JVMs admitted the resulting receipt through production ShaderSetup and verified all 44,313 bytes and 14 files each time. [Measured runs](runtime/evidence/non-custom-v13-offline-shader-reuse.json).

Install over the existing stock app. Keep **enUS** and **Balanced**, then select **Repair local component → Shaders**. If the next reported component is **Database setup**, select **Repair local component → Database setup**. Once ready, choose **Start local game**. Keep the existing import and app data. See [device testing and support export](NON-CUSTOM-TESTING.md).

## Historical v12 handoff

# Esteria Stock v12 — signed startup candidate published

Producer `7f556ff7bec24cdb6472efb0af7b319116dfae4f` on `non-custom`; version `0.1.0-non-custom.12`, code 12, package `io.github.russianranger.esteria.stock`. [Published release](https://github.com/Russianranger/esteria_android/releases/tag/non-custom-v0.1.0-non-custom.12); APK 336,849,664 bytes, SHA-256 `255d3157f0b251b810b9087bbe2c12937927d8cc1a1e0c99cda346716f259fd7`. Android SDK v2/v3 signature and manifest checks passed against the exact v11 baseline; the original certificate is unchanged. All six public assets passed complete anonymous byte readback. Release `437249264`, APK asset `719252553`. [Testing procedure](NON-CUSTOM-TESTING.md).

**Active functional blocker:** the real reconstructed client/title and subsequent stock session cannot be exercised here: no authorized Thor/ARM64 Android runner with the retained imported assets is attached. Last real Thor success remains the v10 Python world-data format check; the next unqualified stages are Android receipt acceptance, shader completion and database/service/client startup. The available support ZIP has bounded logs, not the genuine data/shader receipt or its import-journal preimages. Host Python-produced schema fixtures exercise the actual Android consumers but are not that missing device evidence.

V12 removes preparation orchestration from normal Start. Typed, source-bound selections reuse installed runtime/data/shader/database components under actual ownership. Initial/full preparation and named component repair remain explicit. Fresh session ownership still requires full payload validation; no proof is carried across a released lease. The measured removed cost is one preparation-time full world inventory/hash pass before session admission, not all verification. Host read accounting is in `runtime/evidence/non-custom-prepared-read-baseline-host.json`; its 109-byte synthetic data is not a Thor performance measurement.

Server admission has its own fixed 12-minute budget, separate from the 180-second native auth/world readiness budget. Operation-bound phase receipts expose phase/process/condition/elapsed time; hashing now obeys the selected read policy and cancellation. Large or pressure-throttled admission may still exceed its bound. The internal title-only harness uses the selected reconstructed executable, matching shaders/providers and owned cleanup without requiring local account/service readiness; no real title frame has yet been observed.

**Retained compatibility:** client `471ee42faadf4a97a1d0a86989cf1452621f2dc5`, server `f35f04d01689f034778e3474b3c820092f51e461` plus the same seven hashed patches, Eluna `58d7652138887783228b9727bd1fa4e08f00342b`, all providers and stock SQL selection remain frozen. Six generation-bound helper bytes remain identical to v10/v11: helper identity `c911baddd7c49fa21fa4a3bc022d75c69fa66daddde3a6970129cf652dad18ff`. The reported completed generation `cdf2eec23f3bea5f7036f57c307ae7c91300fd059bcc716ba65b2733bd0b3d7e` remains eligible for checked selection; no migration or new extraction is imposed by this APK change. Imports, mutable databases/configuration and saves are not reset.

The existing cache stays disabled. Actual Android 13 x64/PRoot testing exposed denied hardlink creation; the Java NIO probe also exposed timestamp rounding to whole seconds. Followup run `42324899164` at qualifier `05b656272f58a06bb2fbefd40c9d10c4a9f8cf13` completed all observations, but the same-size/restored-mtime Java edit also left ctime unchanged. Overall qualification remains false; this is no physical Thor or production cache proof. Full verification fallback remains authoritative. Named repair preserves corrupt completed output and may require diagnosis rather than automatically replacing it.

Exact-producer CI passed complete ARM64 packaging (run `42323699677`), launcher/core/lint (`42323699791`), tooling (`42323699763`: 1,519 passed, 101 environment/dependency skips), native ARM64 SQL installation/reentry/restart/clean stop (`42323699722`), Android 13 installation/update/receipts (`42323699667`) and native extractor output (`42323699775`). Native SQL did not execute authserver/worldserver. Clean CI rebuilt the APK/native bridge from declared inputs while restoring and verifying frozen provider/source/debug archives; it did not rebuild every external engine. Local ownership, cancellation, fresh shader integrity, production receipt consumer and instrumentation compilation checks also passed. Real-client capture remains opt-in and unexecuted because the required runner/assets are absent.

Next action: use the signed in-place candidate on the retained device state; Start if prepared, otherwise finish missing shader/database stages once. Collect the first failing phase before changing any pin. Continue through genuine title/login, Human Warrior world entry, saving and three cold offline relaunches. The M2 material guard and later creature-height upstream candidate were inspected and deferred because neither matches a reproduced failure here; native extractor trees were unchanged. No optional MPQ work began before stock acceptance.

Publication staging independently verified the exact signed payload, but both CI creation attempts returned HTTP403 for POST release creation. Authorized browser publication completed additively at the exact producer tag; no repository permission change was made. The signing ledger now records v12; preserve update-12's original baseline-11 transport. Latest publisher-diagnostic launcher/tooling checks passed. No execution task remains running at this handoff. Records: `runtime/evidence/non-custom-v12-release-gates.json`, `non-custom-v12-android13.json`, `non-custom-v12-native-sql.json`, `non-custom-v12-android-stat.json`, `non-custom-v12-public-apk-readback.json` and `runtime/releases/non-custom-v0.1.0-non-custom.12.json`.

## Published v11 baseline — historical

# Esteria Stock v11 handoff

[Signed ARM64 APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.11/Esteria-Stock-3.3.5a-arm64.apk) · [Testing procedure](NON-CUSTOM-TESTING.md).

Install v11 over the existing `io.github.russianranger.esteria.stock` app. Keep the completed import, world/navigation output, app data, databases and saves. Use the same locale and **Balanced** speed, then retry **Prepare local runtime / world**. Matching completed v10 data receives full byte verification before reuse; unchanged valid output does not require another extraction. Hashing still takes time. Do not uninstall, clear storage, reimport or delete the completed output. Export support before another retry after failure.

The v10 owner attempt passed Python world-data checks and activated generation `cdf2eec23f3bea5f7036f57c307ae7c91300fd059bcc716ba65b2733bd0b3d7e`, then Android returned `Prepared data source/import selection differs` after 2,513 seconds. Android JSON escaped forward slashes in mandatory import-ancestry keys and tool paths, while Python generated the fingerprint with literal slashes. V11 fixes that byte contract in both completed-data and shader receipt consumers. Source/import/tool/helper checks remain enforced.

The report separately records a low-memory exit about 4h18m before this attempt, at Android cached-process importance 400. No operation is logged at that timestamp and its trigger is unknown. The reported preparation ended with an explicit Java exception, pressure zero and about 34.7 MB Java heap use. Existing memory guards and speed controls remain active.

All production Python helpers remain byte-identical to v10. The six-file data helper generation remains `c911baddd7c49fa21fa4a3bc022d75c69fa66daddde3a6970129cf652dad18ff`; this Java-only compatibility fix preserves the completed generation key. Client/server/Eluna pins, native providers, one-worker extraction and the offline architecture are unchanged.

Producer `22ef2c726abbd4414c88be19cae921a70d4535c2`; publisher `c174d6f8d9bb4a652c816a5751c99453be35c2c3`, run/job `41557382781` / `125659464379`. Release `432139507`, APK asset `703775893`. APK 336,837,376 bytes, SHA-256 `80bb686f779878d9c9dd459eb642a45fabe55ffb59d2a4d94f0964520e531a80`; certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`.

| Gate | Run | Job |
| --- | ---: | ---: |
| Complete ARM64 package | 41554982006 | 125651616962 |
| Native SQL | 41554982096 | 125651564204 |
| Android 13 | 41554982056 | 125651565419 |
| Launcher/core/lint | 41554982004 | 125651565198 |
| Tooling | 41554982058 | 125651564574 |
| Native extractor output/DBC | 41554982156 | 125651564894 |

All six exact-producer gates passed: complete ARM64 package, native SQL, Android 13, launcher/core/lint, tooling and shipped ARM64 extractor output. Android readback verified all 37 artifact members and 60 unique source identities, preserving the earlier import/update/helper/shader/SAF/control checks and adding three Python-produced receipt tests. Those new tests exercise both Java consumers and canonical byte vectors through Android's own JSON implementation. Native SQL backing/restart and the unchanged native extractor proof retain their separate component scopes.

Local discovery ran 1,613 tests: 1,482 passed and 131 dependency/environment skips. SDK signing/publication guards passed 31 tests and Gradle completed 135 tasks. Five host cross-language tests compiled eleven unchanged Android 13 JSON/reader source files and exercised the real data receipt inspector; the separate Android tests execute both actual data and shader consumers. Exact-producer tooling CI ran 1,613 tests: 1,512 passed and 101 skipped. These are separate runs with distinct scopes.

All six public assets passed complete anonymous length/hash readback. The exact producer tag, SDK v2/v3 signatures, persistent certificate, version 11 manifest and equality with the locally signed APK passed. Update-11 receipts retain their baseline-10 binding. Future publication requires a higher version code and the exact public v11 APK; preserve historical releases and transports. Publisher validation jobs also passed.

Actual Thor shader completion, SQL preparation, normal local client/world startup, controls/audio, persistence and offline relaunch still require the owner retry. Host synthetic formats, native component checks, emulator receipts and package/signature checks do not qualify those device results.

Records: `runtime/releases/non-custom-v0.1.0-non-custom.11.json`, `runtime/evidence/non-custom-v11-public-apk-readback.json`, `non-custom-v11-release-gates.json`, `non-custom-v11-owner-binding.json`, `non-custom-v11-canonical-json-audit.json`, `non-custom-v11-python-receipt-host.json`, `non-custom-v11-host-validation.json`, `non-custom-v11-native-sql.json`, `non-custom-v11-native-output.json` and `non-custom-v11-android13.json`.

## Published v10 baseline — historical

# Esteria Stock v10 handoff

[Signed ARM64 APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.10/Esteria-Stock-3.3.5a-arm64.apk) · [Testing procedure](NON-CUSTOM-TESTING.md).

Install v10 over the existing `io.github.russianranger.esteria.stock` app. Keep the completed import, app data, databases and saves. Use the same locale and **Balanced** speed, then retry **Prepare local runtime / world**. Compatible completed navigation and the failed final assembly are verified for reuse. Hash verification still takes time; a verification stage is not a fresh extraction. Do not reimport or clear storage. Export support before another retry after failure.

The v9 owner bundle reached final generated-data preflight after about 140 minutes and returned a generic format error, with no new low-memory kill recorded. The exact offending filename is unknown because the old diagnostic omitted it. Source review found eleven stock disk layouts rejected by a server SQL-layout check: ten single-float GT tables and packed PowerDisplay. V10 admits only these exact client471 variants in the explicit stock profile, without rewriting payloads. Malformed headers/lengths, custom profiles, continuation fragments and unrelated tables remain strict.

The ten GT variants use the pinned server's SQL loading path. PowerDisplay is read natively from the original packed client file; its source SQL table is empty, so that client file remains required. Reviewed v8/v9 checkpoints and compatible final assemblies survive retry. Bounded diagnostics retain offending group/path/reason and distinguish phase hashing, final assembly and preflight. Existing speed levels, memory controls, one native worker, source pins and the v7 native data provider remain unchanged.

Producer `a7e9f6354f557c0ac52b756a602cbeeaafa7b789`; publisher `ea0f7c416786b5f881b07a66cde61ae04e191aee`, run/job `41388591990` / `125094812270`. Release `431071858`, APK asset `700505644`. APK 336,837,376 bytes, SHA-256 `a18be108682833e7d3efbc1bf6ae2a2722641127e0dda6c5f57211991a4a991d`; certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`.

| Gate | Run | Job |
| --- | ---: | ---: |
| Complete ARM64 package | 41387058436 | 125090158512 |
| Native SQL | 41387058523 | 125090110061 |
| Android 13 | 41387058516 | 125090110250 |
| Launcher/core/lint | 41387058456 | 125090110304 |
| Tooling | 41387058556 | 125090110150 |
| Native extractor output/DBC | 41387058539 | 125090109916 |

All six exact-producer source gates passed: complete ARM64 package, native SQL, Android 13, launcher/core/lint, tooling and shipped ARM64 extractor output. Android readback verified all 35 artifact members, 14 existing named tests plus four preparation-control tests, and 46 unique source identities. Actual native SQL verified canonical nonempty backing for all eleven GT tables across restart; PowerDisplay retained its authentic zero SQL rows. Host C++ fixtures exercised packed PowerDisplay decoding and the GT disk/SQL distinction. The five-member ARM64 extractor proof covers synthetic DBC output and long-path/reentry behavior.

Local host discovery ran 1,601 tests: 1,497 passed and 104 dependency/environment skips. Final focused guards passed 89 tests. Fourteen native-format host fixtures and 61 resume tests passed. Exact-producer tooling CI ran 1,608 tests: 1,507 passed and 101 skipped. These are separate validation runs; fixtures do not establish owner-data conversion or world entry.

All six public release assets passed complete anonymous length/hash readback. The exact producer tag, SDK v2/v3 signatures, persistent certificate, version 10 manifest and equality with the locally signed APK passed. Publisher validation jobs also passed. Update-10 receipts retain their baseline-9 binding; future publication requires a higher code and the exact public v10 APK as its prior baseline. Preserve historical releases, transports and source/debug companions.

Physical Thor preparation, shader completion, normal client login/world entry, controls/audio, persistence and offline gameplay still require the owner retry. No host, SQL, emulator or packaging receipt establishes those device results.

Records: `runtime/releases/non-custom-v0.1.0-non-custom.10.json`, `runtime/evidence/non-custom-v10-public-apk-readback.json`, `non-custom-v10-release-gates.json`, `non-custom-v10-owner-preflight.json`, `non-custom-v10-preflight-review.json`, `non-custom-v10-native-format-host.json`, `non-custom-v10-resume-host.json`, `non-custom-v10-native-sql.json`, `non-custom-v10-native-output.json` and `non-custom-v10-android13.json`.

## Published v9 baseline — historical

# Esteria Stock v9 handoff

[Signed ARM64 APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.9/Esteria-Stock-3.3.5a-arm64.apk) · [Testing procedure](NON-CUSTOM-TESTING.md).

Install over the existing `io.github.russianranger.esteria.stock` app. Keep the completed import, app data, databases and saves. Start with **Balanced** preparation speed and retry **Prepare local runtime / world** with the same locale. To compare a different speed, Stop and wait for cleanup before changing it. While idle, use **Check reclaimable storage**, then **Trim obsolete files**. Do not reimport or clear storage; export support before another retry after failure.

The v8 owner bundle records a memory-pressure pause after about 103 minutes, followed by another attempt that reached navigation meshes and was cancelled. The exact cause of the first memory pause is unknown because the next attempt replaced its diagnostic sample; an automatic restart is not established. No new low-memory kill is recorded. Visible runtime setup reused the same generations with zero copied bytes. The old phase code retained failed UUID navigation directories but started fresh on retry, repeating native work and retaining additional partial copies.

V9 offers Gentle 8, Balanced 32 (default) and Fast 64 MiB/s preparation verification/copy limits. These are I/O pacing levels, not total-world ETAs; native navigation CPU time remains separate. Imports keep their existing 8 MiB/s policy. Real pressure still causes 2 MiB/s backoff or a pause. A critical trim signal with verified healthy system/heap headroom backs off instead of immediately aborting native preparation. Native conversion remains one worker with the 4 GiB address-space guard. Bounded rotating clean-input cache windows replace repeated whole-archive advice.

Exact input/output checks permit completed compatible phases and valid partial navigation tiles to resume, including reviewed v8 staging. Incomplete or incompatible tiles are rebuilt and a stopped phase is never marked complete. Recognized duplicate phase attempts are reclaimed after child cleanup. Idle-only storage maintenance removes obsolete immutable runtime generations and redundant owned archive copies while preserving the current/expected runtime, imported client, world checkpoints, databases and saves. Unrecognized objects remain protected. Stage, native tile and operation/cancellation diagnostics distinguish continued work from a new attempt.

Producer `f39b52459d08fb85bf4fe6da5edddf8bccdea8bf`; publisher `92537ac872242efd0e5b20513c47136b65c2d3bc`, run/job `41369089018` / `125035452108`. Release `430963964`, APK asset `699999137`. APK 336,829,184 bytes, SHA-256 `5066512b124da61a8b6e662f91b3617720fd8f249824300c4e2f6afebfa386d2`; certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`.

| Gate | Run | Job |
| --- | ---: | ---: |
| Complete ARM64 package | 41367490992 | 125030771941 |
| Native SQL | 41367490871 | 125030646825 |
| Android 13 | 41367490918 | 125030684376 |
| Launcher/core/lint | 41367490903 | 125030729067 |
| Tooling | 41367490877 | 125030647252 |
| Native extractor output/DBC | 41367490934 | 125030647184 |

All six exact-producer source gates passed: complete ARM64 APK, native SQL, Android 13, launcher/core/lint, tooling and shipped ARM64 extractor output creation. Android readback verified all 35 artifact members, the existing 14 named import/diagnostic/timing tests and four new preparation-control tests, with 46 unique source identities matched. The new component checks cover activity speed persistence, trim-only backoff versus real low memory, worker-scoped policy and owned-storage cleanup preservation.

Local validation passed 113 Gradle tasks and ran 1,564 host tests: 1,460 passed and 104 dependency/environment skips. Focused checks passed 50 resume tests, 28 speed-policy tests and nine storage filesystem tests. The real-clock host hash fixture exercised all three speed levels with unchanged bytes under a 96 MiB address-space limit; its timings do not measure Android conversion or owner-world preparation.

The unchanged native data archive is 2,913,905 bytes, SHA-256 `e80d1d731902907297ae89f68d8241bca0aa79b8a281521c669353654ce5b436`, preserved with its complete source/debug companion in component release `430726308` / `non-custom-data-tools-v7`. Fresh final-producer native output run/job `41367490934` / `125030647184`, artifact `13107404192`, re-executed the shipped ARM64 map extractor and verified all five proof members. Actual native SQL setup/restart/clean-stop also passed; neither receipt establishes world entry.

Android run/job `41367490918` / `125030684376`, artifact `13107893934` (22,727 bytes, SHA-256 `d426db3fd01ac7cacc16b2799fa9712923eeb1d644648365ff6f6221791394f2`), retains the existing import/update/helper/shader/SAF and native fixture-child boundaries. It additionally verifies the four v9 controls tests against 15 component source bindings; combined with the existing 37 bindings, the independently checked union contains 46 unique source files. These are disposable Android 13 x64 tests, not Thor or ARM64 guest execution.

All six public release assets passed full anonymous length/hash readback. The exact producer tag, SDK v2/v3 signatures, persistent certificate, stock version 9 manifest and equality with the locally signed APK passed. Update-9 receipts retain their baseline-8 binding; future updates require a higher code, the same certificate and the exact public v9 APK. Preserve all historical releases and transports.

Physical Thor preparation, rendering/world entry, controls/audio, persistence and offline gameplay remain unqualified until the owner retry. Client/server/Eluna pins and the source/debug-qualified v7 native data provider remain unchanged. Native extractor evidence covers synthetic DBC output and long-path/reentry behavior; it converts no owner data, map tiles or camera models.

Records: `runtime/releases/non-custom-v0.1.0-non-custom.9.json`, `runtime/evidence/non-custom-v9-public-apk-readback.json`, `non-custom-v9-release-gates.json`, `non-custom-v9-android13.json`, `non-custom-v9-native-output.json`, `non-custom-v9-owner-preparation.json`, `non-custom-v9-resume-host.json`, `non-custom-v9-resume-review.json`, `non-custom-v9-speed-host.json` and `non-custom-v9-storage-host.json`.

## Published v8 baseline — historical

# Esteria Stock v8 handoff

[Signed ARM64 APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.8/Esteria-Stock-3.3.5a-arm64.apk) · [Testing procedure](NON-CUSTOM-TESTING.md).

Install over the existing `io.github.russianranger.esteria.stock` app. Keep the completed import, app data, databases and saves, and retry **Prepare local runtime / world** with the same locale. Do not reimport or clear storage. Verification remains paced at 8 MiB/s, dropping to 2 MiB/s or pausing under pressure; one 15.6 GiB hash pass takes about 34 minutes, with later phases adding time. Export support before another retry after failure.

The v7 owner report stopped at DBC directory creation, with no new low-memory kill and about 8.6 GB available. The extractor truncated its absolute `-o` output argument to 127 bytes and tried to create a directory beneath that nonexistent truncated parent. V8 passes `-o .` inside the same verified private phase working directory. The v7 ordered native tools, input bounds, provider priority, cleanup and memory controls remain unchanged.

Producer `7c1755968afee2fc1ec5448ce7c853a815750b3f`; publisher `7b01584c8a7679536aa95831c0107a81bc0aca1d`, run/job `41341085661` / `124951043905`. Release `430800823`, APK asset `699278685`. APK 336,808,704 bytes, SHA-256 `cfd47c5f0cc921fef0fcceda12df664367471269fe77d4c846c0100defadb76f`; certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`.

| Gate | Run | Job |
| --- | ---: | ---: |
| Complete ARM64 package | 41339632720 | 124946725754 |
| Native SQL | 41339632739 | 124946691034 |
| Android 13 | 41339632718 | 124946691229 |
| Launcher/core/lint | 41339632703 | 124946691137 |
| Tooling | 41339632709 | 124946691205 |
| Native extractor output/DBC | 41339632774 | 124946691389 |

All six exact-producer gates passed: complete ARM64 APK, native SQL, Android 13 components, launcher/core/lint, tooling and shipped ARM64 extractor output creation. Android readback verified all 14 named tests, 37 source identities and 33 artifact members, including update preservation. Local validation passed 109 Gradle tasks, 39 actual SDK release tests, 51 focused adapter/storage/I/O tests and ran 1,539 host tests (1,435 passed, 104 dependency/environment skips). Restoring the old absolute-path argument fails the new regression.

The shipped ARM64 extractor reproduced the old absolute-path failure with a 152-byte output path. The fixed relative output succeeded for fresh and existing directories and emitted the exact synthetic DBC bytes, using the production execute and memory policies. Inputs remained unchanged. This is output-path/DBC-fixture evidence; it converts no owner data, map tiles or camera models and does not establish Android/Thor world preparation.

Native output run/job `41339632774` / `124946691389`; artifact `13096971824`, 4,013 bytes, SHA-256 `f1aad887dff91ef34e50442492363e8542b71b22565a977c7321158dc28bb004`. The same source/debug-qualified v7 data runtime remains selected: SHA-256 `e80d1d731902907297ae89f68d8241bca0aa79b8a281521c669353654ce5b436`, preserved in public component release `430726308` / `non-custom-data-tools-v7`. No native rebuild or provider reinterpretation is required for the adapter change.

All six public release assets passed full anonymous length/hash readback. The exact producer tag, SDK v2/v3 signatures, persistent certificate, stock version 8 manifest and local signed-byte equality passed. Update-8 receipts retain their baseline-7 binding; future updates require a higher code, the same certificate and the exact public v8 APK. Preserve all historical releases and transports.

Physical Thor preparation, rendering/world entry, controls/audio, persistence and offline gameplay remain unqualified until the owner retry. Client/server/Eluna and native-provider pins remain unchanged.

Records: `runtime/releases/non-custom-v0.1.0-non-custom.8.json`, `runtime/evidence/non-custom-v8-public-apk-readback.json`, `non-custom-v8-release-gates.json`, `non-custom-v8-native-output.json`, `non-custom-v8-android13.json`, `non-custom-v8-owner-output-path.json` and `non-custom-v8-adapter-host.json`.

## Published v7 baseline — historical

# Esteria Stock v7 handoff

[Signed ARM64 APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.7/Esteria-Stock-3.3.5a-arm64.apk). Version `0.1.0-non-custom.7` / code 7.

Install over the existing `io.github.russianranger.esteria.stock` app. Keep the completed import, app data, databases and saves; retry **Prepare local runtime / world** with the same locale. Do not reimport or clear data. Verification remains paced at 8 MiB/s (2 MiB/s or paused under pressure); one 15.6 GiB hash pass takes about 34 minutes, with later work adding time. Export support before another retry after failure.

The v6 owner report passed graphics readback in 243 ms, then `map_extractor` failed at `ordered effective file count bound`, with no new low-memory exit and about 9.9 GB available. V7 selects `DBFilesClient/*.dbc` before retaining archive names and avoids redundant listfile copies. Input/selected-count bounds, provider priority, tombstones, path validation and existing memory controls remain enforced.

Producer `31e306fa0d243e850ccfdfed50fc0d400a2ab577`; publisher `86b82a348f91cd1c2b9c1e372c89381dc752ec85`, run/job `41331836047` / `124923385734`. Release `430741271`, APK asset `699011971`. APK 336,808,704 bytes, SHA-256 `d0c307a23bc77efa0a6fb6d13a905552fda35e9e3622713e7437f4f8638a1016`; certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`.

| Gate | Run | Job |
| --- | ---: | ---: |
| Complete ARM64 package | 41330323397 | 124918891769 |
| Native SQL | 41330323365 | 124918852586 |
| Android 13 | 41330323385 | 124918852542 |
| Launcher/core/lint | 41330323337 | 124918852502 |
| Tooling | 41330323383 | 124918852273 |

All five exact-producer ARM64 package/native SQL/launcher/tooling/Android gates passed. Android 13 x64 passed 14 components with 37 source identities and 33 artifact members verified. Actual ARM64 rebuilt readers passed all 26 lookup cases without skips; four-tool CLI/configuration and complete source/debug checks passed. These fixtures do not establish owner-data conversion or Thor world entry.

Native chain: build `bad963b8ae2edd0c8bcfe0db852ac4557f1cc700`, run/job `41327929457` / `124911701196`; source seal `ae905634a994216c676cb1e7739b0a7d52dce25e`, `41328465330` / `124913293701`; composed qualification `8d016467af4d23ab88303ed8ec877f28334e1049`, run `41328868562`, package/native jobs `124914523335` / `124914647426`. New data runtime: 2,913,905 bytes, SHA-256 `e80d1d731902907297ae89f68d8241bca0aa79b8a281521c669353654ce5b436`.

Complete source/debug preservation is public in component release `430726308` / `non-custom-data-tools-v7`; publisher `f57e02162006c14b275d70757f61c1605f7050e0`, run/job `41329589487` / `124916688467`. All four public component assets and full source/runtime/debug/native proof passed independent anonymous readback. The explicit update lock permits only the two measured data-input lock changes. Frozen old providers remain fully verified under their original recipe; old data tools are excluded from the APK, while programs/content/assembler/navigation remain unchanged.

All six public APK release assets passed full anonymous length/hash readback. The exact tag, SDK v2/v3 signatures, certificate, stock version 7 manifest and local signed-byte equality passed. Update-7 receipts retain their baseline-6 binding; future updates require a higher code, the same certificate and the exact public v7 APK. Preserve historical releases and transports.

Local validation passed 109 Gradle tasks, 39 actual SDK release tests and 1,532 host tests (1,428 passed, 104 dependency/environment skips). The old enumeration behavior fails the new regression. Physical Thor preparation, rendering/world entry, controls/audio, persistence and offline gameplay remain unqualified until the owner retry.

Records: `runtime/releases/non-custom-v0.1.0-non-custom.7.json`, `runtime/evidence/non-custom-v7-public-apk-readback.json`, `non-custom-v7-release-gates.json`, `non-custom-v7-android13.json` and the native/component evidence under `runtime/evidence/non-custom-v7-*`. Client/server/Eluna pins remain unchanged.

## Published v6 baseline — historical

# Esteria Stock v6 handoff

[Signed ARM64 APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.6/Esteria-Stock-3.3.5a-arm64.apk). Version `0.1.0-non-custom.6` / code 6.

Install over the existing `io.github.russianranger.esteria.stock` app, keep data and the completed import, then retry **Prepare local runtime / world** with the same locale. Do not reimport. One 15.6 GiB full hash pass still takes about 34 minutes at 8 MiB/s; later phases and pressure add time. Export support before another retry after failure. Physical Thor v6 preparation, GPU/world rendering, controls/audio and persistence remain unqualified.

Producer `cca8f81abe412b65f0c85da2902f24848a694fd2`; publisher `79c9b8e5744daefcbe4b108652ba26297876bc11`, run/job `41277919602` / `124763764353`. Release `430387223`, APK asset `697446059`. APK 336,796,416 bytes, SHA-256 `11dc96d63d9cf2f00774804216dc9ec45a0785654f40c6a08030ffb91c70ffce`; certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`.

The latest owner report was a five-second Turnip graphics timeout with about 9 GB available and no new low-memory kill. V6 completes paced provider/specification admission before starting the unchanged five-second native execution budget, which still includes native startup. GPU receipt/provider validation, cancellation and owned cleanup remain required. Existing preparation memory controls remain active.

| Gate | Run | Job |
| --- | ---: | ---: |
| Complete ARM64 package | 41276822893 | 124760596520 |
| Native SQL | 41276822892 | 124760569790 |
| Android 13 | 41276822782 | 124760569339 |
| Launcher/core/lint | 41276822830 | 124760569469 |
| Tooling | 41276822878 | 124760569905 |

All five exact-producer ARM64 package/native SQL/launcher/tooling/Android gates passed. Android 13 x64 passed 14 named components; readback verified 33 artifact members and 37 source identities. A real paced 48 MiB admission took 6.146 seconds before a 26 ms JNI fixture child; hung/late/launch-budget/cancellation/mutation checks passed. This timing fixture executes no PRoot, Vulkan/KGSL driver or owner game data. Local validation passed 109 Gradle tasks, 1,504 host tests (1,373 passed, 131 dependency skips) and 39 actual SDK tests.

Package artifact `13071478297`; native SQL artifact `13071686390`; Android artifact `13072290437` (19,268 bytes, SHA-256 `7050d004541e3f02750eea65da0a32aa9f319ffe47707f939ba48eee7081b4d1`). Publisher-revision launcher `41277919562` / `124763764419` and tooling `41277919534` / `124763764284` also passed.

All six public assets passed anonymous length/hash downloads. Exact producer tag, SDK v2/v3 signatures/certificate/stock version 6 manifest and local signed-byte equality passed. The official signing ledger advanced to v6 afterward. Update-6 receipts retain their baseline-5 binding; future updates require a higher code, the same certificate and exact public v6 as previous APK. Preserve all historical releases/transports/evidence.

Records: `runtime/releases/non-custom-v0.1.0-non-custom.6.json`, `runtime/evidence/non-custom-v6-public-apk-readback.json`, `non-custom-v6-release-gates.json`, `non-custom-v6-android13.json`, `non-custom-v6-host-timing.json` and `non-custom-v6-owner-turnip-timeout.json`. Client/server/Eluna pins remain unchanged.

## Published v5 identities and evidence — historical

# Esteria Stock v5 handoff

Signed `0.1.0-non-custom.5` / code 5, package `io.github.russianranger.esteria.stock`. [APK](https://github.com/Russianranger/esteria_android/releases/download/non-custom-v0.1.0-non-custom.5/Esteria-Stock-3.3.5a-arm64.apk). **Update over the existing app, retain data and the completed import, and retry Prepare local runtime / world without reimporting.**

## Publication identity

Producer `4adb12f9502af7d734174a94fb8233226d9b4c60`; publisher `46bf279d0283c31132c0752df3450d5a0612608b`; successful publication run/job `41269263210` / `124738460624`. Release `430339293`, APK asset `697210840`.

APK 336,796,416 bytes, SHA-256 `55a00a604d622c90e1d95a104512f9a9a0e085dbd7ed587a1b8ee93ebdca515f`; persistent certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`. Anonymous complete APK/all-six-asset readback, SDK v2/v3 signatures/certificate/manifest, exact tag and local signed-byte equality passed. Records: `runtime/releases/non-custom-v0.1.0-non-custom.5.json` and `runtime/evidence/non-custom-v5-public-apk-readback.json`.

Signing checked exact public v4 hash `af4b77d9ad183e8a4855a9bcce0644da2276e1d6309bb86d0727691ad79e1b29`. Update-5 receipts retain their baseline-4 binding. The official ledger advanced to verified v5 after public readback. Future updates require a higher code, the same certificate and exact v5 as previous APK. Never initial-baseline; preserve all historical releases/transport/evidence.

## Controls and evidence boundaries

The two owner v4 reports confirm successful folder import, followed by three unique preparation `LOW_MEMORY` exits. Exact child/allocation remains unknown; launcher PSS excludes children/cache. See `runtime/evidence/non-custom-v5-owner-world-failure.json`.

`RuntimeReadPolicy` preserves actual hashes/pins while pacing worker-local verification. APK-owned `world_io.py` adds Python hash/copy controls and supervised children without changing frozen recipes/provider bytes. Java/Python verification is 8 MiB/s, dropping to 2 MiB/s or pausing. Native children inherit a 4 GiB virtual-address limit per process and receive clean-input advice: native speed is not capped, reclaimed pages are not measured, and aggregate RAM is not bounded by that limit.

The bounded shader adapter retains packed tables and short-lived expanded IR around verified original decoder/emitter/compiler logic. Exact helper closures are stock-client 7, server-data 6, server-session 24. The translator retains its two-hour budget; the Android owner allows 150 minutes including paced output checks.

Exit 75 propagates as transient memory pressure, never a cached failed stock report. Ordinary Stop records paused preparation. Busy/foreground/import/provider ownership stays retained until child cleanup/reaping completes. Durable admission/child phases and partial RSS/PSS observations survive interruption. Fixed logs use canonical single-line preference encoding; bounded legacy XML recovery and per-role salvage retain strict path validation.

## Exact-producer gates

| Gate | Run | Job |
| --- | ---: | ---: |
| Complete ARM64 package | 41268215575 | 124735393777 |
| Native SQL setup/reentry/restart/stop | 41268215619 | 124735369772 |
| Android 13 components | 41268215574 | 124735369892 |
| Launcher/core/owners/lint | 41268215602 | 124735369719 |
| Tooling | 41268215573 | 124735369730 |

All passed. Android artifact `13068915124`: 18,501 bytes, SHA-256 `143c0d637c29e45dc049789b8ed622997aacb50e15b65e50cbc2cdeca8b469d3`. Readback verified 33 members, 32 source identities and 13 named successes, including real XML recovery, child exits 75/0, durable observations and governed reads. See `runtime/evidence/non-custom-v5-android13.json` and `non-custom-v5-release-gates.json`.

Host discovery: 1,504 run, 1,396 passed, 108 dependency skips. Core/all-owner/assembly/lint and actual child-limit/reaping/pause-retry checks passed. Shader equivalence uses source-derived data with a structural compiler fixture; it does not qualify real owner shader compilation/rendering. Retained detailed/intermediate evidence remains under `runtime/evidence/non-custom-v5-*`.

Publisher-revision launcher `41269263263` / `124738460724` and tooling `41269263255` / `124738460631` also passed; they are separate from the APK producer.

## One owner session

Keep the completed import and retry preparation with the same locale. One full 15.6 GiB hash pass takes about 34 minutes at 8 MiB/s; later verification/extraction/shaders/SQL add time and pressure may slow or pause it. This is not total setup time. Reuse requires matching source/helper identities.

After Android closes the app, reopen and export support before another attempt. Once preparation succeeds, follow `NON-CUSTOM-TESTING.md` for Human Warrior world entry, clean-stop persistence and offline relaunch. Physical Thor v5 preparation/rendering/controls/audio/persistence and prevention of the reported kill remain unqualified.

Client `471ee42faadf4a97a1d0a86989cf1452621f2dc5`, server `f35f04d01689f034778e3474b3c820092f51e461` plus seven adaptations, and Eluna `58d7652138887783228b9727bd1fa4e08f00342b` remain pinned. No engine substitution, custom/HD requirement, save reseeding or key rotation. Historical v4 identities remain in `runtime/releases/non-custom-v0.1.0-non-custom.4.json`.
