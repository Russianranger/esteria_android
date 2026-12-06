# Bottom-screen companion: investigation (no implementation yet)

Owner request (2026-12-06): turn the v49 bottom-screen panel into an optional, toggleable companion with
the map, inventory, quest journal and other windows, tappable, and able to use the AddOns. Investigated
on `multi-profile` at `566b284` before any development. Nothing below is built.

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
