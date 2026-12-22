package io.github.russianranger.esteria;

import android.app.Activity;
import android.app.AlertDialog;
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
import io.github.russianranger.esteria.core.profile.ProfileRegistry;
import io.github.russianranger.esteria.core.profile.ServerProfile;
import io.github.russianranger.esteria.runtime.CharacterBackups;
import java.io.IOException;
import java.nio.file.Path;
import java.text.DateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Options → Backups: the active profile's backups of accounts and characters. Each card says when and
 * why it was made and which characters are in it, before anything is restored. The app makes one before
 * every server update and every restore; the owner makes, exports and imports others here.
 */
public final class BackupsActivity extends Activity {
    private static final int EXPORT = 1, IMPORT = 2;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService reader = java.util.concurrent.Executors.newSingleThreadExecutor();
    private SessionService service;
    private boolean bound, wasBusy;
    private Path root;
    private LinearLayout list;
    private TextView profileLine, summary, serviceStatus;
    private Button make, importOne;
    private ControllerNavigation navigation;
    private volatile List<CharacterBackups.Backup> backups = Collections.emptyList();
    private volatile String readError = "";
    private volatile boolean readPending;
    private long readAt;
    private String shown = "", exporting;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) { service = ((SessionService.LocalBinder) binder).service(); }
        @Override public void onServiceDisconnected(ComponentName name) { service = null; }
    };

    private final Runnable refresh = new Runnable() {
        @Override public void run() { update(); ui.postDelayed(this, 500); }
    };

    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        if (savedState != null) exporting = savedState.getString("exporting");
        try { root = getFilesDir().getCanonicalFile().toPath(); } catch (IOException unavailable) { root = null; }
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xff10161c);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(18), dp(14), dp(18), dp(14));
        scroll.addView(page);
        TextView title = Ui.text(this, "Backups", 24, RealmLauncher.GOLD);
        title.setTypeface(getResources().getFont(R.font.cinzel), Typeface.BOLD);
        page.addView(title);
        profileLine = Ui.text(this, "", 14, RealmLauncher.PAPER);
        page.addView(profileLine);
        Ui.about(this, page, "A backup holds this profile's accounts and characters, with their items, gold, quests and progress. "
            + "The world itself comes from the server and is not part of it. " + BuildConfig.APP_NAME + " makes one by itself before every "
            + "server update and before every restore, and keeps the newest of those; the ones you make or import stay until you delete "
            + "them. A backup from an older version of the same server can be restored: the server's own updater brings it forward.");
        make = button(page, "Back up now", () -> operation(new Intent(this, SessionService.class).setAction(SessionService.BACKUP_NOW)), true);
        importOne = button(page, "Import an exported backup", this::chooseImport, false);
        summary = Ui.text(this, "", 14, Ui.MUTED);
        summary.setPadding(0, dp(8), 0, dp(4));
        page.addView(summary);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        page.addView(list);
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
        ui.post(() -> make.requestFocus());
    }

    @Override protected void onSaveInstanceState(Bundle state) { super.onSaveInstanceState(state); state.putString("exporting", exporting); }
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
        SessionService session = service;
        boolean busy = session != null && session.busy();
        ServerProfile profile = session == null ? null : session.activeProfile();
        ProfileRegistry.Profile named = session == null ? null : session.activeNamedProfile();
        boolean available = session != null && !busy && root != null && !profile.isStock() && !profile.missing() && session.storageMaintenanceAvailable();
        if (session != null) {
            setText(serviceStatus, session.status());
            setText(profileLine, (named == null ? profile.label : named.name) + (profile.isStock()
                ? " · backups are for profiles made from a server recipe; the stock profile's server never changes, so its database is never updated"
                : " · accounts and characters of this profile"));
        }
        make.setEnabled(available);
        importOne.setEnabled(available);
        long now = android.os.SystemClock.elapsedRealtime();
        if ((wasBusy && !busy) || now - readAt > 4000) { readAt = now; read(); }
        wasBusy = busy;
        show(available);
    }

    /** Reads the backups' manifests off the UI thread. */
    private void read() {
        if (root == null || readPending) return;
        readPending = true;
        try {
            reader.execute(() -> {
                try { backups = new CharacterBackups(root).list(); readError = ""; }
                catch (IOException | RuntimeException unreadable) { readError = "The backups cannot be read: " + unreadable.getMessage(); }
                finally { readPending = false; }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) { readPending = false; }
    }

    private void show(boolean available) {
        List<CharacterBackups.Backup> current = backups;
        StringBuilder key = new StringBuilder(readError).append(available);
        for (CharacterBackups.Backup backup : current) key.append(backup.id);
        if (key.toString().equals(shown)) return;
        shown = key.toString();
        long bytes = 0;
        for (CharacterBackups.Backup backup : current) bytes += backup.bytes;
        setText(summary, !readError.isEmpty() ? readError : current.isEmpty() ? "No backups yet." : current.size() + (current.size() == 1 ? " backup · " : " backups · ") + size(bytes));
        list.removeAllViews();
        DateFormat when = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        for (CharacterBackups.Backup backup : current) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(10), dp(12), dp(8));
            card.setBackground(Ui.plate(this, 0x332c2a1f, backup.automatic() ? Ui.MUTED : RealmLauncher.GOLD, 1, 6));
            LinearLayout.LayoutParams margins = new LinearLayout.LayoutParams(-1, -2);
            margins.setMargins(0, dp(4), 0, dp(6));
            list.addView(card, margins);
            card.addView(Ui.text(this, when.format(new Date(backup.createdAtMillis)) + " · " + reason(backup.reason), 15, RealmLauncher.GOLD));
            card.addView(Ui.text(this, characters(backup), 14, RealmLauncher.PAPER));
            card.addView(Ui.text(this, backup.characterCount + (backup.characterCount == 1 ? " character" : " characters") + " on " + backup.accountCount
                + " accounts · server version " + backup.serverRevision.substring(0, 8) + " · " + size(backup.bytes), 13, Ui.MUTED));
            Button restore = button(card, "Restore", () -> confirmRestore(backup), false);
            restore.setEnabled(available);
            Button export = button(card, "Export", () -> chooseExport(backup), false);
            export.setEnabled(available);
            Button delete = button(card, "Delete", () -> confirmDelete(backup), false);
            delete.setEnabled(available);
        }
    }

    private static String reason(String reason) {
        switch (reason) {
            case "before-update": return "before a server update";
            case "before-restore": return "before a restore";
            case "imported": return "imported";
            default: return "made by you";
        }
    }

    /** The owner's characters by name; a server's own (seeded) ones are only counted. */
    static String characters(CharacterBackups.Backup backup) {
        StringBuilder text = new StringBuilder();
        int mine = 0, shown = 0;
        for (CharacterBackups.Person person : backup.characters) if (person.mine) mine++;
        for (CharacterBackups.Person person : backup.characters) {
            if (mine > 0 && !person.mine) continue;
            if (shown == 6) break;
            text.append(text.length() == 0 ? "" : "\n").append(person.name).append(" · level ").append(person.level).append(' ')
                .append(race(person.race)).append(' ').append(characterClass(person.characterClass)).append(" · played ").append(played(person.playedSeconds));
            shown++;
        }
        int more = (mine > 0 ? mine : backup.characters.size()) - shown;
        if (more > 0) text.append("\nand ").append(more).append(" more");
        return text.length() == 0 ? "No characters yet" : text.toString();
    }

    private static String race(int race) {
        String[] names = {null, "Human", "Orc", "Dwarf", "Night Elf", "Undead", "Tauren", "Gnome", "Troll", null, "Blood Elf", "Draenei"};
        return race > 0 && race < names.length && names[race] != null ? names[race] : "(race " + race + ")";
    }

    private static String characterClass(int number) {
        String[] names = {null, "Warrior", "Paladin", "Hunter", "Rogue", "Priest", "Death Knight", "Shaman", "Mage", "Warlock", null, "Druid"};
        return number > 0 && number < names.length && names[number] != null ? names[number] : "(class " + number + ")";
    }

    private static String played(long seconds) {
        return seconds >= 86400 ? seconds / 86400 + " d " + seconds % 86400 / 3600 + " h" : seconds >= 3600 ? seconds / 3600 + " h " + seconds % 3600 / 60 + " min" : seconds / 60 + " min";
    }

    private void confirmRestore(CharacterBackups.Backup backup) {
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Restore this backup?")
            .setMessage("The profile's accounts and characters become the ones in this backup:\n\n" + characters(backup)
                + "\n\nThe ones you have now are backed up first, so you can go back. If anything fails, everything stays as it is now.")
            .setPositiveButton("Restore", (dialog, which) -> operation(new Intent(this, SessionService.class).setAction(SessionService.BACKUP_RESTORE)
                .putExtra(SessionService.BACKUP_ID, backup.id)))
            .setNegativeButton("Cancel", null).show();
    }

    private void confirmDelete(CharacterBackups.Backup backup) {
        new AlertDialog.Builder(this, R.style.RealmDialog).setTitle("Delete this backup?")
            .setMessage("It is removed from this device. The characters in the game are not touched.")
            .setPositiveButton("Delete", (dialog, which) -> operation(new Intent(this, SessionService.class).setAction(SessionService.BACKUP_DELETE)
                .putExtra(SessionService.BACKUP_ID, backup.id)))
            .setNegativeButton("Keep it", null).show();
    }

    private void chooseExport(CharacterBackups.Backup backup) {
        exporting = backup.id;
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
            .putExtra(Intent.EXTRA_TITLE, BuildConfig.APP_NAME + "-characters-" + backup.id.substring(0, 15) + ".zip"), EXPORT);
    }

    private void chooseImport() {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"}), IMPORT);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) return;
        if (request == EXPORT && exporting != null) operation(new Intent(this, SessionService.class).setAction(SessionService.BACKUP_EXPORT)
            .putExtra(SessionService.BACKUP_ID, exporting).setData(uri).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        else if (request == IMPORT) operation(new Intent(this, SessionService.class).setAction(SessionService.BACKUP_IMPORT).setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private void operation(Intent intent) { startForegroundService(intent); }

    private Button button(LinearLayout into, String label, Runnable action, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setFocusable(true);
        button.setOnClickListener(view -> action.run());
        RealmLauncher.styleButton(button, primary, getResources().getFont(R.font.cinzel));
        into.addView(button);
        return button;
    }

    private static void setText(TextView view, String text) { if (!TextUtils.equals(view.getText(), text)) view.setText(text); }
    private static String size(long bytes) {
        if (bytes >= 1L << 20) return String.format(Locale.ROOT, "%.1f MB", bytes / (double) (1L << 20));
        return Math.max(1, bytes >> 10) + " KB";
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
