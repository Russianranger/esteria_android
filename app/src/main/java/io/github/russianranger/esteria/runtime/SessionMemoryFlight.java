package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.system.Os;
import android.system.OsConstants;
import io.github.russianranger.esteria.core.diagnostics.LowMemoryKillerPolicy;
import io.github.russianranger.esteria.core.diagnostics.MemoryFlightRecorder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Four memory readings a second through a whole game session (start, client, closing) on a daemon thread,
 * in a {@link MemoryFlightRecorder} ring. A session that ends normally deletes its ring; one killed before
 * that leaves it, and the next session keeps it as the interrupted one for the support bundle.
 */
public final class SessionMemoryFlight {
    static final long INTERVAL_MS = 250;
    static final String LIVE = "session-memory-flight.txt", INTERRUPTED = "session-memory-flight.interrupted.txt";
    /** Bound of one support fact, as the other session memory facts. */
    static final int MAX_FACT = 8192;

    private final MemoryFlightRecorder recorder;
    private final ScheduledExecutorService timer;
    private final Path live;
    private volatile String stage = "startup";

    private SessionMemoryFlight(MemoryFlightRecorder recorder, Path live) {
        this.recorder = recorder;
        this.live = live;
        timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "esteria-memory-flight");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(() -> recorder.record(stage), 0, INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Keeps a ring left by a session that never finished as the interrupted one, then starts recording a
     * new ring. Null when the ring cannot be written: diagnostics never stop a session.
     */
    public static SessionMemoryFlight begin(Context context) {
        try {
            Path directory = context.getFilesDir().toPath(), live = directory.resolve(LIVE);
            if (Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS))
                Files.move(live, directory.resolve(INTERRUPTED), StandardCopyOption.REPLACE_EXISTING);
            long page = Os.sysconf(OsConstants._SC_PAGESIZE);
            MemoryFlightRecorder recorder = new MemoryFlightRecorder(Paths.get("/proc"), Paths.get("/sys"), android.os.Process.myPid(),
                page >= 1024 ? page / 1024 : 4, live, System::currentTimeMillis);
            return new SessionMemoryFlight(recorder, live);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    /** startup, client or closing. */
    public void stage(String stage) {
        this.stage = stage;
    }

    /** The session reached its end: stop, and delete the ring, which a finished session no longer needs. */
    public void finish() {
        timer.shutdownNow();
        try {
            timer.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        recorder.close();
        try {
            Files.deleteIfExists(live);
        } catch (IOException | RuntimeException ignored) {
            // A ring left behind is reported as interrupted once; it holds no private data.
        }
    }

    /**
     * Support facts: a ring still live without a running session (the app was ended before the session
     * finished), or the one kept as interrupted, as game.interruptedSession.memoryFlight; the running session's
     * as game.currentSession.memoryFlight. Lines oldest first, oldest dropped to stay within the bound.
     */
    public static void supportFacts(Context context, boolean sessionRunning, Map<String, String> facts) {
        try {
            Path directory = context.getFilesDir().toPath(), live = directory.resolve(LIVE);
            boolean liveRing = Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS);
            if (liveRing && sessionRunning) put(facts, "game.currentSession.memoryFlight", live);
            Path interrupted = liveRing && !sessionRunning ? live : directory.resolve(INTERRUPTED);
            if (Files.isRegularFile(interrupted, LinkOption.NOFOLLOW_LINKS)) put(facts, "game.interruptedSession.memoryFlight", interrupted);
        } catch (RuntimeException unavailable) {
            facts.put("game.memoryFlight", "unavailable");
        }
    }

    /**
     * The device's lmkd tuning that getprop shows this app (device.lowMemoryKiller, JSON): which of lmkd's
     * reasons can end a foreground app with memory still available depends on it (complete-stall time,
     * thrashing and swap-utilisation limits). "not readable" when the device shows none of it.
     */
    public static void lowMemoryKillerFacts(Context context, Map<String, String> facts) {
        Path listing = null;
        try {
            listing = Files.createTempFile(context.getCacheDir().toPath(), "getprop", ".txt");
            Process process = new ProcessBuilder("/system/bin/getprop").redirectErrorStream(true).redirectOutput(listing.toFile()).start();
            process.getOutputStream().close();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                facts.put("device.lowMemoryKiller", "unavailable");
                return;
            }
            if (Files.size(listing) > (1 << 20)) {
                facts.put("device.lowMemoryKiller", "unavailable");
                return;
            }
            Map<String, String> policy = LowMemoryKillerPolicy.parse(new String(Files.readAllBytes(listing), StandardCharsets.UTF_8));
            facts.put("device.lowMemoryKiller", policy.isEmpty() ? "not readable" : new JSONObject(policy).toString());
        } catch (IOException | RuntimeException unavailable) {
            facts.put("device.lowMemoryKiller", "unavailable");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            facts.put("device.lowMemoryKiller", "unavailable");
        } finally {
            if (listing != null) {
                try { Files.deleteIfExists(listing); } catch (IOException | RuntimeException ignored) { /* a cache file */ }
            }
        }
    }

    private static void put(Map<String, String> facts, String key, Path ring) {
        List<String> lines = new ArrayList<>(MemoryFlightRecorder.read(ring));
        if (lines.isEmpty()) return;
        String value = new JSONArray(lines).toString();
        while (value.length() > MAX_FACT && lines.size() > 1) {
            lines.remove(0);
            value = new JSONArray(lines).toString();
        }
        if (value.length() <= MAX_FACT) facts.put(key, value);
    }
}
