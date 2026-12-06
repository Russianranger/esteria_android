package io.github.russianranger.esteria;

import android.app.Activity;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ListView;
import java.util.ArrayList;

/**
 * Controller navigation for the launcher's own screens (never the game): the d-pad and the left stick
 * move the highlighted control, A selects it, B goes back, and LB/RB switch between sections.
 * The highlighted control always shows a gold rim, so it can be found without touching the screen.
 */
final class ControllerNavigation {
    interface Sections { void previous(); void next(); }

    private static final float ENTER = 0.55f, LEAVE = 0.3f;
    private static final long FIRST_REPEAT_MS = 380, REPEAT_MS = 130;
    private final Activity activity;
    private final View scope;
    private final Sections sections;
    private final Runnable back;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int held;            // the d-pad key the stick holds, or 0
    private long heldSince;
    private int repeats;
    private boolean swallowA;    // A only highlighted a control; its release selects nothing
    private final Runnable repeat = new Runnable() {
        @Override public void run() {
            if (held == 0) return;
            move(held, ++repeats);
            handler.postDelayed(this, REPEAT_MS);
        }
    };

    /** scope: the screen the highlight rim belongs to (the launcher, never the game shown beside it). */
    ControllerNavigation(Activity activity, View scope, Sections sections, Runnable back) {
        this.activity = activity;
        this.scope = scope;
        this.sections = sections;
        this.back = back;
        View decor = activity.getWindow().getDecorView();
        decor.getViewTreeObserver().addOnGlobalFocusChangeListener((before, now) -> rim(now));
    }

    /** From Activity.dispatchKeyEvent: true when the key was a controller command handled here. */
    boolean key(KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN, up = event.getAction() == KeyEvent.ACTION_UP;
        switch (code) {
            case KeyEvent.KEYCODE_BUTTON_A:
                if (down && event.getRepeatCount() == 0 && highlightIfNeeded()) { swallowA = true; return true; }
                if (swallowA) { if (up) swallowA = false; return true; }
                // Select as the d-pad centre does: buttons click, lists open their row, spinners open.
                forward(new KeyEvent(event.getDownTime(), event.getEventTime(), event.getAction(),
                        KeyEvent.KEYCODE_DPAD_CENTER, event.getRepeatCount(), 0, event.getDeviceId(), 0,
                        KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_DPAD));
                return true;
            case KeyEvent.KEYCODE_BUTTON_B:
                if (up && !event.isCanceled()) back.run();
                return true;
            case KeyEvent.KEYCODE_BUTTON_L1:
            case KeyEvent.KEYCODE_BUTTON_R1:
                if (down && event.getRepeatCount() == 0 && sections != null) {
                    if (code == KeyEvent.KEYCODE_BUTTON_L1) sections.previous(); else sections.next();
                }
                return true;
            default:
                return false;
        }
    }

    /** From Activity.dispatchGenericMotionEvent: the left stick (and a hat d-pad) move the highlight. */
    boolean motion(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK
                || event.getAction() != MotionEvent.ACTION_MOVE) return false;
        float x = event.getAxisValue(MotionEvent.AXIS_X), y = event.getAxisValue(MotionEvent.AXIS_Y);
        float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X), hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        if (Math.abs(hatX) > 0.5f || Math.abs(hatY) > 0.5f) { x = hatX; y = hatY; }
        float limit = held == 0 ? ENTER : LEAVE;
        int next = 0;
        if (Math.max(Math.abs(x), Math.abs(y)) >= limit) {
            next = Math.abs(x) > Math.abs(y)
                    ? (x < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT)
                    : (y < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN);
            // Leaving needs the lower threshold only for the direction already held.
            if (held != 0 && next != held && Math.max(Math.abs(x), Math.abs(y)) < ENTER) next = held;
        }
        if (next != held) {
            handler.removeCallbacks(repeat);
            held = next; repeats = 0;
            if (next != 0) {
                heldSince = SystemClock.uptimeMillis();
                move(next, 0);
                handler.postDelayed(repeat, FIRST_REPEAT_MS);
            }
        }
        return true;
    }

    /** Stops a held stick direction (the screen is going away or a game starts). */
    void release() { handler.removeCallbacks(repeat); held = 0; }

    /** Highlights the first control in a section, or the given fallback when it has none. */
    static void highlightFirst(ViewGroup section, View fallback) {
        ArrayList<View> focusables = section.getFocusables(View.FOCUS_DOWN);
        View target = fallback;
        for (View view : focusables) if (view.isShown() && view.isEnabled()) { target = view; break; }
        if (target == null) return;
        if (target.isInTouchMode()) target.requestFocusFromTouch(); else target.requestFocus();
    }

    /** A gold selection for list rows reached with the controller. */
    static void listSelector(ListView list) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, new ColorDrawable(0x66e1bc76));
        states.addState(new int[]{}, new ColorDrawable(0x44e1bc76));
        list.setSelector(states);
    }

    private void move(int keyCode, int repeatCount) {
        if (highlightIfNeeded()) return;
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(heldSince, now, KeyEvent.ACTION_DOWN, keyCode, repeatCount, 0, -1, 0,
                KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_DPAD);
        // Lists, spinners and the scrolling page move within themselves first, as with the d-pad.
        if (activity.getWindow().superDispatchKeyEvent(down)) {
            activity.getWindow().superDispatchKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP));
            return;
        }
        activity.getWindow().superDispatchKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP));
        View focus = activity.getCurrentFocus();
        if (focus == null) return;
        int direction = keyCode == KeyEvent.KEYCODE_DPAD_UP ? View.FOCUS_UP : keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? View.FOCUS_DOWN
                : keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT : View.FOCUS_RIGHT;
        View next = focus.focusSearch(direction);
        if (next != null) next.requestFocus(direction);
    }

    /** The first controller input only shows where the highlight is; true when it had to place it. */
    private boolean highlightIfNeeded() {
        View focus = activity.getCurrentFocus();
        if (focus != null && focus.isShown() && !focus.isInTouchMode()) return false;
        View content = activity.findViewById(android.R.id.content);
        if (focus != null && focus.isShown()) focus.requestFocusFromTouch();
        else if (content instanceof ViewGroup) highlightFirst((ViewGroup) content, null);
        return true;
    }

    private boolean within(View view) {
        for (View at = view; at != null; at = at.getParent() instanceof View ? (View) at.getParent() : null)
            if (at == scope) return at != view;
        return false;
    }

    private void forward(KeyEvent event) {
        activity.getWindow().superDispatchKeyEvent(event);
    }

    private void rim(View view) {
        // v47 put the rim on whatever took focus, the game's input view included: a gold frame
        // over the whole game. Only the controls of this screen get it.
        if (view == null || view instanceof ListView || view.getForeground() != null || !within(view)) return;
        float density = view.getResources().getDisplayMetrics().density;
        GradientDrawable rim = new GradientDrawable();
        rim.setColor(0x00000000);
        rim.setStroke(Math.round(2 * density), 0xffffe8a0);
        rim.setCornerRadius(4 * density);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, rim);
        states.addState(new int[]{}, new ColorDrawable(0x00000000));
        view.setForeground(states);
    }
}
