package io.github.russianranger.esteria;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.view.Display;
import java.util.function.Consumer;

/**
 * The bottom-screen build monitor's switch and its start on the second display. Recommended (on by
 * default) on a two-screen device; the person's choice is kept. It starts when a build or measurement
 * starts, or when a screen of the app opens while one runs, unless the person closed it for that build.
 */
final class BuildMonitor {
    static final String PREFERENCES = "game-display", KEY = "buildMonitor";
    /** The build the person closed the monitor for (BuildStatus.startedAt), so it is not reopened for it. */
    private static long closedFor = -1;

    private BuildMonitor() { }

    static boolean twoScreens(Activity host) { return BottomScreenHold.secondDisplay(host) != null; }

    static boolean enabled(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY, true);
    }

    static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply();
        if (!enabled) BuildMonitorActivity.finishCurrent();
    }

    /** "On (recommended)", "Off" or "No second screen". */
    static String label(Activity host) {
        if (!twoScreens(host)) return "No second screen";
        return enabled(host) ? "On (recommended)" : "Off";
    }

    /** The person closed it for this build. */
    static void closed(long build) { closedFor = build; }

    /** When the last automatic start was tried (uptime): screens refresh often, so it is retried every 10 seconds at most. */
    private static long triedAt = -1;

    /** From a screen's refresh: shows the monitor for a running build when it is wanted and not shown. */
    static void sync(Activity host, boolean building, long build, Consumer<String> log) {
        if (!building || build == closedFor || BuildMonitorActivity.visible() || !enabled(host)) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (triedAt >= 0 && now - triedAt < 10_000) return;
        triedAt = now;
        show(host, log);
    }

    /** When the monitor was last started (uptime): a loss of input focus right after it is the start's. */
    private static long shownAt = -1;

    /** True for a loss of input focus by the screen that started the monitor, caused by starting it. */
    static boolean justShown() {
        return shownAt >= 0 && android.os.SystemClock.uptimeMillis() - shownAt < BottomScreenHold.FOCUS_WINDOW_MS;
    }

    /** Starts the monitor on the second display; false on a one-screen device or when Android refuses. */
    static boolean show(Activity host, Consumer<String> log) {
        Display below = BottomScreenHold.secondDisplay(host);
        if (below == null || !enabled(host)) return false;
        try {
            host.startActivity(new Intent(host, BuildMonitorActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION),
                ActivityOptions.makeBasic().setLaunchDisplayId(below.getDisplayId()).toBundle());
            log.accept("Build monitor shown on display " + below.getDisplayId());
            shownAt = android.os.SystemClock.uptimeMillis();
            // The monitor takes no focus; give input back to this screen if starting it moved the top display.
            host.getWindow().getDecorView().postDelayed(() -> {
                if (!host.isFinishing() && !host.isDestroyed() && (BottomScreenHold.lostInput(host) || !host.hasWindowFocus()))
                    BottomScreenHold.refocus(host, log);
            }, 700);
            return true;
        } catch (RuntimeException refused) {
            log.accept("Build monitor not shown: " + refused.getClass().getSimpleName());
            return false;
        }
    }
}
