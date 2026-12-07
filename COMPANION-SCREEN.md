# Bottom-screen companion

Owner request (2026-12-06): turn the v49 bottom-screen panel into an optional, toggleable companion with
the map, inventory, quest journal and other windows, tappable, and able to use the AddOns. Investigated
on `multi-profile` at `566b284` before any development (below, unchanged).

**Decision (owner, 2026-12-06): B**, "I dont want to sacrifice too much performance with option A",
with the icons and art read from the client's own files. Built in v50; see "B as built" at the end.

## What the device and the pipeline give us

- AYN Thor: top 6" 1920×1080 120 Hz, bottom 3.92" 1240×1080 60 Hz, both touch. v49's
  `BottomScreenActivity` already owns the bottom display during a session (never focusable, touch works).
- The game is one Windows client window under Wine, drawn into a private `Xtigervnc` screen fixed at
  1280×720 (`X11SessionPlan.server`), read back whole by `esteria-x11-frame` (XGetImage of the root,
  `full-v1` frames, at most 1280×720: `native/presentation/frame_protocol.h`) and blitted into the top
  screen's surface by `SurfaceBridge` (JNI, ANativeWindow). Input goes back as absolute XTest pointer
  motion, five mouse buttons and keys (`InputProtocol`, coordinates up to ±4096).
- Cost today (v47 session, 158 s, cap 60): 42 posted frames/s; frame helper 33 % of a core, X server
  17 %, app 23 %, client 83 % (peak 170 %), worldserver 92 %; changed-frame capture about 6 ms.
- The client's 3D view follows `WorldFrame`'s rectangle (`CGWorldFrame::OnFrameSizeChanged` sets
  `m_viewportDDC/NDC` from the frame rect in wowdecomp_esteria), so an AddOn can confine the world to part of
  the window, as "viewport" AddOns did on 3.3.5. `UIParent` can likewise be re-anchored out of combat.
- AddOns loaded in the owner's last full session (UILoad.log): ClasslessWildcard (Hero Advancement),
  ConsolePort (+Bar, UI_Loot, UI_Menu), Details (+ plugins), DBM, WIM, Postal, AIO_Client, Ace3,
  !!!ClassicAPI, AdaptiveAutoAttack, EverlookBroadcasting, FreebornClaim, NemesisTracker, SquadControl,
  SeasonPassUI, Manastorm_Speedflying/Transmog and the Esteria set (Cosmetics, Crates, Emotes, Finder,
  Garrison, Housing, Incarnations, Manastorm, MountCustomize, Perks, Swap, ToolChest).

## Ways to put game content on the bottom screen

**A. The game's own UI on the bottom screen (extended canvas).** The client window becomes
1280×720 (top) + about 828×720 (bottom, the same 1.5× scale as the top), side by side. A bundled AddOn
re-anchors `UIParent` and `WorldFrame` to the left 1280×720, so the top screen looks as it does now, and
lays out a bottom-screen root frame on the right part: tabs for World Map, Bags, Quest Log/tracker,
Character, Spellbook/Talents, Hero Advancement, Chat/WIM, Meters (Details, DBM bars), Mail (Postal) and
any other AddOn window. The app shows the right part on the bottom display and turns touches there into
mouse input at an offset: tap = left click, long press = right click (new: use bag/quest items), drag =
drag, two fingers = wheel (exists). Clicks are hardware events, so items, spells and secure buttons work
as with a mouse; ConsolePort's cursor can reach the same frames.
- Pros: every window and every AddOn works there with no per-feature code; full fidelity; real clicks.
- Cons: the client renders and presents a 65 % larger window every frame (estimate: roughly a third to
  half of one core more across client, X server and helper, possibly a few fps less); one shared mouse
  pointer; no text entry on the bottom screen; protected frames are placed out of combat.
- Blocker: the shipped frame helper captures only the whole root and only up to 1280×720, and it is part
  of the published Wine cohort (`patches/guest-bridges/README.md`): the APK build rejects changed helper
  sources without a new cohort, and a new cohort is a published dependency release. Two ways through:
  - **A1** (recommended): a capture-rectangle option (plus 15 fps) in `esteria-x11-frame`, run twice
    (top at the game rate, bottom at 15 fps with the existing unchanged-frame skip); wire format unchanged.
    Needs the guest-bridge build and a new Wine cohort release (owner approval).
  - **A2**: no cohort; the app reads both regions itself from the X server (for example Xtigervnc's own
    RFB interface on a private Unix socket). Replaces the qualified presentation path; more work and risk.

**B. Native Android companion fed by game data.** An AddOn collects data through the normal Lua API
(quest log, bags, equipment, money, zone and coordinates); a small bridge added to the reconstructed client
(a Lua function writing to a loopback socket; no release needed, client bundle chain as for v46) sends it
to the app, which draws its own screens. Icons and map art would have to come from the client (texture
export) or from MPQ/CASC extraction; protected actions (use item, cast) need secure bindings driven by
synthetic key presses. Small runtime cost, polished touch layouts, but every feature is built by hand and
AddOn windows are not shown.

**C. Button pad (quick, no pipeline or client change).** Large tappable buttons on the current panel that
send the game's key bindings (map, bags, quest log, character, spellbook, Hero Advancement, mount, etc.).
The windows still open on the top screen.

## Recommendation

A1 as the companion, optional and off by default (Options: bottom screen Off / Panel / Game companion,
bottom refresh 15 or 30 fps). Phases: (1) helper rectangle option and new Wine cohort; (2) app: wider X
screen and client resolution only while the companion is on, second helper and `SurfaceBridge` into the
bottom panel's surface, bottom touch with long-press right click; (3) `_EsteriaCompanion` AddOn: layout,
tabs, automatic pages (bags at vendors/banks, Postal at mailboxes), per-AddOn placement for Details, DBM,
WIM, Postal and the Esteria windows, scales for touch. C can ship first if wanted; B stays an option for
individual native widgets later.

## To verify during implementation

The reconstructed client accepting a 2108×720 window under Wine/Xtigervnc; `UIParent` re-anchoring with
ConsolePort and the Esteria AddOns; WorldMap windowed mode scaled into 828×720; measured CPU and fps with
the companion on and off on the Thor.

## B as built (v50)

- **Client** (wowdecomp_esteria `android/esteria` `0bc07115`, `Extensions/EsteriaCompanion`): when the app
  passes `ESTERIA_COMPANION_PORT` and a per-session 256-bit `ESTERIA_COMPANION_TOKEN`, a worker thread
  connects to the app on 127.0.0.1, says hello with the token and carries `EsteriaCompanion_Send` text to
  the app and the app's commands back (`ESTERIA_COMPANION_COMMAND`). The app may also ask for a texture
  by path (only BLP files under `Interface\`): the client decodes it with its own `CBLPFile` from its own
  archives, at the largest mip no wider than asked, four per frame on its main thread. Without the
  variables nothing starts. Build run 47629527933 (ARM64, x64, native Linux ARM64 Wine job) passed.
- **AddOn** (`profiles/esteria/addons/_EsteriaControllerSetup/Companion.lua`): JSON snapshots of the quest
  log (headers with their lines, quests, objectives, difficulty colors, quest items, tracking), bags, the
  zone map (tile names as the stock `WorldMapFrame_Update` builds them, explored overlays, quest markers),
  position (five times a second, only while the app shows the map and only on change) and player (money,
  zone, combat). Nothing is built while the app is not connected; snapshots are paced per kind (quests
  0.5 s, map 1 s, bags and player 0.25 s). Commands: hello, page, track/untrack, expand/collapse a header,
  questinfo, iteminfo (hidden tooltip scan), use/usequest. Using an item points a
  `SecureActionButtonTemplate` button at it and answers ready; the app then presses the button's
  override binding `ALT-CTRL-SHIFT-F12` (a real key event, as a protected use needs). Refused in combat
  and while a vendor, bank, guild bank, mailbox, trade or auction window is open (there a use sells or
  moves the item).
- **App**: `core/companion` (wire format, strict JSON reader, message model, map tile layout, the loopback
  link: hello within 5 s or closed, bounded frames, one client at a time, a newer one replaces it) and
  `app/companion` (state, 24 MiB texture cache, the screen: Map / Bags / Quests tabs, money with the
  client's coin icons, item and quest details, Use, Track, header expand/collapse). Options → Bottom
  screen in game: Companion / Esteria panel / Left to Android (applies from the next start). The token
  and port never reach a log or a support bundle; bundles get counts (`game.companion.*`).
- **Not covered**: AddOn windows (Details, DBM, WIM and the Esteria windows) are not shown; no character,
  spellbook or talent pages yet; no text entry; the map zooms 2.5x on the player by double tap.
- **Evidence**: host tests only (Lua 5.1 harness, core `CompanionTests` with loopback sockets), the client's CI build with its native ARM64 Wine job (startup, not companion traffic), [launcher checks](https://github.com/Russianranger/esteria_android/actions/runs/47634181881), [package run 47634181825](https://github.com/Russianranger/esteria_android/actions/runs/47634181825), [signing run 47635692392](https://github.com/Russianranger/esteria_android/actions/runs/47635692392) (`Esteria-multi-profile-test-v50-arm64.apk`, SHA-256 `fd026822e7d68a2822e025b53de4a66f56c4a6489f706e9f654b799db318420d`). Not yet run on the Thor.
- **v52**: on the Thor (v51) the client waited for the app all session: the link listened on Android's `getLoopbackAddress()`, IPv6 `::1`, while the extension connects to IPv4 127.0.0.1. It now binds 127.0.0.1 explicitly ([signing run 47738570014](https://github.com/Russianranger/esteria_android/actions/runs/47738570014), `Esteria-multi-profile-test-v52-arm64.apk`, SHA-256 `a19fe87bdf864f33247a5c16092d219b94efdf408e14de4f0748ec872578cd5f`). On the Thor it works (owner).
- **v53**: the gear menu shows the bottom screen again after it was closed (or closes it); closing from the screen asks first ([signing run 47759395186](https://github.com/Russianranger/esteria_android/actions/runs/47759395186), `Esteria-multi-profile-test-v53-arm64.apk`, SHA-256 `f17c978782c847caf6d8645216ba6f9f59aeb21a76a5e1683f3569b202e9f86e`). Not yet run on the Thor.
