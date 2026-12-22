package io.github.russianranger.esteria;

import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import io.github.russianranger.esteria.core.serverbuild.BuildJournal;
import io.github.russianranger.esteria.core.serverbuild.BuildText;
import io.github.russianranger.esteria.core.serverbuild.WorkerGovernor;
import io.github.russianranger.esteria.serverbuild.BuildStatus;
import io.github.russianranger.esteria.serverbuild.ServerBuild;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Locale;

/**
 * The bottom-screen build monitor: while a server build or worker measurement runs, the second display
 * (the Thor's bottom screen) shows its step, progress and time left, workers, memory, processes,
 * storage, battery, temperature and latest output. It covers Android's launcher there, so a stray tap
 * cannot start another app and that launcher is not reloaded under memory pressure. It never takes
 * input focus (the controller stays on the top screen); stopping the build or closing the monitor needs
 * a hold; it dims after ten minutes and drifts a few pixels to protect the screen. After the build it
 * shows the result until closed.
 */
public final class BuildMonitorActivity extends Activity {
    private static WeakReference<BuildMonitorActivity> current = new WeakReference<>(null);
    private static volatile boolean visible;
    private static final long DIM_AFTER_MS = 10 * 60_000L, DRIFT_EVERY_MS = 60_000L;
    private static final String[] CHIPS = {"Prepare", "Configure", "Compile", "Install", "Check"};
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout content;
    private TextView title, chips, step, counts, workers, memory, system, notice, output, result;
    private ProgressBar bar;
    private Button stop, close;
    private View shade;
    private long touchedAt, slowReadAt, driftAt, build = -1;
    private int drift;
    private String systemLine = "";
    private boolean dimmed;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            update();
            handler.postDelayed(this, 1000);
        }
    };

    static boolean visible() {
        BuildMonitorActivity activity = current.get();
        return visible && activity != null && !activity.isFinishing();
    }

    static void finishCurrent() {
        BuildMonitorActivity activity = current.get();
        if (activity != null && !activity.isFinishing()) activity.finish();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        current = new WeakReference<>(this);
        Typeface display = getResources().getFont(R.font.cinzel);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(8, 10, 14));
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        root.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        title = Ui.text(this, BuildConfig.APP_NAME + " · server build", 18, RealmLauncher.GOLD);
        title.setTypeface(display, Typeface.BOLD);
        content.addView(title);
        chips = Ui.text(this, "", 13, Ui.MUTED);
        content.addView(chips);
        step = Ui.text(this, "", 16, RealmLauncher.PAPER);
        step.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
        content.addView(step);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        content.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 14)));
        counts = Ui.text(this, "", 14, RealmLauncher.PAPER);
        content.addView(counts);
        workers = Ui.text(this, "", 14, RealmLauncher.GOLD);
        workers.setPadding(0, Ui.dp(this, 4), 0, 0);
        content.addView(workers);
        memory = Ui.text(this, "", 13, Ui.MUTED);
        content.addView(memory);
        system = Ui.text(this, "", 13, Ui.MUTED);
        content.addView(system);
        notice = Ui.text(this, "", 13, Ui.WARN);
        content.addView(notice);
        result = Ui.text(this, "", 20, Ui.OK);
        result.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        content.addView(result);
        output = Ui.text(this, "", 11, 0xffb5c2b8);
        output.setTypeface(Typeface.MONOSPACE);
        output.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        content.addView(output, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        stop = Ui.hold(this, "Hold to stop the build", 2000, () ->
            startService(new Intent(this, SessionService.class).setAction(SessionService.CANCEL)));
        close = Ui.hold(this, "Hold to close", 1500, () -> { BuildMonitor.closed(build); finish(); });
        for (Button button : new Button[]{stop, close}) {
            RealmLauncher.styleButton(button, false, display);
            LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            half.setMargins(Ui.dp(this, 3), 0, Ui.dp(this, 3), 0);
            buttons.addView(button, half);
        }
        content.addView(buttons);
        // Dimmed: a tap only wakes the screen (it never reaches a button).
        shade = new View(this);
        shade.setBackgroundColor(0xcc000000);
        shade.setVisibility(View.GONE);
        shade.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_UP) wake();
            return true;
        });
        root.addView(shade, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        touchedAt = driftAt = SystemClock.uptimeMillis();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (!dimmed) touchedAt = SystemClock.uptimeMillis();
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onStart() { super.onStart(); visible = true; }
    @Override protected void onStop() { if (current.get() == this) visible = false; super.onStop(); }
    @Override protected void onResume() { super.onResume(); handler.post(refresh); }
    @Override protected void onPause() { handler.removeCallbacks(refresh); super.onPause(); }
    @Override protected void onDestroy() {
        handler.removeCallbacks(refresh);
        if (current.get() == this) { current = new WeakReference<>(null); visible = false; }
        super.onDestroy();
    }

    /** Back does nothing here: the monitor closes only with its hold, so a stray press cannot drop it. */
    @Override public void onBackPressed() { }

    private void update() {
        BuildStatus status = BuildStatus.CURRENT;
        boolean active = status.active;
        if (active) build = status.startedAt;
        long now = SystemClock.uptimeMillis();
        // Keep the screen on only while something runs; after it, the device sleeps normally.
        if (active != ((getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)) {
            if (active) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        set(title, BuildConfig.APP_NAME + " · " + (status.label.isEmpty() ? "server build" : status.label));
        int index = -1;
        for (BuildJournal.Step item : BuildJournal.Step.values()) if (item.label.equals(status.step)) index = item.ordinal();
        StringBuilder line = new StringBuilder();
        if (index >= 0) for (int i = 0; i < CHIPS.length; i++)
            line.append(i == 0 ? "" : "  ").append(i < index ? "✓ " : i == index ? "● " : "○ ").append(CHIPS[i]);
        set(chips, line.toString());
        chips.setVisibility(active && index >= 0 ? View.VISIBLE : View.GONE);
        if (active) {
            int percent = status.percent();
            set(step, status.step + (percent >= 0 ? " · " + percent + "%" : ""));
            bar.setIndeterminate(status.total <= 0);
            if (status.total > 0) bar.setProgress((int) Math.min(1000, status.finished * 1000 / Math.max(1, status.total)));
            String eta = status.etaText();
            set(counts, (status.total > 0 ? String.format(Locale.ROOT, "%,d of %,d", status.finished, status.total) : "Working…")
                + (eta.isEmpty() ? "" : " · " + eta) + (status.elapsedMillis > 0 ? " · " + BuildText.duration(status.elapsedMillis) + " so far" : ""));
            set(workers, status.workers.isEmpty() ? "" : status.workers + (status.running > 0 ? " · " + status.running + " running" : ""));
            set(memory, (status.availableBytes > 0 ? "Memory " + BuildText.gib(status.availableBytes) + " free · build jobs "
                + BuildText.gib(status.buildBytes) : "") + (status.requeues > 0 ? " · requeued " + status.requeues : "")
                + (status.processes > 0 ? String.format(Locale.ROOT, "\nProcesses %d of Android's %d", status.processes, WorkerGovernor.PROCESS_LIMIT) : ""));
            set(notice, (status.notice + (status.notice.isEmpty() || status.storage.isEmpty() ? "" : "\n") + status.storage).trim());
            set(result, "");
        } else {
            set(step, status.outcome.isEmpty() ? "No build is running." : "");
            set(counts, ""); set(workers, ""); set(memory, ""); set(notice, "");
            bar.setIndeterminate(false);
            bar.setVisibility(View.GONE);
            result.setTextColor(status.succeeded ? Ui.OK : Ui.WARN);
            set(result, status.outcome.isEmpty() ? "" : (status.succeeded ? "✓ " : "✗ ") + status.outcome);
        }
        if (active) bar.setVisibility(View.VISIBLE);
        stop.setVisibility(active ? View.VISIBLE : View.GONE);
        List<String> lines = status.recentLines();
        set(output, TextUtils.join("\n", lines.subList(Math.max(0, lines.size() - 8), lines.size())));
        if (now - slowReadAt > 10_000) { slowReadAt = now; systemLine = readSystem(); }
        set(system, systemLine);
        if (!dimmed && now - touchedAt > DIM_AFTER_MS) dim();
        if (now - driftAt > DRIFT_EVERY_MS) {
            driftAt = now;
            drift = (drift + 1) % 4;
            int step = Ui.dp(this, 3);
            content.setTranslationX((drift == 1 || drift == 2) ? step : 0);
            content.setTranslationY((drift >= 2) ? step : 0);
        }
    }

    /** Storage, battery (charging or not) and the device's thermal state. */
    private String readSystem() {
        StringBuilder text = new StringBuilder("Storage ").append(BuildText.gib(ServerBuild.freeStorage(getFilesDir().toPath()))).append(" free");
        Intent battery = Ui.battery(this);
        if (battery != null) {
            int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            boolean plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            if (level >= 0 && scale > 0) text.append(" · Battery ").append(level * 100 / scale).append('%').append(plugged ? " charging" : " not charging");
        }
        String heat = thermal(this);
        if (!heat.isEmpty()) text.append(" · ").append(heat);
        return text.toString();
    }

    /** "Temperature normal", "Device warm", … from Android's thermal status, or "" before Android 10. */
    static String thermal(android.content.Context context) {
        if (Build.VERSION.SDK_INT < 29) return "";
        PowerManager power = context.getSystemService(PowerManager.class);
        if (power == null) return "";
        switch (power.getCurrentThermalStatus()) {
            case PowerManager.THERMAL_STATUS_NONE: return "Temperature normal";
            case PowerManager.THERMAL_STATUS_LIGHT: return "Device slightly warm";
            case PowerManager.THERMAL_STATUS_MODERATE: return "Device warm";
            case PowerManager.THERMAL_STATUS_SEVERE: return "Device hot";
            default: return "Device very hot";
        }
    }

    private void dim() {
        dimmed = true;
        shade.setVisibility(View.VISIBLE);
        WindowManager.LayoutParams layout = getWindow().getAttributes();
        layout.screenBrightness = 0.05f;
        getWindow().setAttributes(layout);
    }

    private void wake() {
        dimmed = false;
        touchedAt = SystemClock.uptimeMillis();
        shade.setVisibility(View.GONE);
        WindowManager.LayoutParams layout = getWindow().getAttributes();
        layout.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(layout);
    }

    private static void set(TextView view, CharSequence value) {
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
        view.setVisibility(value == null || value.length() == 0 ? View.GONE : View.VISIBLE);
    }
}
