package io.github.russianranger.esteria.core.input;

import io.github.russianranger.esteria.core.presentation.InputSink;
import java.io.IOException;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

/** Keyboard/mouse controller profiles. Confined to the presentation UI thread. */
public final class GameInputRouter {
    public enum Button { A, B, X, Y, LB, RB, START, SELECT, L3, R3, UP, DOWN, LEFT, RIGHT, LT, RT }
    /**
     * CLASSIC: the built-in mapping (Y switches between camera and pointer controls).
     * CONSOLEPORT: one fixed key per controller button, for the ConsolePort add-on, which binds
     * them itself. The keys are WoWpadX's defaults with the shoulders as Xbox-layout triggers
     * (LB, RB) and the triggers as modifiers (LT Shift, RT Ctrl); the Esteria controller setup
     * add-on gives ConsolePort the same calibration ({@link #CONSOLEPORT_CALIBRATION}).
     */
    public enum Layout { CLASSIC, CONSOLEPORT }
    private static final int ESC = 0xff1b, TAB = 0xff09, UP = 0xff52, DOWN = 0xff54,
            LEFT = 0xff51, RIGHT = 0xff53, SHIFT_L = 0xffe1, CONTROL_L = 0xffe3;
    /** X11 keysym of F1; F2..F12 follow it. */
    private static final int F1 = 0xffbe;
    /**
     * ConsolePort binding name → the WoW key this layout sends for it. Must match
     * profiles/esteria/addons/_EsteriaControllerSetup/Setup.lua.
     */
    public static final String CONSOLEPORT_CALIBRATION =
            "CP_R_UP=F9 CP_R_RIGHT=F10 CP_R_DOWN=F11 CP_R_LEFT=F12 CP_L_UP=F1 CP_L_RIGHT=F2 CP_L_DOWN=F3 CP_L_LEFT=F4 " +
            "CP_X_LEFT=F5 CP_X_RIGHT=F6 CP_T1=F7 CP_T2=F8";
    private final InputSink sink;
    private final EnumSet<Button> held = EnumSet.noneOf(Button.class);
    private final Set<Integer> keys = new HashSet<>();
    private Layout layout = Layout.CLASSIC;
    private boolean cursorMode, forward, backward, left, right, leftTrigger, rightTrigger;
    private boolean hatUp, hatDown, hatLeft, hatRight;
    private float cameraX, cameraY;
    private double remainderX, remainderY;
    private int mouseMask, touchMask;
    public GameInputRouter(InputSink sink) {
        if (sink == null) throw new IllegalArgumentException("A connected input sink is required");
        this.sink = sink;
    }
    private int lookPercent=100;
    public void setLookPercent(int percent){
        if(percent!=75 && percent!=100 && percent!=150)throw new IllegalArgumentException("Unsupported stick sensitivity");
        lookPercent=percent;
    }
    public Layout layout() { return layout; }
    /** Releases everything held under the previous layout before switching. */
    public void setLayout(Layout next) throws IOException {
        if (next == null) throw new IllegalArgumentException("A controller layout is required");
        if (next == layout) return;
        release(); layout = next; cursorMode = false;
    }
    /** Only deflected camera/pointer axes need integration on display frames. */
    public boolean hasStickMotion() { return cameraX != 0 || cameraY != 0; }
    public boolean cursorMode() { return cursorMode; }
    public void button(Button button, boolean down) throws IOException {
        boolean changed = down ? held.add(button) : held.remove(button);
        if (!changed) return;
        if (layout == Layout.CLASSIC && button == Button.Y && down) {
            boolean next = !cursorMode;
            release(); cursorMode = next; held.add(Button.Y);
        }
        updateKeys(); updateButtons();
    }
    /** Android axes are normalized by the adapter before reaching this method. */
    public void sticks(float moveX, float moveY, float lookX, float lookY, float triggerL, float triggerR) throws IOException {
        for (float value : new float[]{moveX, moveY, lookX, lookY, triggerL, triggerR})
            if (!Float.isFinite(value) || value < -1 || value > 1) throw new IOException("Invalid controller axis");
        forward = active(-moveY, forward); backward = active(moveY, backward);
        left = active(-moveX, left); right = active(moveX, right);
        cameraX = curve(lookX); cameraY = curve(lookY);
        leftTrigger = triggerL >= (leftTrigger ? .35f : .55f);
        rightTrigger = triggerR >= (rightTrigger ? .35f : .55f);
        updateKeys(); updateButtons();
    }
    public void hat(float x,float y)throws IOException{
        if(!Float.isFinite(x)||!Float.isFinite(y)||Math.abs(x)>1||Math.abs(y)>1)throw new IOException("Invalid controller hat");
        hatUp=y<-.5f;hatDown=y>.5f;hatLeft=x<-.5f;hatRight=x>.5f;updateKeys();
    }
    private static boolean active(float value, boolean previous) { return value >= (previous ? .15f : .25f); }
    private static float curve(float value) {
        float magnitude = Math.abs(value);
        if (magnitude <= .20f) return 0;
        float normalized = (magnitude - .20f) / .80f;
        return Math.copySign(normalized * normalized, value);
    }
    /** Frame-time integration prevents event frequency from changing camera speed. ConsolePort turns
     * the camera or moves the pointer itself, so its layout uses one speed between the two. */
    public void step(double elapsedSeconds) throws IOException {
        if (!Double.isFinite(elapsedSeconds) || elapsedSeconds < 0) throw new IOException("Invalid input elapsed time");
        int base = layout == Layout.CONSOLEPORT ? 900 : cursorMode ? 700 : 1000;
        double delta = Math.min(.05, elapsedSeconds), speed = base * lookPercent / 100.0;
        remainderX += cameraX * delta * speed; remainderY += cameraY * delta * speed;
        int dx = (int)remainderX, dy = (int)remainderY;
        remainderX -= dx; remainderY -= dy;
        if (dx != 0 || dy != 0) sink.relativeMotion(dx, dy);
    }
    private void updateKeys() throws IOException {
        Set<Integer> next = new HashSet<>();
        boolean consolePort = layout == Layout.CONSOLEPORT;
        if (forward) next.add(consolePort ? (int)'w' : cursorMode ? UP : (int)'w');
        if (backward) next.add(consolePort ? (int)'s' : cursorMode ? DOWN : (int)'s');
        if (left) next.add(consolePort ? (int)'a' : cursorMode ? LEFT : (int)'q');
        if (right) next.add(consolePort ? (int)'d' : cursorMode ? RIGHT : (int)'e');
        if(hatUp)next.add(binding(Button.UP));
        if(hatDown)next.add(binding(Button.DOWN));
        if(hatLeft)next.add(binding(Button.LEFT));
        if(hatRight)next.add(binding(Button.RIGHT));
        if (consolePort && leftTrigger) next.add(SHIFT_L);
        if (consolePort && rightTrigger) next.add(CONTROL_L);
        for (Button button : held) {
            int key = binding(button);
            if (key != 0) next.add(key);
        }
        // A modifier goes down before, and up after, the keys it modifies in the same change.
        for (boolean modifiers : new boolean[]{false, true})
            for (int key : new HashSet<>(keys))
                if (!next.contains(key) && modifier(key) == modifiers) { sink.key(key, false); keys.remove(key); }
        for (boolean modifiers : new boolean[]{true, false})
            for (int key : next)
                if (!keys.contains(key) && modifier(key) == modifiers) { sink.key(key, true); keys.add(key); }
    }
    private static boolean modifier(int key) { return key == SHIFT_L || key == CONTROL_L; }
    private int binding(Button button) {
        return layout == Layout.CONSOLEPORT ? consolePort(button) : classic(button, cursorMode);
    }
    private static int classic(Button button, boolean cursor) {
        switch (button) {
            case A: return cursor ? 0 : ' ';
            case B: return cursor ? ESC : '1';
            case X: return 'b';
            case LB: return TAB;
            case RB: return cursor ? 0xff0d : '2';
            case START: return ESC;
            case SELECT: return 'm';
            case L3: return 'j';
            case R3: return 'c';
            case UP: return cursor ? UP : '3';
            case RIGHT: return cursor ? RIGHT : '4';
            case DOWN: return cursor ? DOWN : '5';
            case LEFT: return cursor ? LEFT : '6';
            default: return 0;
        }
    }
    /** L3 and R3 are the left and right mouse buttons ({@link #desiredButtons}). */
    private static int consolePort(Button button) {
        switch (button) {
            case UP: return F1;          // CP_L_UP
            case RIGHT: return F1 + 1;   // CP_L_RIGHT
            case DOWN: return F1 + 2;    // CP_L_DOWN
            case LEFT: return F1 + 3;    // CP_L_LEFT
            case SELECT: return F1 + 4;  // CP_X_LEFT
            case START: return F1 + 5;   // CP_X_RIGHT
            case LB: return F1 + 6;      // CP_T1
            case RB: return F1 + 7;      // CP_T2
            case Y: return F1 + 8;       // CP_R_UP
            case B: return F1 + 9;       // CP_R_RIGHT
            case A: return F1 + 10;      // CP_R_DOWN
            case X: return F1 + 11;      // CP_R_LEFT
            case LT: return SHIFT_L;     // CP_M1
            case RT: return CONTROL_L;   // CP_M2
            default: return 0;
        }
    }
    private int desiredButtons() {
        int next = touchMask;
        if (layout == Layout.CONSOLEPORT) {
            if (held.contains(Button.L3)) next |= 1;
            if (held.contains(Button.R3)) next |= 4;
            return next;
        }
        if (leftTrigger || held.contains(Button.LT) || (cursorMode && held.contains(Button.A))) next |= 1;
        if (rightTrigger || held.contains(Button.RT) || (!cursorMode && hasStickMotion())) next |= 4;
        return next;
    }
    private void updateButtons() throws IOException {
        int next = desiredButtons();
        if (next != mouseMask) { sink.buttons(next); mouseMask = next; }
    }
    /** Coordinate conversion is independent of controller camera mode. */
    public void touch(float x, float y, int viewWidth, int viewHeight, int frameWidth, int frameHeight, boolean down) throws IOException {
        if (!Float.isFinite(x) || !Float.isFinite(y) || viewWidth <= 0 || viewHeight <= 0 || frameWidth <= 0 || frameHeight <= 0)
            throw new IOException("Presentation geometry is unavailable");
        int px = frameCoordinate(x, viewWidth, frameWidth);
        int py = frameCoordinate(y, viewHeight, frameHeight);
        touchMask = down ? 1 : 0;
        int next = desiredButtons();
        sink.pointer(px, py, next); mouseMask = next;
    }
    /** At most this many wheel notches per call; each is two button events in the bounded input queue. */
    public static final int MAX_WHEEL_NOTCHES = 6;
    /**
     * Mouse-wheel notches at a view position (a two-finger touch scroll): positive scrolls up (X11
     * button 4), negative down (button 5); Wine turns both into WM_MOUSEWHEEL for the frame under the
     * pointer. Buttons already held stay held.
     */
    public void wheel(float x, float y, int viewWidth, int viewHeight, int frameWidth, int frameHeight, int notches) throws IOException {
        if (!Float.isFinite(x) || !Float.isFinite(y) || viewWidth <= 0 || viewHeight <= 0 || frameWidth <= 0 || frameHeight <= 0)
            throw new IOException("Presentation geometry is unavailable");
        if (notches == 0) return;
        int steps = Math.min(MAX_WHEEL_NOTCHES, Math.abs(notches)), wheel = notches > 0 ? 8 : 16;
        int mask = desiredButtons();
        sink.pointer(frameCoordinate(x, viewWidth, frameWidth), frameCoordinate(y, viewHeight, frameHeight), mask);
        mouseMask = mask;
        for (int i = 0; i < steps; i++) { sink.buttons(mask | wheel); sink.buttons(mask); }
    }
    private static int frameCoordinate(float coordinate, int viewSize, int frameSize) {
        if (viewSize == 1) return 0;
        float fraction = Math.max(0, Math.min(1, coordinate / (viewSize - 1)));
        return Math.round(fraction * (frameSize - 1));
    }
    /** Call on focus loss, controller removal, cancellation, pause and shutdown. */
    public void release() throws IOException {
        held.clear(); keys.clear(); forward = backward = left = right = leftTrigger = rightTrigger = false;
        hatUp=hatDown=hatLeft=hatRight=false;
        cameraX = cameraY = 0; remainderX = remainderY = 0; mouseMask = touchMask = 0;
        sink.releaseAll();
    }
}
