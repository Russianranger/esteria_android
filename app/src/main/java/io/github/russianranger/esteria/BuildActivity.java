package io.github.russianranger.esteria;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.russianranger.esteria.core.companion.CompanionJson;
import io.github.russianranger.esteria.core.diagnostics.FailureCauses;
import io.github.russianranger.esteria.core.serverbuild.BuildJournal;
import io.github.russianranger.esteria.core.serverbuild.BuildText;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.core.serverbuild.WorkerGovernor;
import io.github.russianranger.esteria.core.profile.ProfileRegistry;
import io.github.russianranger.esteria.core.serverbuild.BuiltPrograms;
import io.github.russianranger.esteria.runtime.EsteriaServer;
import io.github.russianranger.esteria.runtime.ServerVersions;
import io.github.russianranger.esteria.serverbuild.BuildChoices;
import io.github.russianranger.esteria.serverbuild.BuildKits;
import io.github.russianranger.esteria.serverbuild.BuildStatus;
import io.github.russianranger.esteria.serverbuild.ServerBuild;
import java.io.IOException;
import java.nio.file.Path;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Setup → step 1 → Build the server on this device: choose a version of the active profile's server (a
 * build kit of this app version, or any version whose source is stored here), import the build tools
 * once, choose Max allowed workers, measure them, and compile the server here. A finished build is used
 * for the profile by choice, and the version before it stays to go back to. Starting asks the
 * pre-build check first (charging, battery, storage, memory, temperature, the bottom-screen monitor
 * and screen pinning). A failure shows one card with what happened and what to do; a build Android
 * stopped offers to resume one worker lower. Measurements are charted and past builds listed.
 */
public final class BuildActivity extends Activity {
    private static final int IMPORT = 1, EXPORT = 2, SUPPORT = 3;
    private static final String PIN_PREFERENCE = "pinDuringBuilds";
    private static final long STORAGE_COMFORT_BYTES = 5L << 30, MEMORY_COMFORT_BYTES = 3L << 30;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Button> actions = new ArrayList<>();
    private SessionService service;
    private boolean bound;
    /** The kit of the version this page shows; null while a stored source has none yet, or nothing can be built. */
    private KitManifest kit;
    private BuildChoices.Choice choice;
    private volatile List<BuildChoices.Choice> choices = Collections.emptyList();
    /** The active profile as the page last read it; null for the stock setup before named profiles. */
    private volatile ProfileRegistry.Profile profile;
    /** The kit whose build tools versions from stored sources use, or null; the version the profile can go back to, or null. */
    private volatile KitManifest toolchain;
    private volatile BuiltPrograms.Version backTo;
    private volatile String databaseRevision;
    private String wanted, choicesShown = "";
    private volatile String choicesError = "";
    private static final String BANNER = "Close other apps and games and keep the device charging. While a build runs, " + BuildConfig.APP_NAME
        + " runs no servers, game or preparation.";
    private Path root;
    private Typeface display;
    private TextView banner, choicesIntro, kitDetails, kitState, workers, live, serviceStatus, programs, comebackText, failureTitle, failureText, measureNote, historyText;
    private LinearLayout comebackCard, failureCard, failureActions, choiceList;
    private Button otherVersion, getSource, goBack, declared, importKit, whereKit, exportKit, build, stop, startOver, fewer, more, deploy, bundled, measure, monitorToggle, unpin, comebackResume;
    private MeasurementChart chart;
    private ControllerNavigation navigation;
    /** Disk state, read off the UI thread every few seconds (checking the environment hashes its tools). */
    private final java.util.concurrent.ExecutorService reader = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile boolean imported, environmentReady, receiptPresent, wasBusy, overridden;
    private volatile String programsState = "", lastProgress = "";
    private volatile BuildJournal journal = new BuildJournal();
    private volatile List<MeasurementChart.Run> measurementRuns = Collections.emptyList();
    private volatile List<ServerBuild.Record> history = Collections.emptyList();
    private long stateReadAt;
    private String failureShown = "", historyShown = "";
    private boolean pinnedByBuild;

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
        TextView title = text("Build the server on this device", 24, RealmLauncher.GOLD);
        title.setTypeface(display, Typeface.BOLD);
        page.addView(title);
        page.addView(text("Compile a server here, with no network. What the profile runs now stays ready the whole time.",
            14, RealmLauncher.PAPER));
        button(page, "Guide · building on this device", () -> GuideActivity.open(this, GuideActivity.BUILD), false);

        banner = text(BANNER, 15, 0xff201608);
        banner.setBackground(Ui.plate(this, 0xffe0a86a, 0xffe0a86a, 1, 6));
        banner.setPadding(dp(12), dp(10), dp(12), dp(10));
        page.addView(banner, margins(0, 10, 0, 4));

        // Android stopped the build: resume one worker lower.
        comebackCard = card(page, 0xf2302b1e, RealmLauncher.GOLD);
        comebackCard.addView(text("Android stopped the build", 17, RealmLauncher.GOLD));
        comebackText = text("", 14, RealmLauncher.PAPER);
        comebackCard.addView(comebackText);
        comebackResume = button(comebackCard, "Resume the build", () -> preflight(false), true);

        // A build that did not finish: what happened and the one thing to do.
        failureCard = card(page, 0xf2332220, Ui.BAD);
        failureTitle = text("", 17, Ui.BAD);
        failureCard.addView(failureTitle);
        failureText = text("", 14, RealmLauncher.PAPER);
        failureText.setTextIsSelectable(true);
        failureCard.addView(failureText);
        failureActions = new LinearLayout(this);
        failureActions.setOrientation(LinearLayout.VERTICAL);
        failureCard.addView(failureActions);

        wanted = getIntent().getStringExtra(SessionService.SOURCE_COMMIT) != null ? getIntent().getStringExtra(SessionService.SOURCE_COMMIT)
            : getIntent().getStringExtra(SessionService.KIT_ID);
        page.addView(heading("Version to build"));
        choicesIntro = text("", 14, RealmLauncher.PAPER);
        page.addView(choicesIntro);
        choiceList = new LinearLayout(this);
        choiceList.setOrientation(LinearLayout.VERTICAL);
        page.addView(choiceList);
        otherVersion = button(page, "Get another version…", this::getVersion, false);
        {
            page.addView(heading("Build tools"));
            kitDetails = text("", 13, Ui.MUTED);
            page.addView(kitDetails);
            kitState = text("", 14, RealmLauncher.GOLD);
            page.addView(kitState);
            getSource = button(page, "Get this version's source", this::getSource, false);
            importKit = button(page, "Import the build tools or a kit (ZIP)…", this::chooseImport, false);
            whereKit = button(page, "Where to get the ZIP", this::explainKit, false);
            exportKit = button(page, "Export build kit…", this::chooseExport, false);
            declared = button(page, "Downloads the source declares", this::explainDownloads, false);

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
            Ui.about(this, page, "The build starts with this many jobs, opened over about 30 seconds. When memory runs short it "
                + "runs fewer and shows why; after about 45 seconds of headroom it goes back up one at a time. If memory drops "
                + "sharply the newest job is stopped and run again later. You can change this while a build runs. A job that fails "
                + "or that Android stops does not stop the others; up to two more compile passes build what is left. Above 6 "
                + "workers a build can pass Android's limit of 32 background processes for an app.");

            page.addView(heading("Build"));
            build = button(page, "Build the server on this device", () -> preflight(false), true);
            stop = button(page, "Stop build", this::stopBuild, false);
            measure = button(page, "Measure workers 1–" + Math.min(4, ServerBuild.cores()) + " (about 20–40 minutes)", () -> preflight(true), false);
            startOver = button(page, "Start over (remove the build folder)", this::confirmStartOver, false);
            monitorToggle = button(page, "Bottom-screen monitor", this::toggleMonitor, false);
            unpin = button(page, "Unpin the app", this::unpinNow, false);
            live = text("", 14, RealmLauncher.PAPER);
            live.setTypeface(Typeface.MONOSPACE);
            live.setPadding(0, dp(8), 0, dp(8));
            page.addView(live);

            page.addView(heading("Worker measurements"));
            chart = new MeasurementChart(this);
            page.addView(chart, margins(0, 4, 0, 4));
            measureNote = text("", 13, Ui.MUTED);
            page.addView(measureNote);

            page.addView(heading("Build history"));
            historyText = text("", 13, RealmLauncher.PAPER);
            historyText.setTextIsSelectable(true);
            page.addView(historyText);
            button(page, "Copy the measurements and history", this::copySummary, false);

            page.addView(heading("Use the build"));
            programs = text("", 14, RealmLauncher.PAPER);
            page.addView(programs);
            deploy = button(page, "Use this build for the active profile", this::confirmDeploy, false);
            goBack = button(page, "Go back to the version before", this::confirmGoBack, false);
            bundled = button(page, "Use the bundled server", () -> operation(new Intent(this, SessionService.class)
                .setAction(SessionService.BUILD_USE_BUNDLED)), false);
            Ui.about(this, page, "Using the build swaps the server programs of the active profile, which must be made from this server's "
                + "template; another version also brings its own database files and scripts. Each profile keeps its own choice. Settings and "
                + "maps stay as they are; when the build is another version of the server, the next start updates the database after backing up "
                + "your characters. The version before stays on the device, and until the new servers have run once you can go back to it with "
                + "the database as it was. After that the database only goes forward.");
        }
        button(page, "Server sources · stored source archives", () -> startActivity(new Intent(this, SourcesActivity.class)), false);
        serviceStatus = text("", 13, Ui.MUTED);
        page.addView(serviceStatus);
        button(page, "Done", this::finish, false);
        setContentView(scroll);
        navigation = new ControllerNavigation(this, page, new ControllerNavigation.Sections() {
            @Override public void previous() { scroll.pageScroll(View.FOCUS_UP); }
            @Override public void next() { scroll.pageScroll(View.FOCUS_DOWN); }
        }, this::onBackPressed);
        bound = bindService(new Intent(this, SessionService.class), connection, Context.BIND_AUTO_CREATE);
        update();
        // The controller starts on the build button.
        ui.post(() -> { if (build.isEnabled()) build.requestFocus(); });
    }

    @Override protected void onResume() { super.onResume(); ui.post(refresh); }
    /** Starting the monitor below moves Android's top display there; the monitor takes no keys, so take them back. */
    @android.annotation.TargetApi(29)
    @Override public void onTopResumedActivityChanged(boolean top) {
        super.onTopResumedActivityChanged(top);
        BottomScreenHold.topResumedChanged(this, top);
        SessionService bound = service;
        if (!top && BuildMonitor.justShown() && BottomScreenHold.lostInput(this))
            BottomScreenHold.refocus(this, line -> { if (bound != null) bound.note(line); });
    }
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
        BuildStatus running = BuildStatus.CURRENT;
        banner.setVisibility(building || running.active ? View.VISIBLE : View.GONE);
        // How far it is, where the page opens; the details are further down.
        int percent = running.percent();
        String left = running.etaText();
        setText(banner, (!running.active ? "Building now" : running.step + (percent >= 0 ? " · " + percent + "%" : "") + (left.isEmpty() ? "" : " · " + left)) + ". " + BANNER);
        // Keep this screen on while a build runs here; the device sleeps normally otherwise. Setting a flag lays the window out again.
        if (building != ((getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)) {
            if (building) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        if (bound != null) {
            setText(serviceStatus, bound.status());
            BuildMonitor.sync(this, building, BuildStatus.CURRENT.startedAt, bound::note);
        }
        boolean pinned = pinned();
        if (pinnedByBuild && !building && !busy && pinned) unpinNow();
        unpin.setVisibility(pinned ? View.VISIBLE : View.GONE);
        monitorToggle.setVisibility(BuildMonitor.twoScreens(this) ? View.VISIBLE : View.GONE);
        setText(monitorToggle, "Bottom-screen monitor · " + BuildMonitor.label(this));
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - stateReadAt > 4000 || busy != wasBusy) {
            stateReadAt = now;
            wasBusy = busy;
            readState(building);
        }
        showChoices();
        boolean imported = this.imported, source = choice != null && choice.fromSource(), noSource = choice != null && choice.needsSource;
        BuildJournal journal = this.journal;
        KitManifest tools = toolchain;
        setText(kitDetails, choice == null ? "Choose or get a version first." : source
            ? "Built from its stored source with the build tools, one import that serves every server." + (kit == null ? "" : String.format(Locale.ROOT,
                " Its build files: %s, %d source%s.", BuildText.size(kit.totalBytes - kit.environment.archiveBytes), kit.repositories.size(), kit.repositories.size() == 1 ? "" : "s"))
            : String.format(Locale.ROOT, "%s · kit %s · build environment: Ubuntu 24.04 snapshot %s",
                kit.serverUrl.replace("https://github.com/", "").replace(".git", "") + " " + kit.shortCommit(), BuildText.gib(kit.totalBytes), kit.environment.snapshot));
        setText(kitState, choice == null ? "" : (source ? (noSource ? "Source: not stored yet\n" : "Source: stored\n") + (tools == null ? "Build tools: not imported on this device"
                : "Build tools: imported" + (environmentReady ? ", ready" : "; they install when you build"))
            : !imported ? "Not imported on this device" : environmentReady ? "Imported · build environment installed"
                : "Imported · the build environment installs when you build"));
        getSource.setVisibility(noSource ? View.VISIBLE : View.GONE);
        getSource.setEnabled(!busy);
        exportKit.setVisibility(source ? View.GONE : View.VISIBLE);
        declared.setVisibility(kit == null ? View.GONE : View.VISIBLE);
        importKit.setVisibility(source && tools != null && tools.toolchainOnly() ? View.GONE : View.VISIBLE);
        whereKit.setVisibility(importKit.getVisibility());
        otherVersion.setVisibility(choice == null || choice.forProfile || forProfile() ? View.VISIBLE : View.GONE);
        otherVersion.setEnabled(!busy);
        int max = ServerBuild.maxWorkers(this), cores = ServerBuild.cores(), suggested = ServerBuild.suggestedMax(this);
        setText(workers, String.format(Locale.ROOT, "%d of %d cores · suggested for this device: %d", max, cores, suggested)
            + (max > WorkerGovernor.PROCESS_BUDGET_WORKERS ? "\nAbove " + WorkerGovernor.PROCESS_BUDGET_WORKERS
                + ": may pass Android's 32-process limit; stopped jobs run again, slower." : ""));
        fewer.setEnabled(max > 1);
        more.setEnabled(max < cores);
        boolean complete = journal.started() && journal.next() == null;
        boolean stoppedByAndroid = !building && "stopped by Android".equals(journal.result);
        setText(build, journal.started() && !complete ? "Resume build" : complete ? "Build again" : "Build the server on this device");
        build.setEnabled(!busy && imported && !noSource);
        importKit.setEnabled(!busy);
        exportKit.setEnabled(!busy && imported);
        startOver.setEnabled(!busy && journal.started());
        stop.setVisibility(building ? View.VISIBLE : View.GONE);
        stop.setEnabled(building);
        setText(programs, programsState);
        BuiltPrograms.Version before = backTo;
        deploy.setEnabled(!busy && complete && choice != null && choice.forProfile);
        goBack.setVisibility(before == null ? View.GONE : View.VISIBLE);
        if (before != null) setText(goBack, "Go back to " + (before.bundled ? "the bundled server " : "") + before.shortRevision());
        goBack.setEnabled(!busy);
        bundled.setVisibility(bundledServer() ? View.VISIBLE : View.GONE);
        measure.setEnabled(!busy && imported && kit != null);
        bundled.setEnabled(!busy && overridden);
        // Android stopped it: the comeback card; any other unfinished build: the failure card.
        comebackCard.setVisibility(stoppedByAndroid && imported ? View.VISIBLE : View.GONE);
        if (stoppedByAndroid) {
            int resume = resumeWorkers(journal);
            String at = lastProgress.isEmpty() ? "" : " Its compile was at " + lastProgress + ".";
            setText(comebackText, "Android ended " + BuildConfig.APP_NAME + " during the build, usually because memory ran short."
                + at + " Finished steps and compiled objects are kept. Resume continues with " + resume + " worker"
                + (resume == 1 ? "" : "s") + ", one fewer than it had. Close other apps first.");
            setText(comebackResume, "Resume with " + resume + " worker" + (resume == 1 ? "" : "s"));
            comebackResume.setEnabled(!busy);
        }
        showFailure(!busy && !stoppedByAndroid ? journal : null);
        if (BuildStatus.CURRENT.active) {
            setText(live, BuildStatus.CURRENT.describe());
        } else {
            StringBuilder text = new StringBuilder();
            if (!BuildStatus.CURRENT.outcome.isEmpty() && BuildStatus.CURRENT.succeeded) text.append("✓ ").append(BuildStatus.CURRENT.outcome).append("\n\n");
            if (journal.started()) {
                for (String line : journal.summaryLines()) text.append(line).append('\n');
                if (journal.interruptions > 0) text.append("Stopped by Android ").append(journal.interruptions).append(" time(s).\n");
            } else if (imported) {
                text.append("Ready to build. The first build unpacks the source, configures and compiles everything; on a phone "
                    + "that takes hours, so keep the device charging. Later versions use what is compiled already where the code is the same.");
            }
            if (receiptPresent) text.append("\nEach build's receipt is in the build history below and in the support bundle.");
            setText(live, text.toString().trim());
        }
        List<MeasurementChart.Run> runs = measurementRuns;
        if (chart != null && chart.getTag() != runs) { chart.setTag(runs); chart.show(runs); }
        setText(measureNote, runs.isEmpty() ? "Not measured yet. Measure workers compiles the same objects with 1 to 4 workers and "
            + "charts the time and memory of each, so you can choose Max allowed workers."
            : "Fastest with at least 1 GB of memory left: " + (chart == null ? "" : chart.suggestion())
                + ". Set Max allowed workers near it; more workers than that only add heat and memory pressure.");
        String shown = historyLines();
        if (!shown.equals(historyShown)) { historyShown = shown; setText(historyText, shown); }
    }

    /** One card for an unfinished build: what happened in a sentence, and the action that helps. */
    private void showFailure(BuildJournal journal) {
        String key = "";
        String title = "", text = "";
        List<Object[]> options = new ArrayList<>();
        BuildStatus status = BuildStatus.CURRENT;
        if (journal != null) {
            String result = journal.result;
            BuildJournal.StepRecord failed = journal.failed();
            String detail = failed == null ? "" : failed.detail;
            if ("stopped".equals(result)) {
                title = "You stopped the build";
                text = "Finished steps and compiled objects are kept; Resume continues where it stopped.";
                options.add(new Object[]{"Resume the build", (Runnable) () -> preflight(false)});
            } else if (result.startsWith("Stopped: only")) {
                title = "The build stopped: storage ran low";
                text = result.substring("Stopped: ".length()) + " A full build uses a few GB.";
                options.add(new Object[]{"Free storage (Android settings)", (Runnable) this::openStorageSettings});
                options.add(new Object[]{"Resume the build", (Runnable) () -> preflight(false)});
            } else if (failed != null && !failed.cause.isEmpty()) {
                title = failed.why;
                text = failed.fix + ".\n\n" + result + ":\n" + firstLines(detail, 6);
                boolean another = false;
                switch (failed.cause) {
                    case FailureCauses.MEMORY: {
                        int resume = Math.max(1, Math.min(resumeWorkers(journal), ServerBuild.maxWorkers(this) - 1));
                        options.add(new Object[]{"Resume with " + resume + " worker" + (resume == 1 ? "" : "s"), (Runnable) () -> { ServerBuild.setMaxWorkers(this, resume); preflight(false); }});
                        break;
                    }
                    case FailureCauses.STORAGE:
                        options.add(new Object[]{"Free storage (Android settings)", (Runnable) this::openStorageSettings});
                        options.add(new Object[]{"Resume the build", (Runnable) () -> preflight(false)});
                        break;
                    case FailureCauses.DOWNLOAD:
                        if (kit != null && kit.madeHere() && !kit.fetchable().isEmpty()) options.add(new Object[]{"Get the missing downloads…", (Runnable) this::confirmDownloads});
                        another = true;
                        break;
                    default: another = true;
                }
                if (another && forProfile()) options.add(new Object[]{"Choose another version…", (Runnable) this::getVersion});
                if (another) options.add(new Object[]{"Export support bundle…", (Runnable) this::chooseSupportExport});
            } else if (result.endsWith(" failed") && detail.contains("passes")) {
                title = "The compile failed the same way in every pass";
                text = "This is a real error, not a stopped job. Export the support bundle and send it.\n\n" + firstLines(detail, 6);
                options.add(new Object[]{"Export support bundle…", (Runnable) this::chooseSupportExport});
                options.add(new Object[]{"Guide · troubleshooting", (Runnable) () -> GuideActivity.open(this, GuideActivity.TROUBLESHOOTING)});
            } else if (result.endsWith(" failed") && detail.toLowerCase(Locale.ROOT).contains("network")) {
                title = "The build tried to reach the network";
                text = "Builds never download; the attempt was refused. Export the support bundle and send it.\n\n" + firstLines(detail, 6);
                options.add(new Object[]{"Export support bundle…", (Runnable) this::chooseSupportExport});
            } else if (result.endsWith(" failed")) {
                title = result;
                text = firstLines(detail, 8);
                options.add(new Object[]{"Try again (Resume)", (Runnable) () -> preflight(false)});
                options.add(new Object[]{"Export support bundle…", (Runnable) this::chooseSupportExport});
            } else if (!status.active && !status.succeeded && !status.outcome.isEmpty() && !journal.started()) {
                title = "The build did not start";
                text = status.outcome;
                options.add(new Object[]{"Guide · troubleshooting", (Runnable) () -> GuideActivity.open(this, GuideActivity.TROUBLESHOOTING)});
            }
            key = title + "|" + text;
        }
        failureCard.setVisibility(title.isEmpty() ? View.GONE : View.VISIBLE);
        if (key.equals(failureShown)) return;
        failureShown = key;
        setText(failureTitle, title);
        setText(failureText, text);
        failureActions.removeAllViews();
        for (Object[] option : options) button(failureActions, (String) option[0], (Runnable) option[1], false);
    }

    /** True when the active profile's server is one the app also carries, so there is a bundled one to use. */
    private boolean bundledServer() {
        ProfileRegistry.Profile named = profile;
        if (named == null || named.template().missing()) return false;
        try { return named.template().recipe().bundled() && !named.template().isStock(); } catch (IOException missing) { return false; }
    }

    /** True when the active profile runs a server built from a recipe, whose versions this page offers. */
    private boolean forProfile() {
        ProfileRegistry.Profile named = profile;
        return named != null && !named.template().missing() && !named.template().isStock();
    }

    /** The versions as buttons, made again only when they change; the chosen one keeps its place while its kit is made. */
    private void showChoices() {
        List<BuildChoices.Choice> all = choices;
        ProfileRegistry.Profile named = profile;
        BuildChoices.Choice shown = null;
        for (BuildChoices.Choice each : all)
            if (shown == null && (choice != null && wanted == null ? each.key().equals(choice.key())
                    : wanted != null && (wanted.equals(each.commit) || each.kit != null && (wanted.equals(each.kit.kitId) || wanted.equals(each.kit.serverCommit))))) shown = each;
        if (shown != null) wanted = null;
        if (shown == null && !all.isEmpty() && (choice == null || !all.contains(choice))) shown = remembered(all);
        if (shown != null && shown != choice) { choice = shown; kit = shown.kit; stateReadAt = 0; }
        StringBuilder key = new StringBuilder(choice == null ? "" : choice.key()).append('|').append(named == null ? "" : named.name).append('|').append(databaseRevision);
        for (BuildChoices.Choice each : all) key.append('|').append(each.key()).append(each.title()).append(each.needsKit).append(each.needsSource);
        key.append('|').append(choicesError);
        if (key.toString().equals(choicesShown)) return;
        choicesShown = key.toString();
        String unreadable = choicesError;
        setText(choicesIntro, !unreadable.isEmpty() ? "The versions here could not be read: " + unreadable : forProfile() ? "For " + named.name + " (" + named.template().label + "):" : all.isEmpty() ? "Nothing here can be built yet."
            : "This version of the app has kits for these servers. A profile made from the server's template can use the build.");
        choiceList.removeAllViews();
        boolean others = false;
        String runs = "";
        try { if (forProfile()) runs = ServerVersions.revision(named); } catch (IOException unknown) { runs = ""; }
        for (BuildChoices.Choice each : all) {
            if (!each.forProfile && !others && forProfile()) {
                others = true;
                choiceList.addView(text("Kits for other servers:", 13, Ui.MUTED));
            }
            boolean on = choice != null && each.key().equals(choice.key());
            button(choiceList, (on ? "✓  " : "") + each.title() + (each.forProfile && each.revision.equals(runs) ? databaseRevision == null ? " · this profile's" : " · in use" : "")
                + (each.needsKit ? " · kit not imported" : each.needsSource ? " · source not stored" : ""), () -> {
                    choice = each; kit = each.kit; stateReadAt = 0; choicesShown = "";
                    journal = new BuildJournal(); measurementRuns = Collections.emptyList(); history = Collections.emptyList(); receiptPresent = false;
                    if (each.kit != null) BuildKits.remember(this, each.kit.kitId);
                    update();
                }, on);
        }
        setText(otherVersion, !forProfile() || all.isEmpty() || !all.get(0).forProfile ? "Choose the server's source…"
            : address().isEmpty() ? "Get another version…" : "Look for a newer version…");
    }

    /** Where the active profile's server comes from on GitHub, or "" when that is not known (an archive imported without its address). */
    private String address() {
        ProfileRegistry.Profile named = profile;
        try {
            String repository = forProfile() ? named.sourceRepository() : "";
            return io.github.russianranger.esteria.core.source.GitHubSource.isImported(repository) ? "" : repository;
        } catch (IOException unknown) { return ""; }
    }

    /** The version whose kit was built or chosen last (a running build keeps its page), else the first one. */
    private BuildChoices.Choice remembered(List<BuildChoices.Choice> all) {
        String last = BuildKits.remembered(this);
        boolean building = service != null && service.building();
        for (BuildChoices.Choice each : all) if (each.kit != null && each.kit.kitId.equals(last) && (each.forProfile || building || !all.get(0).forProfile)) return each;
        return all.get(0);
    }

    /** Another version of the profile's server, or its first source: the sources page looks it up and stores it. */
    private void getVersion() {
        Intent intent = new Intent(this, SourcesActivity.class);
        // Without a known address the page opens without a suggestion.
        if (!address().isEmpty()) intent.putExtra(SourcesActivity.REPOSITORY, address()).putExtra(SourcesActivity.COMMIT, SourcesActivity.NEWEST);
        startActivity(intent);
    }

    /** This version's own source and what belongs to it, at its exact commit. */
    private void getSource() {
        if (choice == null || choice.repository.isEmpty()) { getVersion(); return; }
        startActivity(new Intent(this, SourcesActivity.class).putExtra(SourcesActivity.REPOSITORY, choice.repository).putExtra(SourcesActivity.COMMIT, choice.commit));
    }

    private void confirmGoBack() {
        BuiltPrograms.Version before = backTo;
        if (before == null) return;
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Go back to " + before.shortRevision() + "?")
            .setMessage("The active profile runs " + (before.bundled ? "the server that comes with the app" : "the server it ran before") + " again, with the database as it was "
                + "then. Nobody has played on the newer version yet, so nothing is lost. The newer version's programs are removed from the profile; its build stays "
                + "until another one is built.")
            .setPositiveButton("Go back", (dialog, which) -> operation(new Intent(this, SessionService.class).setAction(SessionService.BUILD_GO_BACK)))
            .setNegativeButton("Stay", null).show();
    }

    private static String firstLines(String text, int count) {
        String[] lines = text.split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(count, lines.length); i++) out.append(i == 0 ? "" : "\n").append(lines[i]);
        return out.toString();
    }

    private int resumeWorkers(BuildJournal journal) {
        int max = ServerBuild.maxWorkers(this);
        return journal.lastAllowed > 0 ? Math.max(1, Math.min(max, journal.lastAllowed - 1)) : max;
    }

    private void readState(boolean building) {
        if (root == null) return;
        BuildChoices.Choice shown = choice;
        KitManifest kit = this.kit;
        try {
            reader.execute(() -> {
                ProfileRegistry.Profile named = null;
                try {
                    named = new io.github.russianranger.esteria.core.profile.ProfileStore(root).peekProfile();
                    choices = BuildChoices.of(this, root, named);
                    choicesError = "";
                } catch (IOException | RuntimeException unreadable) { choicesError = String.valueOf(unreadable.getMessage()); }
                profile = named;
                KitManifest tools = null;
                try { tools = BuildKits.toolchain(root); } catch (IOException unreadable) { tools = null; }
                toolchain = tools;
                backTo = ServerVersions.backTo(root);
                try { databaseRevision = EsteriaServer.databaseServerRevision(root); } catch (IOException | RuntimeException none) { databaseRevision = null; }
                programsState = ServerBuild.programsState(root, bundledServer());
                overridden = java.nio.file.Files.exists(root.resolve(ServerBuild.PROGRAMS_POINTER));
                boolean present = false, ready;
                if (kit == null) {
                    // A stored source without a kit: its build needs the tools, and has no journal yet.
                    imported = shown != null && tools != null;
                    environmentReady = tools != null && BuildKits.currentEnvironment(root, tools) != null;
                    journal = new BuildJournal(); lastProgress = ""; receiptPresent = false;
                    return;
                }
                try { present = BuildKits.store(root).installed(kit) != null; } catch (IOException unreadable) { present = false; }
                ready = present && BuildKits.currentEnvironment(root, kit) != null;
                BuildJournal read = ServerBuild.journal(root, kit, building);
                String progress = "stopped by Android".equals(read.result) ? ServerBuild.lastProgress(root, kit) : "";
                boolean receipt = ServerBuild.latestReceipt(root, kit) != null;
                List<MeasurementChart.Run> runs = runs(ServerBuild.latestMeasurement(root, kit));
                List<ServerBuild.Record> records = ServerBuild.history(root, kit, 10);
                if (kit != this.kit) return; // another version was chosen meanwhile
                lastProgress = progress; measurementRuns = runs; history = records; imported = present; environmentReady = ready; journal = read; receiptPresent = receipt;
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            // The screen is closing.
        }
    }

    /** The measurement file's runs (workers, time, memory). */
    private static List<MeasurementChart.Run> runs(String json) {
        if (json == null) return Collections.emptyList();
        try {
            Object value = CompanionJson.parse(json, 64 * 1024, "Measurement");
            if (!(value instanceof Map)) return Collections.emptyList();
            @SuppressWarnings("unchecked") Map<String, Object> top = (Map<String, Object>) value;
            List<MeasurementChart.Run> runs = new ArrayList<>();
            for (Map<String, Object> run : CompanionJson.objects(top, "runs")) {
                runs.add(new MeasurementChart.Run((int) CompanionJson.whole(run, "workers"), CompanionJson.whole(run, "millis"),
                    CompanionJson.whole(run, "peakBuildBytes"), (long) CompanionJson.number(run, "lowestAvailableBytes")));
            }
            return Collections.unmodifiableList(runs);
        } catch (IOException | RuntimeException unreadable) {
            return Collections.emptyList();
        }
    }

    private String historyLines() {
        List<ServerBuild.Record> records = history;
        if (records.isEmpty()) return "No finished builds yet.";
        DateFormat format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        StringBuilder text = new StringBuilder();
        for (ServerBuild.Record record : records) {
            text.append(text.length() == 0 ? "" : "\n").append(format.format(new Date(record.finishedAt))).append(" · built in ")
                .append(BuildText.duration(record.millis)).append(" · max ").append(record.maxWorkers).append(" workers · jobs peak ")
                .append(BuildText.gib(record.peakBuildBytes)).append(" · ").append(record.passes).append(record.passes == 1 ? " pass" : " passes")
                .append(record.peakProcesses > 0 ? " · " + record.peakProcesses + " processes" : "");
        }
        return text.toString();
    }

    private void copySummary() {
        String text = BuildConfig.APP_NAME + " " + BuildConfig.VERSION_NAME + " · " + (kit == null ? "" : kit.label + " " + kit.shortCommit())
            + "\nDevice: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + ", " + ServerBuild.cores() + " cores"
            + "\n\nWorker measurements:\n" + (chart == null || measurementRuns.isEmpty() ? "none\n" : chart.summary())
            + "\nBuilds:\n" + historyLines() + "\n";
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Server build summary", text));
            setText(serviceStatus, "Copied the measurements and history.");
        }
    }

    private void changeWorkers(int step) {
        ServerBuild.setMaxWorkers(this, ServerBuild.maxWorkers(this) + step);
        update();
    }

    /**
     * The pre-build check: each condition with ✓, ⚠ or ✗ and how to fix it, then the person's choice of
     * the bottom-screen monitor and of screen pinning. Too little storage keeps Start disabled.
     */
    private void preflight(boolean measurement) {
        if (choice == null || measurement && kit == null) return;
        BuildJournal current = journal;
        boolean again = !measurement && current.started() && current.next() == null;
        boolean resume = !measurement && current.started() && !again;
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(20), dp(8), dp(20), 0);
        ScrollView holder = new ScrollView(this);
        holder.addView(list);
        if (again) list.addView(text("The finished build's objects are removed and the server is built again from the pristine "
            + "source; its receipt stays.", 13, Ui.WARN));
        // Charging and battery.
        Intent battery = Ui.battery(this);
        boolean plugged = battery != null && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        int level = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / Math.max(1, battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        check(list, plugged ? 0 : 1, plugged ? "Charging" : "Not charging: plug in the charger. " + (measurement ? "A measurement" : "A build")
            + " runs the device at full power for " + (measurement ? "half an hour or more." : "hours."));
        if (level >= 0) check(list, level >= 50 || plugged ? 0 : 1, "Battery " + level + "%" + (level < 50 && !plugged ? ": charge it first or plug it in" : ""));
        // Storage.
        long free = ServerBuild.freeStorage(getFilesDir().toPath());
        boolean tooLittle = free < ServerBuild.STORAGE_START_BYTES;
        check(list, tooLittle ? 2 : free < STORAGE_COMFORT_BYTES ? 1 : 0, "Storage " + BuildText.gib(free) + " free"
            + (tooLittle ? ": at least " + BuildText.gib(ServerBuild.STORAGE_START_BYTES) + " is needed to start"
                : free < STORAGE_COMFORT_BYTES ? ": a full build uses a few GB; it stops by itself below " + BuildText.gib(ServerBuild.STORAGE_STOP_BYTES) : ""));
        if (free < STORAGE_COMFORT_BYTES) {
            Button fix = button(list, "Free storage (Android settings)", this::openStorageSettings, false);
            actions.remove(fix);
        }
        // Memory and temperature.
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ActivityManager activities = getSystemService(ActivityManager.class);
        if (activities != null) activities.getMemoryInfo(memory);
        check(list, memory.availMem >= MEMORY_COMFORT_BYTES ? 0 : 1, "Memory " + BuildText.gib(memory.availMem) + " free"
            + (memory.availMem >= MEMORY_COMFORT_BYTES ? "" : ": close other apps and games for more workers"));
        String heat = BuildMonitorActivity.thermal(this);
        if (!heat.isEmpty()) check(list, heat.equals("Temperature normal") || heat.equals("Device slightly warm") ? 0 : 1,
            heat + (heat.startsWith("Temperature") || heat.contains("slightly") ? "" : ": let it cool, or expect fewer workers"));
        // The person's choices.
        CheckBox monitor = null;
        if (BuildMonitor.twoScreens(this)) {
            monitor = choice(list, "Show the bottom-screen monitor (recommended)", BuildMonitor.enabled(this),
                "Shows progress on the bottom screen and keeps that screen for " + BuildConfig.APP_NAME + ", so a stray tap cannot "
                    + "start another app and Android's launcher there is not reloaded.");
        }
        CheckBox pin = choice(list, "Pin the app while building (optional)", getPreferences(MODE_PRIVATE).getBoolean(PIN_PREFERENCE, false),
            "Android's screen pinning: home and recent-apps gestures cannot leave the build by accident. Android asks you to "
                + "confirm; nothing else opens until you unpin (the app unpins when the build ends).");
        TextView more = text("About pinning and the monitor ›", 13, RealmLauncher.GOLD);
        more.setFocusable(true);
        more.setClickable(true);
        more.setPadding(0, dp(6), 0, dp(6));
        more.setOnClickListener(view -> GuideActivity.open(this, GuideActivity.PINNING));
        list.addView(more);
        final CheckBox chosenMonitor = monitor;
        // A profile without a server has nothing to lose; one with characters is asked.
        ProfileRegistry.Profile named = profile;
        CheckBox useIt = null;
        if (!measurement && choice.forProfile && named != null) {
            boolean moves = databaseRevision != null && !databaseRevision.equals(choice.revision);
            useIt = choice(list, "Use it for " + named.name + " when it is built", databaseRevision == null,
                moves ? "The next start then updates the database from " + databaseRevision.substring(0, 8) + " to this version; your characters are backed up first, and "
                    + "until the new servers have run once you can go back." : "Otherwise choose Use this build on this page later.");
        }
        final CheckBox use = useIt;
        BuildChoices.Choice chosen = choice;
        KitManifest kit = this.kit;
        String start = measurement ? "Measure" : again ? "Build again" : resume ? "Resume the build" : "Start the build";
        AlertDialog dialog = new AlertDialog.Builder(this, R.style.RealmDialog)
            .setTitle(measurement ? "Before measuring" : "Before building").setView(holder)
            .setPositiveButton(start, (which, button) -> {
                if (chosenMonitor != null) BuildMonitor.setEnabled(this, chosenMonitor.isChecked());
                getPreferences(MODE_PRIVATE).edit().putBoolean(PIN_PREFERENCE, pin.isChecked()).apply();
                if (kit != null) SetupReadiness.acknowledge(this, kit.kitId, current.interruptions);
                if (kit != null) BuildKits.remember(this, kit.kitId);
                Intent start2 = new Intent(this, SessionService.class).setAction(measurement ? SessionService.BUILD_MEASURE : SessionService.BUILD_SERVER)
                    .putExtra(SessionService.USE_WHEN_BUILT, use != null && use.isChecked());
                // A stored source's build files are made again each time (a minute): the same ones for the same source, recipe and tools.
                boolean remake = !measurement && chosen.fromSource() && !chosen.needsSource && !(kit != null && current.started() && current.next() != null);
                if (kit == null || remake) start2.putExtra(SessionService.SOURCE_REPOSITORY, chosen.repository).putExtra(SessionService.SOURCE_COMMIT, chosen.commit);
                else start2.putExtra(SessionService.KIT_ID, kit.kitId);
                operation(start2);
                SessionService bound = service;
                BuildMonitor.show(this, line -> { if (bound != null) bound.note(line); });
                if (pin.isChecked()) ui.postDelayed(this::pinNow, 1500);
            })
            .setNeutralButton("Guide", (which, button) -> GuideActivity.open(this, GuideActivity.BUILD))
            .setNegativeButton("Not now", null).create();
        dialog.show();
        if (tooLittle) dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
    }

    private void check(LinearLayout list, int level, String message) {
        TextView row = text((level == 0 ? "✓  " : level == 1 ? "⚠  " : "✗  ") + message, 14, level == 0 ? Ui.OK : level == 1 ? Ui.WARN : Ui.BAD);
        row.setPadding(0, dp(4), 0, dp(4));
        list.addView(row);
    }

    private CheckBox choice(LinearLayout list, String label, boolean checked, String detail) {
        CheckBox box = new CheckBox(this);
        box.setText(label);
        box.setTextColor(RealmLauncher.PAPER);
        box.setTextSize(15);
        box.setChecked(checked);
        box.setPadding(0, dp(10), 0, 0);
        list.addView(box);
        TextView note = text(detail, 12, Ui.MUTED);
        note.setPadding(dp(32), 0, 0, dp(4));
        list.addView(note);
        return box;
    }

    private void toggleMonitor() {
        BuildMonitor.setEnabled(this, !BuildMonitor.enabled(this));
        if (BuildMonitor.enabled(this) && service != null && service.building()) {
            SessionService bound = service;
            BuildMonitor.show(this, line -> bound.note(line));
        }
        update();
    }

    private boolean pinned() {
        ActivityManager activities = getSystemService(ActivityManager.class);
        return activities != null && activities.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
    }

    /** Android's screen pinning, by the person's choice; Android confirms it with them. */
    private void pinNow() {
        try {
            startLockTask();
            pinnedByBuild = true;
            ui.postDelayed(() -> {
                if (!pinned()) setText(serviceStatus, "Android did not pin the app. Turn on App pinning in Android's settings "
                    + "(Security → App pinning) to use it; the build runs the same either way.");
            }, 4000);
        } catch (RuntimeException refused) {
            setText(serviceStatus, "Android refused to pin the app; the build runs the same.");
        }
    }

    private void unpinNow() {
        pinnedByBuild = false;
        try { stopLockTask(); } catch (RuntimeException notPinned) { /* already unpinned */ }
    }

    private void openStorageSettings() {
        try { startActivity(new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)); }
        catch (android.content.ActivityNotFoundException none) { setText(serviceStatus, "Open Android's settings → Storage to free space."); }
    }

    private void chooseSupportExport() {
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip").addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_TITLE, BuildConfig.APP_NAME + "-support-" + System.currentTimeMillis() + ".zip"), SUPPORT);
    }

    private void confirmDeploy() {
        if (kit == null) return;
        String database = databaseRevision;
        boolean moves = database != null && !database.equals(kit.serverRevision);
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Use this build?")
            .setMessage("The active profile (made from this server's template) will run the authserver, worldserver and dbimport built "
                + "on this device from server commit " + kit.shortCommit() + ". Settings and maps are not changed."
                + (moves ? "\n\nIts database is at " + database.substring(0, 8) + ". The next start updates it, after backing up your characters, and undoes the update if "
                    + "it fails. Until the new servers have run once you can go back to the version before; after that the database only goes forward."
                    : bundledServer() ? " You can go back to the bundled server at any time." : ""))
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
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (request == SUPPORT) {
            operation(new Intent(this, SessionService.class).setAction(SessionService.EXPORT).setData(uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        } else if (request == IMPORT) {
            // The ZIP says itself which kit it is.
            operation(new Intent(this, SessionService.class).setAction(SessionService.BUILD_KIT_IMPORT)
                .setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } else if (kit == null) {
            return;
        } else if (request == EXPORT) {
            operation(new Intent(this, SessionService.class).setAction(SessionService.BUILD_KIT_EXPORT)
                .putExtra(SessionService.KIT_ID, kit.kitId).setData(uri).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        }
    }

    /**
     * Revision 9: say where the ZIP comes from; offline, the person downloads it and imports it. One ZIP of build tools
     * serves every server; a version this app pins also has a kit of its own.
     */
    private void explainKit() {
        KitManifest tools = null;
        try { tools = BuildKits.pinnedToolchain(this); } catch (IOException invalid) { tools = null; }
        KitManifest own = choice != null && choice.needsKit ? choice.kit : null, offered = tools != null ? tools : own;
        if (offered == null) return;
        String link = kitLink(offered);
        StringBuilder text = new StringBuilder(BuildConfig.APP_NAME).append(" checks every file of a ZIP against the list this version pins and downloads nothing itself.");
        if (tools != null) text.append("\n\nBuild tools, one ZIP for every server (").append(BuildText.gib(tools.totalBytes)).append("), AzeRRothMulti-build-tools.zip:\n")
            .append(kitLink(tools)).append("\nWith it, any version whose source is stored here can be built.");
        if (own != null) text.append("\n\nOr the kit of ").append(own.label).append(" (").append(BuildText.gib(own.totalBytes)).append("), the artifact named azerrothmulti-build-kit-")
            .append(own.kit).append("-… (signed in to GitHub, while it is kept there):\n").append(kitLink(own));
        text.append("\n\nOpen the link in a browser, download the ZIP, then choose Import the build tools or a kit and pick it.");
        TextView body = text(text.toString(), 14, RealmLauncher.PAPER);
        body.setPadding(dp(20), dp(8), dp(20), 0);
        body.setTextIsSelectable(true);
        ScrollView holder = new ScrollView(this);
        holder.addView(body);
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Where to get the ZIP").setView(holder)
            .setPositiveButton("Open the link", (dialog, which) -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link))); }
                catch (android.content.ActivityNotFoundException none) { setText(serviceStatus, link); }
            })
            .setNegativeButton("Close", null).show();
    }

    /** The build tools have a public release of their own, which stays (azerrothmulti-release.yml); a server's kit is a file of the run that made it. */
    private static String kitLink(KitManifest kit) {
        String page = "https://github.com/Russianranger/esteria_android/", run = kit.provenanceRun();
        if (kit.toolchainOnly()) return page + "releases/tag/azerrothmulti-toolchain-" + kit.kitId.substring(0, 12);
        return page + "actions/" + (run.isEmpty() ? "workflows/azerrothmulti-build-kit.yml" : "runs/" + run);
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
        AlertDialog.Builder dialog = new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Downloads the source declares").setMessage(text.toString())
            .setPositiveButton("Close", null);
        if (kit.madeHere() && !kit.fetchable().isEmpty()) dialog.setNeutralButton("Get the missing ones…", (view, which) -> confirmDownloads());
        dialog.show();
    }

    /** Only by the person's word, with every address shown; each file counts only with the hash the source declares for it. */
    private void confirmDownloads() {
        KitManifest shown = kit;
        if (shown == null) return;
        StringBuilder links = new StringBuilder("The build tools do not carry these downloads the source declares. Most servers build without them; get them only when a build "
            + "says one is missing. Each is kept only if it has the hash the source declares.\n");
        for (String[] item : shown.fetchable()) links.append("\n• ").append(item[0]).append("\n  ").append(item[1]);
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Allow these downloads?").setMessage(links)
            .setPositiveButton("Allow download", (dialog, which) -> operation(new Intent(this, SessionService.class).setAction(SessionService.BUILD_DOWNLOADS)
                .putExtra(SessionService.KIT_ID, shown.kitId))).setNegativeButton("Not now", null).show();
    }

    private void operation(Intent intent) { startForegroundService(intent); }

    private LinearLayout card(LinearLayout page, int fill, int rim) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(Ui.plate(this, fill, rim, 2, 6));
        card.setVisibility(View.GONE);
        page.addView(card, margins(0, 8, 0, 4));
        return card;
    }

    private LinearLayout.LayoutParams margins(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return layout;
    }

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

    private TextView text(String value, int size, int color) { return Ui.text(this, value, size, color); }

    private static void setText(TextView view, CharSequence value) {
        if (view != null && !TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private int dp(int value) { return Ui.dp(this, value); }
}
