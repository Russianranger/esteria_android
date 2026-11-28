# multi-profile branch: client folders linked in place

This branch adds a second way to supply the build 12340 client. **Link client folder** reads the client where it already is, for example on an SD card, instead of copying it into app storage. **Import client folder** and **Import client ZIP** work as before and remain the fallback. It is the first step of the multi-profile plan (one launcher, several server profiles); the profile registry itself comes after this has been tested.

Status: implemented, with host tests and green CI. No linked folder has been read on an Android device yet. The ARM64 package workflow builds an unsigned candidate at versionCode 30 and does not sign or publish anything.

## What changes for the owner

- **Setup → Link client folder · SD card, no copy.** A short explanation comes first. Android then asks once for **All files access** (Android 11 or newer), the folder picker opens, and Esteria checks the folder in place. Every linked file is read once to verify it and record its SHA-256. Nothing is copied, and nothing in the folder is written or changed.
- **The current client stays in use until the check finishes.** An interrupted check resumes where it stopped: link the same folder again.
- **Prepare once after linking.** World data and shaders are bound to the client generation, so the first **Prepare / fully verify** after linking rebuilds them from the linked folder, as on the first install.
- **Keep the card inserted** while you prepare and play. Before each launch or preparation step, Esteria checks that the folder is present and that every linked file still has its recorded size and modification time. If the card is missing, the message says so and nothing starts. If a linked file changed, the message asks you to link the folder again. Removing the card during play, preparation or linking stops that work at a safe point; saves are kept.
- **Sharing the folder with Winlator.** `WTF`, `Cache`, `Logs`, `Screenshots`, `Errors` and `realmlist.wtf` are left out of the link. Esteria keeps its own settings, caches and realm list in app storage, so another emulator can play from the same folder without invalidating the link. Changing a game archive does invalidate it. Linking again then reads only the new or changed files.
- **Getting the storage back.** **Tools → Check reclaimable storage** now also lists unused client copies: an import replaced by a linked folder or a newer import, and the unselected source that a stock selection leaves behind. **Trim obsolete files** removes them. The client in use (imported or linked), its overlay bases, saves, unfinished imports and world work are kept. A removed copy can be imported again. Trim only after a linked session has worked for you.
- **Switching back.** Importing a client folder or ZIP makes the imported copy current again. The linked folder is left as it was.
- **Limits.** Linking needs Android 11 or newer and a folder on this device's storage, an SD card or a USB drive, chosen through the system picker. Folders from cloud providers and other apps can only be imported. A linked folder supports the stock profile. The custom-UI profile needs an imported client, and content overlays need an imported base. Reading from an SD card can make loading slower than from internal storage.

## How it works

A linked client is an ordinary import generation under `game/generations/<id>`, so every existing identity, receipt and stale-check contract still applies:

- `complete` and `journal.tsv` have the usual format. The journal records each linked file's size, modification time and SHA-256, read from the folder itself. The generation id covers the folder's real path and each file's path, size and time.
- `linked.tsv` (new) records the volume label, the folder's real path and a list of binds: whole folders where every file below them is linked, and single files elsewhere. At most 512 binds.
- `data/` holds only empty mount points with the client's names: directories and zero-byte placeholder files.

Every process that reads the client mounts the import store as before. `ProotLaunch.linkedMounts` adds one bind per entry in `linked.tsv` (`-b <card path>:<data path>!`) over the empty mount points, after a fast availability check. This applies to stock inspection, shader generation, world-data extraction and the game. PRoot resolves the most specific bind first, so helpers and Wine see the usual paths with real files, and nothing outside the selection. Java readers use `ImportedClientView`, which maps the data directory to the linked folder and hides unselected paths. `ProotProcess` keeps its private-path rule for every other mount; linked binds must lie under a private data mount and outside runtime state.

The stock profile's selection (Interface, fonts, unidentified overlays and so on) does not copy anything for a linked folder. It becomes a second linked generation that binds only the selected files, with journal hashes taken from the checked base. A full selection keeps the base generation unchanged.

Code: `core/.../importer/LinkedClient.java`, `ImportedClientView.java`, `GameDataImporter.linkFolder` / `linkSelection` / `unusedGenerations` / `removeUnusedGenerations`, `ProotLaunch.linkedMounts`; app side `LinkedClientFolders.java` (picker folder to real path, All files access), `SessionService.LINK_CLIENT` and the media-removal receiver.

## Evidence

Host only, at the commit that adds this file. All 32 core host test mains pass, including the new `linkedClientTest` (`core/.../runtime/install/LinkedClientTests.java`) on synthetic headers. These tests cover:

- linking a wrapped folder without writing to it or copying bytes, with journal hashes taken from the folder;
- client-written folders left out, and linking again after a patch reads only the new file;
- the stock selection as a filtered view, with zero bytes copied;
- refused changed overlays; detection of a modified file, a new archive in a bound folder, and a moved or missing folder;
- PRoot argv binding only selected files, after the data mount, with guest paths confined to `/esteria-data`;
- the launch view linking only selected archives, with client state in app storage;
- shader helper mounts using the linked view;
- overlays and custom UI refused on a linked base, and ordinary imports still copying;
- unused-copy removal keeping the current client, overlay bases, unfinished imports and files shared by hard link.

CI at `f21e9bd`: [launcher, host tests and lint](https://github.com/Russianranger/esteria_android/actions/runs/45778761593) and the [ARM64 package, versionCode 30](https://github.com/Russianranger/esteria_android/actions/runs/45778761620) pass. That covers the core tests above, app compilation, debug and release lint, release verification, and the retained-database job installing the debug APK on Android 13 ARM64. The persistent key signed nothing and nothing was published.

Not yet established: SD-card access through PRoot and Wine on the Thor, preparation or play from a linked folder, the media-removal stop, and loading speed.

## Startup speed

The owner's first session on the persistent-key v30 (`562e085`, support bundle `f44716fa…`, preparation speed Fast) reached the character screen, but took 522 s from **Start local game** to the client. Measured phases:

| Phase | Time |
| --- | --- |
| World admission (provider, data, shader and database checks) | 27.8 s |
| Shader integrity, then client launch checks | 6.1 s + 7.0 s |
| Database start | 15.8 s |
| Private world-data integrity index (first start only: 7.3 GB re-read) | 345 s |
| Server helper: content 10.5 s, world-data stats 9.3 s, schemas 20.3 s, configuration 0.6 s | 40.8 s |
| World server startup, of which mod-playerbots' destination cache 52.5 s | 63.4 s |
| Display and client launch | 14.0 s |

Without the first-start index that is about 163 s to a ready server. The 2.4 h preparation before it ran once, after the reinstall that the change of signing key required.

Changes in this build:

- **Playerbots destination cache.** At every start, mod-playerbots looks up the area of every creature spawn on the random-bot maps (`AiPlayerbot.RandomBotMaps`, default `0,1,530,571`). Random bots are disabled here (`MaxRandomBots=0`), so this list has no other use. The session now launches the world server with `AC_AI_PLAYERBOT_RANDOM_BOT_MAPS=65535`, a map id no spawn uses. The cache then builds empty at once, which should save about 52 s. Controlled bots are unaffected. It is a launch default like the world tick: the saved configuration, its generation and the installation stay as they are. **Server settings** shows the default and can override it, for example after enabling random bots.
- **Session-start reads.** On the app side, the checks of already prepared providers at **Start** now read up to 512 MiB/s instead of the preparation speed. Comparing the Balanced and Fast starts puts the paced part at about 2.2 GB per start, about 34 s at Fast. Android memory pressure still slows these reads to 2 MiB/s or pauses them. Guest helpers keep the selected speed. Imports and preparation are unchanged.
- **Database first.** The existing database now starts before the shader and client checks, so the engine boots while they run. Readiness is still awaited before the servers start.
- **Display alongside the servers.** The display (X server, frame and input bridges) starts on its own thread while the auth and world servers start, instead of after them. The game session waits for both before it writes the login handoff and launches the client, and a failure of either stops the start as before.
- **Integrity index during preparation.** A full preparation now ends by sealing the private world-data integrity index, with the same sealer, trial, import lease and private anchor that a first session used. This adds about 6 minutes to preparation, and the first start then admits world data by stat comparison, like any later start. If the volume cannot qualify, or the step is stopped, the first start verifies the data in full, as before.

Expected effect, not yet measured on the Thor: roughly 75 s to a ready server and 80 s to the client, for the first start after a preparation as well as later ones. The installed v30 keeps its prepared world, database and index when this build updates it, because no data helper, receipt or installation input changed.

Next, to reach the 60 s target:

- start the server helper's content and world-data checks while the database boots;
- reuse the content hashes for the updater ledger check instead of hashing the SQL files twice.

**Prepared world data reuse.** An update signed with the same key keeps the prepared world (`World setup reused … extractionInvocations=0`), so the 2.4 h preparation does not repeat on app updates. It runs again only when the client import, the server revision, the extractor tools, the locale or the data helpers change. Reusing data across server revisions whose map tools are unchanged, and importing data prepared on a PC, are separate steps that are not built yet.

## Custom profile: the synced server and client

The owner synced EsteriaWoW `ccb64f09` (one commit over the pinned `f35f04d0`, 1,439 files) and wowdecomp_esteria `Esteria` `dc9d0a5`, and wants the full custom Esteria client (about 70 GB, on the SD card). The owner uses only the Android device, with no PC. Evaluation from source, with nothing built:

- **Stock profile on the new server would fail at startup.** The core now prepares statements on about 30 new tables (perks, traits, world PvP, incarnations, backpack appearances, Manastorm). The world ones come from `pending_db_world` updates, which the stock SQL policy deliberately leaves out (`server_update_setup.stock_update_selected`). The stock profile therefore stays on `f35f04d0`; `ccb64f09` belongs to a custom profile with a full Esteria SQL selection and a new SQL audit.
- **Patches.** `0006-empty-script-modules.patch` no longer applies: upstream `ConfigureScripts.cmake` now skips the empty `Custom` directory itself, so the patch retires. The other six touch unchanged files, and the Eluna gitlink is unchanged. The new `DISABLED_AC_MODULES` CMake list can leave out modules that cannot run on Android.
- **Modules.** Ten are new: arcade, casino, crates, emotes, garrison, housing, toolchest, world PvP, ilusixn dev menu and Manastorm Endless. Casino, garrison and housing default off; `Manastorm.Enable` and `DevMenu.Enable` default on. None adds a network listener. Housing's SQL reaches the core updater through `tools/server_install/sync_housing_sql.py`.
- **Protocol.** There are 45 new opcodes from `0x527` (`NUM_MSG_TYPES` is now `0x6B3`), covering perks, traits, housing, garrison, arcade, mount looks, character swap and spell charges. Client and server must be pinned as a pair. The stock reconstructed client drops opcodes it has no handler for (`NetClient::ProcessMessage`).
- **Data.** `SpellEntryfmt` now reads fields 13 and 15 (shapeshift masks for forms 33–64). The record size is unchanged, but `server_data_preflight` layouts must be regenerated for the new pin. `data/server/manifest.json` adds the Esteria DBC bundle (344 files, navmesh version 20). `exports/maps-import-20261112` carries server tiles for the imported custom maps. `mmaps_generator` fixes buffers for map ids of 1000 and above, so custom-map navmeshes need the new tools.
- **Client.** The app's client is `non-custom` `c05a3af`: Esteria at `800cdd2` (2026-10-28) plus 26 Android commits. `Esteria` is 124 commits past `800cdd2` and has none of the Android commits. The Android port (ARM64 build, Vulkan loader and context under Wine, local login, MPQ short reads) must move onto `Esteria` in a new branch first. Both lines changed the Vulkan backend, Glue, ComponentCore, Model2 and CMake. There is new native code to build for ARM64: zlib-ng, the Arcade, Eclipse and Skate extensions, arcade cores, BodySlider, and the Retail/CASC loaders. The HD visual sets run on the Vulkan backend with embedded SPIR-V, including compute passes; they are untested on Adreno 740, so start with Visuals = Stock.
- **Linked custom client.** The client writes Retail and Forever caches under `Data/Retail/Cache/…` in the game folder. These must become client-written state, or they would invalidate a linked folder. Missing assets are fetched from the CDN, which needs internet through Wine. Linking checks files at the import pace of 8 MiB/s, about 2.5 h for 70 GB, so it should read at SD-card speed.

**Client port, done on the runners.** The owner granted push access to wowdecomp_esteria. Branch `android/esteria` starts at `Esteria` `dc9d0a5`, replays the 31 Android commits with `cherry picked from` provenance, and adds seven commits: CI triggers, restored zlib-ng ARM and x86 sources, portable packed-archive reads, Retail tests updated to current Esteria rules, Retail enabled (MountCustomize needs it), GxEffects left out of the device-free Vulkan fixtures, and the record. At `32a2b2e`, [run 46090774962](https://github.com/Russianranger/wowdecomp_esteria/actions/runs/46090774962) builds x64 and ARM64. In the native Linux ARM64 Wine job, with this repository's harness at `0146ca89`, it passes the codec, the Vulkan presentation and texture fixtures with engine-frame readback, client entry, offline boundaries, loopback transport, Grunt against the synthetic peer, and FMOD PCM transport. The Retail-enabled complete client built at `3018ba5` ([run 46087122207](https://github.com/Russianranger/wowdecomp_esteria/actions/runs/46087122207)); no client or engine source changed after it. This is runner evidence on a software Vulkan adapter. Nothing has run on Android or the Thor, against a server, or with the GxEffects passes or HD visual sets. The fixes are listed in wowdecomp `docs/android-arm64-platform.md`. The app still uses `non-custom` `c05a3af`.

Order from here: add the custom profile on this branch, pinned to `ccb64f09` and a client provider built from `android/esteria` at an exact revision; rebuild the server providers; write the Esteria SQL policy; build the layered map pack described in the planning notes; then run one fresh preparation on the Thor.

## Custom profile and map packs: build plan (in progress)

The owner asked for the custom-fork profile and independent map extraction in the app. Decisions, following the whiteboard plan (one APK, each profile owns its world) and the map planning notes:

- **One APK, two profiles.** `stock-3.3.5a` (today's setup, unchanged pins) and `esteria-custom`. Only one profile is active. Switching moves the profile-owned state (client link or import, database, prepared world, settings, Wine prefix, logs, profile-specific runtimes) into `profiles/<id>/` with a crash-safe journal and moves the other profile's state back. Runtimes that do not depend on the server (PRoot, Wine, MySQL engine, bridges, Turnip, shader tools) stay shared. The stock state stays where it is while stock is active, so an update keeps the current setup.
- **The Esteria pair needs 1000 quest slots.** EsteriaWoW from 2026-11-20 (`ccb64f09` included) sets `MAX_QUEST_LOG_SIZE` 1000, shifts every later player field by 4875 dwords and uses a 2-byte abandon slot. A 25-slot client is not compatible. wowdecomp_esteria `android/esteria` `abf6cc4` therefore builds with `WOWDECOMP_QUEST_LOG_SLOTS=1000`; its Wine job uses the harness branch `harness/esteria-quest-slots` `1e5b153` (harness `0146ca89` plus acceptance of that protocol). The 25-slot rule in AGENTS.md stays for the stock profile.
- **Server pins.** `profiles/esteria/sources.lock.json`: EsteriaWoW `ccb64f09` with patches 0001–0005 and 0007 (copies beside the lock; 0006 retires), client `abf6cc4`. `tools/verify_protocol.py --quest-slots 1000` checks the pair field by field, expanding the server header's documented 26..1000 range: 4115 player fields, 6201 active-player dwords, 194 masks. The workflow `esteria-profile-server.yml` compiles the server and map tools on ARM64 and uploads the install tree, build sources and diagnostics.
- **Map packs, independent of the server.** World terrain (maps, vmaps, mmaps, cameras) becomes a shared, read-only pack, keyed by its formats and source, not by the server revision: the official AzerothCore v20 `Data.zip` (the same SHA-256-pinned file EsteriaWoW's own `tools/server_install/prepare_data.py` installs), or terrain generated from a client with the extractors. **Install maps into server** composes the profile's server data: the pack's terrain plus the profile's DBC layer (the client's DBCs for stock; the pinned Esteria DBC bundle `data/server/esteria-dbc-20261117.tar.gz`, 344 files with continuations, for Esteria), then runs the existing format preflight and publishes atomically. A server update with the same map formats keeps the pack.

Order: client and server builds (CI, running), profile store and switching, Maps section, Esteria providers (programs, extractors, content with the full Esteria SQL selection, client), packaging of both profiles, signing, Thor test.

Progress so far (host evidence and CI only; nothing has run on the Thor):

- **Client:** wowdecomp `android/esteria` `abf6cc4` with 1000 quest slots passes all its CI ([run 46093802167](https://github.com/Russianranger/wowdecomp_esteria/actions/runs/46093802167): Windows ARM64/x64 builds and every ARM64 Wine flag; [Retail run 46093802164](https://github.com/Russianranger/wowdecomp_esteria/actions/runs/46093802164)). Client artifact `client-ARM64-abf6cc4…` id 15242817141, 57,059,420 bytes, SHA-256 `e7906849f2eaac8e648cd7cba4982e83e05b748de47303dc1355cfada501654f`, kept until 2027-02-26.
- **Server:** `esteria-profile-server.yml` compiles `ccb64f09` on ARM64 after the paired protocol check. `esteria-profile-bundle.yml` (dispatch with the build run id) packages it with `tools/esteria_profile_bundle.py`: stripped programs with a native `--version` check, the four map tools, the content the Esteria image installs (all SQL including pending and archived updates, module SQL, unpacked Manastorm rows, the worgoblin Lua scripts, the DBC snapshot) and a separate debug archive.
- **App:** `core/profile/ProfileStore` (journaled switch, host test `profileStoreTest`), `runtime/esteria_server.py` (dbimport with every update, realm and account with the shared helpers, world data = terrain + Esteria DBC snapshot, private configuration, the two servers; `tests/test_esteria_server.py`), `EsteriaProfileSetup` (installs the bundle) and `EsteriaServer` (runs the helper). PRoot accepts `/esteria-world` and `/esteria-terrain` mounts.
- **Next:** profile selector and switch action, the Maps section (terrain from the parked stock world or the official v20 Data.zip), the Esteria game session (database, servers, client), the Esteria client provider (renderer pairing with the stock shader tools is still open), Gradle assets and pins for the bundle, then the packaging workflow and signing.


## Testing on the Thor

**Startup-speed build (versionCode 31, `522e112`).** [Package run 46078711708](https://github.com/Russianranger/esteria_android/actions/runs/46078711708) passes all four jobs (package, native ARM64, release lint, Android 13 ARM64 retained database), and the [launcher and host checks](https://github.com/Russianranger/esteria_android/actions/runs/46078711655) pass. [Signing run 46081309480](https://github.com/Russianranger/esteria_android/actions/runs/46081309480) signed it with the persistent stock identity: [artifact 15236993288](https://github.com/Russianranger/esteria_android/actions/runs/46081309480/artifacts/15236993288) (a ZIP, until 2026-12-27) holds `Esteria-multi-profile-test-v31-arm64.apk`, SHA-256 `2b70d4c794b4c03e76c9441efa1604ff7f8a02ddf8cded6980101414620e3251`, certificate `5e6921a0…d9fa`. It installs over the v30 test build without uninstalling, and keeps the linked client, prepared world, database and integrity index. Then **Start local game** and export a support bundle after the session. The log should show `Config: Found config value 'AiPlayerbot.RandomBotMaps' from environment variable` in the world server log, and `bytesPerSecond=536870912` in the `Preparation policy` lines of the start. Nothing was published.

1. **Get the signed test APK.** The **multi-profile signed test APK** workflow (`.github/workflows/multi-profile-test-signing.yml`) signs the latest verified unsigned multi-profile package. By default it uses your persistent stock identity from the repository secrets, which you chose after the first fresh install. The signer checks the certificate pin and continuity with the published v29, and nothing is published. Download the artifact `signed-multi-profile-test-arm64-<commit>`. It holds `Esteria-multi-profile-test-v30-arm64.apk`, a `README.txt` with the APK and certificate SHA-256, and the signing receipt. For the fixed build `562e085` that is [run 45936148840](https://github.com/Russianranger/esteria_android/actions/runs/45936148840), [artifact 15170736747](https://github.com/Russianranger/esteria_android/actions/runs/45936148840/artifacts/15170736747) (a ZIP, until 2026-12-27). Its APK is SHA-256 `90630f06624a3ec7b2a3ea2442036b466f898398c45e8785f4ef3b2cc4e49ee5`, with stock certificate `5e6921a036142cf2da217ddd17a3f7bb734706268e4ee913e2037da898b4d9fa`.
2. **Install.** An install signed with the earlier one-time key (`f21e9bd`, certificate `14ad0ca2…e39f`) must be uninstalled first, because no other key can update it. This deletes its saves, linked-client record and prepared world; the SD card is not touched. After that, later test builds signed this way, and releases, install over this one and keep your setup.

   A one-time key is still available: run the workflow with `key: one-time` for a fresh install that nothing can update. The first test build, `f21e9bd`, was signed that way ([run 45849625225](https://github.com/Russianranger/esteria_android/actions/runs/45849625225)).
3. **Link.** Setup → **Link client folder** → Choose folder → allow **All files access** for Esteria → pick the client folder on the SD card. Expect "Checking N / M files" and then "Client folder linked on <card>: N files checked in place, nothing copied". Note how long the check took.
4. **Prepare.** **Prepare / fully verify local runtime and world** with your client language. On a fresh install this is the full first preparation: runtimes, database, world data and shaders.
5. **Play.** **Start local game**, enter the world, move around, log out normally and wait for **Local session stopped**. Export a support bundle. It should show `import.client.source=linked-folder` and `import.client.linkedAvailable=true`. If Android closes the app while the game starts, reopen it and export a bundle right away. It then carries `game.interruptedSession.memory`, with `stage=startup` or `stage=client` and the memory of each process role.
6. **Optional checks:**
   - start the same folder in Winlator, then start Esteria again without linking;
   - remove the card while Prepare runs (expect a stop at a safe point and the removal message), then reinsert and prepare again;
   - storage trim: import the client folder once, then link the folder again. **Tools → Check reclaimable storage** should list the import as one unused client copy, and **Trim obsolete files** should remove it.
7. **Report.** Send the support bundle and any message text that looked wrong.

To go back to the copied client at any time, use **Import client folder** or **Import client ZIP**. To return to the published app, uninstall the test APK and install v29; v29 itself is unchanged on `non-custom`.
