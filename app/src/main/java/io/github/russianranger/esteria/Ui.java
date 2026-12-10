package io.github.russianranger.esteria;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;

/** Small pieces the launcher, the build screen, the guide and the bottom-screen monitor share. */
final class Ui {
    static final int MUTED = Color.rgb(145, 163, 177), OK = 0xff8fd18b, WARN = 0xffe0a86a, BAD = 0xffe58a7a;
    private static final int CARD = 0xe61a2420, CARD_NEXT = 0xf2302b1e, RIM = 0xff46504a, RIM_NEXT = 0xffe8c36e;

    private Ui() { }

    static int dp(Context context, int value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    /** Android's last battery broadcast (level, scale, plugged), read without registering a receiver. */
    static android.content.Intent battery(Context context) {
        android.content.IntentFilter filter = new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED);
        try {
            return android.os.Build.VERSION.SDK_INT >= 33 ? context.registerReceiver(null, filter, Context.RECEIVER_NOT_EXPORTED)
                : context.registerReceiver(null, filter);
        } catch (RuntimeException refused) {
            return null;
        }
    }

    static TextView text(Context context, String value, int size, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.START);
        return view;
    }

    static GradientDrawable plate(Context context, int fill, int rim, int strokeDp, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setStroke(Math.max(1, dp(context, strokeDp)), rim);
        shape.setCornerRadius(dp(context, radiusDp));
        return shape;
    }

    /**
     * Longer help behind a toggle: "About this ▸" opens it, "About this ▾" closes it. Focusable, so the
     * controller reaches it like a button. Returns the holder of both (to hide them together).
     */
    static View about(Context context, LinearLayout parent, String details) {
        LinearLayout holder = new LinearLayout(context);
        holder.setOrientation(LinearLayout.VERTICAL);
        TextView toggle = text(context, "About this ▸", 13, RealmLauncher.GOLD);
        TextView body = text(context, details, 13, MUTED);
        body.setVisibility(View.GONE);
        toggle.setFocusable(true);
        toggle.setClickable(true);
        toggle.setPadding(0, dp(context, 4), 0, dp(context, 6));
        toggle.setOnClickListener(view -> {
            boolean open = body.getVisibility() != View.VISIBLE;
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            toggle.setText(open ? "About this ▾" : "About this ▸");
        });
        holder.addView(toggle);
        holder.addView(body);
        parent.addView(holder);
        return holder;
    }

    /** One setup step: a badge (its number, or ✓ once done), its title, its state, and a body for its controls. */
    static final class StepCard {
        final LinearLayout card, body;
        final TextView badge, title, state;
        private final int number;
        private final Context context;
        private String shown;

        StepCard(Context context, LinearLayout parent, int number, String title, Typeface display) {
            this.context = context;
            this.number = number;
            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));
            LinearLayout.LayoutParams outer = new LinearLayout.LayoutParams(-1, -2);
            outer.setMargins(0, dp(context, 6), 0, dp(context, 6));
            parent.addView(card, outer);
            LinearLayout header = new LinearLayout(context);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            badge = text(context, Integer.toString(number), 15, RealmLauncher.INK);
            badge.setGravity(Gravity.CENTER);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            header.addView(badge, new LinearLayout.LayoutParams(dp(context, 30), dp(context, 30)));
            this.title = text(context, title, 17, RealmLauncher.PAPER);
            if (display != null) this.title.setTypeface(display, Typeface.BOLD);
            this.title.setPadding(dp(context, 10), 0, 0, 0);
            header.addView(this.title, new LinearLayout.LayoutParams(0, -2, 1));
            card.addView(header);
            state = text(context, "", 14, MUTED);
            state.setPadding(0, dp(context, 6), 0, dp(context, 4));
            card.addView(state);
            body = new LinearLayout(context);
            body.setOrientation(LinearLayout.VERTICAL);
            card.addView(body);
            show(null, false);
        }

        /** The step's state; {@code next} highlights it as the one to do now. */
        void show(SetupReadiness.Step step, boolean next) {
            SetupReadiness.State kind = step == null ? SetupReadiness.State.TODO : step.state;
            String key = kind + "|" + next + "|" + (step == null ? "" : step.text);
            if (key.equals(shown)) return;    // the launcher refreshes four times a second
            shown = key;
            card.setBackground(plate(context, next ? CARD_NEXT : CARD, next ? RIM_NEXT : RIM, next ? 2 : 1, 6));
            String mark;
            int fill;
            switch (kind) {
                case DONE: mark = "✓"; fill = OK; break;
                case RUNNING: mark = "…"; fill = RealmLauncher.GOLD; break;
                case ATTENTION: mark = "!"; fill = WARN; break;
                default: mark = Integer.toString(number); fill = next ? RealmLauncher.GOLD : 0xff8d9890;
            }
            if (!mark.contentEquals(badge.getText())) badge.setText(mark);
            badge.setBackground(plate(context, fill, fill, 1, 15));
            title.setTextColor(next ? RealmLauncher.GOLD : RealmLauncher.PAPER);
            String text = step == null ? "" : (next && kind != SetupReadiness.State.DONE ? "Next · " : "") + step.text;
            int color = kind == SetupReadiness.State.DONE ? OK : kind == SetupReadiness.State.ATTENTION ? WARN
                : kind == SetupReadiness.State.RUNNING || next ? RealmLauncher.GOLD : MUTED;
            if (!text.contentEquals(state.getText())) state.setText(text);
            state.setTextColor(color);
        }
    }

    /**
     * A button that acts only after it is held for {@code millis} (a tap only says so), for actions a stray
     * touch must not trigger: stopping a build from the bottom screen, or closing it.
     */
    static Button hold(Context context, String label, long millis, Runnable action) {
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        Handler handler = new Handler(Looper.getMainLooper());
        long[] downAt = {-1};
        Runnable tick = new Runnable() {
            @Override public void run() {
                if (downAt[0] < 0) return;
                long held = android.os.SystemClock.uptimeMillis() - downAt[0];
                if (held >= millis) {
                    downAt[0] = -1;
                    button.setText(label);
                    action.run();
                    return;
                }
                button.setText(String.format(Locale.ROOT, "Keep holding… %.1f s", (millis - held) / 1000.0));
                handler.postDelayed(this, 100);
            }
        };
        button.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downAt[0] = android.os.SystemClock.uptimeMillis();
                    handler.post(tick);
                    view.setPressed(true);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    boolean early = downAt[0] >= 0;
                    downAt[0] = -1;
                    handler.removeCallbacks(tick);
                    view.setPressed(false);
                    if (early) button.setText(label + " · hold " + Math.round(millis / 1000.0) + " s");
                    return true;
                default:
                    return true;
            }
        });
        return button;
    }
}
