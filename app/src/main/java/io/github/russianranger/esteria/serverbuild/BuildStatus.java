package io.github.russianranger.esteria.serverbuild;

import android.os.SystemClock;
import io.github.russianranger.esteria.core.serverbuild.BuildText;

/** The running build as the screens show it; written by the build, read by the UI. */
public final class BuildStatus {
    public static final BuildStatus CURRENT = new BuildStatus();

    public volatile boolean active;
    public volatile String label = "", step = "", what = "", detail = "", notice = "", storage = "", workers = "", outcome = "";
    public volatile long finished, total, elapsedMillis, availableBytes, buildBytes, startedAt;
    public volatile int allowed, max, running, requeues, processes;
    /** True when the outcome is a success (the screens show a check), false for a failure or a stop. */
    public volatile boolean succeeded;
    /** The last lines of the build's output, newest last (the bottom-screen monitor shows them). */
    private final java.util.ArrayDeque<String> recent = new java.util.ArrayDeque<>();
    /** Progress samples (elapsed realtime, finished) of the current count, for the time left. */
    private final java.util.ArrayDeque<long[]> samples = new java.util.ArrayDeque<>();
    private static final int RECENT_LINES = 10;
    private static final long RATE_WINDOW_MS = 10 * 60_000L, RATE_MINIMUM_MS = 90_000L;

    void begin(String label) {
        this.label = label;
        step = what = detail = notice = storage = workers = outcome = "";
        finished = total = elapsedMillis = availableBytes = buildBytes = 0;
        allowed = max = running = requeues = processes = 0;
        succeeded = false;
        synchronized (this) { recent.clear(); samples.clear(); }
        startedAt = SystemClock.elapsedRealtime();
        active = true;
    }
    /** A build whose build files are still being made: the screens show it as running. */
    public void preparing(String label, String step) { begin(label); step(step); }
    /** It could not start after all. */
    public void notStarted(String reason) { failed(reason); end(); }
    void step(String step) { this.step = step; what = ""; finished = total = 0; synchronized (this) { samples.clear(); } line("— " + step); }
    void progress(long finished, long total, String what) {
        if (total != this.total) synchronized (this) { samples.clear(); }   // a new pass counts again
        this.finished = finished; this.total = total; this.what = what;
        long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            long[] last = samples.peekLast();
            if (last == null || now - last[0] >= 5_000) samples.addLast(new long[]{now, finished});
            while (samples.size() > 2 && now - samples.peekFirst()[0] > RATE_WINDOW_MS) samples.removeFirst();
        }
        line("[" + finished + "/" + total + "] " + what);
    }
    /** One output line for the monitor's tail. */
    synchronized void line(String line) {
        if (line == null || line.isEmpty()) return;
        recent.addLast(line.length() > 200 ? line.substring(0, 200) : line);
        while (recent.size() > RECENT_LINES) recent.removeFirst();
    }
    public synchronized java.util.List<String> recentLines() { return new java.util.ArrayList<>(recent); }

    /**
     * Milliseconds left at the rate of the last ten minutes (at least 90 seconds of samples), or -1
     * while that is not known yet.
     */
    public long etaMillis() {
        long done = finished, all = total;
        if (all <= 0 || done >= all) return -1;
        synchronized (this) {
            long[] first = samples.peekFirst(), last = samples.peekLast();
            if (first == null || last == null || last[0] - first[0] < RATE_MINIMUM_MS || last[1] <= first[1]) return -1;
            double perMilli = (double) (last[1] - first[1]) / (last[0] - first[0]);
            return Math.round((all - done) / perMilli);
        }
    }

    /** "about 1 h 32 min left", or "" while unknown. */
    public String etaText() {
        long millis = etaMillis();
        if (millis < 0) return "";
        long minutes = Math.max(1, Math.round(millis / 60_000.0));
        return "about " + (minutes >= 60 ? (minutes / 60) + " h " + (minutes % 60) + " min" : minutes + " min") + " left";
    }

    /** Percent of the current count, or -1 without one. */
    public int percent() { long all = total; return all > 0 ? (int) (finished * 100 / all) : -1; }
    void detail(String detail) { this.detail = detail; line(detail); }
    /** A line that stays visible while the progress runs (a compile pass that runs what Android stopped). */
    void notice(String notice) { this.notice = notice; }
    void processes(int processes) { this.processes = processes; }
    /** A storage warning while it applies; empty when there is room again. */
    void storage(String storage) { this.storage = storage; }
    void elapsed(long millis) { elapsedMillis = millis; }
    void workers(int allowed, int max, String display, int running) { this.allowed = allowed; this.max = max; workers = display; this.running = running; }
    void memory(long available, long build, int requeues) { availableBytes = available; buildBytes = build; this.requeues = requeues; }
    void done(String summary) { outcome = summary; succeeded = true; }
    void failed(String reason) { outcome = reason == null ? "The build stopped" : reason; succeeded = false; }
    void end() { active = false; workers = ""; }

    /** "[1234/5678] Building CXX Player.cpp.o" while compiling, otherwise the step. */
    public String progressLine() {
        if (total > 0) return "[" + finished + "/" + total + "] " + what;
        return detail;
    }

    /** Several lines for the build screen. */
    public String describe() {
        if (!active) return outcome;
        StringBuilder text = new StringBuilder(label).append('\n').append(step);
        if (elapsedMillis > 0) text.append(" · ").append(BuildText.duration(elapsedMillis));
        if (total > 0) {
            String eta = etaText();
            text.append(String.format(java.util.Locale.ROOT, "\n%d of %d (%d%%)", finished, total, finished * 100 / total))
                .append(eta.isEmpty() ? "" : " · " + eta);
            if (!what.isEmpty()) text.append("\n").append(what);
        }
        if (!workers.isEmpty()) {
            text.append('\n').append(workers);
            if (running > 0) text.append(" · ").append(running).append(" running");
        }
        if (availableBytes > 0) text.append("\nFree memory ").append(BuildText.gib(availableBytes))
            .append(" · build jobs ").append(BuildText.gib(buildBytes));
        if (requeues > 0) text.append(" · requeued ").append(requeues);
        if (processes > 0) text.append(String.format(java.util.Locale.ROOT, "\nProcesses %d (Android's limit for an app: %d)",
            processes, io.github.russianranger.esteria.core.serverbuild.WorkerGovernor.PROCESS_LIMIT));
        if (!notice.isEmpty()) text.append('\n').append(notice);
        if (!storage.isEmpty()) text.append('\n').append(storage);
        if (!detail.isEmpty() && total == 0) text.append('\n').append(detail);
        return text.toString();
    }
}
