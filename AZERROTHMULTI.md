# AzeRRothMulti

AzeRRothMulti is a separate app on the `azerrothmulti` branch: a multi-server launcher for
WotLK 3.3.5a servers that builds every server on the device, offline after a one-time
source pull. It starts from the working Esteria multi-profile app (`multi-profile`
`82c85d7`, versionCode 53), which stays the working Esteria app and is not changed by this
branch.

## Identity and signing

- App name `AzeRRothMulti`; package `io.github.russianranger.azerrothmulti`. Both come from
  `app/identity.json`, which Gradle, the signing tools, the retained-database QA and CI read.
  It installs beside the Esteria apps and shares nothing with them.
- versionCode starts at 1 and advances with each delivered build (`RELEASE_VERSION_CODE` for
  `refs/heads/azerrothmulti` in `android-local-game-profile.yml`); versionName is `0.1.<code>`.
- Signed with the owner's persistent key, the same key as the Esteria apps, from the existing
  repository secrets. `app/azerrothmulti-signing.lock.json` pins that key's certificate
  (`5e6921a0…b4d9fa`, the same pin as `app/stock-signing.lock.json`). Nothing is published, so
  the lock has no published baseline; every build is signed on the pinned certificate, and
  Android itself requires the same certificate and a higher versionCode to update.
- Sign a finished package run with
  `gh workflow run azerrothmulti-signing.yml --ref azerrothmulti -f package_run=<id>`.
  Do not publish releases.

## Approved plan

1. **Profiles.** Up to 5 named profiles, each with its own folders (client link or import,
   server build, database, settings). Switching moves a pointer, never the data. Stock 3.3.5a
   and Esteria become ordinary templates.
2. **On-device compilation.** Every server is compiled in the app, on the device, in the
   pinned build environment under PRoot (the Trasc approach).
3. **Pinned build environment.** Shipped in the APK, or a one-time download that can also be
   imported offline and exported.
4. **Source intake.** A one-time GitHub pull of an exact commit (submodules, AzerothCore
   modules, TDB), or a ZIP import with family detection.
5. **Source vault.** Untouched, hashed archives of every source input. Every build starts from
   the vault.
6. **No network in builds.** Compilers, CMake and scripts never reach the network.
7. **Downloads (revision 9).** If a download is needed, or a build tries one, the app says
   where it is trying to download from, and offers "Allow download" or "Offline only" with the
   link it was trying to reach. Mechanism: a pre-flight scan for declared downloads, an app
   DNS/proxy gate, and a PRoot connect block as the backstop. The app downloads the file itself
   into the vault. The build fails fast and then resumes. Imported files are checked by hash.
8. **Build flow (Trasc-style).** Pristine source → patched copy → compile → check → stage →
   deploy → rollback, with a receipt for each step.
9. **Max allowed workers (revision 11).** The build starts at the maximum (jobs opened in quick
   succession over about 30 s), scales down under memory pressure and back up after 30–60 s of
   headroom, and shows the count live, e.g. "Workers: 3 of 6 · scaled down: memory".
   Mechanism: a CMake compiler and linker launcher gate with slot tokens; in a sharp spike the
   newest job is cancelled and requeued; a build stopped by Android resumes.
10. **While building.** A banner asks the user to stop all background activity. The app itself
    blocks server, game, preparation and shader work while a build runs.
11. **Family adapters.** TrinityCore-style first, AzerothCore/Ashen Order second, CMaNGOS later.
    Phase 1 builds Esteria's pinned server, which is AzerothCore-based (`acore.json`,
    AzerothCore's CMake options), so Phase 1 also exercises the AzerothCore build path.
12. **Database.** MySQL 8.0 engine; an automatic database backup before every update.
13. **Client.** The client stays prebuilt (the decomp needs MSVC). After a server build, a
    server-to-client pairing check.
14. **Templates and backups** in two sizes: standard (enough to rebuild offline) and full (also
    binaries and maps). Restore one profile or all, with a preview first.
15. **Hardening.** Bounded inputs, hash checks, private storage, no silent fallbacks.
16. **CI as a test bench.** CI builds the same pinned inputs for comparison; it is never the
    source of an on-device build.
17. **Formats aligned with Trasc** for templates, backups and receipts.
18. **Phases.** (1) Prove an on-device build of Esteria's pinned server and measure time and
    memory at 1–4 workers against Trasc. (2) Profiles and the switcher. (3) Source store and
    intake. (4) AzerothCore/Ashen Order. (5) Backups and rollback. (6) CMaNGOS and developer
    tools.

## Base system: Ubuntu 24.04, not Debian 12

The plan said "Debian 12, as in Trasc". The app's server runtime, which runs authserver,
worldserver and MySQL, is Ubuntu 24.04: the pinned base image
`ubuntu@sha256:19cad596…` with packages from `snapshot.ubuntu.com` at `20261029T000000Z`
(`runtime/server/Dockerfile`, `runtime/server/sources.lock.json`). Only the Wine guest for the
client is Debian. A server built on the device must link against the libraries the runtime
ships (Boost 1.83, OpenSSL 3, libmysqlclient 8.0.46), so the build environment is that same
base image and snapshot plus the compiler and development packages. The Wine guest is
unchanged.

## Phase 1: acceptance

- CI builds the build environment from the pinned base and snapshot: InRelease hashes checked,
  exact package versions recorded, a deterministic archive with recorded hashes, notices kept
  in `usr/share/doc`, and the corresponding sources recorded.
- The app installs the environment from the APK (or an imported archive), checks it, and can
  export it.
- The app builds Esteria's pinned server on the device with no network: EsteriaWoW `ccb64f09`,
  LuaEngine `58d76521` and the six pinned patches, with CI's configuration (Release code
  without debug info). The output passes the same checks as CI's programs.
- Time and memory are measured at 1, 2, 3 and 4 workers: wall time, the lowest
  MemAvailable, peak job memory, and every scale event. Compared with Trasc on the same
  device.
- Max allowed workers can be changed, scales live, and the count shows on screen; a cancelled
  job is requeued; a build stopped by Android resumes.
- A build blocks the other work and shows the banner.
- A built server can replace the Esteria profile's prebuilt one, with rollback.

Host tests, CI, an emulator and the Thor are recorded as separate evidence. A compile that
finishes is not gameplay evidence.
