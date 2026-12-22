package io.github.russianranger.esteria;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.russianranger.esteria.core.source.GitHubSource;
import io.github.russianranger.esteria.core.source.SourcePlan;
import io.github.russianranger.esteria.core.source.SourceSet;
import io.github.russianranger.esteria.core.source.SourceVault;
import java.io.IOException;
import java.nio.file.Path;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Options → Server sources (AzeRRothMulti Phase 3): the source store every server build will start
 * from. It gets a source from GitHub at an exact commit (a branch or tag is only looked up; every
 * link is shown first, with "Allow download" or "Offline only"), imports a source archive (ZIP or
 * tar.gz) untouched and named by its SHA-256, lists complete sources, sources waiting for archives
 * and every stored archive, and checks every stored archive against its hash.
 */
public final class SourcesActivity extends Activity {
    private static final int IMPORT = 1;
    /** Opens with this repository and commit already chosen (a recipe's own source); the lookup is still confirmed first. */
    static final String REPOSITORY = "repository", COMMIT = "commit";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService reader = java.util.concurrent.Executors.newSingleThreadExecutor();
    private SessionService service;
    private boolean bound;
    private Path root;
    private Typeface display;
    private LinearLayout list;
    private TextView summary, serviceStatus;
    private Button importSource, check;
    private ControllerNavigation navigation;
    private volatile List<SourceVault.Entry> entries = Collections.emptyList();
    private volatile List<SourceSet> sets = Collections.emptyList();
    private volatile List<SourcePlan> plans = Collections.emptyList();
    private volatile java.util.Map<String, List<SourcePlan.Part>> missing = Collections.emptyMap();
    private LinearLayout setList, planList;
    private TextView setsHeading, plansHeading, objectsHeading;
    private Button fromGitHub;
    /** The GitHub lookup in progress (off the UI thread); cancelled by its dialog. */
    private volatile boolean lookupCancelled;
    private volatile String readError = "";
    private volatile boolean readPending;
    private boolean wasBusy;
    private long readAt;
    private String shown = "";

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
        TextView title = Ui.text(this, "Server sources", 24, RealmLauncher.GOLD);
        title.setTypeface(display, Typeface.BOLD);
        page.addView(title);
        page.addView(Ui.text(this, "Server source archives, stored untouched. Server builds will start from these.", 14, RealmLauncher.PAPER));
        Ui.about(this, page, "Each archive is kept exactly as it came, named by its SHA-256, once for all profiles. "
            + BuildConfig.APP_NAME + " looks at the names inside it (it unpacks and runs nothing) to recognise the server family "
            + "(AzerothCore, TrinityCore or CMaNGOS) and reads the commit GitHub writes into its archives, so an archive "
            + "downloaded from GitHub is tied to its exact commit. A source it does not recognise is kept, but nothing can build "
            + "it until a recipe for its family exists. Imports keep only the file's name, never where it was on the device. "
            + "Getting a source straight from GitHub at an exact commit comes next; building from these sources follows.");
        fromGitHub = button(page, "Get a source from GitHub", this::askGitHub, true);
        importSource = button(page, "Import a source archive (ZIP or tar.gz)", this::chooseArchive, false);
        setsHeading = heading(page, "Ready to build");
        setList = column(page);
        plansHeading = heading(page, "Waiting for archives");
        planList = column(page);
        objectsHeading = heading(page, "Stored archives");
        summary = Ui.text(this, "", 15, RealmLauncher.PAPER);
        summary.setPadding(0, 0, 0, dp(4));
        page.addView(summary);
        list = column(page);
        check = button(page, "Check the stored sources", () -> operation(new Intent(this, SessionService.class)
            .setAction(SessionService.SOURCE_VERIFY)), false);
        Ui.about(this, page, "Checking reads every stored archive again and compares it with its SHA-256; a source that changed is "
            + "named, and nothing builds from it.");
        serviceStatus = Ui.text(this, "", 13, Ui.MUTED);
        serviceStatus.setPadding(0, dp(10), 0, 0);
        page.addView(serviceStatus);
        button(page, "Done", this::finish, false);
        setContentView(scroll);
        navigation = new ControllerNavigation(this, page, new ControllerNavigation.Sections() {
            @Override public void previous() { scroll.pageScroll(View.FOCUS_UP); }
            @Override public void next() { scroll.pageScroll(View.FOCUS_DOWN); }
        }, this::onBackPressed);
        bound = bindService(new Intent(this, SessionService.class), connection, Context.BIND_AUTO_CREATE);
        ui.post(() -> fromGitHub.requestFocus());
        String wanted = savedState == null ? getIntent().getStringExtra(REPOSITORY) : null, commit = getIntent().getStringExtra(COMMIT);
        if (wanted != null && commit != null) ui.post(() -> {
            try { confirmLookup(GitHubSource.repo(wanted), commit); }
            catch (IOException invalid) { message("Not a GitHub source", invalid.getMessage()); }
        });
    }

    @Override protected void onResume() { super.onResume(); readAt = 0; ui.post(refresh); }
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
        if (bound != null) setText(serviceStatus, bound.status());
        importSource.setEnabled(bound != null && !busy && root != null);
        fromGitHub.setEnabled(bound != null && !busy && root != null);
        check.setEnabled(bound != null && !busy && !entries.isEmpty());
        // The store is read again when an operation ends, and every few seconds.
        long now = android.os.SystemClock.elapsedRealtime();
        if ((wasBusy && !busy) || now - readAt > 4000) { readAt = now; read(); }
        wasBusy = busy;
        show();
    }

    /** Reads the store's index off the UI thread (it is small, but the screen never waits for storage). */
    private void read() {
        if (root == null || readPending) return;
        readPending = true;
        try {
            reader.execute(() -> {
                try {
                    SourceVault vault = new SourceVault(root.resolve("vault"));
                    List<SourceVault.Entry> read = new ArrayList<>(vault.entries());
                    read.sort((a, b) -> Long.compare(b.addedAt, a.addedAt));
                    List<SourcePlan> waiting = vault.plans();
                    java.util.Map<String, List<SourcePlan.Part>> needs = new java.util.HashMap<>();
                    for (SourcePlan plan : waiting) needs.put(plan.fileName(), vault.missing(plan));
                    sets = vault.sets(); plans = waiting; missing = needs;
                    entries = read; readError = "";
                } catch (IOException | RuntimeException unreadable) {
                    readError = "The source store cannot be read: " + unreadable.getMessage();
                } finally { readPending = false; }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) { readPending = false; }
    }

    private void show() {
        List<SourceVault.Entry> current = entries;
        List<SourceSet> complete = sets;
        List<SourcePlan> waiting = plans;
        java.util.Map<String, List<SourcePlan.Part>> needs = missing;
        StringBuilder key = new StringBuilder(readError);
        for (SourceVault.Entry entry : current) key.append(entry.sha256).append(entry.origins.size());
        for (SourceSet set : complete) key.append(set.fileName());
        for (SourcePlan plan : waiting) key.append(plan.fileName()).append(needs.containsKey(plan.fileName()) ? needs.get(plan.fileName()).size() : -1);
        if (key.toString().equals(shown)) return;
        shown = key.toString();
        showSets(complete, current);
        showPlans(waiting, needs);
        list.removeAllViews();
        long bytes = 0;
        for (SourceVault.Entry entry : current) bytes += entry.bytes;
        objectsHeading.setVisibility(current.isEmpty() ? View.GONE : View.VISIBLE);
        setText(summary, !readError.isEmpty() ? readError : current.isEmpty() ? "No sources stored yet."
            : current.size() + (current.size() == 1 ? " archive · " : " archives · ") + size(bytes));
        DateFormat when = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        for (SourceVault.Entry entry : current) {
            LinearLayout card = card(list, entry.family.isEmpty() ? Ui.MUTED : RealmLauncher.GOLD);
            card.addView(Ui.text(this, familyLabel(entry.family) + (entry.commit.isEmpty() ? " · commit not recorded"
                : " · commit " + entry.commit.substring(0, 12)), 15, entry.family.isEmpty() ? RealmLauncher.PAPER : RealmLauncher.GOLD));
            card.addView(Ui.text(this, size(entry.bytes) + " · stored " + when.format(new Date(entry.addedAt)) + " · SHA-256 "
                + entry.sha256.substring(0, 16) + "…", 13, Ui.MUTED));
            for (SourceVault.Origin origin : entry.origins) card.addView(Ui.text(this, "From " + origin(origin), 13, RealmLauncher.PAPER));
            if (entry.family.isEmpty())
                card.addView(Ui.text(this, "Not a server this app recognises: it is kept, but nothing builds it.", 13, Ui.MUTED));
        }
    }

    private void showSets(List<SourceSet> complete, List<SourceVault.Entry> stored) {
        setList.removeAllViews();
        setsHeading.setVisibility(complete.isEmpty() ? View.GONE : View.VISIBLE);
        DateFormat when = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        for (SourceSet set : complete) {
            String family = "";
            for (SourceVault.Entry entry : stored) if (entry.sha256.equals(set.object)) family = entry.family;
            LinearLayout card = card(setList, family.isEmpty() ? Ui.MUTED : RealmLauncher.GOLD);
            card.addView(Ui.text(this, set.label(), 15, RealmLauncher.GOLD));
            card.addView(Ui.text(this, familyLabel(family) + " · " + (set.parts.isEmpty() ? "no submodules"
                : set.parts.size() + (set.parts.size() == 1 ? " submodule" : " submodules")) + " · complete " + when.format(new Date(set.createdAt)),
                13, Ui.MUTED));
            for (SourceSet.Part part : set.parts)
                card.addView(Ui.text(this, part.path + ": " + part.repo.replace("https://github.com/", "") + " at " + part.commit.substring(0, 12),
                    13, RealmLauncher.PAPER));
            if (family.isEmpty()) card.addView(Ui.text(this, "Not a server this app recognises: nothing builds it.", 13, Ui.MUTED));
        }
    }

    private void showPlans(List<SourcePlan> waiting, java.util.Map<String, List<SourcePlan.Part>> needs) {
        planList.removeAllViews();
        plansHeading.setVisibility(waiting.isEmpty() ? View.GONE : View.VISIBLE);
        for (SourcePlan plan : waiting) {
            LinearLayout card = card(planList, Ui.WARN);
            card.addView(Ui.text(this, plan.label() + (plan.resolvedFrom.isEmpty() ? "" : " (" + plan.resolvedFrom + " when looked up)"), 15, RealmLauncher.GOLD));
            List<SourcePlan.Part> still = needs.get(plan.fileName());
            StringBuilder links = new StringBuilder();
            try { for (SourcePlan.Part part : still == null ? plan.parts() : still) links.append(links.length() == 0 ? "" : "\n").append(part.archiveUrl()); }
            catch (IOException invalid) { links.append(invalid.getMessage()); }
            card.addView(Ui.text(this, (still == null ? "Needs" : "Still needs " + still.size() + " of " + (plan.submodules.size() + 1))
                + " archive" + (still != null && still.size() == 1 ? "" : "s") + ". Download them anywhere, then import each here; an archive "
                + "counts only if it records the commit this source expects.", 13, RealmLauncher.PAPER));
            TextView urls = Ui.text(this, links.toString(), 13, RealmLauncher.PAPER);
            urls.setTextIsSelectable(true);
            card.addView(urls);
            String copied = links.toString();
            Button copy = button(card, "Copy these links", () -> copyLinks(copied), false);
            copy.setEnabled(true);
            button(card, "Download them now", () -> confirmDownload(plan, false), false);
            button(card, "Forget this source", () -> operation(new Intent(this, SessionService.class)
                .setAction(SessionService.SOURCE_PLAN_REMOVE).putExtra(SessionService.SOURCE_PLAN, plan.json())), false);
        }
    }

    static String familyLabel(String family) {
        switch (family) {
            case "azerothcore": return "AzerothCore";
            case "trinitycore": return "TrinityCore";
            case "cmangos": return "CMaNGOS";
            default: return "Unrecognised source";
        }
    }

    private static String origin(SourceVault.Origin origin) {
        switch (origin.kind) {
            case "github": return origin.repo.replace("https://github.com/", "GitHub ") + " at " + origin.commit.substring(0, 12)
                + (origin.path.isEmpty() ? "" : " (submodule " + origin.path + ")");
            case "download": return origin.url;
            default: return "an imported file: " + origin.fileName;
        }
    }

    private static String size(long bytes) {
        if (bytes >= 1L << 30) return String.format(Locale.ROOT, "%.1f GB", bytes / (double) (1L << 30));
        if (bytes >= 1L << 20) return String.format(Locale.ROOT, "%.1f MB", bytes / (double) (1L << 20));
        return Math.max(1, bytes >> 10) + " KB";
    }

    // GitHub: what the person means, then every link, then their choice (revision 9).

    private void askGitHub() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(8), dp(18), 0);
        android.widget.EditText repository = field("Repository: owner/name or its github.com address");
        android.widget.EditText ref = field("Commit (40 characters), or a branch or tag to look up");
        form.addView(repository);
        form.addView(ref);
        form.addView(Ui.text(this, "Only an exact commit selects a source. A branch or tag is looked up once and its commit shown for you "
            + "to confirm; that commit is what is recorded.", 12, RealmLauncher.PAPER));
        new android.app.AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Get a source from GitHub").setView(form)
            .setPositiveButton("Next", (dialog, which) -> {
                try {
                    GitHubSource.Repo repo = GitHubSource.repo(repository.getText().toString());
                    String given = ref.getText().toString().trim();
                    if (!GitHubSource.isCommit(given)) GitHubSource.refName(given);
                    confirmLookup(repo, given);
                } catch (IOException invalid) { message("Not a GitHub source", invalid.getMessage()); }
            }).setNegativeButton("Cancel", null).show();
    }

    /** First choice: the small reads that find the commit and the submodules. Nothing is stored by them. */
    private void confirmLookup(GitHubSource.Repo repo, String ref) {
        StringBuilder links = new StringBuilder();
        try {
            boolean commit = GitHubSource.isCommit(ref);
            if (!commit) links.append("• ").append(GitHubSource.resolveUrl(repo, ref)).append("\n   (which commit ").append(ref).append(" is now)\n");
            links.append("• ").append(commit ? GitHubSource.gitmodulesUrl(repo, ref) : GitHubSource.RAW + "/" + repo.label() + "/<that commit>/.gitmodules")
                .append("\n   (its submodules, if any)\n");
            links.append("• ").append(GitHubSource.API).append("/repos/").append(repo.label()).append("/contents/<path>?ref=<commit>\n   (once for each submodule: the commit it records)");
        } catch (IOException invalid) { message("Not a GitHub source", invalid.getMessage()); return; }
        TextView body = Ui.text(this, "To find exactly what " + repo.label() + " needs, " + BuildConfig.APP_NAME + " first reads these from GitHub "
            + "(small files; nothing is stored yet):\n\n" + links + "\n\nThen it shows every archive it would download, and you choose again.",
            14, RealmLauncher.PAPER);
        body.setPadding(dp(18), dp(8), dp(18), 0);
        body.setTextIsSelectable(true);
        new android.app.AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Look up " + repo.label() + "?").setView(scrolled(body))
            .setPositiveButton("Allow lookup", (dialog, which) -> lookUp(repo, ref))
            .setNeutralButton("Offline only", (dialog, which) -> offlineWithoutLookup(repo, ref))
            .setNegativeButton("Cancel", null).show();
    }

    private void lookUp(GitHubSource.Repo repo, String ref) {
        lookupCancelled = false;
        TextView progress = Ui.text(this, "Reading from GitHub…", 14, RealmLauncher.PAPER);
        progress.setPadding(dp(18), dp(12), dp(18), dp(6));
        android.app.AlertDialog waiting = new android.app.AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Looking up " + repo.label())
            .setView(progress).setCancelable(false).setNegativeButton("Stop", (dialog, which) -> lookupCancelled = true).show();
        try {
            reader.execute(() -> {
                try {
                    SourcePlan plan = SourceDownloads.lookUp(repo, ref, url -> ui.post(() -> progress.setText("Reading " + url)),
                        () -> lookupCancelled);
                    ui.post(() -> { dismiss(waiting); if (!lookupCancelled && !isFinishing()) confirmDownload(plan, true); });
                } catch (IOException | RuntimeException failed) {
                    ui.post(() -> {
                        dismiss(waiting);
                        if (!lookupCancelled && !isFinishing()) message("The lookup stopped", failed.getMessage());
                    });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) { dismiss(waiting); }
    }

    private static void dismiss(android.app.Dialog dialog) {
        try { dialog.dismiss(); } catch (RuntimeException gone) { /* The screen closed meanwhile. */ }
    }

    /** Second choice: every archive link. Allow download, or Offline only (the plan waits for imported archives). */
    private void confirmDownload(SourcePlan plan, boolean fresh) {
        StringBuilder text = new StringBuilder();
        if (!plan.resolvedFrom.isEmpty())
            text.append(plan.resolvedFrom).append(" was commit ").append(plan.commit).append(" when looked up. That commit is what will be "
                + "recorded; ").append(plan.resolvedFrom).append(" itself never selects a source.\n\n");
        text.append(plan.submodules.isEmpty() ? "No submodules. " : plan.submodules.size() + (plan.submodules.size() == 1 ? " submodule. " : " submodules. "))
            .append("These archives would be downloaded (github.com hands them out from codeload.github.com):\n");
        try { for (String url : plan.archiveUrls()) text.append("\n• ").append(url); }
        catch (IOException invalid) { message("The plan is invalid", invalid.getMessage()); return; }
        text.append("\n\nEach is stored untouched and kept only if it records the commit listed. Builds never download anything.");
        TextView body = Ui.text(this, text.toString(), 14, RealmLauncher.PAPER);
        body.setPadding(dp(18), dp(8), dp(18), 0);
        body.setTextIsSelectable(true);
        new android.app.AlertDialog.Builder(this, R.style.RealmDialog).setTitle(plan.label()).setView(scrolled(body))
            .setPositiveButton("Allow download", (dialog, which) -> operation(new Intent(this, SessionService.class)
                .setAction(SessionService.SOURCE_GITHUB).putExtra(SessionService.SOURCE_PLAN, plan.json())))
            .setNeutralButton("Offline only", (dialog, which) -> {
                if (fresh) operation(new Intent(this, SessionService.class).setAction(SessionService.SOURCE_PLAN_SAVE)
                    .putExtra(SessionService.SOURCE_PLAN, plan.json()));
                message("Offline only", "Download these archives on any device, then import each one here with Import a source archive. "
                    + "They are listed under Waiting for archives until every one has arrived; each counts only if it records the commit "
                    + "this source expects.");
            })
            .setNegativeButton("Cancel", null).show();
    }

    /** Offline only before any lookup: with a commit, its archive link; a branch or tag needs its commit first. */
    private void offlineWithoutLookup(GitHubSource.Repo repo, String ref) {
        if (!GitHubSource.isCommit(ref)) {
            message("Offline only", "Offline, " + BuildConfig.APP_NAME + " cannot find which commit " + ref + " is. Open " + repo.url()
                + "/commits/" + ref + " anywhere, then enter the commit's full 40-character id here.");
            return;
        }
        try {
            SourcePlan plan = new SourcePlan(repo.url(), GitHubSource.commit(ref), "", System.currentTimeMillis(), Collections.emptyList());
            operation(new Intent(this, SessionService.class).setAction(SessionService.SOURCE_PLAN_SAVE).putExtra(SessionService.SOURCE_PLAN, plan.json()));
            message("Offline only", "Download " + plan.archiveUrls().get(0) + " on any device, then import it here. If the source has "
                + "submodules (its .gitmodules file lists them), look it up once online, or import an archive of the whole source.");
        } catch (IOException invalid) { message("Not a GitHub source", invalid.getMessage()); }
    }

    private void copyLinks(String links) {
        android.content.ClipboardManager clipboard = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Source links", links));
        setText(serviceStatus, "Links copied.");
    }

    private void message(String title, String text) {
        TextView body = Ui.text(this, text == null ? "" : text, 14, RealmLauncher.PAPER);
        body.setPadding(dp(18), dp(8), dp(18), 0);
        body.setTextIsSelectable(true);
        new android.app.AlertDialog.Builder(this, R.style.RealmDialog).setTitle(title).setView(scrolled(body)).setPositiveButton("OK", null).show();
    }

    private ScrollView scrolled(View content) {
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        return scroll;
    }

    private android.widget.EditText field(String hint) {
        android.widget.EditText field = new android.widget.EditText(this);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(300)});
        return field;
    }

    private TextView heading(LinearLayout page, String label) {
        TextView view = Ui.text(this, label, 16, RealmLauncher.GOLD);
        view.setPadding(0, dp(14), 0, dp(2));
        view.setVisibility(View.GONE);
        page.addView(view);
        return view;
    }

    private LinearLayout column(LinearLayout page) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        page.addView(column);
        return column;
    }

    private LinearLayout card(LinearLayout parent, int rim) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(8), dp(12), dp(8));
        card.setBackground(Ui.plate(this, 0xf21c252e, rim, 1, 6));
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.setMargins(0, dp(6), 0, 0);
        parent.addView(card, layout);
        return card;
    }

    private void chooseArchive() {
        // Every file is offered: providers label .tar.gz and ZIP files inconsistently, and the store refuses anything else.
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try { startActivityForResult(pick, IMPORT); }
        catch (android.content.ActivityNotFoundException missing) { setText(serviceStatus, "No file picker is available on this device."); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != IMPORT || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        operation(new Intent(this, SessionService.class).setAction(SessionService.SOURCE_IMPORT).setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private void operation(Intent intent) { startForegroundService(intent); }

    private Button button(LinearLayout layout, String label, Runnable action, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setFocusable(true);
        button.setOnClickListener(view -> action.run());
        RealmLauncher.styleButton(button, primary, display);
        layout.addView(button);
        return button;
    }

    private static void setText(TextView view, CharSequence value) {
        if (view != null && !TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private int dp(int value) { return Ui.dp(this, value); }
}
