package io.github.russianranger.esteria;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.view.Display;
import java.util.function.Consumer;

/**
 * Starts {@link BottomScreenActivity} on the second display once per game session, while the player has
 * not turned it off in Options, and ends it when the session ends. A player who gives the screen back keeps
 * it for the rest of that session.
 */
final class BottomScreenHold {
    static final String PREFERENCE = "holdBottomScreen";
    /** The session a panel was started for, and the one the player gave the screen back for. */
    private static Object heldFor, releasedFor;

    private BottomScreenHold() { }

    static boolean enabled(Context context) {
        return context.getSharedPreferences("game-display", Context.MODE_PRIVATE).getBoolean(PREFERENCE, true);
    }

    static void setEnabled(Context context, boolean hold) {
        context.getSharedPreferences("game-display", Context.MODE_PRIVATE).edit().putBoolean(PREFERENCE, hold).apply();
        if (!hold) BottomScreenActivity.finishCurrent();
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
        heldFor = session;
        try {
            Display target = secondDisplay(host);
            if (target == null) return;
            Intent intent = new Intent(host, BottomScreenActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            host.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(target.getDisplayId()).toBundle());
            log.accept("Bottom screen held for the session on display " + target.getDisplayId());
            // Starting an activity on the other display can move input focus there; the panel takes none,
            // so give focus back to the game (or the launcher) on this display.
            host.getWindow().getDecorView().postDelayed(() -> {
                if (host.isFinishing() || host.isDestroyed() || host.hasWindowFocus()) return;
                try {
                    ActivityManager activities = host.getSystemService(ActivityManager.class);
                    if (activities != null) activities.moveTaskToFront(host.getTaskId(), 0);
                    log.accept("Input focus returned to the game display after holding the bottom screen");
                } catch (RuntimeException refused) {
                    log.accept("Input focus could not be returned: " + refused.getClass().getSimpleName());
                }
            }, 700);
        } catch (RuntimeException refused) {
            log.accept("Bottom screen not held: " + refused.getClass().getSimpleName());
        }
    }

    /** The first other display that apps may use, or null on a single-screen device. */
    static Display secondDisplay(Activity host) {
        DisplayManager displays = host.getSystemService(DisplayManager.class);
        if (displays == null) return null;
        Display own = null;
        if (Build.VERSION.SDK_INT >= 30) own = host.getDisplay();
        @SuppressWarnings("deprecation")
        int ownId = own != null ? own.getDisplayId() : host.getWindowManager().getDefaultDisplay().getDisplayId();
        for (Display display : displays.getDisplays()) {
            if (display.getDisplayId() != ownId && display.isValid() && (display.getFlags() & Display.FLAG_PRIVATE) == 0) return display;
        }
        return null;
    }
}
