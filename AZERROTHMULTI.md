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
  (`5e6921a0…b4d9fa`, the same pin as `app/stock-signing.lock.json`). The lock has no published
  baseline: every build is signed on the pinned certificate, the release job takes only a higher
  versionCode than the last release, and Android itself requires both to update.
- Sign a finished package run with
  `gh workflow run azerrothmulti-signing.yml --ref azerrothmulti -f package_run=<id>`.
- **Public releases** (owner decision, 2026-12-22; before that nothing was published): a run's own files go after 30 days,
  a release stays. `azerrothmulti-release.yml` takes a signing run and the page `release-notes/<versionCode>.md`:
  `gh workflow run azerrothmulti-release.yml --ref azerrothmulti -f signing_run=<id>` checks and publishes nothing, with
  `-f publish=true` it publishes. It checks the APK against its receipt and the pinned certificate, makes sure that anyone
  can read the sources the page names, and searches everything packed in it for private keys, tokens, keystores and files
  in the game's formats. What it finds passes only when anyone can already get it byte for byte. In v14 that is GnuTLS's
  own test keys (the kept server runtime), 564 pictures of the ConsolePort add-on, and 247 data tables of the Esteria
  server, which EsteriaWoW has in public at the bundled commit; the releases of the older Esteria app had no such tables,
  and the page says that this one does. Afterwards it downloads the published file as anyone would. First release: v14,
  `azerrothmulti-v14`, run 51209615892. The build tools the app imports have a release of their own, with
  `-f toolchain_run=<id>` in place of the signing run: `azerrothmulti-toolchain-21cc6ddeae40`, run 51215445258, the same
  bytes as the artifact of run 50964989199 (195,113,413 bytes, SHA-256 `5b713764…`), with the license of each of its 204
  Ubuntu packages inside and the source of each in Ubuntu's snapshot of the same day. From v15 on the app links to that
  release, so a new kit has to be released before a version that pins it. CI still takes the kit from the artifact, which
  goes on 2027-03-22. The newest version is always at
  `https://github.com/Russianranger/esteria_android/releases/latest`; the Esteria app's releases are prereleases, which
  GitHub never calls the latest.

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
    server-to-client pairing check. Owner decision (2026-12-21): a profile may use either our own
    client or the server's own patched `Wow.exe`; see "Two kinds of client".
14. **Templates and backups** in two sizes: standard (enough to rebuild offline) and full (also
    binaries and maps). Restore one profile or all, with a preview first.
15. **Hardening.** Bounded inputs, hash checks, private storage, no silent fallbacks.
16. **CI as a test bench.** CI builds the same pinned inputs for comparison; it is never the
    source of an on-device build.
17. **Formats aligned with Trasc** for templates, backups and receipts.
18. **Phases.** (1) Prove an on-device build of Esteria's pinned server and measure time and
    memory at 1–4 workers against Trasc (the Trasc comparison became optional on 2026-12-14 and
    is skipped; see Phase 1). (2) Profiles and the switcher. (3) Source store and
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
  MemAvailable, peak job memory, and every scale event. The comparison with Trasc on the same
  device is optional: the owner chose to skip it (2026-12-14).
- Max allowed workers can be changed, scales live, and the count shows on screen; a cancelled
  job is requeued; a build stopped by Android resumes.
- A build blocks the other work and shows the banner.
- A built server can replace the Esteria profile's prebuilt one, with rollback.

Host tests, CI, an emulator and the Thor are recorded as separate evidence. A compile that
finishes is not gameplay evidence.

## Phase 1: what is built

- **Build kit** (`tools/build_kit.py`, `azerrothmulti-build-kit.yml`): the build environment
  (`runtime/build-environment/`: the runtime's Ubuntu 24.04 base and snapshot, binary packages
  only, plus gcc/g++ 13, CMake, Ninja, ccache, patch and the -dev packages of the runtime's
  libraries, and the no-network library), the pristine compile subset of EsteriaWoW `ccb64f09`
  and LuaEngine `58d76521` streamed out of git, the six pinned patches, Lua 5.2.4 (the one
  download this configuration declares and uses, checked against the source's own SHA-256), and
  the recipe as plain files. `kit.json` pins every file. CI uploads the kit and then builds the
  server from the kit alone with the app's guest scripts in a container with no network (the
  test bench), checks the patched tree equals CI's git-applied checkout, and checks the
  no-network library catches a CMake download.
- **Guest scripts** (`app/src/main/assets/build-kit/guest/`, shipped in the APK): `azm-build`
  (prepare, configure, compile, install, check, measure; each resumable), `azm-slot` (the
  compiler and linker launcher: worker slots, requeue), `azm-revision` (AzerothCore's git
  revision answers from the pin).
- **In the app**: Setup → step 1 → Build the server on this device (`BuildActivity`): import or export the kit
  (a ZIP; the app checks every file against the pinned kit.json and downloads nothing), where to
  get the kit (the CI run's link), the downloads the source declares, Max allowed workers, Build /
  Resume / Stop / Start over, Measure workers 1–4, Use this build for the Esteria profile / Use the
  bundled server, and the banner to stop all background activity while building. Builds and
  measurements are busy operations of the foreground service (special use), so nothing else runs
  beside them. Receipts, measurements, the worker timeline and log tails go into support bundles.
- **Max allowed workers** (`core/.../serverbuild/WorkerGovernor`): see revision 11 above;
  memory is read from /proc/meminfo and Android's low-memory threshold every second, each job's
  memory from /proc (its launcher's process tree).
- **Android's limit on child processes**: Android 12 and later stop an app's child ("phantom")
  processes beyond 32. Ninja runs one job per worker, each two shells plus the compiler driver and
  compiler (or a waiting flock), so a build runs about 3 + 3 × workers + running jobs: 27 at 6.
  The suggested maximum is therefore at most 6 (the person may choose more, up to the cores, and
  the screen says what that risks); the live status and the receipt show the process count.
  Waiting jobs do not poll: one at a time looks for a slot, the rest sleep in flock, because
  under PRoot every process start goes through the one tracer the compiles need. The compile
  runs `ninja -k 0` with up to three passes, so a job Android or the kernel stops does not stop
  the others and runs again in the next pass; a real error repeats and is reported.
- **No network**: the kit provides every download the recipe uses, the environment has no
  resolver, and `azm-nonet.so` (preloaded in every step) refuses lookups and connections off the
  device and records them; a failed step names what it tried to reach. The kernel-level half is
  `azm-seal` (`guest/azm-seal.c`, compiled once on the device with the kit's own compiler): every
  step runs under its seccomp filter, which no process of the step can remove and which refuses
  socket() for every family but Unix and netlink (EACCES) and io_uring, so statically linked
  programs cannot reach the network either. It stacks on PRoot's own filter (a refusal wins over
  PRoot's tracing). Before each step its probe must show, sealed, no Internet socket and a working
  Unix socket; receipts, measurements and support bundles say "networkSeal": "seccomp". If a
  kernel ever refused the filter the step would run with the preload alone and say so (CI
  requires the seal).

**Device result (Thor, 2026-12-11):** measured 1-4 workers (3 min 47 s, 2 min 04 s, 2 min 05 s,
1 min 47 s for 12 objects, about 1 GB per job) and built the whole server at 3 workers in
2 h 09 min 44 s, once resumed after Android stopped it, sealed, with no network attempt; peak
3.09 GB of build memory, 15 processes, a 1.1 GB build folder; the programs report the pinned
revision.

**Deployed and played (Thor, 2026-12-14 UTC, v8):** "Use this build for the active profile" put
the device build into the Esteria custom profile (`Server build deployed kit=1597df17…
commit=ccb64f09…`, 2 s; the build screen then reads "This profile runs the server built on this
device"). The next session mounted those programs (a pointer that does not verify stops the start;
there is no silent fallback to the bundled server), started the authserver and worldserver with
the Esteria content and Eluna scripts, and the owner played about 20 minutes in the world (33,738
world renders) before quitting the client normally (exit code 0, clean close, 22 min session).
Still open in Phase 1: "Use the bundled server" (the rollback) tried once on the device. The
comparison with Trasc's numbers on the same device is optional and skipped (owner, 2026-12-14).

## Phase 2: named profiles (in progress)

Aligned with Trasc's named worlds (TRASC Android 0.10.0): profiles are made from templates,
each keeps its own files, and a template travels as a small JSON file.

- **Profiles and templates** (`core/.../profile/ProfileRegistry`): up to five named profiles in
  fixed slots p1 to p5 (a slot never changes with the name). Each records its name (1 to 40
  characters, one line, unique), a stable identity, the server template it was made from (Stock
  3.3.5a or Esteria custom, the two former fixed profiles), its client, and a repository and
  revision (empty for these templates, which build the app's pinned sources; later phases add
  templates that name an exact commit, never a branch). Stored in `named-profiles.properties`
  with Trasc's keys (`pN.name`, `pN.uuid`, `pN.family`, `pN.client`, `pN.repo`, `pN.ref`).
- **Switching** (`ProfileStore`): unchanged mechanism, now by slot. The active profile's state
  stays at the app's usual paths (so every reader and guard keeps its canonical-storage rules);
  a switch renames each component of the current profile into `profiles/<slot>/` and the
  target's back, journaled and crash-safe. Nothing is copied or deleted. This deviates from the
  plan's wording ("switching moves a pointer"): a rename moves only directory entries, never
  data, and keeping the active state at fixed paths avoids changing every path in the app.
- **Adoption**: storage from the two-profile launcher (v1 to v3) is adopted once at the first
  start: Stock 3.3.5a becomes p1 and Esteria custom p2, their parked folders are renamed to the
  slots, an interrupted switch of the old launcher is finished first, and the selection is
  rewritten last so an interrupted adoption runs again. A fresh install starts with the same two.
- **Profile choices**: the client language follows the profile (kept in its state, parked with
  it). A server built on the device is used per profile: "Use this build" copies it into the
  active profile's state (`state/built-server/`), so each profile keeps its own choice.
- **Screen**: Profiles · switch, add (name and template), add from a template file, rename,
  export template, remove (only an inactive profile that keeps no files; removing one with files
  waits for Phase 5's backups so nothing is lost by accident).
- **Templates**: `{"version": 1, "name", "family", "client"[, "repo", "ref"]}`, the same shape as
  Trasc's world templates; public settings only (no files, accounts or passwords), at most 16 KiB,
  strict UTF-8 JSON, unknown fields refused.
- Support bundles list the profiles by slot and template (names are the owner's labels and stay
  out), and which keep files.

## Setup, guide and build screens (v5)

The user's direction (2026-12-10): Setup as easy steps, the server first; the bundled server by
default with a call-out for building on the device; an integrated guide; on two-screen devices a
recommended bottom-screen monitor during builds, as the person's choice; screen pinning offered
with its benefits and caveats, the person decides; steps open in any order with the next one
highlighted and finished ones checked.

- **Setup steps** (`MainActivity`, `SetupReadiness`, `Ui.StepCard`): 1 Server · bundled or other
  (the bundled server is the default and shows ✓; "Or build it yourself" opens the build screen;
  "Use the bundled server" appears while a device build is in use), 2 Client, 3 World, 4 Extras ·
  optional, 5 Ready to Play. States come from the app's records, read off the UI thread every few
  seconds: the server the profile runs (bundled or `state/built-server`), how its client is
  present, the last world preparation's recorded result (and the Esteria map pack), operations in
  progress. The next required step is highlighted (Ready to Play once all are done); the
  controller lands on its main action; a fresh start opens on Setup until the profile is ready.
- **Guide** (`GuideActivity`): the bundled server and a device build compared, the whole process,
  the build step by step, the bottom-screen monitor (benefits), screen pinning (benefits and
  caveats), troubleshooting. Opens at a section; "Show the guide on the bottom screen" moves it to
  the second display.
- **Bottom-screen monitor** (`BuildMonitor`, `BuildMonitorActivity`): on by default (recommended)
  on two-screen devices, switchable in the pre-build check, Setup step 4, Options and the build
  screen. Holds the second display during a build or measurement (same mechanism as the game's
  bottom screen, never focusable): steps, progress, time left, workers, memory, processes,
  storage, battery, temperature, the latest output; stop needs a 2-second hold and close a
  1.5-second hold; dims after 10 minutes and drifts a few pixels; shows the result until closed.
- **Notifications**: the ongoing notification shows the step, a progress bar, the time left and
  the workers during a build; a separate audible notification ("Server build results") says when
  a build or measurement finishes, stops or fails.
- **Build screen** (`BuildActivity`): the pre-build check (charging, battery, storage with a fix,
  memory, temperature; the monitor and pinning choices; Start stays disabled below 1 GB free);
  one failure card with what happened and the action that helps (resume, free storage, export the
  support bundle, troubleshooting); the comeback card when Android stopped a build (resume one
  worker lower; the launcher asks once and its status strip offers it too); the measurement chart
  (`MeasurementChart`, fastest count with 1 GB free marked) and the build history from receipts,
  copyable; the screen stays on while building; pinning (`startLockTask`) after the monitor
  starts, unpinned when the build ends.
- **Launcher**: a status strip on every page (a build's step, percent and time left; another
  operation; a build Android stopped), long help behind "About this" toggles on Setup, Options,
  Play and the build screen.

## A client in the wrong profile (v6, v7)

The owner's first setup (v5 bundle) linked the Esteria client to the Stock 3.3.5a profile (p1);
stock world preparation needs the original 3.3.5a Wow.exe and stopped at step 3.

- **Fit record** (v6, `SessionService.recordClientFit`): linking or importing a client writes
  `state/client-fit.properties` (template, fits, the first reason, whether it looks like the
  Esteria client by its archive names). It lives in the profile's state, so it parks with it.
- **Clients from before the record** (v7): the v6 bundle showed a client linked under v5 with no
  record, and a failed preparation recorded as `"\nfailure=java.io.IOException: …"`, whose first
  line Setup read as empty, so step 2 kept its ✓. Now `core/.../diagnostics/RecordedFailure` reads
  every record format the app has written (host-tested), and the readiness worker checks a
  client without a record once per profile and client generation, reading only (no folder
  created, no record written). Order of evidence: the record, then that check, then (only without
  both) the failed preparation's text, which may be an earlier client's.
- **Moving a client** (`ProfileStore.moveToProfile`): one rename of `game` into the target
  profile's parking, then a switch to it; nothing is copied or checked again. A profile that was
  opened without a client parks the empty client store a reader created (folders only); v7 lets a
  client take its place (`parkedHasFiles`), while anything with a file or a link still refuses.
  The source profile's fit record is deleted with the move and the target's is written.
- **Profile moves and readers** (v7): a folder created by a reader between parking and restoring
  stops a switch ("both live and parked … exist"). Setup's snapshot and support exports wait while
  `SWITCH_PROFILE` or `MOVE_CLIENT` runs, and the Esteria map pack lookup no longer creates
  `server-data-work/esteria-maps` (Setup asked it every few seconds in Esteria profiles).

## Phase 3: source store and intake (design, first parts built)

- **Vault** (`core/.../source/SourceVault`, built): `vault/objects/<sha256>` holds every source
  input untouched, named by its SHA-256; `vault/index.json` records each object's size, kind and
  origins (a GitHub repository and exact commit, an imported file's name, or a download URL with
  the hash it declared) and the family detected in it. Objects are written to `vault/incoming/`,
  hashed while written, checked against an expected hash when one is known, synced and renamed
  into place; an object never changes, and adding the same bytes again only adds an origin.
  Shared by all profiles: a profile's sources name vault objects, so two profiles never keep two
  copies. Every build will start from the vault.
- **Family detection** (`core/.../source/SourceFamily`, built): from an archive's member names
  (ZIP or tar.gz, GitHub's single top folder ignored) it recognises AzerothCore (`acore.json`, or
  its worldserver app with `data/sql/base`), TrinityCore (`src/server/worldserver` with
  `sql/base/auth_database.sql`) and CMaNGOS (`src/mangosd` with `src/game`), and reads the commit
  GitHub writes into its archives (the ZIP comment; the tar's pax `comment` record), so an
  imported GitHub ZIP is tied to its exact commit.
- **GitHub intake** (built, v9; `core/.../source/GitHubSource`, `SourcePlan`, app `SourceDownloads`,
  Options → Server sources): repository (owner/name, a github.com address or git@github.com:…) and
  an exact 40-hex commit; a branch or tag is looked up once (`api.github.com/…/commits/<ref>`), its
  commit shown and recorded with the name it came from, and the name never selects anything. Two
  choices, each showing its links first: the lookup (the branch lookup, `.gitmodules` from
  raw.githubusercontent.com at the commit, and GitHub's contents listing for each submodule path,
  which gives the commit the parent records; nested submodules to depth 3, at most 32; a submodule
  hosted outside GitHub stops the lookup), then the downloads (one `github.com/<repo>/archive/
  <commit>.zip` per repository and commit, served from codeload.github.com). "Allow download" runs
  them in the app (only api.github.com, raw.githubusercontent.com, github.com and
  codeload.github.com; every redirect checked again; bounded; cancellable); each archive is kept only
  if it records the commit it was fetched for (git archive writes it). "Offline only" keeps the plan
  waiting in the vault (`plans/`) with the links to download elsewhere; imported archives that record
  the expected commits complete it. A complete source becomes a source set (`sets/<owner>_<name>_
  <commit>.json`: the top archive and each submodule's path, repository, commit and vault object),
  written only after every object is stored. An interrupted download resumes with what is missing.
  The tree listing the plan text mentioned is done as `.gitmodules` plus the contents listing per
  submodule path: the same commits, without reading a whole repository's tree.
- **ZIP intake** (built, v9): Import a source archive stores any ZIP or tar.gz untouched (only its file
  name is kept as its origin, and stays out of logs and support bundles); the detected family and
  commit are shown; an unknown family is kept but marked as not buildable. Check the stored sources
  hashes every object again.
- **Builds from the vault** (Phase 3/4 boundary): the build environment becomes its own pinned
  artifact (the Phase 1 kit carries it today), the family adapter supplies the recipe (CMake
  arguments, outputs, declared downloads), and `azm-build prepare` unpacks vault objects instead
  of a kit's source.

## Phase 4 candidate: From the Ashes (planning notes, nothing built)

The owner wants From the Ashes (FTA), a customized AzerothCore server, as one of the app's
servers. Its source, modules, Lua scripts and database seed go to
`Russianranger/fta_server_android`; its client data (`dbc`, `maps`, `vmaps`, `mmaps`, `Cameras`
and a `data` folder) stays out of Git. The owner's agent is still setting the repository up,
so no commit is pinned. Read-only inspection of `c514f1f` (2026-12-14) found:

- **Intake fits v9.** Public, one AzerothCore tree (`acore.json`; AzerothCore `7086d183…` with
  NPCBots in the core and 52 modules, mod-ale among them), no submodules, no Git LFS. A
  `git archive` ZIP of the commit is 307,861,211 bytes with 6,412 files, inside the vault's
  limits (4 GiB an object, 400,000 members); `SourceFamily` reads it as `azerothcore`.
- **Build inputs.** The one declared download is mod-ale's Lua 5.2.4 (FetchContent, SHA-256
  `b9e2e4aa…`, the file the Esteria kit carries); LuaJIT (a git FetchContent) is used only with
  `LUA_VERSION=luajit`. Only each module's `src/` is compiled (`ConfigureModules.cmake`), so
  mod-warcraftxl-gameobject-editor's Windows `client-native` tool is not built.
  mod-azercore-ops runs `git` itself at configure time and records `unknown` without it. FTA has
  never been compiled with GCC or on Linux (its BUILDING.txt). Compile volume: 1,149 core and
  242 module `.cpp` files (33.4 MB) against EsteriaWoW `ccb64f09`'s 1,029 and 1,372 (46.5 MB);
  the largest single file is NPCBots' `bot_ai.cpp` (1.72 MB), the job to watch for memory.
  Esteria's core patches 0005, 0006 and 0007 pass `git apply --check` on `c514f1f`; 0001–0003
  target Esteria's Eluna gitlink (FTA uses mod-ale) and 0004 a module FTA lacks.
- **Client data formats** in the source: maps 9, `VMAP_4.8`, mmaps 20, the same as `ccb64f09`.
  The stock map extractor reads only fixed archive names (common, common-2, lichking, expansion,
  patch, patch-2 … patch-5 and the locale archives), so a custom patch under another name would
  be skipped if the data were regenerated from the client.
- **Database seed.** `data/sql/base/db_{auth,characters,world}` (about 0.7, 46 and 552 MB of
  SQL; MySQL 8.4.2 exports) and `data/sql/updates` (16 MB). Three world tables are split into
  `.partNN.sql` files whose part 1 holds the DROP and CREATE, so files must run in name order:
  AzerothCore's `DBUpdater::Populate` sorts them; the app's own journalled baseline import must
  as well. 546 of the 805 SQL files keep CRLF bytes on purpose (the updater hashes them against
  the seed's receipts). `trigger-trg_ct_spellshim_bi.sql` creates a trigger: the app's mysqld
  (`runtime/mysql_service.py`) leaves MySQL 8.0's binary logging on and the app's database user
  has per-database grants only (`runtime/mysql_bootstrap.py`), so MySQL would refuse it unless
  binary logging is off or `log_bin_trust_function_creators=1`. No module SQL is in the tree.
  FTA has no playerbots database. The seed has four accounts (ADMIN and AHBOT at GM level 3,
  BILLY, BILLY2; the author's passwords) and 12 characters; Auctionator is set to
  `CharacterId = 2`, `CharacterGuid = 5`, so AHBOT stays. Realm 1 is `127.0.0.1:8085`.
- **Configuration.** `src/server/apps/worldserver/worldserver.conf.dist` equals
  `configs/worldserver.conf` (2,723 settings, under `ServerConfigFile`'s 4,096; Esteria has 603),
  so the app's overlay on the `.dist` keeps FTA's values. 49 module configurations hold 954
  settings. Both servers bind `0.0.0.0` (the app forces `127.0.0.1`). Heavy for a phone:
  `NpcBot.WanderingBots.Continents.Count = 3000` (FTA's own comment suggests 300–800 to start),
  wandering battleground bots on, Auctionator sellers of up to 10,000 auctions each for Alliance
  and Horde and 18,000 neutral, each cycling every minute, `MapUpdate.Threads = 4` (the app
  sets 1). On the Thor (15,255 MiB) Esteria's worldserver
  held 3,877 MiB beside a 1,572 MiB client when Android's low-memory killer ended v48.
- **Lua and client side.** `ALE.ScriptPath = "lua_scripts"`; the AIO server is version 1.75 and
  its client half is not in the repository. Client addons in the tree: `client-addons/`
  (AshenBotUpgrade, PaperDollAH), DinkleIP (mod-individual-progression), PocketPals (333 TGA
  files, 178 MB) and AzerCoreOps; mod-questie-bridge and mod-dbm-fta-bridge expect Questie and
  DBM. The server's `dbc` must come from FTA's data, matching the FTA client's patches.
- **Licenses.** Core GPL-2.0; modules: 15 MIT, 10 AGPL-3.0, 4 GPL (mod-ale GPL-3.0), 23 without
  a license file. Built on the device, never redistributed.

What the app needs (Phase 4): an AzerothCore family adapter with an FTA recipe (CMake options,
Lua 5.2.4, the applicable core patches plus whatever a first comparison build finds), a profile
template naming the repository and an exact commit, a client-data pack imported and checked
(names with exact case, formats, per-file hashes), an FTA client fit rule, the baseline import of
the seed in name order followed by `dbimport`, the trigger setting, server settings without
playerbots and with device defaults for bot and auction load, and `ALE.ScriptPath` pointing at
the source's `lua_scripts`.

Path to an FTA profile (2026-12-16, after the owner stored FTA `c514f1f` from its ZIP in v9 and found
no template to make a profile from):

1. **Revision 10: FTA builds on the device.** The build-kit workflow takes a recipe (`fta`:
   `profiles/fta/sources.lock.json`, the Esteria configuration without `-DELUNA=ON`, core patches
   0005 and 0007); its CI comparison build checks GCC 13 on ARM64 before the Thor spends hours.
   The app pins the FTA kit beside the Esteria kit; Server builds shows one page per kit (each
   keeps `builds/<kitId>`); a deploy stays Esteria-only, so an FTA build waits in its folder.
   Also the GitHub lookup fix (the commit lookup asks for `application/vnd.github.sha`).
2. **FTA profile template** (the larger part): runtime content from the stored source at the
   build's commit (`data/sql`, `lua_scripts`, `configs/modules`; the kit's compile subset leaves
   them out), client data imported from FTA's Data folder or generated with the build's own
   extractors (one choice per profile), the database (the three `acore_*` databases, no
   playerbots; the seed in name order, then the build's `dbimport`; the trigger setting),
   settings (the build's `worldserver.conf.dist` with the app-managed keys, FTA's module
   configurations, device defaults for bot and auction load, `ALE.ScriptPath`), the client (fit
   rule for FTA's addons; ConsolePort per profile), then sessions as for Esteria.
3. **Builds from stored sources**: the app assembles a kit on the device from a source set (the
   environment and the Lua download from an imported kit, the compile subset from the vault
   archive, the recipe and patches from the APK), so a newer FTA commit needs neither CI nor a
   new APK.

Owner decisions (2026-12-16):

1. **Client data: either way, one choice per profile.** The app offers both, importing FTA's
   Data folder or generating the data on the device from the FTA client, and the profile
   records which one it used.
2. **Adaptations: either way.** A profile may pin a commit of the owner's FTA repository that
   already carries its Linux/Android fixes, or apply patches from this repository on top of
   the pinned commit. Either way the commit is exact and any patches are hashed and recorded
   (AGENTS.md, AzeRRothMulti section). Third-party server repositories stay patches-only.
3. **Keep the seed's accounts** (ADMIN, AHBOT, BILLY, BILLY2): FTA's server functions use them.
   The app's account step creates the player's own account beside them; it never adopts or
   resets an existing account (`runtime/provision_local_account.py`), and the servers stay
   bound to `127.0.0.1`. The seed's next account id is 506 and its 12 characters belong to
   accounts 1–4 (AHBOT's is GUID 5, Auctionator's `CharacterGuid`), so the step's inheritance
   checks have nothing to trip on.
4. **Addons: FTA's client carries its own; the app adds ConsolePort.** The app does not install
   FTA's addons (the client fit check can confirm they are there, AIO's client half matching the
   server's 1.75). It adds ConsolePort and its setup addon, and leaves its ConsolePort out when
   the client folder already has one: the rule `ClientLaunchView.BundledAddOns` already applies
   to the Esteria profile (the folder's own AddOns win; a user's ConsolePort is never mixed with
   the bundled one). Today `ControllerAddOnsSetup` and the Controller layout option are tied to
   the Esteria profile, so FTA needs them per profile; whether the setup addon's calibration
   fits a client's own ConsolePort version needs checking when that case appears.

## Roadmap: servers without app changes (2026-12-21)

The owner asked for work that can be done without device tests, towards the original goal: servers
run with minimal need to develop or tune the app each time. The measure: adding an AzerothCore
server, or moving one to a newer commit, needs no code change and no new APK.

**What a change costs today.** Moving Esteria from `ccb64f09` to `a53fb1b5` (v11) took eight commits,
edits to ten build, pin and script files, three hours of CI and a new APK. `ServerProfile` knows two
servers; 58 lines in 20 Java files branch on "stock or Esteria". The guest server step
(`runtime/esteria_server.py`) is nearly general already: 6 of its 676 lines name an Esteria-only
feature, the rest follows AzerothCore's own `dbimport` and `.conf.dist` files.

**Defect found in v11.** v11 is the first version that changes the server under a prepared
database, and there is no update path: `EsteriaServer.prepareDatabase` returns the old receipt
as soon as one exists, so 85 new SQL files (mod-battlemon, mod-seamless-ocean, mod-esteria-legacy,
mod-esteria-skate, mod-account-mounts, core pending updates) are never applied, and the receipt and
`accounts/local-player.json` keep `ccb64f09`. Every start then ends in
`GameSession.esteriaLogin` ("The Esteria database differs from the one its setup prepared"), if the
worldserver has not already aborted on a missing table. A profile created on v11 gets the full
schema. Nothing in CI starts the Esteria server or updates its database, so no check saw it.

**Owner's order (2026-12-21):** stages 1 and 2 ship together as v12, then stage 3 as v13. What v12
does and what proves it is in "What v12 does" below.

Stage 1, safe updates (v12, built):

1. **Update path.** On a changed server revision: stop, back up, run the new `dbimport`, check,
   then advance the database receipt and the realm and account records together; on failure restore
   the backup and say why.
2. **Automatic backups** of accounts and characters before every update (plan item 12), kept in
   generations, exportable, with a restore that previews first (`tools/qualify_mysql_backup.py` has
   the dump and restore rules).
3. **Robot test** on `ubuntu-24.04-arm` with the app's own runtime and helpers: database, both
   servers, then a scripted client that logs in, creates a character, enters the world, moves, logs
   out and finds the character again after a restart. Data: AzerothCore's public v20 archive plus
   EsteriaWoW's own DBC snapshot (the app's Data.zip path). The update case starts from the
   `ccb64f09` bundle (artifact 15981345299, kept until 2027-03-06). The Android 13 ARM64 container,
   which today checks only the stock database, runs the app's own Esteria steps before a release.
   Existing pieces: `tools/auth_protocol.py` (logon), run 42491096080 (stock world start).

Stage 2, servers as files, From the Ashes first (v12, built):

4. **Recipes instead of code.** One file per server: source and exact commit, build options and
   patches, database steps, settings and their device defaults, Lua folder, data options, client
   layout, addons. Stock and Esteria become the first two; an AzerothCore source without a recipe
   gets a default one. Recipes import as files (Profiles, "Add a profile from a template file").
5. **From the Ashes recipe**: seed in name order, trigger setting, module configurations, both
   data options, `ALE.ScriptPath`, ConsolePort per profile, lighter bot and auction defaults. CI can
   start it only with stock DBCs, because FTA's data is not on GitHub.
6. **Both kinds of client** ("Two kinds of client" below), chosen per profile: our own client in the
   ordinary layout, and a runner for a server's own Windows client, first proven in CI with a real
   3.3.5a `Wow.exe` up to entering the world. FTA offers both, to be compared on the device.
   For our own client: both client builds use EsteriaWoW's 254-slot containers; FTA, like
   unmodified 3.3.5a servers, has 36. `verify_protocol.py` refuses FTA with the shipped stock client
   and passes it with a 25-quest, 36-slot layout (215 player fields). The client source has that
   layout as its default (`WOWDECOMP_CONTAINER_SLOTS`), so one more build serves every ordinary
   server; the app picks the client from the source's `UpdateFields.h`.

Stage 3, no app version needed (v13, built; "What v13 does" below):

7. **Builds from stored sources** with one shared toolchain kit: a new commit is downloaded, built
   and updated on the device, without CI or an APK (step 3 of "Path to an FTA profile").
8. **Client packages imported like build kits.** The client needs Microsoft's compiler, so it stays
   a CI build, but an Esteria client update no longer needs a new app. The planned version 2 of the
   client arrives the same way.
9. **Self-tuning and plain failures.** Bot, auction and thread defaults from the device's memory;
   one step down after Android ends a session for memory; each failure names its cause and offers the
   fix. Calibrated in CI under memory limits.

Finish line: an AzerothCore server the app has never seen, added by link and recipe alone, passes the
robot test. TrinityCore and CMaNGOS adapters follow the same recipe format.

**Only the device can show** graphics, controller, heat, memory beside the real client and compile
speed. Those are batched into one session after v12 and one after v13.

## What v12 does (2026-12-22)

**A recipe describes a server** (`config/server-recipes/*.json`; `runtime/server_recipe.py` and
`core/.../profile/ServerRecipe` read the same file). It names the source and its exact commit, where the
programs come from (the bundle in the APK or a build kit), which parts of the source hold SQL and
scripts, the data layout, which clients fit, where DBC tables and terrain may come from, the database
collation and SQL corrections, and its own configuration values. Shipped: Stock 3.3.5a, Esteria, From the
Ashes, and `azerothcore`, the default for sources without one. Others import as files. A value with a
placeholder (`{content}`, `{data}`, `{state}`, `{db:name}`) belongs to the installation and is reserved; a
plain one is a starting value Server settings may change. FTA starts with 300 wandering bots, 5,000
auctions every 5 minutes and 2 map threads instead of 3,000, 38,000 every minute and 4.

**Updates.** When the profile's server revision differs from its database's, the next start or Prepare
(1) copies the whole database directory (`state/update-undo`), (2) backs accounts and characters up,
(3) runs the server's own `dbimport`, (4) moves the database record, realm and account records forward and
(5) refreshes the DBC tables beside the installed maps. A failure, a cancel or a kill at any point puts the
copy back; the copy goes away when the servers have run on the new database. Backups
(`state/backups/<time-id>`, the newest six automatic ones kept, the owner's own always) have a character
preview, export to a file, import, and a restore that backs the present up first.

**SQL that does not fit.** `dbimport` runs in its dry-run mode, which applies everything and carries on
past a failing file. Failed files run again once the others are in, if what they did before the failing
statement may be done twice (`repeatable`). A module's world content that still fails is left out and named
in the database record, the log and the status; a core file, an accounts file or a characters file that
fails ends the step, which is undone.

EsteriaWoW `a53fb1b5` needs all of this. Reported to the owner, for the server's own repository:

- `modules/mod-seamless-ocean/data/sql/db-world/seamless_islands_move.sql` names the author's development
  databases (`housing_dev_world`, `housing_dev_characters`), and its `_undo.sql` lies beside it, so the
  updater would apply both. The Esteria recipe maps the names and skips the undo file.
- `mod-battlemon`'s `2026_11_28_04_battlemon_breeding_pen.sql` and `2026_11_28_07_battlemon_housing.sql` use
  `housing_decor_catalog`, which `rev_20261117020000000_housing.sql` creates later in name order. They are
  applied second.
- `seamless_islands_graveyards.sql` and `_2.sql` insert spawns 9840050 to 9840057, numbers other modules'
  spawns already have in a new database. They are left out: those islands have no spirit healers.

**v11 cannot set up or update an Esteria database at all** (the first of these files stops it). v12
repairs that; nothing in v11's profiles needs to be removed.

**Two clients.** `ClientRuntimeSetup.forRecipe` picks this app's client by the server's layout: Esteria's
(1000 quests, 254 slots) or the standard one (25 and 36; wowdecomp_esteria `d71c03a`,
`profiles/standard-client`), which shares the Esteria bundle's shader translator. A server's own Windows
client runs through `runtime/windows_client.py`: it starts in a view of links, so the linked folder is only
read; its settings, caches, logs and small configuration files live in the app; its realm list names this
device; the app's AddOns join unless the folder has a ConsolePort; x86 runs through the packaged FEX, and
Direct3D 9 through DXVK 1.10.3 (`runtime/windows-client/sources.lock.json`) in a prefix of its own. The app
asks once for each client program, by its SHA-256, and types the password on the login screen when the
player chooses Log in from the gear.

**On Android 13 ARM64 under PRoot, with the installed app's own code** (`azerrothmulti-android.yml`, run
50970828720 on the signed build's package; no screen, no graphics chip):

| What | Result |
| --- | --- |
| Esteria from the APK, public Data.zip | New database 188 s; servers ready in 20 s; played, restarted, updated from an older record behind the undo copy, backed up, restored; the same character in the same place each time |
| From the Ashes from its stored source and a finished build, data folder outside the app | New database 91 s; servers ready in 20 s; the same steps; every stop saved |
| A server's own Windows client (32-bit stand-in) | Windows set up in 27 s; two sessions: display, sound, controller mapping, typed login, saved settings, Alt+F4 |

This test exists since v12 and runs before every release. It found faults that no Linux test could, all of
which would have stopped v12 on the device:

- 32-bit Windows programs crashed at once: FEX counts the processors in `/sys/devices/system/cpu`, which
  the guest did not have.
- Every step on the database ended in an error after it had succeeded: it asked for a longer orderly stop
  than the process rules allow.
- From the Ashes could not be prepared: its source and content folders were not among the mounts a guest
  may have. Its data folder was refused for lying outside the app's storage.
- World data from a server's own folder, or from the client, was refused for `CharVariations.dbc`, which is
  an empty file in every 3.3.5a client (found by the new-server run 50965418821).

**On native ARM64 Linux in CI (no Android, no PRoot, no graphics chip):**

| What | Run | Result |
| --- | --- | --- |
| Esteria `ccb64f09` to `a53fb1b5` under an existing character | robot player 50953510159, update | Undo copy 5 s, backup and update 21 s, tables 5 s; the same character in the same place; backup and restore |
| New Esteria database at `a53fb1b5` | same run, fresh | Two files applied late, two left out; played, restored |
| From the Ashes built from its kit | same run, fta | Servers ready in 15 to 18 s, worldserver 2.2 GB; played, restarted, restored. Public DBC tables with 1,641 stand-in models, because FTA's own data is not public |
| A 32-bit client program through the runner | Windows client 50955884032, standin | Prefix in 12.5 s; drew through DXVK, logged in with the typed password, saved in the app, closed on Alt+F4, twice; the folder unchanged |
| Database updates, undo, backups on a real MySQL 8.0.46 | `tests/test_server_backup.py` | 8 tests |

FTA's worldserver crashes on exit after its last database connection closes (its own shutdown, seen on
every run). `esteria_server.py run` therefore reports whether everything was saved, and the app calls a
stop that did not save a failed one.

**Not proven at v12:** a real `Wow.exe`. The public client's web server refuses CI machines; its torrent does not
("A real `Wow.exe`, played once" below). On the device: graphics with Turnip, the client's
memory beside the server, speed and heat.

**From the Ashes' client (new finding, `c514f1f`).** FTA's players run a patched 32-bit `Wow.exe` with
`WarcraftXL.dll` and an own `d3d9.dll`; the app runs its own ARM64 client instead. Glider movement,
loot beams, reforge tooltips and the 1024 face atlas live in that patched client, and some FTA models
(the Thermal Anvil) stay in the MD21 format that WarcraftXL converts. The server reaches those
features through ordinary addon messages and adds no opcodes (`NUM_MSG_TYPES` 0x521), so the base game
should run without them; unproven. Our client loads any `patch-<name>.MPQ` and has an MD21 converter
for Retail data; whether that covers models inside patch archives needs a check. FTA adds races 9, 14,
17 and 22 to 26, also to be checked against the client. With its own `Wow.exe` none of this needs
porting. FTA's launcher notes already start that `Wow.exe` through Wine on Linux; its deploy notes also
name a helper program, `WarcraftXLHost.exe`.

## What v13 does (2026-12-22)

**One set of build tools for every server.** The toolchain kit (`azerrothmulti-toolchain-kit.yml`, pinned in
`app/src/main/assets/build-kit/kits/toolchain.kit.json`, kit `21cc6ddeae40…`) holds the build environment of
the older kits, byte for byte, without a server in it. The app makes the server's own part itself
(`runtime/source_kit.py` in the server runtime, `runtime/SourceKits`): from the source in the vault at one
commit, its submodules and any modules of their own, the recipe's build options, and the recipe's patches as
far as they fit that version (one the source already has, or that does not fit, is left out and named). A kit
made this way is a kit like the others: every file hashed, the same guest steps, no network. What a source
declares as a download and the tools do not carry is named before the build, and fetched only on the owner's
word, with every address shown and the declared hash checked.

**Versions.** A profile knows the repository and commit it runs. The build page lists the versions stored for
its server, "Look for a newer version" asks GitHub for the latest commit, and a build can be put to use when it
finishes. With the programs come that version's own database files, scripts and data tables, unpacked from the
same source. The next start updates the database behind the undo copy of v12. Until the new servers have run
once, "Go back" returns to the version before with the database as it was; after that a database only goes
forward, by commit date, and an older version is refused. Compiled objects are kept (`builds/ccache`, at most
3 GB) and used again where the code is the same.

**Client packages.** A build of the app's own client may come as a ZIP: what a client build makes
(`client-bundle.json`, `client-runtime/`, and `shader-tools/` when it brings its own translator). Its
descriptor names the server layout it speaks and pins every file; the descriptor's SHA-256 is its identity.
The app stores it only when every file matches, says which servers it fits, and runs it only after its owner
allowed exactly that package. Each profile chooses its client build; the app's own always stays. A package of
a kind this version does not know is refused by name, so version 2 of the client can bring a new kind.

**Server load.** `esteria_server.py --load 0..3` limits, in any AzerothCore server that has them, computer
players (80, 40, 20, none; under both names mod-playerbots has used), wandering NPC bots (300, 150, 75, none),
auctions per house (2,000, 1,000, 500, 200) and map threads (2, 2, 1, 1). At 0 a recipe's own values stand and
only what no recipe describes is limited. The app starts at 0 with 10 GB of memory or more, at 1 with 6.5, at 2
with 4.5, else at 3 (`core/.../server/ServerLoad`), and goes one level down when Android ended a session for
memory: the world server or the game killed, or the whole app, which its exit record says at the next start.
Options → Server load shows and changes it; what the owner sets in Server settings always wins.

**Failures in plain words.** A failed server's last words travel apart from the message, and
`core/.../diagnostics/FailureCauses` reads known causes from them, from the database updater's report and from a
build's last pass: memory, storage, data tables or maps that are missing or of another version, a database that
lacks what this version reads, a taken port, an unreachable database, a check the server failed; missing
libraries and downloads, compile and link errors. Each comes with what helps, and the build page offers the
matching action. The texts are AzerothCore's own (checked against its source); anything unknown is shown as it is.
A port that already answers is refused at once: another program there would have been taken for the server.

**A server the app has never seen**: add a profile from the AzerothCore recipe, give it the repository's link
(and modules that lie beside the server), build, link the client, prepare. This is the roadmap's finish line, and
it passed on Android (table below).

**The app as its owner uses it** (`tools/android_app/screens.py`): on Android in CI the test opens every page and
screen, sets an Esteria profile up through its buttons, ends the world server and the app while they run, takes a
new server from its archive through a stopped and resumed build to a test-start, and exports the support bundle,
which must not name a profile. The pictures it prints into its log are the first look at the screens without a
device. They showed the app's name broken over two lines, a server state written as raw data, and an address made
up for an imported archive; the reader itself could not read the launcher at all, because buttons were switched on
and off four times a second; and a build its owner stopped was recorded as a failed one, so the page did not offer to
go on with it (all fixed). A support bundle leaves out profile names in every fact and log line, also of profiles
renamed or removed since and of lines older versions wrote.

**A profile that never started again** was the worst thing this test found, and every version since v1 has it (the
Esteria app too). A world server marks its realm as not ready while it starts. When Android ends it just then, the
mark stays; the authserver marks the realm offline as well, finds none it may offer and ends, at every later start.
The helper now reasserts its realm before every start, and both the robot test and the Android test end a starting
world server on purpose.

| What | Run | Result |
| --- | --- | --- |
| Host checks and package, versionCode 13 | 51024835759, 51024835820 at `fd55e08` | success |
| Servers built from stored sources with the toolchain kit, ARM64 Linux, each played by the robot, ended while starting, restarted, backed up and restored | 51006230824 | AzerothCore in two versions: compile 765 s, then 754 s with 166 of 1,145 objects reused; world server 1.3 to 1.4 GB, ready in 8 s. With mod-playerbots: compile 2,474 s; 3.7 GB at load 0, 3.0 GB at load 2 (4.0 to 4.1 GB without limits, in earlier runs). From the Ashes: 1,302 s, 2.2 GB, ready in 15 to 17 s. EsteriaWoW `a53fb1b5`: 4,674 s, 2.7 GB, ready in 56 s, later 15 s |
| Robot player: Esteria new and updated (the bundle in the app), From the Ashes (its older kit) | 51004724497 | success |
| The installed APK on Android 13 ARM64 under PRoot: Esteria, From the Ashes, stand-in Windows client, client package | 51027362359 | success |
| The same: an AzerothCore commit the app has never seen, from its archive and the toolchain kit to play, then a newer commit, back to the first, and forward for good | 51027362359 | success; 16 min 15 s on four cores, the newer commit 15 min 30 s with 166 of 1,145 objects reused; ready in 12 s; the older version refused at the end |
| The same: the app's own pages and buttons (`screens.py`) | 51036732176 | success; Esteria ready in 65 s, then 20 s; the never-seen server built with one stop in 18 min 44 s and ready in 12 s; the support bundle names no profile. In 51027362359 this test had lost its way on a page near the end (a swipe a busy screen missed), so it was repeated on the same package with a more patient scroll |
| Stand-in client under Wine and FEX on ARM64 Linux | 50975905336 | success |

**Not proven at v13:** a real `Wow.exe` ("A real `Wow.exe`" below: v13's servers crash it at the character screen); on
the device graphics, speed, heat, memory beside the client, and whether the lighter load is enough there. The lookup at GitHub runs only on a device, because the Android fixture has no network.

**One session on the Thor, for v12 and v13 together** (a support bundle after each step that surprises):

1. Install over what is there. Esteria: start it; its database moves from `ccb64f09` behind a backup, the character
   stands where it stood.
2. From the Ashes: import the toolchain ZIP once, build, use the build. Note the time, heat and lowest free memory
   (Build history). Prepare with FTA's data folder, then test-start.
3. From the Ashes with the app's own client: login, movement, controller, ConsolePort, races 9, 14, 17 and 22 to 26,
   the Thermal Anvil's model. Then with its own `Wow.exe`: does it draw, does it take input, how warm and how fast is it,
   what memory is left beside the server.
4. Look for a newer version of a server over the network, and leave the game with Quit both times: saved, and it starts again.

## A real `Wow.exe`, played once (2026-12-22)

On the owner's word, for one run (`azerrothmulti-windows-client.yml`, `play=public-client`, run 51102311479): the public
ChromieCraft 3.3.5a client, 17.7 GB, by its project's own torrent (description `2ba2833b…`, pinned in
`tools/public_client.py`), started by the app's runner in the app's Wine filesystem on GitHub's ARM64 Linux, beside real
servers. The client was deleted with the machine; only pictures and logs were kept. `Wow.exe` is build 12340, SHA-256
`aa63a575…`. The run is marked failed because the client did not get into the world.

| What | Result |
| --- | --- |
| The program under Wine and FEX | Runs as it is: first picture 9 s after its start, later 4.6 s; film, login screen with its scene, realm list and character screen drawn correctly through DXVK (about 2 pictures a second, all on the processor there) |
| Login | The filled-in name and the typed password are accepted, on AzerothCore `46f7c899` and From the Ashes `c514f1f` |
| Closing | Alt+F4 ends it in 5 s with exit code 0, and its settings stay in the app |
| Memory | 445 MB resident, 27 to 29 threads |
| Into the world | No. With Warden on, as in every AzerothCore configuration and in v13: `ERROR #132 … 0xC000001D (ILLEGAL_INSTRUCTION)` outside every module right after the character list, in four of four starts. With Warden off (the second part, From the Ashes): no crash, but the client stopped at its list of one realm, which the test did not choose from |

**Warden** is the server's check for cheats. It sends the client a piece of x86 code to run, and that code dies under
translation. This app's own client answers nothing at all; AzerothCore `46f7c899` throws such a client out ten minutes
after it entered the world (`Warden.ClientResponseDelay`; the robot, made to behave like it, was thrown out in run
51093123629). From the Ashes `c514f1f` and EsteriaWoW `a53fb1b5` do not have that limit yet, newer versions may. On a
player's own device there is nobody to check, so the app's servers start with `Warden.Enabled = 0` since v14. The owner
can switch it on in Server settings.

## What v14 does (2026-12-22)

What that run showed, and what an evening with such a client showed after it:

- **Warden is off** on every server the app runs (above). v13 crashes a real `Wow.exe` at the character screen.
- **Straight to the characters.** The server says what its realm is called, and the runner writes it into the client's
  settings (`realmName`). Without it a client that already has a character stops at a list of one realm.
- **A crash says why.** A client that crashed waits behind a window of its own. The runner notices its crash report, ends
  it, and the app names the error. The support bundle takes the report without the lines and names that say who plays,
  with what the client logged about its connection, picture and sound (`client-report.log`). The Direct3D log, meant for
  the bundle since v12, had been refused there as an unknown role.
- **The film of a first start** can be skipped from the gear: with the ConsolePort layout no button is Esc before the world.
- **The reason is what the launcher shows.** `tools/android_app/play.py` plays an evening as the owner will, through the
  app's own buttons on Android: a From the Ashes profile with its built server, a client folder on the device's storage
  (the stand-in as its `Wow.exe`), link, allow, prepare, start, log in, stop, start again and crash. Its first run found
  that the launcher said "stopped with recovery checks required" where the reason belonged. Following that up showed that
  a client Android ends for memory did not count as one, so the server's load stayed as it was; now it does. A client that
  closed when asked, without a crash report, counts as closed whatever number it leaves.

| What | Run | Result |
| --- | --- | --- |
| Host checks and package, versionCode 14 | 51150086247, 51150086171 at `ed6a666` | success |
| The installed APK on Android 13 ARM64 under PRoot, every job (screens, play, client, package, Esteria, From the Ashes, a never-seen server) | 51167319513 | success |
| Of these, the evening with a server's own Windows client (`play`), drawn by the runtime's software driver because the fixture has no graphics chip | 51167276301 and 51167319513 | success: ready to play 160 s after Prepare was tapped, the game on the screen 27 to 36 s after Start; password typed, realm known, folder unchanged, saved and closed; a client without a driver and a crash each named in the launcher; the support bundle names neither account, folder nor profile |
| Stand-in client under Wine and FEX on ARM64 Linux, with a crash | 51167378270 | success |
| The test for a real client, rehearsed with the stand-in on AzerothCore and From the Ashes, as the app sets them now | 51138781665 | success |
| Robot player: Esteria new and updated, From the Ashes | 51145472211 | success |

**Not proven:** that a real `Wow.exe` enters the world; it has not been started again since the fix. On the device,
graphics, speed, heat and memory. The list for the session on the Thor above stands, with v14 in place of v13.

## Two kinds of client (owner decision, 2026-12-21)

The owner expects a version 2 of the client, a decompiled one that changes how the client runs, with
details still open, and wants the app able to use either our own client or a patched `Wow.exe`, so that
it works with more kinds of servers. A profile's recipe names its client type; the rest of the app
asks that type instead of assuming `WowClient64.exe`:

| Question | Our own client | The server's own Windows client |
| --- | --- | --- |
| Where from | A package in the app or imported (today's builds, later version 2) | The linked client folder, never changed |
| Program | ARM64 `WowClient64.exe` | `Wow.exe` (32-bit) or a 64-bit build, with its DLLs and helper programs |
| Processor | Native | FEX inside the packaged Wine |
| Graphics | Own Vulkan renderer, shaders translated beforehand | Direct3D 9 through DXVK on Turnip, no shader step |
| Data layout | From the package's `limits.json` | 25 quests, 36 slots for build 12340 unless the recipe says otherwise |
| Login | Automatic (`LocalAccountHandoff`) | Realm list written by the app, name filled in, password typed through the app's keyboard input |
| App extras | Companion, stall watch, frame limit argument | Frame limit through `Config.wtf`; companion later, if an addon alone can feed it |

Shared by both: Wine, driver, display, sound, controller mapping, ConsolePort, the launch view that
keeps the client folder unchanged, and everything on the server side. Settings (`WTF`), caches and logs
are kept per client type, so a profile can switch between them. A server's own program is other
people's code, so the app shows its name and hash and asks once before the first start and again when
the file changes. Version 2 needs only a new package if it is an ARM64 build; a Windows-only build could
use the second column.

**Probe (`runtime/windows-client-probe`, CI run 50923370141, ARM64 Linux, offline, the exact packaged
Wine 10.13 with FEX 2510).** 32-bit and 64-bit x86 programs run. A Direct3D 9 window through DXVK 1.10.3
draws the right picture in both, on the packaged software Vulkan driver (Shader Model 3, about 51,000
draws a second). DXVK 2.7.1 does not start on that old driver; the device's Turnip is Mesa 26.1.4 and
is untested with either. Speed against native ARM64 code: integer 83 %, indirect calls 60 %, SSE floating
point 25 %, x87 floating point 16 % with `FEX_X87REDUCEDPRECISION=1` and about 100 times slower than
that without it, so the runner must set it. Setup needed in the prefix: both FEX libraries in `system32`
and the `HKLM\Software\Microsoft\Wow64` values `x86` and `amd64`. DXVK belongs in the prefix's system
folder rather than beside `Wow.exe`: FTA ships its own `d3d9.dll` there, a proxy for native Direct3D 9
that should load the system one (to confirm with the real files).

A real `Wow.exe` runs up to its character screen ("A real `Wow.exe`, played once"); that it enters the world, and on the
device under PRoot with Turnip its speed, heat and memory beside the server, are still unproven. A stand-in client program
has proved the runner itself ("What v12 does").
