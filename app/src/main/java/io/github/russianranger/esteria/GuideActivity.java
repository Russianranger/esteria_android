package io.github.russianranger.esteria;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Display;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The integrated guide: the bundled server and a server built on this device, the whole setup
 * process, the build itself, the bottom-screen monitor, screen pinning and troubleshooting. It opens
 * on the screen it was asked from, or on the second screen ("Show on the bottom screen"), so it can
 * be followed while the top screen is used.
 */
public final class GuideActivity extends Activity {
    static final String SECTION = "section";
    static final String SERVER = "server", PROCESS = "process", BUILD = "build", MONITOR = "monitor", PINNING = "pinning",
        TROUBLESHOOTING = "troubleshooting", UPDATES = "updates", RECIPES = "recipes";
    private final Map<String, View> anchors = new LinkedHashMap<>();
    private ScrollView scroll;
    private ControllerNavigation navigation;

    /** Opens the guide at a section on this screen. */
    static void open(Activity host, String section) {
        host.startActivity(new Intent(host, GuideActivity.class).putExtra(SECTION, section));
    }

    /** Opens the guide on the second screen (true), or here when there is none (false). */
    static boolean openBelow(Activity host, String section) {
        Display below = BottomScreenHold.secondDisplay(host);
        if (below == null) { open(host, section); return false; }
        try {
            host.startActivity(new Intent(host, GuideActivity.class).putExtra(SECTION, section)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(below.getDisplayId()).toBundle());
            host.getWindow().getDecorView().postDelayed(() -> {
                if (!host.isFinishing() && !host.isDestroyed() && (BottomScreenHold.lostInput(host) || !host.hasWindowFocus()))
                    BottomScreenHold.refocus(host, line -> { });
            }, 700);
            return true;
        } catch (RuntimeException refused) {
            open(host, section);
            return false;
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Typeface display = getResources().getFont(R.font.cinzel);
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xff10161c);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 18));
        scroll.addView(page);
        TextView title = Ui.text(this, BuildConfig.APP_NAME + " guide", 26, RealmLauncher.GOLD);
        title.setTypeface(display, Typeface.BOLD);
        page.addView(title);
        page.addView(Ui.text(this, "Everything about setting up a profile, the bundled server and building one on this device, "
            + "the bottom-screen monitor, screen pinning, and what to do when something stops.", 14, RealmLauncher.PAPER));
        LinearLayout index = new LinearLayout(this);
        index.setOrientation(LinearLayout.VERTICAL);
        page.addView(index);
        boolean below = BottomScreenHold.secondDisplay(this) != null;
        if (below) button(page, "Show the guide on the bottom screen", () -> {
            if (openBelow(this, currentSection())) finish();
        }, false);

        section(page, index, SERVER, "Your server: bundled or built on this device",
            "Bundled server (recommended). Built by the project's CI from the pinned sources this app records, and included in "
                + "the app. It is ready at once: nothing to download or compile. Choose it to play.",
            "Built on this device. Compiles a server here from its source, with no network: the same version as the bundled one, a "
                + "newer one, or a server the app does not carry. It costs hours of heavy work the first time, as much memory as it is "
                + "allowed, a few GB of storage, heat and battery: keep the device charging. Later versions take less, because what did "
                + "not change is not compiled again.",
            "Going back is instant: Setup → step 1 → Use the bundled server. The device build stays for later. Each profile keeps "
                + "its own choice.",
            "Some servers exist only as a build: From the Ashes, for example, or any AzerothCore server you add by its link. Such a "
                + "profile shows \"Not built yet\" in step 1 until its build is finished and in use.");
        section(page, index, UPDATES, "Server updates and backups",
            "When an app update (or a newer build on this device) brings another version of a profile's server, the next start "
                + "or Prepare brings the profile along by itself: it backs up your accounts and characters, applies the server's "
                + "own database updates, and installs the new version's data tables with the maps you already have.",
            "The whole database is copied before that. If anything goes wrong, or Android ends the app halfway, it is put back "
                + "exactly as it was, and the message says what failed.",
            "Until the new version has run once, the build screen offers Go back: the version before, with the database as it was. "
                + "After that the database only goes forward, and older versions are refused; a backup brings your characters back.",
            "Options → Backups lists every backup with the characters in it. Back up now makes one, Export saves it as a file "
                + "outside the app, Import brings one in, and Restore puts its accounts and characters back (the ones you have at "
                + "that moment are backed up first). A backup from an older version of the same server can be restored too.");
        section(page, index, RECIPES, "Servers, recipes and clients",
            "A recipe is a small file that tells the app about one server: its source, its settings, where its data comes from "
                + "and which clients fit. The app has recipes for Stock 3.3.5a, Esteria, From the Ashes and any other AzerothCore server; "
                + "Options → Server recipes shows them and imports others. A profile is made from one recipe.",
            "Any AzerothCore server from GitHub: Profiles → Add a profile → AzerothCore, and switch to it. Step 1: choose the server's "
                + "source, paste its link, allow the download, and use it for the profile (modules that lie beside the server can be "
                + "added the same way). Then build it. Step 2: link the client its players use. Step 3: Prepare, then maps.",
            "From the Ashes, step by step: Profiles → Add a profile → From the Ashes, and switch to it. Step 1: build it from its kit "
                + "and choose Use this build; get its source when asked (its database files come from there). Step 2: link the "
                + "client folder its players use. Step 3: Prepare, then maps: from the client, or from the server's data folder.",
            "Which client plays: this app's own client is native and logs in by itself. A server's own Windows client (the Wow.exe "
                + "in your folder) brings everything that server added to it, needs more from the device, and asks you to log in. "
                + "Where a recipe offers both, step 2 has the choice; you can change it at any time.",
            "Playing with a server's own Windows client: link its folder (step 2), then check and allow its program there; the app asks "
                + "once, and again when the program changes. It runs inside the app, and your folder is only read: settings, caches and "
                + "logs stay in the app. The first start sets up Windows for it, which takes a few minutes, and plays the game's film "
                + "(tap the gear, then Skip film). When the login screen shows, tap the gear and choose Log in: the account name is "
                + "filled in, the app types your password, and your server's realm is chosen. When this client crashes, the app ends "
                + "it, says why, and the support bundle has its report.",
            "The app adds its controller AddOns (ConsolePort) to either client, unless the client folder already has a ConsolePort.",
            "This app's own client can come newer than the app: step 2 → Client build imports a client package (ZIP) from the people who "
                + "build that client. The app shows its SHA-256 and asks before anything of it runs, and each profile chooses which build it "
                + "plays with. The one that comes with the app always stays.");
        section(page, index, PROCESS, "Setting up a profile, step by step",
            "1 · Server: the bundled server is ready by default; you can build your own instead.",
            "2 · Client: link your client folder on the SD card (read in place, no copy) or import a folder or ZIP, and choose its "
                + "language. The client must fit the profile's template: a Stock 3.3.5a profile needs an unmodified 3.3.5a (build "
                + "12340) client, every other profile the client its server's players use. Step 2 says when it does not fit, and can move the "
                + "client to a profile of the right template (nothing is copied or checked again).",
            "3 · World: prepare and verify the local world from the client. A custom server also needs its maps: generate them "
                + "from the client (hours, with the custom zones), take them from the server's own data folder, or use a quick test option.",
            "4 · Extras (optional): server settings, the bottom-screen monitor, and the game options.",
            "5 · Ready to Play: shows what is still missing, or opens Play.",
            "Steps can be done in any order. The next one is highlighted, finished ones show ✓, and one that needs you shows ! "
                + "with what to do.");
        section(page, index, BUILD, "Building the server on this device",
            "1 · Get the build tools once: Setup → step 1 → Build the server on this device → Where to get the ZIP. Download the "
                + "artifact named azerrothmulti-toolchain-kit-… from GitHub (signed in), keep it as a ZIP and import it. These tools build "
                + "every server and version. The older kits, one per server, still work.",
            "2 · Choose the version: the build screen lists what is stored here for the profile's server. Look for a newer version "
                + "asks GitHub for its latest commit and stores that version's source after you allow the download. Nothing is "
                + "downloaded while a build runs.",
            "3 · Measure workers 1–4 (recommended once, about 20–40 minutes): compiles the same 12 objects with 1 to 4 workers and "
                + "charts the time and memory of each, so you can choose Max allowed workers.",
            "4 · The pre-build check: charging, battery, storage, memory and temperature, plus your choice of the bottom-screen "
                + "monitor and screen pinning.",
            "5 · Build: unpack and patch, configure, compile and link (the long part), install, check. The build starts at Max "
                + "allowed workers over about 30 seconds, runs fewer when memory runs short and goes back up after headroom. A job "
                + "that fails or that Android stops runs again in the next compile pass (up to three).",
            "6 · Use this build: the active profile runs the programs built here, with that version's database files and scripts; the "
                + "next start brings the database along behind a backup. The pre-build check can do this by itself when the build "
                + "finishes. Use the bundled server or Go back returns.",
            "Stop at any time: finished steps are kept and Resume continues. If Android ends the app during a build, the app "
                + "offers to resume one worker lower. Each build's receipt (time, workers, memory, processes, passes, sizes) is in "
                + "the build history and the support bundle.");
        section(page, index, MONITOR, "The bottom-screen monitor (two-screen devices)",
            "Recommended on a device with a second screen, such as the AYN Thor. While a build or measurement runs, the bottom "
                + "screen shows its step, progress and time left, the workers, memory, processes, storage, battery and temperature, "
                + "and the latest output.",
            "Why it helps: the app keeps both screens, so a stray tap on the bottom screen cannot start another app that takes "
                + "memory from the build. Android's own launcher there stays stopped while the monitor covers it, so it is not "
                + "reloaded again and again when memory is tight. And the progress is always in view while the top screen stays "
                + "free for the controller.",
            "Safe to touch: nothing on it opens anything. Stopping the build takes a 2-second hold and closing the monitor a "
                + "1.5-second hold. It dims after 10 minutes and shifts slightly to protect the screen; a tap wakes it. After the "
                + "build it shows the result until you close it.",
            "Turn it on or off in the pre-build check, in Setup → step 4, or on the build screen. It is your choice; the build runs "
                + "the same either way.");
        section(page, index, PINNING, "Screen pinning (optional)",
            "Android's screen pinning keeps " + BuildConfig.APP_NAME + " in front until you unpin it. Benefit: home and recent-apps "
                + "gestures cannot leave the build by accident, and notifications cannot pull you into another app.",
            "Caveats: Android asks you to confirm every time, so it never happens silently. While pinned you cannot open other "
                + "apps, the notification shade or quick settings until you unpin. To unpin, follow what Android shows when pinning "
                + "starts: usually swipe up and hold with gestures, or hold Back and Overview with buttons.",
            "Some devices turn pinning off: Settings → Security → App pinning (or Screen pinning). When it is off, the app cannot "
                + "pin. On two-screen devices pinning covers the whole device, so the app starts the bottom-screen monitor first; "
                + "a monitor closed while pinned cannot be reopened until you unpin.",
            "The app unpins itself when the build ends. It is your choice: the build runs the same either way.");
        section(page, index, TROUBLESHOOTING, "Troubleshooting",
            "Android stopped the build: Android ended the app, usually for memory. Finished work is kept; Resume starts the compile "
                + "one worker lower. Close other apps and games; lower Max allowed workers if it repeats.",
            "Jobs Android stopped run again in the next pass: Android 12 and later stop an app's processes beyond 32. A build stays "
                + "under that at 6 workers or fewer; lower Max allowed workers if it repeats.",
            "The build stopped for storage: free space (Tools → Check reclaimable storage, or Android's storage settings), then "
                + "Resume. A full build uses a few GB; the build stops by itself below 600 MB.",
            "A build that failed says why when it can: a library or download the tools do not carry, an error in that version of the "
                + "source, or memory. Try the version before or a newer one; most servers fix such errors within days. When it says "
                + "nothing known, Tools → Export support bundle, and send it.",
            "The servers stopped or did not start: the message on Play says why when their log names it, and what helps: maps of "
                + "another version, a database that does not fit, memory. The support bundle has the whole log.",
            "Android closed the game for memory: the next start gives the server a lighter load by itself (fewer computer players, "
                + "wandering bots and auctions). Options → Server load shows it and lets you choose; what you set in Server settings "
                + "always wins.",
            "The build tried to reach the network: builds never download. The message names the address; send the support bundle.",
            "The kit import failed: download the kit ZIP again (a partial download fails its check) and make sure it is the kit for "
                + "this app version. An interrupted import continues where it stopped.",
            "The build environment did not install: it needs about 1 GB free. Free space and build again.",
            "The build is slow: keep the device charging and cool, check the workers line (\"scaled down: memory\"), and measure "
                + "workers to find the best count.",
            "The monitor did not appear: it needs a second screen and to be turned on, and starts with a build or measurement. If "
                + "Android's home took the bottom screen, it shows again when the build screen opens.",
            "Pinning did not start: turn on App pinning in Android's settings.",
            "\"This client does not fit the Stock 3.3.5a template\" (before version 6: \"Stock client preparation: Wow.exe: No "
                + "VERSIONINFO resource\"): the active profile is a Stock 3.3.5a profile and the client is a custom one (for example "
                + "the Esteria client, whose Wow.exe has no 3.3.5a version information). Setup → step 2 → Move this client to an "
                + "Esteria custom profile, then prepare there; or link an unmodified 3.3.5a client to the Stock profile. The move "
                + "copies nothing and does not check the folder again; an Esteria profile you only opened before can take it.",
            "World preparation failed or paused: prepare again; it continues where it stopped. Send the support bundle if it repeats.",
            "The client cannot be read: insert the SD card; link the folder again if it moved.",
            "The controller seems to do nothing at the login and character screens: with the ConsolePort layout its buttons "
                + "send ConsolePort's keys, and ConsolePort only runs once you are in the world. On those screens the right stick "
                + "moves the pointer, pressing the left stick (L3) clicks and the right stick (R3) right-clicks; type with the "
                + "on-screen keyboard (⚙ → Keyboard) or a keyboard connected to the device. Options → Controller layout → Classic "
                + "uses Y to switch the sticks between camera and pointer instead.",
            "The controller or keyboard does nothing in the game at all: tap the top screen once. Since version 8 the app takes "
                + "the keys back by itself after the bottom screen opens; if it still happens, export the support bundle: its "
                + "game input line counts what reached the app, the game view and the game (never which keys).");
        button(page, "Close the guide", this::finish, true);
        setContentView(scroll);
        navigation = new ControllerNavigation(this, page, new ControllerNavigation.Sections() {
            @Override public void previous() { scroll.pageScroll(View.FOCUS_UP); }
            @Override public void next() { scroll.pageScroll(View.FOCUS_DOWN); }
        }, this::finish);
        String section = getIntent().getStringExtra(SECTION);
        View anchor = section == null ? null : anchors.get(section);
        if (anchor != null) scroll.post(() -> scroll.scrollTo(0, Math.max(0, anchor.getTop() - Ui.dp(this, 8))));
    }

    @Override protected void onDestroy() {
        if (navigation != null) navigation.release();
        super.onDestroy();
    }

    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        return (navigation != null && navigation.key(event)) || super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent event) {
        return (navigation != null && navigation.motion(event)) || super.dispatchGenericMotionEvent(event);
    }

    /** The section heading nearest the top of the view, for "Show on the bottom screen". */
    private String currentSection() {
        String found = SERVER;
        for (Map.Entry<String, View> entry : anchors.entrySet()) if (entry.getValue().getTop() <= scroll.getScrollY() + Ui.dp(this, 24)) found = entry.getKey();
        return found;
    }

    private void section(LinearLayout page, LinearLayout index, String id, String heading, String... paragraphs) {
        TextView title = Ui.text(this, heading, 18, RealmLauncher.GOLD);
        title.setPadding(0, Ui.dp(this, 18), 0, Ui.dp(this, 4));
        page.addView(title);
        anchors.put(id, title);
        for (String paragraph : paragraphs) {
            TextView text = Ui.text(this, paragraph, 14, RealmLauncher.PAPER);
            text.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
            text.setLineSpacing(0, 1.1f);
            page.addView(text);
        }
        TextView link = Ui.text(this, "›  " + heading, 14, RealmLauncher.PAPER);
        link.setFocusable(true);
        link.setClickable(true);
        link.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        link.setOnClickListener(view -> scroll.smoothScrollTo(0, Math.max(0, title.getTop() - Ui.dp(this, 8))));
        index.addView(link);
    }

    private Button button(LinearLayout layout, String label, Runnable action, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setFocusable(true);
        button.setOnClickListener(view -> action.run());
        RealmLauncher.styleButton(button, primary, getResources().getFont(R.font.cinzel));
        layout.addView(button);
        return button;
    }
}
