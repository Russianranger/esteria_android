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
 * from. It lists what the store holds (the server family recognised in each archive, the commit
 * GitHub wrote into it, its size and where it came from), imports a source archive (ZIP or tar.gz)
 * untouched and named by its SHA-256, and checks every stored source against its hash. Getting a
 * source from GitHub at an exact commit comes next.
 */
public final class SourcesActivity extends Activity {
    private static final int IMPORT = 1;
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
        summary = Ui.text(this, "", 15, RealmLauncher.PAPER);
        summary.setPadding(0, dp(10), 0, dp(4));
        page.addView(summary);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        page.addView(list);
        importSource = button(page, "Import a source archive (ZIP or tar.gz)", this::chooseArchive, true);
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
        ui.post(() -> importSource.requestFocus());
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
                    List<SourceVault.Entry> read = new ArrayList<>(new SourceVault(root.resolve("vault")).entries());
                    read.sort((a, b) -> Long.compare(b.addedAt, a.addedAt));
                    entries = read; readError = "";
                } catch (IOException | RuntimeException unreadable) {
                    readError = "The source store cannot be read: " + unreadable.getMessage();
                } finally { readPending = false; }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) { readPending = false; }
    }

    private void show() {
        List<SourceVault.Entry> current = entries;
        StringBuilder key = new StringBuilder(readError);
        for (SourceVault.Entry entry : current) key.append(entry.sha256).append(entry.origins.size());
        if (key.toString().equals(shown)) return;
        shown = key.toString();
        list.removeAllViews();
        long bytes = 0;
        for (SourceVault.Entry entry : current) bytes += entry.bytes;
        setText(summary, !readError.isEmpty() ? readError : current.isEmpty() ? "No sources stored yet."
            : current.size() + (current.size() == 1 ? " source · " : " sources · ") + size(bytes));
        DateFormat when = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        for (SourceVault.Entry entry : current) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(8), dp(12), dp(8));
            card.setBackground(Ui.plate(this, 0xf21c252e, entry.family.isEmpty() ? Ui.MUTED : RealmLauncher.GOLD, 1, 6));
            card.addView(Ui.text(this, familyLabel(entry.family) + (entry.commit.isEmpty() ? " · commit not recorded"
                : " · commit " + entry.commit.substring(0, 12)), 15, entry.family.isEmpty() ? RealmLauncher.PAPER : RealmLauncher.GOLD));
            card.addView(Ui.text(this, size(entry.bytes) + " · stored " + when.format(new Date(entry.addedAt)) + " · SHA-256 "
                + entry.sha256.substring(0, 16) + "…", 13, Ui.MUTED));
            for (SourceVault.Origin origin : entry.origins) card.addView(Ui.text(this, "From " + origin(origin), 13, RealmLauncher.PAPER));
            if (entry.family.isEmpty())
                card.addView(Ui.text(this, "Not a server this app recognises: it is kept, but nothing builds it.", 13, Ui.MUTED));
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
            layout.setMargins(0, dp(6), 0, 0);
            list.addView(card, layout);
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
