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

## Testing on the Thor

1. **Get the fresh-install APK.** The **multi-profile fresh-install test APK** workflow signs the verified unsigned package (for `f21e9bd`: versionCode 30, from [package run 45778761620](https://github.com/Russianranger/esteria_android/actions/runs/45778761620)) with a one-time key that is discarded after signing. Download its artifact `fresh-install-test-signed-arm64-<commit>`, which holds `Esteria-multi-profile-fresh-test-v30-arm64.apk`, a `README.txt` with the APK and certificate SHA-256, and the signing receipt. For `f21e9bd` that is [run 45849625225](https://github.com/Russianranger/esteria_android/actions/runs/45849625225), [artifact 15134090633](https://github.com/Russianranger/esteria_android/actions/runs/45849625225/artifacts/15134090633) (a ZIP, until 2026-12-26). The APK is 337,239,731 bytes, SHA-256 `0673ee5a4816866002ab7c531bf984735b3fec419f74264579f478494d547a8a`, one-time certificate SHA-256 `14ad0ca2ccd959299b3e74de39855092f5495718ff82a33adc81b2b7a611e39f`. The receipt shows the application contents unchanged by signing and `qualificationOnly: true`.
2. **Install from scratch.** Uninstall the existing Esteria first. This deletes its saves, imported client and prepared world; the SD card is not touched. Then install the APK. Because the one-time key is not the published signing identity, this install cannot update v29, and later releases cannot update it. Each run of the workflow signs with a new key, so a later test build also needs an uninstall first.

   To update in place and keep data instead, sign the unsigned artifact `unsigned-local-game-profile-release-arm64-<commit>` with your persistent key: `python3 tools/sign_android_apk.py sign` with `--version-code 30` and the published v29 APK as `--previous-apk`, then install over v29.
3. **Link.** Setup → **Link client folder** → Choose folder → allow **All files access** for Esteria → pick the client folder on the SD card. Expect "Checking N / M files" and then "Client folder linked on <card>: N files checked in place, nothing copied". Note how long the check took.
4. **Prepare.** **Prepare / fully verify local runtime and world** with your client language. On a fresh install this is the full first preparation: runtimes, database, world data and shaders.
5. **Play.** **Start local game**, enter the world, move around, log out normally and wait for **Local session stopped**. Export a support bundle. It should show `import.client.source=linked-folder` and `import.client.linkedAvailable=true`.
6. **Optional checks:**
   - start the same folder in Winlator, then start Esteria again without linking;
   - remove the card while Prepare runs (expect a stop at a safe point and the removal message), then reinsert and prepare again;
   - storage trim: import the client folder once, then link the folder again. **Tools → Check reclaimable storage** should list the import as one unused client copy, and **Trim obsolete files** should remove it.
7. **Report.** Send the support bundle and any message text that looked wrong.

To go back to the copied client at any time, use **Import client folder** or **Import client ZIP**. To return to the published app, uninstall the test APK and install v29; v29 itself is unchanged on `non-custom`.
