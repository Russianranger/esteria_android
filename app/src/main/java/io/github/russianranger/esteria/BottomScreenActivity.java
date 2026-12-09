package io.github.russianranger.esteria;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
 * game; touch still reaches it.
 *
 * <p>When the session runs the companion (Options → Bottom screen in game → Companion, Esteria profile),
 * this screen is {@link CompanionScreen} instead of the plain panel: the map, bags and quest log from the
 * game, by touch.
 *
 * <p>Closing it gives the whole screen back to Android, so it is never one tap (owner report on v52: the
 * companion was closed by accident): its close control and Back ask first, saying what closes and how to
 * bring it back, the game's gear menu → "Show the bottom screen" ({@link BottomScreenHold#reopen}).
 */
public final class BottomScreenActivity extends Activity {
    private static WeakReference<BottomScreenActivity> current = new WeakReference<>(null);
    private static volatile boolean visible;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private CompanionScreen companion;
    private FrameLayout confirm;
    private float density;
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
        density = getResources().getDisplayMetrics().density;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(8, 10, 14));
        if (CompanionHub.active()) {
            companion = new CompanionScreen(this, this::askToClose);
            root.addView(companion.view(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            root.addView(panel(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        confirm = confirmation();
        confirm.setVisibility(View.GONE);
        root.addView(confirm, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private View panel() {
        int pad = dp(32);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER);
        page.setPadding(pad, pad, pad, pad);
        TextView title = text(BuildConfig.APP_NAME, 26, RealmLauncher.GOLD);
        title.setGravity(Gravity.CENTER);
        page.addView(title);
        TextView body = text("The game runs on the top screen. " + BuildConfig.APP_NAME + " keeps this screen while it runs, so Android does not hand "
            + "it to the launcher and close the game to make room.\n\nOptions → Bottom screen in game chooses what shows here "
            + "(Companion shows the map, bags and quests for the Esteria profile).", 15, Color.rgb(196, 204, 212));
        body.setGravity(Gravity.CENTER);
        body.setPadding(0, dp(16), 0, dp(24));
        page.addView(body);
        page.addView(closeButton());
        return page;
    }

    /** The control that closes the whole screen: labelled as such, red, and asking first. */
    private TextView closeButton() {
        TextView close = text("Close the bottom screen", 15, Color.rgb(255, 120, 110));
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(18), dp(12), dp(18), dp(12));
        close.setBackground(outline(Color.rgb(40, 16, 16), Color.rgb(200, 70, 60)));
        close.setContentDescription("Close the whole bottom screen and give it back to Android");
        close.setOnClickListener(view -> askToClose());
        return close;
    }

    /** "Close the bottom screen?": what closes, why keeping it helps, and how to bring it back. */
    private FrameLayout confirmation() {
        FrameLayout shade = new FrameLayout(this);
        shade.setBackgroundColor(0xf0060809);
        shade.setClickable(true);
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(24), dp(24), dp(24));
        TextView title = text("Close the bottom screen?", 21, RealmLauncher.GOLD);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        box.addView(title);
        String what = companion != null
            ? "This closes the whole bottom screen: the map, bags and quests stop showing here and Android gets the screen back."
            : "This closes the " + BuildConfig.APP_NAME + " panel and gives the bottom screen back to Android.";
        TextView body = text(what + " The game keeps running on the top screen.\n\nTo bring it back, open the gear menu in the "
            + "game (⚙) and choose “Show the bottom screen”.\n\nWhile " + BuildConfig.APP_NAME + " holds this screen, Android cannot restart its home "
            + "screen here and close the game for memory.", 15, Color.rgb(200, 208, 216));
        body.setGravity(Gravity.CENTER);
        body.setPadding(0, dp(14), 0, dp(22));
        box.addView(body);
        TextView keep = text("Keep it open", 16, RealmLauncher.GOLD);
        keep.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        keep.setGravity(Gravity.CENTER);
        keep.setPadding(dp(22), dp(14), dp(22), dp(14));
        keep.setBackground(outline(Color.rgb(28, 24, 14), Color.rgb(160, 130, 70)));
        keep.setOnClickListener(view -> shade.setVisibility(View.GONE));
        LinearLayout.LayoutParams wide = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        box.addView(keep, wide);
        TextView close = text("Close the bottom screen", 15, Color.rgb(255, 120, 110));
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(22), dp(12), dp(22), dp(12));
        close.setBackground(outline(Color.rgb(40, 16, 16), Color.rgb(200, 70, 60)));
        close.setOnClickListener(view -> release());
        LinearLayout.LayoutParams spaced = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spaced.topMargin = dp(12);
        box.addView(close, spaced);
        scroll.addView(box);
        shade.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return shade;
    }

    private void askToClose() {
        if (confirm != null) confirm.setVisibility(View.VISIBLE);
    }

    /** Gives the screen back to Android until the gear menu shows it again. */
    private void release() {
        BottomScreenHold.released();
        finish();
    }

    private GradientDrawable outline(int fill, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setStroke(dp(1), stroke);
        shape.setCornerRadius(dp(8));
        return shape;
    }

    private TextView text(String value, int sp, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        return view;
    }

    private int dp(int value) { return Math.round(value * density); }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Shown again from the gear menu: show the screen itself, not a question left open before.
        if (confirm != null) confirm.setVisibility(View.GONE);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override protected void onStop() {
        if (current.get() == this) visible = false;
        super.onStop();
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
        if (current.get() == this) {
            current = new WeakReference<>(null);
            visible = false;
        }
        super.onDestroy();
    }

    /** Back asks first, as the close control does; Back on the question keeps the screen. */
    @Override public void onBackPressed() {
        if (confirm != null && confirm.getVisibility() == View.VISIBLE) confirm.setVisibility(View.GONE);
        else askToClose();
    }

    /** True while the screen is shown (started and not stopped, as when Android's home covers it). */
    static boolean visible() {
        BottomScreenActivity activity = current.get();
        return visible && activity != null && !activity.isFinishing();
    }

    /** Ends the panel, if one is shown. */
    static void finishCurrent() {
        BottomScreenActivity activity = current.get();
        if (activity != null && !activity.isFinishing()) activity.finish();
    }
}
