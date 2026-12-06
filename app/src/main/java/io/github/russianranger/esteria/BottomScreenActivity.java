package io.github.russianranger.esteria;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.russianranger.esteria.companion.CompanionHub;
import io.github.russianranger.esteria.companion.CompanionScreen;
import java.lang.ref.WeakReference;

/**
 * A plain Esteria panel on the second display (the Thor's bottom screen) while a game session runs.
 *
 * <p>v48 was ended this way (Thor bug report, 2026-12-06 00:33): starting the client pushed Android's
 * low-memory killer into a run of kills down to oom_score_adj 50; one of them was the launcher, whose
 * secondary-display home was resumed on the bottom screen. Android relaunched that home at once and gave
 * it the top-resumed slot, Esteria dropped from 0 (top) to 50 and was the next process killed. While this
 * panel covers the bottom screen, the launcher there is stopped, so a kill does not relaunch it, and both
 * resumed activities are Esteria's. The panel never takes input focus, so the controller stays with the
 * game; touch still reaches its button, which gives the screen back for the rest of the session.
 *
 * <p>When the session runs the companion (Options → Bottom screen in game → Companion, Esteria profile),
 * this screen is {@link CompanionScreen} instead of the plain panel: the map, bags and quest log from the
 * game, by touch.
 */
public final class BottomScreenActivity extends Activity {
    private static WeakReference<BottomScreenActivity> current = new WeakReference<>(null);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private CompanionScreen companion;
    private final Runnable watch = new Runnable() {
        @Override public void run() {
            if (!SessionService.gameSessionActive()) { finish(); return; }
            handler.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Never take input focus: the controller and keys stay with the game on the top screen.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        current = new WeakReference<>(this);
        if (CompanionHub.active()) {
            companion = new CompanionScreen(this, this::release);
            setContentView(companion.view());
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(32 * density);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER);
        page.setPadding(pad, pad, pad, pad);
        page.setBackgroundColor(Color.rgb(8, 10, 14));
        TextView title = new TextView(this);
        title.setText("Esteria");
        title.setTextSize(26);
        title.setTextColor(RealmLauncher.GOLD);
        title.setGravity(Gravity.CENTER);
        page.addView(title);
        TextView body = new TextView(this);
        body.setText("The game runs on the top screen. Esteria keeps this screen while it runs, so Android does not hand "
            + "it to the launcher and close the game to make room.\n\nOptions → Bottom screen in game turns this off.");
        body.setTextSize(15);
        body.setTextColor(Color.rgb(196, 204, 212));
        body.setGravity(Gravity.CENTER);
        body.setPadding(0, Math.round(16 * density), 0, Math.round(24 * density));
        page.addView(body);
        Button release = new Button(this);
        release.setText("Give this screen back");
        release.setOnClickListener(view -> release());
        page.addView(release);
        setContentView(page);
    }

    /** Gives the screen back to Android for the rest of the session. */
    private void release() {
        BottomScreenHold.released();
        finish();
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(watch);
        if (companion != null) companion.start();
    }

    @Override protected void onPause() {
        handler.removeCallbacks(watch);
        if (companion != null) companion.stop();
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(watch);
        if (current.get() == this) current = new WeakReference<>(null);
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        BottomScreenHold.released();
        super.onBackPressed();
    }

    /** Ends the panel, if one is shown. */
    static void finishCurrent() {
        BottomScreenActivity activity = current.get();
        if (activity != null && !activity.isFinishing()) activity.finish();
    }
}
