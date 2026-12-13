package io.github.russianranger.esteria;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.SystemClock;
import android.view.Display;
import java.util.function.Consumer;

/**
 * Starts {@link BottomScreenActivity} on the second display once per game session, while the player has
 * not turned it off in Options, and ends it when the session ends. A player who gives the screen back keeps
 * it given back until the gear menu's "Show the bottom screen" ({@link #reopen}), which also shows it for a
 * session that started with it left to Android.
 */
final class BottomScreenHold {
    /** What the second display shows during a session (Options → Bottom screen in game). */
    enum Mode {
        /** The Esteria profile's companion (map, bags, quests from the game); the panel for the stock profile. */
        COMPANION("Companion"),
        /** The launcher's plain panel. */
        PANEL(BuildConfig.APP_NAME + " panel"),
        /** Nothing: Android keeps the screen. */
        ANDROID("Left to Android");
        final String label;
        Mode(String label) { this.label = label; }
        Mode next() { return values()[(ordinal() + 1) % values().length]; }
    }

    static final String PREFERENCE = "holdBottomScreen", COMPANION_PREFERENCE = "bottomScreenCompanion";
    /** The session a panel was started for, and the one the player gave the screen back for. */
    private static Object heldFor, releasedFor;
    /** When the panel was last started (uptime): a focus loss right after it is the launch's, not the player's. */
    private static long heldAtMs = -1;
    static final long FOCUS_WINDOW_MS = 3000;

    private BottomScreenHold() { }

    static boolean enabled(Context context) {
        return context.getSharedPreferences("game-display", Context.MODE_PRIVATE).getBoolean(PREFERENCE, true);
    }

    static Mode mode(Context context) {
        if (!enabled(context)) return Mode.ANDROID;
        return context.getSharedPreferences("game-display", Context.MODE_PRIVATE).getBoolean(COMPANION_PREFERENCE, true)
            ? Mode.COMPANION : Mode.PANEL;
    }

    /** The companion's link starts with a session, so a change to or from it applies from the next start. */
    static void setMode(Context context, Mode mode) {
        context.getSharedPreferences("game-display", Context.MODE_PRIVATE).edit()
            .putBoolean(PREFERENCE, mode != Mode.ANDROID).putBoolean(COMPANION_PREFERENCE, mode == Mode.COMPANION).apply();
        if (mode == Mode.ANDROID) BottomScreenActivity.finishCurrent();
    }

    /** The player gave the screen back: not again for this session. */
    static void released() {
        releasedFor = heldFor;
    }

    /**
     * From the launcher's refresh with the running session, or null when none runs. Never throws: the
     * session runs whether or not the screen can be held.
     */
    static void sync(Activity host, Object session, Consumer<String> log) {
        if (session == null) {
            heldFor = null;
            releasedFor = null;
            BottomScreenActivity.finishCurrent();
            return;
        }
        if (session == heldFor || session == releasedFor || !enabled(host)) return;
        show(host, session, log);
    }

    /**
     * From the game's gear menu: shows the screen again for this session (after the player closed it, after
     * Android's home took it over, or when Options leaves it to Android). True when it was started.
     */
    static boolean reopen(Activity host, Object session, Consumer<String> log) {
        if (session == null) return false;
        releasedFor = null;
        return show(host, session, log);
    }

    /** True while the screen is shown on the second display. */
    static boolean showing() {
        return BottomScreenActivity.visible();
    }

    private static boolean show(Activity host, Object session, Consumer<String> log) {
        heldFor = session;
        try {
            Display target = secondDisplay(host);
            if (target == null) return false;
            Intent intent = new Intent(host, BottomScreenActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            heldAtMs = SystemClock.uptimeMillis();
            host.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(target.getDisplayId()).toBundle());
            log.accept("Bottom screen held for the session on display " + target.getDisplayId());
            // Starting an activity on the other display moves that display to the top, and Android sends keys and
            // the controller to the top display. The panel takes no focus, so they would wait there until the top
            // screen is touched: give the top back to this display (MainActivity also does this when it stops being
            // the top resumed activity within FOCUS_WINDOW_MS of the start).
            host.getWindow().getDecorView().postDelayed(() -> {
                if (!host.isFinishing() && !host.isDestroyed() && (lostInput(host) || !host.hasWindowFocus())) refocus(host, log);
            }, 700);
            return true;
        } catch (RuntimeException refused) {
            log.accept("Bottom screen not held: " + refused.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Whether each screen of the app is Android's top resumed activity. Since Android 10 each display keeps its own
     * focused window, so a screen on the top display keeps window focus when another display moves to the top; only
     * the top resumed state says where keys and the controller go (v49's check of window focus never saw the loss).
     */
    private static final java.util.WeakHashMap<Activity, Boolean> topResumed = new java.util.WeakHashMap<>();

    /** From an activity's onTopResumedActivityChanged. */
    static void topResumedChanged(Activity activity, boolean top) {
        synchronized (topResumed) { topResumed.put(activity, top); }
    }

    /**
     * True when keys and the controller no longer reach this screen although it is still in front on its own
     * display (it keeps window focus there): another display moved to the top. After Home or another app, the
     * screen has lost window focus as well, and the person's choice stands. Before Android 10: window focus only.
     * Devices that keep one focused window for all displays take window focus away instead; the 700 ms checks and
     * MainActivity's window-focus path (v49) cover those.
     */
    static boolean lostInput(Activity host) {
        Boolean top;
        synchronized (topResumed) { top = topResumed.get(host); }
        return top != null ? !top && host.hasWindowFocus() : !host.hasWindowFocus();
    }

    /** True for a loss of input focus by the game's activity caused by starting the panel. */
    static boolean justHeld() {
        return heldAtMs >= 0 && SystemClock.uptimeMillis() - heldAtMs < FOCUS_WINDOW_MS;
    }

    /** Moves the host's task to the front of its display, which makes that display take input focus again. */
    static void refocus(Activity host, Consumer<String> log) {
        try {
            ActivityManager activities = host.getSystemService(ActivityManager.class);
            if (activities != null) activities.moveTaskToFront(host.getTaskId(), 0);
            log.accept("Input focus returned to the top screen (" + host.getClass().getSimpleName() + ") after a bottom-screen start");
        } catch (RuntimeException refused) {
            log.accept("Input focus could not be returned: " + refused.getClass().getSimpleName());
        }
    }

    /**
     * The first other display that apps may use, while Esteria itself is on the main display (the Thor's
     * top screen); null on a single-screen device or when Esteria was moved to another display.
     */
    static Display secondDisplay(Activity host) {
        DisplayManager displays = host.getSystemService(DisplayManager.class);
        if (displays == null) return null;
        Display own = null;
        if (Build.VERSION.SDK_INT >= 30) own = host.getDisplay();
        @SuppressWarnings("deprecation")
        int ownId = own != null ? own.getDisplayId() : host.getWindowManager().getDefaultDisplay().getDisplayId();
        if (ownId != Display.DEFAULT_DISPLAY) return null;
        for (Display display : displays.getDisplays()) {
            if (display.getDisplayId() != ownId && display.isValid() && (display.getFlags() & Display.FLAG_PRIVATE) == 0) return display;
        }
        return null;
    }
}
