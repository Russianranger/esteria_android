package io.github.russianranger.esteria;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.russianranger.esteria.serverbuild.BuildKits;
import io.github.russianranger.esteria.serverbuild.BuildStatus;
import io.github.russianranger.esteria.serverbuild.ServerBuild;
import io.github.russianranger.esteria.core.serverbuild.BuildJournal;
import io.github.russianranger.esteria.core.serverbuild.BuildText;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Server builds: import a build kit, set "Max allowed workers", and compile the kit's server on
 * this device (Phase 1 of AzeRRothMulti). While a build runs a banner asks for every background
 * activity to stop, and the app itself runs nothing else.
 */
public final class BuildActivity extends Activity {
    private static final int IMPORT = 1, EXPORT = 2;
    private static final int MUTED = Color.rgb(145, 163, 177), WARN = 0xffe0a86a;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Button> actions = new ArrayList<>();
    private SessionService service;
    private boolean bound;
    private KitManifest kit;
    private Path root;
    private Typeface display;
    private TextView banner, kitState, workers, live, serviceStatus;
    private Button importKit, exportKit, build, stop, startOver, fewer, more, deploy, bundled, measure;
    private TextView programs;
    private ControllerNavigation navigation;
    /** Disk state, read off the UI thread every few seconds (checking the environment hashes its tools). */
    private final java.util.concurrent.ExecutorService reader = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile boolean imported, environmentReady, receiptPresent, wasBusy, overridden;
    private volatile String programsState = "", measurement = "";
    private volatile BuildJournal journal = new BuildJournal();
    private long stateReadAt;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) { service = ((SessionService.LocalBinder) binder).service(); }
        @Override public void onServiceDisconnected(ComponentName name) { service = null; }
    };

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            update();
            ui.postDelayed(this, 500);
        }
    };

    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        display = getResources().getFont(R.font.cinzel);
        try { root = getFilesDir().getCanonicalFile().toPath(); } catch (IOException unavailable) { root = null; }
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xff10161c);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(18), dp(14), dp(18), dp(14));
        scroll.addView(page);
        TextView title = text("Server builds", 26, RealmLauncher.GOLD);
        title.setTypeface(display, Typeface.BOLD);
        page.addView(title);
        page.addView(text("Compile a server on this device from a build kit: the pinned source, its patches, the files its build "
            + "would download, and a pinned Linux build environment. Nothing is downloaded while a build runs.", 14, RealmLauncher.PAPER));

        banner = text("Building now: stop all background activity. Close other apps and games, keep the screen on and the device "
            + "charging. While a build runs, " + BuildConfig.APP_NAME + " runs no servers, game, preparation or shader work.", 15, 0xff201608);
        GradientDrawable plate = new GradientDrawable();
        plate.setColor(0xffe0a86a);
        plate.setCornerRadius(dp(6));
        banner.setBackground(plate);
        banner.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams bannerLayout = new LinearLayout.LayoutParams(-1, -2);
        bannerLayout.setMargins(0, dp(10), 0, dp(4));
        page.addView(banner, bannerLayout);

        try {
            List<KitManifest> kits = BuildKits.pinned(this);
            kit = kits.isEmpty() ? null : kits.get(0);
        } catch (IOException invalid) {
            page.addView(text("This app version's build kit manifest is invalid: " + invalid.getMessage(), 14, WARN));
        }
        page.addView(heading("Build kit"));
        if (kit == null) {
            page.addView(text("This app version pins no build kit yet. A later version adds one; nothing can be built until then.", 14, MUTED));
        } else {
            page.addView(text(kit.label, 16, RealmLauncher.PAPER));
            page.addView(text(String.format(Locale.ROOT, "%s · kit %s · build environment: Ubuntu 24.04 snapshot %s",
                kit.serverUrl.replace("https://github.com/", "").replace(".git", "") + " " + kit.shortCommit(),
                BuildText.gib(kit.totalBytes), kit.environment.snapshot), 13, MUTED));
            kitState = text("", 14, RealmLauncher.GOLD);
            page.addView(kitState);
            importKit = button(page, "Import build kit (ZIP)…", this::chooseImport, false);
            exportKit = button(page, "Export build kit…", this::chooseExport, false);
            button(page, "Where to get the build kit", this::explainKit, false);
            button(page, "Downloads the source declares", this::explainDownloads, false);

            page.addView(heading("Max allowed workers"));
            workers = text("", 16, RealmLauncher.PAPER);
            page.addView(workers);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            fewer = button(row, "−  Fewer", () -> changeWorkers(-1), false);
            more = button(row, "+  More", () -> changeWorkers(1), false);
            for (Button button : new Button[]{fewer, more}) {
                LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, -2, 1);
                half.setMargins(dp(2), dp(3), dp(2), dp(3));
                button.setLayoutParams(half);
            }
            page.addView(row);
            page.addView(text("The build starts with this many jobs, opened over about 30 seconds. When memory runs short it runs "
                + "fewer and shows why; after about 45 seconds of headroom it goes back up one at a time. If memory drops sharply the "
                + "newest job is stopped and run again later. You can change this while a build runs. A job that fails or that "
                + "Android stops does not stop the others; up to two more compile passes build what is left.", 13, MUTED));

            page.addView(heading("Build"));
            build = button(page, "Build the server on this device", this::startBuild, true);
            stop = button(page, "Stop build", this::stopBuild, false);
            startOver = button(page, "Start over (remove the build folder)", this::confirmStartOver, false);
            measure = button(page, "Measure workers 1–" + Math.min(4, ServerBuild.cores()) + " (about 20–40 minutes)", this::confirmMeasure, false);
            live = text("", 14, RealmLauncher.PAPER);
            live.setTypeface(Typeface.MONOSPACE);
            live.setPadding(0, dp(8), 0, dp(8));
            page.addView(live);

            page.addView(heading("Use the build"));
            programs = text("", 14, RealmLauncher.PAPER);
            page.addView(programs);
            deploy = button(page, "Use this build for the active profile", this::confirmDeploy, false);
            bundled = button(page, "Use the bundled server", () -> operation(new Intent(this, SessionService.class)
                .setAction(SessionService.BUILD_USE_BUNDLED)), false);
            page.addView(text("Using the build swaps only the server programs (authserver, worldserver, dbimport and their "
                + "configuration templates) of the active profile, which must be made from the Esteria custom template. Each profile "
                + "keeps its own choice. Its database, world, maps and settings stay as they are, and the bundled programs stay "
                + "installed, so going back is instant.", 13, MUTED));
        }
        serviceStatus = text("", 13, MUTED);
        page.addView(serviceStatus);
        button(page, "Done", this::finish, false);
        setContentView(scroll);
        navigation = new ControllerNavigation(this, page, new ControllerNavigation.Sections() {
            @Override public void previous() { }
            @Override public void next() { }
        }, this::onBackPressed);
        bound = bindService(new Intent(this, SessionService.class), connection, Context.BIND_AUTO_CREATE);
        update();
    }

    @Override protected void onResume() { super.onResume(); ui.post(refresh); }
    @Override protected void onPause() { ui.removeCallbacks(refresh); super.onPause(); }
    @Override protected void onDestroy() {
        reader.shutdownNow();
        if (navigation != null) navigation.release();
        if (bound) unbindService(connection);
        super.onDestroy();
    }
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        return (navigation != null && navigation.key(event)) || super.dispatchKeyEvent(event);
    }
    @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent event) {
        return (navigation != null && navigation.motion(event)) || super.dispatchGenericMotionEvent(event);
    }

    private void update() {
        SessionService bound = service;
        boolean busy = bound != null && bound.busy();
        boolean building = bound != null && bound.building();
        banner.setVisibility(building || BuildStatus.CURRENT.active ? View.VISIBLE : View.GONE);
        if (bound != null) setText(serviceStatus, bound.status());
        if (kit == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - stateReadAt > 4000 || busy != wasBusy) {
            stateReadAt = now;
            wasBusy = busy;
            readState(building);
        }
        boolean imported = this.imported;
        BuildJournal journal = this.journal;
        setText(kitState, !imported ? "Not imported on this device" : environmentReady ? "Imported · build environment installed"
            : "Imported · the build environment installs when you build");
        int max = ServerBuild.maxWorkers(this), cores = ServerBuild.cores(), suggested = ServerBuild.suggestedMax(this);
        setText(workers, String.format(Locale.ROOT, "%d of %d cores · suggested for this device: %d", max, cores, suggested)
            + (max > io.github.russianranger.esteria.core.serverbuild.WorkerGovernor.PROCESS_BUDGET_WORKERS
                ? String.format(Locale.ROOT, "\nAbove %d workers a build can pass Android's limit of %d background processes for an app "
                    + "(Android 12 and later); jobs Android stops run again in the next compile pass, which takes longer.",
                    io.github.russianranger.esteria.core.serverbuild.WorkerGovernor.PROCESS_BUDGET_WORKERS,
                    io.github.russianranger.esteria.core.serverbuild.WorkerGovernor.PROCESS_LIMIT) : ""));
        fewer.setEnabled(max > 1);
        more.setEnabled(max < cores);
        boolean complete = journal.started() && journal.next() == null;
        setText(build, journal.started() && !complete ? "Resume build" : complete ? "Build again" : "Build the server on this device");
        build.setEnabled(!busy && imported);
        importKit.setEnabled(!busy);
        exportKit.setEnabled(!busy && imported);
        startOver.setEnabled(!busy && journal.started());
        stop.setVisibility(building ? View.VISIBLE : View.GONE);
        stop.setEnabled(building);
        setText(programs, programsState);
        deploy.setEnabled(!busy && complete);
        measure.setEnabled(!busy && imported);
        bundled.setEnabled(!busy && overridden);
        if (BuildStatus.CURRENT.active) {
            setText(live, BuildStatus.CURRENT.describe());
        } else {
            StringBuilder text = new StringBuilder();
            if (!BuildStatus.CURRENT.outcome.isEmpty()) text.append(BuildStatus.CURRENT.outcome).append("\n\n");
            if (journal.started()) {
                for (String line : journal.summaryLines()) text.append(line).append('\n');
                if (!journal.result.isEmpty()) text.append("Last result: ").append(journal.result).append('\n');
                if (journal.interruptions > 0) text.append("Stopped by Android ").append(journal.interruptions).append(" time(s); a resumed compile starts one worker lower.\n");
            } else if (imported) {
                text.append("Ready to build. The first build unpacks the source, configures and compiles everything; "
                    + "on a phone that takes hours, so keep the device charging.");
            }
            if (receiptPresent) text.append("\nThe last receipt is in the support bundle and in the app's build folder.");
            if (!measurement.isEmpty()) text.append("\n\nLast worker measurement:\n").append(measurement);
            setText(live, text.toString().trim());
        }
    }

    private void readState(boolean building) {
        if (root == null || kit == null) return;
        try {
            reader.execute(() -> {
                boolean present;
                try { present = BuildKits.store(root).installed(kit) != null; } catch (IOException unreadable) { present = false; }
                boolean ready = present && BuildKits.currentEnvironment(root, kit) != null;
                BuildJournal read = ServerBuild.journal(root, kit, building);
                boolean receipt = ServerBuild.latestReceipt(root, kit) != null;
                String state = ServerBuild.programsState(root);
                String measured = describeMeasurement(ServerBuild.latestMeasurement(root, kit));
                measurement = measured;
                overridden = java.nio.file.Files.exists(root.resolve(ServerBuild.PROGRAMS_POINTER));
                programsState = state;
                imported = present;
                environmentReady = ready;
                journal = read;
                receiptPresent = receipt;
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            // The screen is closing.
        }
    }

    private void changeWorkers(int step) {
        ServerBuild.setMaxWorkers(this, ServerBuild.maxWorkers(this) + step);
        update();
    }

    private void startBuild() {
        if (kit == null) return;
        BuildJournal current = journal;
        boolean again = current.started() && current.next() == null;
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle(again ? "Build again" : "Build on this device")
            .setMessage((again ? "The finished build's objects are removed and the server is built again from the pristine source; "
                + "its receipt stays. " : "")
                + "Before you start: close every other app and game, stop downloads and anything else running in the background, "
                + "keep the screen on and the device charging. A full build takes hours on a phone and uses as much memory as "
                + "it is allowed. You can stop it at any time; finished steps are kept and Resume continues from there.\n\n"
                + "Free storage now: " + io.github.russianranger.esteria.core.serverbuild.BuildText.gib(ServerBuild.freeStorage(getFilesDir().toPath()))
                + ". A full build uses a few GB; it stops by itself (resumable) if storage drops below "
                + io.github.russianranger.esteria.core.serverbuild.BuildText.gib(ServerBuild.STORAGE_STOP_BYTES) + ".")
            .setPositiveButton("Start the build", (dialog, which) -> operation(new Intent(this, SessionService.class)
                .setAction(SessionService.BUILD_SERVER).putExtra(SessionService.KIT_ID, kit.kitId)))
            .setNegativeButton("Not now", null).show();
    }

    private void confirmMeasure() {
        if (kit == null) return;
        int most = Math.min(4, ServerBuild.cores());
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Measure workers")
            .setMessage("Compiles the same " + ServerBuild.MEASURE_OBJECTS + " objects of this server with 1" + (most > 1 ? " to " + most : "")
                + " worker(s), one count after the other, and records the time and the device's memory for each. The source is "
                + "unpacked and configured first if needed. Close every other app first; the compiled objects count toward a later build.")
            .setPositiveButton("Measure", (dialog, which) -> operation(new Intent(this, SessionService.class)
                .setAction(SessionService.BUILD_MEASURE).putExtra(SessionService.KIT_ID, kit.kitId)))
            .setNegativeButton("Not now", null).show();
    }

    /** "1 worker: 12 objects in 9 min 12 s · lowest free 7.1 GB · jobs peak 1.3 GB" per run. */
    private static String describeMeasurement(String json) {
        if (json == null) return "";
        try {
            Object value = io.github.russianranger.esteria.core.companion.CompanionJson.parse(json, 64 * 1024, "Measurement");
            if (!(value instanceof java.util.Map)) return "";
            @SuppressWarnings("unchecked") java.util.Map<String, Object> root = (java.util.Map<String, Object>) value;
            StringBuilder text = new StringBuilder();
            for (java.util.Map<String, Object> run : io.github.russianranger.esteria.core.companion.CompanionJson.objects(root, "runs")) {
                long workers = io.github.russianranger.esteria.core.companion.CompanionJson.whole(run, "workers");
                long lowest = (long) io.github.russianranger.esteria.core.companion.CompanionJson.number(run, "lowestAvailableBytes");
                text.append(text.length() == 0 ? "" : "\n").append(String.format(Locale.ROOT, "%d worker%s: %d objects in %s · lowest free %s · jobs peak %s",
                    workers, workers == 1 ? "" : "s", io.github.russianranger.esteria.core.companion.CompanionJson.whole(run, "objects"),
                    BuildText.duration(io.github.russianranger.esteria.core.companion.CompanionJson.whole(run, "millis")),
                    lowest < 0 ? "?" : BuildText.gib(lowest), BuildText.gib(io.github.russianranger.esteria.core.companion.CompanionJson.whole(run, "peakBuildBytes"))));
            }
            return text.toString();
        } catch (IOException | RuntimeException unreadable) {
            return "";
        }
    }

    private void confirmDeploy() {
        if (kit == null) return;
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Use this build?")
            .setMessage("The active profile (Esteria custom template) will start the authserver, worldserver and dbimport built on "
                + "this device, from the "
                + "same server commit (" + kit.shortCommit() + ") as its bundled ones. The database, world and settings are not "
                + "changed. You can go back to the bundled server at any time.")
            .setPositiveButton("Use this build", (dialog, which) -> operation(new Intent(this, SessionService.class)
                .setAction(SessionService.BUILD_DEPLOY).putExtra(SessionService.KIT_ID, kit.kitId)))
            .setNegativeButton("Not now", null).show();
    }

    private void stopBuild() {
        operation(new Intent(this, SessionService.class).setAction(SessionService.CANCEL));
    }

    private void confirmStartOver() {
        if (kit == null) return;
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Start over?")
            .setMessage("This removes the patched source, the compiled objects and the staged programs of this build. The kit, the "
                + "build environment and earlier receipts stay. The next build starts from the pristine source.")
            .setPositiveButton("Remove the build folder", (dialog, which) -> operation(new Intent(this, SessionService.class)
                .setAction(SessionService.BUILD_RESET).putExtra(SessionService.KIT_ID, kit.kitId)))
            .setNegativeButton("Keep it", null).show();
    }

    private void chooseImport() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
        startActivityForResult(pick, IMPORT);
    }

    private void chooseExport() {
        if (kit == null) return;
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
            .putExtra(Intent.EXTRA_TITLE, BuildConfig.APP_NAME + "-build-kit-" + kit.kit + "-" + kit.shortCommit() + ".zip"), EXPORT);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null || kit == null) return;
        Uri uri = data.getData();
        if (request == IMPORT) {
            operation(new Intent(this, SessionService.class).setAction(SessionService.BUILD_KIT_IMPORT)
                .putExtra(SessionService.KIT_ID, kit.kitId).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } else if (request == EXPORT) {
            operation(new Intent(this, SessionService.class).setAction(SessionService.BUILD_KIT_EXPORT)
                .putExtra(SessionService.KIT_ID, kit.kitId).setData(uri).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        }
    }

    /** Revision 9: say where the kit comes from; offline, the person downloads it and imports the ZIP. */
    private void explainKit() {
        if (kit == null) return;
        String run = kit.provenanceRun();
        String link = run.isEmpty() ? "https://github.com/Russianranger/esteria_android/actions/workflows/azerrothmulti-build-kit.yml"
            : "https://github.com/Russianranger/esteria_android/actions/runs/" + run;
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Where to get the build kit")
            .setMessage("The kit is built by the repository's CI and kept there as a download (signed in to GitHub):\n\n" + link
                + "\n\nOpen the link in a browser, download the artifact named azerrothmulti-build-kit-esteria-…, then choose Import "
                + "build kit and pick that ZIP. " + BuildConfig.APP_NAME + " checks every file against the kit this version pins ("
                + BuildText.gib(kit.totalBytes) + "). It does not download anything itself.\n\nAfter importing, Export build kit "
                + "saves a copy you can import again later without GitHub.")
            .setPositiveButton("Open the link", (dialog, which) -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link))); }
                catch (android.content.ActivityNotFoundException none) { setText(serviceStatus, link); }
            })
            .setNegativeButton("Close", null).show();
    }

    private void explainDownloads() {
        if (kit == null) return;
        StringBuilder text = new StringBuilder("The source's build files declare these downloads. A build on this device never "
            + "downloads: the kit carries each one this build uses, checked against the hash the source declares.\n");
        for (String[] provided : kit.providedDownloads) text.append("\nProvided by the kit: ").append(provided[0]).append("\n  ").append(provided[1]).append('\n');
        text.append("\nDeclared but not used by this build:");
        for (String[] declared : kit.declaredDownloads) {
            boolean provided = false;
            for (String[] item : kit.providedDownloads) if (item[0].equals(declared[0])) provided = true;
            if (!provided) text.append("\n• ").append(declared[0].isEmpty() ? "(file)" : declared[0]).append(" — ").append(declared[1]);
        }
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Downloads the source declares").setMessage(text.toString())
            .setPositiveButton("Close", null).show();
    }

    private void operation(Intent intent) { startForegroundService(intent); }

    private Button button(LinearLayout layout, String label, Runnable action, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setFocusable(true);
        button.setOnClickListener(view -> action.run());
        RealmLauncher.styleButton(button, primary, display);
        layout.addView(button);
        actions.add(button);
        return button;
    }

    private TextView heading(String label) {
        TextView view = text(label, 15, RealmLauncher.GOLD);
        view.setPadding(0, dp(14), 0, dp(4));
        return view;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.START);
        return view;
    }

    private static void setText(TextView view, CharSequence value) {
        if (view != null && !TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
