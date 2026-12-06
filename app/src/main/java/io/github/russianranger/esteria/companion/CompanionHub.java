package io.github.russianranger.esteria.companion;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;
import io.github.russianranger.esteria.core.companion.CompanionLink;
import io.github.russianranger.esteria.core.companion.CompanionState;
import io.github.russianranger.esteria.core.companion.CompanionWire;
import io.github.russianranger.esteria.core.presentation.InputSink;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The companion's state in this process: the session's {@link CompanionLink}, the latest of each add-on
 * message, and the client's textures (icons, map tiles) the screen has asked for. The game session starts
 * and stops it; the bottom screen reads it and listens for changes on the main thread.
 */
public final class CompanionHub {
    /** On the main thread, once per changed kind: link, quests, bags, map, pos, player, questinfo, iteminfo, use, texture. */
    public interface Listener { void changed(String kind); }

    /** The add-on's use key: ALT-CTRL-SHIFT-F12 as X keysyms (Alt_L, Control_L, Shift_L, F12). */
    private static final int[] USE_CHORD = {0xffe9, 0xffe3, 0xffe1, 0xffc9, 0xffc9, 0xffe1, 0xffe3, 0xffe9};
    private static final boolean[] USE_CHORD_DOWN = {true, true, true, true, false, false, false, false};
    private static final long USE_WINDOW_MS = 3000;
    private static final int TEXTURE_CACHE_BYTES = 24 << 20, MAX_MISSING = 4096, MAX_PENDING_TEXTURES = 512;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Object LOCK = new Object();
    private static final LruCache<String, Bitmap> TEXTURES = new LruCache<String, Bitmap>(TEXTURE_CACHE_BYTES) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
    };
    private static final Map<Integer, String> PENDING = new HashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger ADDON_ERRORS = new java.util.concurrent.atomic.AtomicInteger();
    private static final Set<String> MISSING = new LinkedHashSet<>();
    private static final Set<String> CHANGED = new LinkedHashSet<>();
    private static boolean deliveryPosted;
    private static int nextTexture = 1;

    private static CompanionLink link;
    private static Supplier<InputSink> input;
    private static Consumer<String> log;
    private static volatile String page = "";
    private static volatile CompanionState.Quests quests;
    private static volatile CompanionState.Bags bags;
    private static volatile CompanionState.GameMap map;
    private static volatile CompanionState.Position position;
    private static volatile CompanionState.Player player;
    private static volatile CompanionState.QuestInfo questInfo;
    private static volatile CompanionState.ItemInfo itemInfo;
    private static volatile CompanionState.Use use;
    /** The use the player asked for ("bag slot" or "quest id") and when; a reply only presses the key for it. */
    private static String wantedUse;
    private static long wantedAt;

    private CompanionHub() { }

    /** Starts the session's link; the client gets {@link CompanionLink#environment()}. */
    public static CompanionLink start(Consumer<String> sessionLog, Supplier<InputSink> sessionInput) throws IOException {
        synchronized (LOCK) {
            if (link != null) throw new IOException("A companion link is already running");
            clear();
            log = sessionLog;
            input = sessionInput;
            link = CompanionLink.open(new Events());
        }
        sessionLog.accept("Companion link listening for the game client");
        changed("link");
        return link;
    }

    /** Ends the session's link (null is ignored). */
    public static void stop(CompanionLink ended) {
        if (ended == null) return;
        synchronized (LOCK) {
            if (link != ended) return;
            link = null;
            input = null;
            clear();
        }
        ended.close();
        changed("link");
    }

    private static void clear() {
        PENDING.clear();
        MISSING.clear();
        TEXTURES.evictAll();
        quests = null; bags = null; map = null; position = null; player = null; questInfo = null; itemInfo = null; use = null;
        wantedUse = null;
    }

    /** A session with the companion on is running. */
    public static boolean active() { synchronized (LOCK) { return link != null; } }

    /** The game client is connected. */
    public static boolean connected() {
        CompanionLink current;
        synchronized (LOCK) { current = link; }
        return current != null && current.connected();
    }

    public static void listen(Listener listener) { LISTENERS.add(listener); }
    public static void unlisten(Listener listener) { LISTENERS.remove(listener); }

    public static CompanionState.Quests quests() { return quests; }
    public static CompanionState.Bags bags() { return bags; }
    public static CompanionState.GameMap map() { return map; }
    public static CompanionState.Position position() { return position; }
    public static CompanionState.Player player() { return player; }
    public static CompanionState.QuestInfo questInfo() { return questInfo; }
    public static CompanionState.ItemInfo itemInfo() { return itemInfo; }
    public static CompanionState.Use lastUse() { return use; }

    /** The page the screen shows: map, bags, quests, or "" when none (the add-on then sends no positions). */
    public static void page(String name) {
        page = name == null ? "" : name;
        command("page " + (page.isEmpty() ? "none" : page));
    }

    /** A command for the add-on; dropped when the client is not connected. */
    public static boolean command(String text) {
        CompanionLink current;
        synchronized (LOCK) { current = link; }
        return current != null && current.command(text);
    }

    /** Uses a bag item through the add-on's secure button. */
    public static boolean use(int bag, int slot) { return requestUse(bag + " " + slot, "use " + bag + " " + slot); }

    /** Uses a quest's item. */
    public static boolean useQuest(int quest) { return requestUse("quest " + quest, "usequest " + quest); }

    private static boolean requestUse(String what, String command) {
        synchronized (LOCK) {
            wantedUse = what;
            wantedAt = SystemClock.uptimeMillis();
        }
        return command(command);
    }

    /**
     * A texture from the client, scaled down by the client to no wider than {@code max} (0: full size), or
     * null until it arrives; the screen hears "texture" when it does. A texture the client lacks stays null.
     */
    public static Bitmap texture(String path, int max) {
        String normalized = CompanionWire.texturePath(path);
        if (normalized == null) return null;
        String key = normalized.toLowerCase(java.util.Locale.ROOT) + "@" + max;
        Bitmap cached = TEXTURES.get(key);
        if (cached != null) return cached;
        CompanionLink current;
        int id;
        synchronized (LOCK) {
            current = link;
            if (current == null || !current.connected() || MISSING.contains(key) || PENDING.containsValue(key)
                    || PENDING.size() >= MAX_PENDING_TEXTURES) return null;
            id = nextTexture++;
            PENDING.put(id, key);
        }
        if (!current.requestTexture(id, max, normalized)) {
            synchronized (LOCK) { PENDING.remove(id); }
        }
        return null;
    }

    /** For the support bundle: the mode's link counts (no token, no port). */
    public static Map<String, String> facts() {
        CompanionLink current;
        synchronized (LOCK) { current = link; }
        Map<String, String> facts = new TreeMap<>();
        facts.put("active", Boolean.toString(current != null));
        if (current != null) facts.putAll(current.facts());
        facts.put("texturesCachedKiB", Integer.toString(TEXTURES.size() >> 10));
        facts.put("addOnErrors", Integer.toString(ADDON_ERRORS.get()));
        return facts;
    }

    private static void changed(String kind) {
        synchronized (CHANGED) {
            CHANGED.add(kind);
            if (deliveryPosted) return;
            deliveryPosted = true;
        }
        MAIN.post(() -> {
            List<String> kinds;
            synchronized (CHANGED) {
                kinds = new ArrayList<>(CHANGED);
                CHANGED.clear();
                deliveryPosted = false;
            }
            for (String each : kinds) for (Listener listener : LISTENERS) listener.changed(each);
        });
    }

    private static void note(String line) {
        Consumer<String> sink;
        synchronized (LOCK) { sink = log; }
        if (sink != null) sink.accept(line);
    }

    /** Presses the add-on's use key for a ready reply the player asked for within the last few seconds. */
    private static void pressForUse(CompanionState.Use reply) {
        String what = reply.quest > 0 ? "quest " + reply.quest : reply.bag + " " + reply.slot;
        Supplier<InputSink> keys;
        synchronized (LOCK) {
            boolean wanted = what.equals(wantedUse) && SystemClock.uptimeMillis() - wantedAt <= USE_WINDOW_MS;
            wantedUse = null;
            if (!wanted || !reply.ok || !"ALT-CTRL-SHIFT-F12".equals(reply.key)) return;
            keys = input;
        }
        try {
            InputSink sink = keys == null ? null : keys.get();
            if (sink == null) throw new IOException("Game input is not ready");
            sink.keySequence(USE_CHORD, USE_CHORD_DOWN);
        } catch (IOException | RuntimeException failure) {
            note("Companion use key not sent: " + failure.getClass().getSimpleName());
        }
    }

    private static final class Events implements CompanionLink.Events {
        @Override public void connected() {
            synchronized (LOCK) { PENDING.clear(); }
            // A new connection is a new client: ask for everything and say which page shows.
            command("hello");
            if (!page.isEmpty()) command("page " + page);
            changed("link");
        }

        @Override public void disconnected() {
            synchronized (LOCK) { PENDING.clear(); }
            changed("link");
        }

        @Override public void message(String json) {
            Object value;
            try {
                value = CompanionState.parse(json);
            } catch (IOException damaged) {
                return;
            }
            if (value instanceof CompanionState.Ready) {
                if (!page.isEmpty()) command("page " + page);
            } else if (value instanceof CompanionState.Quests) {
                quests = (CompanionState.Quests) value; changed("quests");
            } else if (value instanceof CompanionState.Bags) {
                bags = (CompanionState.Bags) value; changed("bags");
            } else if (value instanceof CompanionState.GameMap) {
                map = (CompanionState.GameMap) value; changed("map");
            } else if (value instanceof CompanionState.Position) {
                position = (CompanionState.Position) value; changed("pos");
            } else if (value instanceof CompanionState.Player) {
                player = (CompanionState.Player) value; changed("player");
            } else if (value instanceof CompanionState.QuestInfo) {
                questInfo = (CompanionState.QuestInfo) value; changed("questinfo");
            } else if (value instanceof CompanionState.ItemInfo) {
                itemInfo = (CompanionState.ItemInfo) value; changed("iteminfo");
            } else if (value instanceof CompanionState.AddOnError) {
                CompanionState.AddOnError error = (CompanionState.AddOnError) value;
                ADDON_ERRORS.incrementAndGet();
                note("Companion add-on error in " + error.where + ": " + error.message);
            } else if (value instanceof CompanionState.Use) {
                use = (CompanionState.Use) value;
                pressForUse(use);
                changed("use");
            }
        }

        @Override public void texture(CompanionWire.Texture texture) {
            String key;
            synchronized (LOCK) {
                key = PENDING.remove(texture.id);
                if (key == null) return;
                if (!texture.available()) {
                    if (MISSING.size() >= MAX_MISSING) MISSING.clear();
                    MISSING.add(key);
                }
            }
            if (texture.available()) {
                Bitmap bitmap = Bitmap.createBitmap(texture.argb(), texture.width, texture.height, Bitmap.Config.ARGB_8888);
                TEXTURES.put(key, bitmap);
            }
            changed("texture");
        }

        @Override public void note(String line) { CompanionHub.note(line); }
    }
}
