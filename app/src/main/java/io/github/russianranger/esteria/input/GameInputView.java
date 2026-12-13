package io.github.russianranger.esteria.input;

import android.content.Context;
import android.hardware.input.InputManager;
import android.os.Build;
import android.text.InputType;
import android.view.Choreographer;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.KeyCharacterMap;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import io.github.russianranger.esteria.core.input.GameInputRouter;
import io.github.russianranger.esteria.core.input.KeyboardText;
import io.github.russianranger.esteria.core.presentation.InputSink;
import io.github.russianranger.esteria.presentation.SurfaceBridge;
import java.io.IOException;

/** Real Surface/input endpoint. The session owner must supply connected qualified bridges. */
public final class GameInputView extends SurfaceView implements SurfaceHolder.Callback,
        InputManager.InputDeviceListener, Choreographer.FrameCallback {
    public interface Events { void failed(String reason); void cursorModeChanged(boolean enabled); void rejected(String reason); }
    private final InputSink sink;
    private final GameInputRouter router;
    private final SurfaceBridge presentation;
    private final Events events;
    private final InputManager inputs;
    private int frameWidth, frameHeight, controller = -1, touch = -1;
    /** A second finger within this time of the first makes a scroll, so the first never clicks. */
    private static final long TOUCH_SETTLE_MS = 80;
    /** Finger travel per mouse-wheel notch while two fingers scroll. */
    private static final float SCROLL_STEP_DP = 24;
    private final int touchSlop;
    private boolean touchPressed, scrolling;
    private float touchDownX, touchDownY, scrollY, scrollTravel;
    private final Runnable pressTouch = () -> {
        if (touch >= 0 && !touchPressed && !scrolling && controlsReady()) pressTouchAt(touchDownX, touchDownY);
    };
    private boolean attached, ticking, failed, keyboard, surfaceReady, writerAttached, sessionPaused;
    private boolean keyboardRequested, imeWasVisible;
    private final ViewTreeObserver.OnPreDrawListener observeIme = () -> { refreshImeVisibility(); return true; };
    private long keyboardGeneration;
    private long previousFrame;
    /**
     * What reached this view during the session and what became of it, for the input summary in the launcher
     * log and support bundle. Counts only: never which keys or text.
     */
    private int touches, controllerButtons, stickMoves, keyboardKeys, otherKeys, setAside, imeCommits, imeRefused,
            keyboardsOpened, keyboardsUnavailable, focusLosses, windowFocusLosses;
    private String firstSetAside = "";
    private long firstControllerAt = -1;
    private final long boundAt = android.os.SystemClock.elapsedRealtime();
    public GameInputView(Context context, InputSink sink, SurfaceBridge presentation, Events events) {
        super(context);
        this.sink = sink; this.router = new GameInputRouter(sink);
        this.presentation = presentation; this.events = events;
        inputs = (InputManager)context.getSystemService(Context.INPUT_SERVICE);
        setFocusable(true); setFocusableInTouchMode(true);
        setContentDescription("Game display. Controller Y switches between camera and pointer controls; drag two fingers to scroll.");
        touchSlop = android.view.ViewConfiguration.get(context).getScaledTouchSlop();
        getHolder().addCallback(this);
    }
    public void setLookPercent(int percent){router.setLookPercent(percent);}
    /** Held input of the previous layout is released first. */
    public void setLayout(GameInputRouter.Layout layout){
        if(layout==null||router.layout()==layout)return;
        act(()->router.setLayout(layout));
    }
    public GameInputRouter.Layout layout(){return router.layout();}
    public boolean cursorMode(){return router.cursorMode();}
    public void frameSize(int width, int height) {
        if (width <= 0 || height <= 0 || width > 1280 || height > 768 || (long)width * height > 1280 * 720) {
            fail("Invalid game frame geometry"); return;
        }
        frameWidth = width; frameHeight = height; openPendingKeyboard(); startTick();
    }
    private interface Action { void run() throws IOException; }
    private boolean act(Action action) {
        if (failed) return false;
        try { action.run(); return true; }
        catch (KeyboardText.RejectedText | InputSink.BatchRejected rejection) { if (events != null) events.rejected(rejection.getMessage()); return false; }
        catch (IOException | RuntimeException error) { fail(error.getMessage()); return false; }
    }
    private void fail(String reason) {
        if (failed) return;
        failed = true; invalidateKeyboard(); stopTick();
        try { sink.releaseAll(); } catch (IOException ignored) { /* Broken transport also releases on guest EOF. */ }
        if (events != null) events.failed(reason == null ? "Game input failed" : reason);
    }
    /** Session pause/focus loss must neutralize injected keys even while no frame is drawn. */
    public void pauseInput() { sessionPaused = true; neutralize(true); detachPresentation(); }
    public void resumeInput() { sessionPaused = false; attachPresentation(); startTick(); }
    private void attachPresentation() {
        if (writerAttached || !attached || !surfaceReady || sessionPaused || failed || !getHolder().getSurface().isValid()) return;
        frameWidth = frameHeight = 0;
        writerAttached = act(() -> presentation.attach(getHolder().getSurface()));
    }
    private void detachPresentation() { writerAttached = false; presentation.detach(); }
    private void neutralize(boolean cancelKeyboard) {
        stopTick(); endTouch();
        if (cancelKeyboard) invalidateKeyboard();
        act(router::release);
    }
    public void showKeyboard() {
        if (sessionPaused || failed || !attached) {
            if (events != null) events.rejected("Game input is suspended"); return;
        }
        // Closing the settings dialog reattaches the Surface. Its first frame arrives asynchronously.
        keyboardRequested = true;
        openPendingKeyboard();
    }
    private void openPendingKeyboard() {
        if (!keyboardRequested || !controlsReady()) return;
        neutralize(true); if (failed) return;
        keyboard = true; keyboardGeneration++; requestFocus();
        InputMethodManager ime = (InputMethodManager)getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (ime != null) ime.restartInput(this);
        if (ime == null || !ime.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)) {
            keyboardsUnavailable++;
            invalidateKeyboard(); startTick();
            if (events != null) events.rejected("Software keyboard is unavailable");
        } else {
            keyboardsOpened++;
            if (Build.VERSION.SDK_INT >= 30) getViewTreeObserver().addOnPreDrawListener(observeIme);
        }
    }
    private void invalidateKeyboard() {
        if (keyboard && Build.VERSION.SDK_INT >= 30 && getViewTreeObserver().isAlive()) {
            getViewTreeObserver().removeOnPreDrawListener(observeIme);
        }
        keyboardRequested = keyboard = imeWasVisible = false;
        keyboardGeneration++;
    }
    public void hideKeyboard() {
        invalidateKeyboard();
        InputMethodManager ime = (InputMethodManager)getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (ime != null) ime.hideSoftInputFromWindow(getWindowToken(), 0);
        startTick();
    }
    @Override public void surfaceCreated(SurfaceHolder holder) {
        frameWidth = frameHeight = 0;
        requestSurfaceFrameRate(holder.getSurface());
        surfaceReady = true; attachPresentation(); startTick();
    }
    /** Frames arrive at the session cap. Without this hint a 120 Hz panel composes every refresh. */
    private void requestSurfaceFrameRate(Surface surface) {
        String outcome = "unsupported-api";
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                surface.setFrameRate(presentation.frameCap(), Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
                outcome = "requested-" + presentation.frameCap();
            } catch (IllegalArgumentException | IllegalStateException rejected) {
                outcome = "rejected";
            }
        }
        getContext().getSharedPreferences("game-display", Context.MODE_PRIVATE).edit()
            .putString("surfaceFrameRateHint", outcome).apply();
    }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false; frameWidth = frameHeight = 0; neutralize(true); detachPresentation();
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow(); attached = true;
        if (inputs != null) inputs.registerInputDeviceListener(this, null); attachPresentation(); startTick();
    }
    @Override protected void onDetachedFromWindow() {
        neutralize(true); attached = surfaceReady = false;
        if (inputs != null) inputs.unregisterInputDeviceListener(this);
        detachPresentation(); super.onDetachedFromWindow();
    }
    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) { openPendingKeyboard(); startTick(); } else { windowFocusLosses++; neutralize(true); }
    }
    @Override protected void onFocusChanged(boolean focus, int direction, android.graphics.Rect previous) {
        super.onFocusChanged(focus, direction, previous);
        if (!focus) focusLosses++;
    }
    private void refreshImeVisibility() {
        if (!keyboard || Build.VERSION.SDK_INT < 30) return;
        // The window decor may consume IME insets before they reach this SurfaceView.
        WindowInsets root = getRootWindowInsets();
        if (root == null) return;
        if (root.isVisible(WindowInsets.Type.ime())) {
            imeWasVisible = true;
        } else if (imeWasVisible) {
            invalidateKeyboard();
            post(this::startTick);
        }
    }
    private boolean controlsReady() {
        refreshImeVisibility();
        return attached && surfaceReady && writerAttached && frameWidth > 0 && !failed && !keyboard && !sessionPaused && hasWindowFocus();
    }
    /** Why {@link #controlsReady()} says no, for the input summary. */
    private String notReady() {
        if (failed) return "input-failed";
        if (!attached) return "view-detached";
        if (!surfaceReady) return "no-surface";
        if (!writerAttached) return "display-detached";
        if (frameWidth <= 0) return "no-frame-yet";
        if (keyboard) return "on-screen-keyboard-open";
        if (sessionPaused) return "session-paused";
        if (!hasWindowFocus()) return "no-window-focus";
        return "ready";
    }
    /** A controller or keyboard event that arrived while input was not ready: set aside, never queued. */
    private boolean setAside() {
        setAside++;
        if (firstSetAside.isEmpty()) firstSetAside = notReady();
        return true;
    }
    private void controllerSeen() {
        if (firstControllerAt < 0) firstControllerAt = android.os.SystemClock.elapsedRealtime();
    }
    /** One line for the launcher log and support bundle: what reached the game view and what it did with it. */
    public String inputSummary() {
        return "touches=" + touches + " controllerButtons=" + controllerButtons + " stickMoves=" + stickMoves
            + " keyboardKeys=" + keyboardKeys + " otherKeys=" + otherKeys
            + " setAside=" + setAside + (firstSetAside.isEmpty() ? "" : " (first: " + firstSetAside + ")")
            + " onScreenKeyboard=" + keyboardsOpened + " opened/" + keyboardsUnavailable + " unavailable"
            + " onScreenText=" + imeCommits + " committed/" + imeRefused + " refused"
            + " viewFocusLosses=" + focusLosses + " windowFocusLosses=" + windowFocusLosses
            + (firstControllerAt < 0 ? " firstController=none" : " firstController=+" + (firstControllerAt - boundAt) / 1000 + "s")
            + " now=" + notReady() + (hasFocus() ? " focused" : " not-focused");
    }
    private void startTick() {
        if (ticking || !router.hasStickMotion() || !controlsReady()) return;
        ticking = true;
        previousFrame = System.nanoTime();
        Choreographer.getInstance().postFrameCallback(this);
    }
    private void stopTick() { ticking = false; previousFrame = 0; Choreographer.getInstance().removeFrameCallback(this); }
    @Override public void doFrame(long nanos) {
        if (!ticking) return;
        if (!router.hasStickMotion()) {
            ticking = false;
            return;
        }
        if (nanos > previousFrame) act(() -> router.step((nanos - previousFrame) / 1_000_000_000.0));
        previousFrame = nanos;
        if (ticking) Choreographer.getInstance().postFrameCallback(this);
    }
    @Override public void onInputDeviceAdded(int id) { }
    @Override public void onInputDeviceChanged(int id) { if (id == controller) neutralize(false); startTick(); }
    @Override public void onInputDeviceRemoved(int id) { if (id == controller) { controller = -1; neutralize(false); startTick(); } }
    private boolean selectController(int id) {
        if (controller == id) return true;
        if (controller != -1) {
            if (!act(router::release)) return false;
            endTouch();
        }
        controller = id; return true;
    }
    private static float axis(MotionEvent event, int code) {
        InputDevice device = event.getDevice();
        InputDevice.MotionRange range = device == null ? null : device.getMotionRange(code, event.getSource());
        if (range == null) return 0;
        float value = event.getAxisValue(code);
        if (Math.abs(value) <= Math.max(.05f, range.getFlat())) return 0;
        return Math.max(-1, Math.min(1, value));
    }
    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK && event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            stickMoves++; controllerSeen();
            if (!controlsReady()) return setAside();
            if (!selectController(event.getDeviceId())) return true;
            return act(() -> { router.sticks(axis(event, MotionEvent.AXIS_X), axis(event, MotionEvent.AXIS_Y),
                    axis(event, MotionEvent.AXIS_Z), axis(event, MotionEvent.AXIS_RZ),
                    Math.max(axis(event, MotionEvent.AXIS_LTRIGGER), axis(event, MotionEvent.AXIS_BRAKE)),
                    Math.max(axis(event, MotionEvent.AXIS_RTRIGGER), axis(event, MotionEvent.AXIS_GAS)));
                router.hat(axis(event,MotionEvent.AXIS_HAT_X),axis(event,MotionEvent.AXIS_HAT_Y));
                startTick(); });
        }
        return super.onGenericMotionEvent(event);
    }
    private static GameInputRouter.Button mapping(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_BUTTON_A: return GameInputRouter.Button.A;
            case KeyEvent.KEYCODE_BUTTON_B: return GameInputRouter.Button.B;
            case KeyEvent.KEYCODE_BUTTON_X: return GameInputRouter.Button.X;
            case KeyEvent.KEYCODE_BUTTON_Y: return GameInputRouter.Button.Y;
            case KeyEvent.KEYCODE_BUTTON_L1: return GameInputRouter.Button.LB;
            case KeyEvent.KEYCODE_BUTTON_R1: return GameInputRouter.Button.RB;
            case KeyEvent.KEYCODE_BUTTON_L2: return GameInputRouter.Button.LT;
            case KeyEvent.KEYCODE_BUTTON_R2: return GameInputRouter.Button.RT;
            case KeyEvent.KEYCODE_BUTTON_START: return GameInputRouter.Button.START;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return GameInputRouter.Button.SELECT;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return GameInputRouter.Button.L3;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return GameInputRouter.Button.R3;
            case KeyEvent.KEYCODE_DPAD_UP: return GameInputRouter.Button.UP;
            case KeyEvent.KEYCODE_DPAD_DOWN: return GameInputRouter.Button.DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT: return GameInputRouter.Button.LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return GameInputRouter.Button.RIGHT;
            default: return null;
        }
    }
    /** A hardware keyboard with letters (not a controller, not the on-screen keyboard's virtual device). */
    private static boolean physicalKeyboard(InputDevice device) {
        return device != null && !device.isVirtual() && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }
    /**
     * The X11 symbol a physical key sends, or 0 for keys the game does not get (Android's own keys, the number
     * pad, lock keys, Meta). Only symbols the US keymap has unshifted: the guest refuses any other, and a refusal
     * ends the session's input. Right-hand modifiers send the left-hand ones.
     */
    static int keyboardSymbol(int code) {
        if (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) return 'a' + (code - KeyEvent.KEYCODE_A);
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) return '0' + (code - KeyEvent.KEYCODE_0);
        if (code >= KeyEvent.KEYCODE_F1 && code <= KeyEvent.KEYCODE_F12) return 0xffbe + (code - KeyEvent.KEYCODE_F1);
        switch (code) {
            case KeyEvent.KEYCODE_SPACE: return ' ';
            case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: return 0xff0d;
            case KeyEvent.KEYCODE_ESCAPE: return 0xff1b;
            case KeyEvent.KEYCODE_TAB: return 0xff09;
            case KeyEvent.KEYCODE_DEL: return 0xff08;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0xff51;
            case KeyEvent.KEYCODE_DPAD_UP: return 0xff52;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0xff53;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0xff54;
            case KeyEvent.KEYCODE_SHIFT_LEFT: case KeyEvent.KEYCODE_SHIFT_RIGHT: return 0xffe1;
            case KeyEvent.KEYCODE_CTRL_LEFT: case KeyEvent.KEYCODE_CTRL_RIGHT: return 0xffe3;
            case KeyEvent.KEYCODE_ALT_LEFT: case KeyEvent.KEYCODE_ALT_RIGHT: return 0xffe9;
            case KeyEvent.KEYCODE_GRAVE: return '`';
            case KeyEvent.KEYCODE_MINUS: return '-';
            case KeyEvent.KEYCODE_EQUALS: return '=';
            case KeyEvent.KEYCODE_LEFT_BRACKET: return '[';
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return ']';
            case KeyEvent.KEYCODE_BACKSLASH: return '\\';
            case KeyEvent.KEYCODE_SEMICOLON: return ';';
            case KeyEvent.KEYCODE_APOSTROPHE: return '\'';
            case KeyEvent.KEYCODE_COMMA: return ',';
            case KeyEvent.KEYCODE_PERIOD: return '.';
            case KeyEvent.KEYCODE_SLASH: return '/';
            default: return 0;
        }
    }
    @Override public boolean onKeyPreIme(int code, KeyEvent event) {
        if (keyboard && code == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) hideKeyboard();
        return super.onKeyPreIme(code, event);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        GameInputRouter.Button button = mapping(event.getKeyCode());
        InputDevice device = event.getDevice();
        boolean gamepad = event.isFromSource(InputDevice.SOURCE_GAMEPAD) || event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
                (device != null && (device.supportsSource(InputDevice.SOURCE_GAMEPAD) || device.supportsSource(InputDevice.SOURCE_JOYSTICK)));
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (button == null || !gamepad) {
            int symbol = gamepad || !physicalKeyboard(device) ? 0 : keyboardSymbol(event.getKeyCode());
            if (symbol == 0) { if (down && event.getRepeatCount() == 0) otherKeys++; return super.dispatchKeyEvent(event); }
            // A physical keyboard: the key's US base symbol, as the on-screen keyboard sends it; the game's own
            // Shift makes capitals and symbols. Android's repeats are not sent (the key stays down until it is up).
            if (event.getAction() != KeyEvent.ACTION_DOWN && event.getAction() != KeyEvent.ACTION_UP) return true;
            if (down && event.getRepeatCount() > 0) return true;
            if (down) keyboardKeys++;
            if (!controlsReady()) return setAside();
            return act(() -> sink.key(symbol, down));
        }
        // A controller button the router maps.
        if (down && event.getRepeatCount() == 0) { controllerButtons++; controllerSeen(); }
        if (!controlsReady()) return setAside();
        if (event.getAction() != KeyEvent.ACTION_DOWN && event.getAction() != KeyEvent.ACTION_UP) return true;
        if (!selectController(event.getDeviceId())) return true;
        boolean oldMode = router.cursorMode();
        boolean result = act(() -> router.button(button, down));
        if (events != null && oldMode != router.cursorMode()) events.cursorModeChanged(router.cursorMode());
        return result;
    }
    /** True for an event a controller or a physical keyboard sends, which the game owns while it runs. */
    public static boolean gameKey(KeyEvent event) {
        InputDevice device = event.getDevice();
        boolean gamepad = event.isFromSource(InputDevice.SOURCE_GAMEPAD) || event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
                (device != null && (device.supportsSource(InputDevice.SOURCE_GAMEPAD) || device.supportsSource(InputDevice.SOURCE_JOYSTICK)));
        return gamepad ? mapping(event.getKeyCode()) != null : physicalKeyboard(device) && keyboardSymbol(event.getKeyCode()) != 0;
    }
    /**
     * One finger is the left mouse button where it touches. Two fingers dragged up or down turn the
     * mouse wheel under them (the Thor has no wheel, and some lists, such as the classless window's
     * class list, scroll only with one). The first finger's button waits {@link #TOUCH_SETTLE_MS}
     * for a second finger, or until the finger moves, so a scroll never clicks what it starts on.
     */
    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!controlsReady()) { endTouch(); return false; }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                touches++;
                requestFocus(); endTouch();
                touch = event.getPointerId(0);
                touchDownX = event.getX(0); touchDownY = event.getY(0);
                // The pointer moves there now; the button goes down once no second finger follows.
                boolean moved = act(() -> router.touch(touchDownX, touchDownY, getWidth(), getHeight(), frameWidth, frameHeight, false));
                postDelayed(pressTouch, TOUCH_SETTLE_MS);
                return moved;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (touch >= 0 && !touchPressed && !scrolling && event.getPointerCount() == 2) {
                    removeCallbacks(pressTouch);
                    scrolling = true; scrollY = averageY(event); scrollTravel = 0;
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (scrolling) return scroll(event);
                int index = event.findPointerIndex(touch);
                if (index < 0) return true;
                float x = event.getX(index), y = event.getY(index);
                if (!touchPressed) {
                    float dx = x - touchDownX, dy = y - touchDownY;
                    if (dx * dx + dy * dy <= touchSlop * touchSlop) return true;
                    // A drag: the button goes down where the finger did, then follows it.
                    removeCallbacks(pressTouch);
                    if (!pressTouchAt(touchDownX, touchDownY)) return false;
                }
                return act(() -> router.touch(x, y, getWidth(), getHeight(), frameWidth, frameHeight, true));
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (scrolling || touch < 0 || event.getPointerId(event.getActionIndex()) != touch) return true;
                return releaseTouch(event, event.getActionIndex());
            case MotionEvent.ACTION_UP:
                if (scrolling || touch < 0) { endTouch(); return true; }    // a scroll never clicks
                return releaseTouch(event, 0);
            case MotionEvent.ACTION_CANCEL:
                endTouch(); return act(router::release);
            default:
                return true;
        }
    }
    /** A tap shorter than the settle time presses and releases at once. */
    private boolean releaseTouch(MotionEvent event, int index) {
        removeCallbacks(pressTouch);
        float x = event.getX(index), y = event.getY(index);
        boolean result = (touchPressed || pressTouchAt(touchDownX, touchDownY))
                && act(() -> router.touch(x, y, getWidth(), getHeight(), frameWidth, frameHeight, false));
        endTouch(); performClick();
        return result;
    }
    private boolean pressTouchAt(float x, float y) {
        touchPressed = true;
        return act(() -> router.touch(x, y, getWidth(), getHeight(), frameWidth, frameHeight, true));
    }
    private boolean scroll(MotionEvent event) {
        if (event.getPointerCount() < 2) return true;
        float x = averageX(event), y = averageY(event);
        scrollTravel += y - scrollY; scrollY = y;
        float step = SCROLL_STEP_DP * getResources().getDisplayMetrics().density;
        int notches = (int)(scrollTravel / step);
        if (notches == 0) return true;
        scrollTravel -= notches * step;
        // Fingers moving down pull the content down, showing what is above: the wheel turns up.
        return act(() -> router.wheel(x, y, getWidth(), getHeight(), frameWidth, frameHeight, notches));
    }
    private void endTouch() {
        removeCallbacks(pressTouch);
        touch = -1; touchPressed = scrolling = false; scrollTravel = 0;
    }
    private static float averageX(MotionEvent event) {
        float sum = 0; for (int i = 0; i < event.getPointerCount(); i++) sum += event.getX(i);
        return sum / event.getPointerCount();
    }
    private static float averageY(MotionEvent event) {
        float sum = 0; for (int i = 0; i < event.getPointerCount(); i++) sum += event.getY(i);
        return sum / event.getPointerCount();
    }
    @Override public boolean performClick() { super.performClick(); return true; }
    @Override public boolean onCheckIsTextEditor() { return true; }
    @Override public InputConnection onCreateInputConnection(EditorInfo info) {
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        info.imeOptions = EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        final long generation = ++keyboardGeneration;
        return new BaseInputConnection(this, false) {
            private final KeyboardText.Composition composing = new KeyboardText.Composition();
            private boolean ready() {
                refreshImeVisibility();
                boolean valid = composing.isOpen() && !failed && keyboard && !sessionPaused && attached && surfaceReady && hasWindowFocus() && generation == keyboardGeneration;
                if (!valid) composing.invalidate();
                return valid;
            }
            private boolean submitEditor() {
                if(!ready())return false;
                boolean accepted=act(()->composing.submit(sink));
                if(accepted)hideKeyboard();
                return accepted;
            }
            @Override public void closeConnection() {
                composing.invalidate();
                super.closeConnection();
            }
            @Override public boolean commitText(CharSequence text, int position) {
                if (!ready()) { imeRefused++; return false; }
                boolean sent = act(() -> composing.commit(sink, text));
                if (sent) imeCommits++; else imeRefused++;
                return sent;
            }
            @Override public boolean setComposingText(CharSequence text, int position) {
                return ready() && composing.stage(text);
            }
            @Override public boolean finishComposingText() {
                return ready() && act(() -> composing.finish(sink));
            }
            @Override public boolean deleteSurroundingText(int before, int after) {
                if (!ready() || after != 0 || before < 0 || before > 64) return false;
                return act(() -> composing.delete(sink, before));
            }
            @Override public boolean performEditorAction(int action) {
                if(action!=EditorInfo.IME_ACTION_DONE&&action!=EditorInfo.IME_NULL)return false;
                return submitEditor();
            }
            @Override public boolean sendKeyEvent(KeyEvent event) {
                if (!ready()) return false;
                if (event.getAction() != KeyEvent.ACTION_DOWN) return true;
                if (event.getKeyCode() == KeyEvent.KEYCODE_DEL) return act(() -> composing.delete(sink, 1));
                if (event.getKeyCode() == KeyEvent.KEYCODE_ENTER) return submitEditor();
                int code = event.getUnicodeChar();
                if ((code & KeyCharacterMap.COMBINING_ACCENT) != 0 || !Character.isValidCodePoint(code)) {
                    if (events != null) events.rejected("Dead-key composition is not supported by this keyboard bridge");
                    return false;
                }
                return code != 0 && commitText(new String(Character.toChars(code)), 1);
            }
        };
    }
}
