package io.github.russianranger.esteria.serverbuild;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import io.github.russianranger.esteria.core.serverbuild.BuildJournal;
import io.github.russianranger.esteria.core.serverbuild.BuildSlots;
import io.github.russianranger.esteria.core.serverbuild.BuildText;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.core.serverbuild.ProcessTree;
import io.github.russianranger.esteria.core.serverbuild.WorkerGovernor;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.runtime.ProotProcess;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Builds a kit's server on the device: the kit's pinned build environment as a PRoot root, the
 * kit mounted read-only in practice at /azm-kit, and the app's guest script running each step in
 * /work. Every step is resumable; during the compile the "Max allowed workers" governor samples
 * memory every second and moves the worker count (see {@link WorkerGovernor}). The build never
 * uses the network: the kit carries the source and every download the recipe needs.
 */
public final class ServerBuild {
    public static final String PREFERENCES = "server-builds", MAX_WORKERS = "maxWorkers";
    private static final int TIMELINE_LIMIT = 2000;
    private static final long JOB_WINDOW_MILLIS = 10 * 60_000;

    /** What a finished build produced and measured. */
    public static final class Result {
        public final Path receipt;
        public final String summary;
        Result(Path receipt, String summary) { this.receipt = receipt; this.summary = summary; }
    }

    private ServerBuild() { }

    public static int cores() { return Math.max(1, Runtime.getRuntime().availableProcessors()); }

    public static int suggestedMax(Context context) {
        ActivityManager.MemoryInfo memory = memory(context);
        return WorkerGovernor.suggestedMax(cores(), memory.totalMem, memory.threshold);
    }

    /** The person's "Max allowed workers" (1 to the number of cores); the suggestion until they choose. */
    public static int maxWorkers(Context context) {
        int value = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getInt(MAX_WORKERS, 0);
        if (value < 1) value = suggestedMax(context);
        return Math.max(1, Math.min(cores(), value));
    }

    public static void setMaxWorkers(Context context, int value) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putInt(MAX_WORKERS, Math.max(1, Math.min(cores(), value))).apply();
    }

    public static Path folder(Path root, KitManifest kit) { return root.resolve("builds").resolve(kit.kitId); }

    /** The kit's build journal, with a build Android stopped marked as such. */
    public static BuildJournal journal(Path root, KitManifest kit, boolean buildActiveHere) {
        try {
            Path file = folder(root, kit).resolve("journal.json");
            BuildJournal journal = BuildJournal.read(file);
            if (!buildActiveHere && journal.recoverAfterRestart()) journal.write(file);
            return journal;
        } catch (IOException unreadable) {
            BuildJournal empty = new BuildJournal();
            empty.result = "journal unreadable: " + unreadable.getMessage();
            return empty;
        }
    }

    /** Removes the kit's build folder (sources, objects, stage); receipts are kept. */
    public static void startOver(Path root, KitManifest kit) throws IOException {
        Path folder = folder(root, kit);
        for (String name : new String[]{"work", "sessions", "journal.json", "timeline.tsv"}) delete(folder.resolve(name));
    }

    public static Result run(Context context, Path root, KitManifest kit, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled) throws IOException {
        BuildStatus status = BuildStatus.CURRENT;
        Path kitFolder = BuildKits.store(root).installed(kit);
        if (kitFolder == null) throw new IOException("Import the build kit first (Setup → step 1 → Build the server on this device → Import build kit)");
        status.begin(kit.label);
        try {
            status.step("Preparing the build environment");
            BuildKits.prepareEnvironment(root, kit, kitFolder, (phase, path, done, total) -> {
                String line = "Installing the build environment…" + (total > 0 ? " " + (done >> 20) + " of " + (total >> 20) + " MB" : "");
                status.detail(line);
                if (progress != null) progress.update("server-build-environment", line, done, total);
            }, cancelled);
            Path folder = Files.createDirectories(folder(root, kit));
            Path work = Files.createDirectories(folder.resolve("work"));
            Path journalFile = folder.resolve("journal.json");
            requireStorage(folder);
            BuildJournal journal = BuildJournal.read(journalFile);
            journal.recoverAfterRestart();
            // Android ended the last compile: resume it one worker lower than it had.
            boolean resumedAfterKill = "stopped by Android".equals(journal.result) && journal.lastAllowed > 0;
            if (kit.kitId.equals(journal.kitId) && journal.started() && journal.next() == null) {
                // Build again: a finished build starts over from the pristine source (receipts stay).
                startOver(root, kit);
                work = Files.createDirectories(folder.resolve("work"));
                journal = new BuildJournal();
                resumedAfterKill = false;
            }
            if (!kit.kitId.equals(journal.kitId)) {
                journal = new BuildJournal();
                journal.kitId = kit.kitId;
                journal.label = kit.label;
                journal.createdAt = System.currentTimeMillis();
            }
            int max = maxWorkers(context);
            journal.maxWorkers = max;
            journal.result = "";
            journal.write(journalFile);
            BuildKits.installGuestScripts(context, work.resolve(".azm/bin"));
            Measurements measured = new Measurements();
            for (BuildJournal.Step step = journal.next(); step != null; step = journal.next()) {
                runStep(context, root, kit, kitFolder, folder, work, journal, journalFile, step, max,
                    resumedAfterKill && step == BuildJournal.Step.COMPILE, measured, progress, cancelled);
                resumedAfterKill = false;
            }
            Path receipt = receipt(context, kit, folder, work, journal, measured);
            journal.result = "built in " + BuildText.duration(journal.totalMillis());
            journal.write(journalFile);
            String summary = kit.label + " built on this device in " + BuildText.duration(journal.totalMillis())
                + (measured.minAvailable < Long.MAX_VALUE ? " · lowest free memory " + BuildText.gib(measured.minAvailable) : "")
                + (measured.requeues > 0 ? " · " + measured.requeues + " job(s) requeued" : "");
            status.done(summary);
            return new Result(receipt, summary);
        } catch (IOException | RuntimeException failure) {
            status.failed(failure.getMessage());
            throw failure;
        } finally {
            status.end();
        }
    }

    /** Peak and timeline measurements of the compile, for the receipt. */
    static final class Measurements {
        long minAvailable = Long.MAX_VALUE, peakBuildBytes, peakJobBytes, memTotal;
        int requeues, peakAllowed, peakProcesses;
        long minFreeStorage = Long.MAX_VALUE;
        final List<String> timeline = new ArrayList<>();
    }

    /** One guest command under PRoot: how it ended, its session folder and the lines it marked for the caller. */
    private static final class GuestRun {
        int exit;
        boolean stopped;
        /** Why the app stopped it by itself (storage), or null when the person stopped it. */
        String stopReason;
        Path session;
        long millis;
        final List<String> marked = new ArrayList<>();
    }

    /**
     * Runs {@code azm-build <command>} in the kit's environment, relaying ninja's progress and the script's
     * lines to the status until it exits or the person stops it. Lines starting with "azm-measure " are
     * kept for the caller. A running governor samples (and, for a compile, steers) the workers.
     */
    private static GuestRun runGuest(Context context, Path root, KitManifest kit, Path kitFolder, Path folder, Path work,
            String command, Map<String, String> extra, Governor governor, long baseMillis, String progressPhase,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        BuildStatus status = BuildStatus.CURRENT;
        GuestRun run = new GuestRun();
        run.session = newSession(folder, command);
        Map<String, String> environment = new TreeMap<>(extra);
        environment.put("AZM_KIT", BuildKits.KIT_MOUNT);
        List<ProotLaunch.Mount> mounts = Collections.singletonList(new ProotLaunch.Mount(kitFolder, BuildKits.KIT_MOUNT));
        BuildSlots slots = new BuildSlots(work.resolve(".azm/slots"));
        long began = SystemClock.elapsedRealtime();
        OwnedProcess process = ProotProcess.start(context, BuildKits.environmentInstaller(root), BuildKits.environmentPlan(kit),
            work, run.session, java.util.Arrays.asList("/bin/sh", "/work/.azm/bin/azm-build", command), environment, mounts, null);
        LogTail stdout = new LogTail(run.session.resolve("logs/stdout.log"));
        if (governor != null) governor.start();
        try {
            while (process.isAlive()) {
                if (cancelled != null && cancelled.isCancelled()) {
                    run.stopped = true;
                    break;
                }
                if (governor != null && governor.stopReason != null) {
                    run.stopped = true;
                    run.stopReason = governor.stopReason;
                    break;
                }
                relay(stdout, status, run);
                status.elapsed(SystemClock.elapsedRealtime() - began + baseMillis);
                if (progress != null) progress.update(progressPhase, status.progressLine(), status.finished, status.total);
                sleep(500);
            }
            if (run.stopped) {
                slots.stop();
                if (governor != null) governor.stopAllJobs();
                process.stop(Duration.ofSeconds(20));
            }
        } catch (IOException | RuntimeException error) {
            if (process.isAlive()) try { slots.stop(); process.stop(Duration.ofSeconds(20)); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        } finally {
            if (governor != null) governor.finish();
            run.millis = SystemClock.elapsedRealtime() - began;
        }
        relay(stdout, status, run);
        run.exit = run.stopped ? -1 : process.exitCode();
        return run;
    }

    private static void relay(LogTail stdout, BuildStatus status, GuestRun run) {
        for (String line : stdout.lines()) {
            long[] ninja = BuildText.ninjaProgress(line);
            if (ninja != null) status.progress(ninja[0], ninja[1], BuildText.ninjaWhat(line));
            else if (line.startsWith("azm-measure ")) run.marked.add(line);
            else if (line.startsWith("azm: some jobs failed or were stopped")) status.notice(line.substring(5));
            else if (line.startsWith("azm: ")) status.detail(line.substring(5));
            else if (line.startsWith("FAILED: ") || line.contains(" error: ") || line.startsWith("ninja: ")) status.line(line);
        }
    }

    private static void runStep(Context context, Path root, KitManifest kit, Path kitFolder, Path folder, Path work,
            BuildJournal journal, Path journalFile, BuildJournal.Step step, int max, boolean resumedAfterKill,
            Measurements measured, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        BuildStatus status = BuildStatus.CURRENT;
        BuildJournal.StepRecord record = journal.steps.get(step);
        record.status = "running";
        record.attempts++;
        record.detail = "";
        journal.running = true;
        journal.write(journalFile);
        status.step(step.label);
        Map<String, String> environment = new TreeMap<>();
        environment.put("AZM_JOBS", Integer.toString(max));
        environment.put("AZM_GOVERNED", "1");
        Governor governor = null;
        if (step == BuildJournal.Step.COMPILE) {
            WorkerGovernor policy = resumedAfterKill && journal.lastAllowed > 0
                ? WorkerGovernor.resumed(max, journal.lastAllowed) : new WorkerGovernor(max);
            BuildSlots slots = new BuildSlots(work.resolve(".azm/slots"));
            slots.prepare(policy.allowed());
            governor = new Governor(context, policy, slots, journal, journalFile, measured, folder.resolve("timeline.tsv"));
        }
        GuestRun run;
        try {
            run = runGuest(context, root, kit, kitFolder, folder, work, step.id, environment, governor, record.millis,
                "server-build-" + step.id, progress, cancelled);
        } catch (IOException | RuntimeException error) {
            record.status = "failed";
            record.detail = String.valueOf(error.getMessage());
            journal.running = false;
            journal.write(journalFile);
            throw error;
        }
        record.millis += run.millis;
        journal.running = false;
        if (run.stopped) {
            record.status = "stopped";
            journal.result = run.stopReason != null ? run.stopReason : "stopped";
            journal.write(journalFile);
            if (run.stopReason != null) throw new IOException(run.stopReason);
            throw new RuntimeWork.CancelledException();
        }
        if (run.exit != 0) {
            record.status = "failed";
            record.detail = failureText(run.session, run.exit);
            journal.result = step.label + " failed";
            journal.write(journalFile);
            throw new IOException(step.label + " failed: " + record.detail);
        }
        record.status = "done";
        journal.write(journalFile);
        pruneSessions(folder.resolve("sessions"), 12);
    }

    /** Objects compiled at each worker count by {@link #measure}. */
    public static final int MEASURE_OBJECTS = 12;

    /**
     * Storage: a build does not start with less than {@link #STORAGE_START_BYTES} free, warns below
     * {@link #STORAGE_WARN_BYTES} and stops (resumable) below {@link #STORAGE_STOP_BYTES}, before
     * the device itself runs out: a full phone misbehaves well beyond this app.
     */
    public static final long STORAGE_START_BYTES = 1L << 30, STORAGE_WARN_BYTES = 1536L << 20, STORAGE_STOP_BYTES = 600L << 20;

    /** Free storage where builds are kept. */
    public static long freeStorage(Path root) { return root.toFile().getUsableSpace(); }

    private static void requireStorage(Path folder) throws IOException {
        long free = freeStorage(folder);
        if (free < STORAGE_START_BYTES)
            throw new IOException("Only " + BuildText.gib(free) + " of storage is free; a build needs at least "
                + BuildText.gib(STORAGE_START_BYTES) + " to start (a full build of this server uses a few GB). Free some space first.");
    }

    /**
     * Phase 1's comparison: the same sample of objects compiled at each worker count, with the time and
     * the device's memory recorded for each. The source is prepared and configured first if needed; the
     * worker count is fixed for each run (no governor decisions), only sampled.
     */
    public static Result measure(Context context, Path root, KitManifest kit, int[] counts, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled) throws IOException {
        BuildStatus status = BuildStatus.CURRENT;
        Path kitFolder = BuildKits.store(root).installed(kit);
        if (kitFolder == null) throw new IOException("Import the build kit first (Setup → step 1 → Build the server on this device → Import build kit)");
        status.begin(kit.label + " · measuring workers");
        try {
            status.step("Preparing the build environment");
            BuildKits.prepareEnvironment(root, kit, kitFolder, (phase, path, done, total) -> status.detail(
                "Installing the build environment…" + (total > 0 ? " " + (done >> 20) + " of " + (total >> 20) + " MB" : "")), cancelled);
            Path folder = Files.createDirectories(folder(root, kit));
            Path work = Files.createDirectories(folder.resolve("work"));
            Path journalFile = folder.resolve("journal.json");
            requireStorage(folder);
            BuildJournal journal = BuildJournal.read(journalFile);
            journal.recoverAfterRestart();
            if (!kit.kitId.equals(journal.kitId)) {
                journal = new BuildJournal();
                journal.kitId = kit.kitId;
                journal.label = kit.label;
                journal.createdAt = System.currentTimeMillis();
            }
            journal.write(journalFile);
            BuildKits.installGuestScripts(context, work.resolve(".azm/bin"));
            Measurements unused = new Measurements();
            for (BuildJournal.Step step : new BuildJournal.Step[]{BuildJournal.Step.PREPARE, BuildJournal.Step.CONFIGURE})
                if (!"done".equals(journal.steps.get(step).status))
                    runStep(context, root, kit, kitFolder, folder, work, journal, journalFile, step, 1, false, unused, progress, cancelled);
            List<String> rows = new ArrayList<>();
            StringBuilder summary = new StringBuilder();
            for (int index = 0; index < counts.length; index++) {
                int jobs = counts[index];
                status.step(String.format(Locale.ROOT, "Measuring %d worker%s (%d of %d)", jobs, jobs == 1 ? "" : "s", index + 1, counts.length));
                Measurements measured = new Measurements();
                Governor sampler = new Governor(context, null, new BuildSlots(work.resolve(".azm/slots")), journal, journalFile,
                    measured, folder.resolve("timeline.tsv"));
                Map<String, String> environment = new TreeMap<>();
                environment.put("AZM_JOBS", Integer.toString(jobs));
                environment.put("AZM_MEASURE_OBJECTS", Integer.toString(MEASURE_OBJECTS));
                GuestRun run = runGuest(context, root, kit, kitFolder, folder, work, "measure", environment, sampler, 0,
                    "server-build-measure", progress, cancelled);
                if (run.stopped && run.stopReason != null) throw new IOException(run.stopReason);
                if (run.stopped) throw new RuntimeWork.CancelledException();
                if (run.exit != 0 || run.marked.isEmpty())
                    throw new IOException("Measuring " + jobs + " workers failed: " + failureText(run.session, run.exit));
                Map<String, String> fields = new TreeMap<>();
                for (String item : run.marked.get(run.marked.size() - 1).substring(12).trim().split("\\s+")) {
                    int equals = item.indexOf('=');
                    if (equals > 0) fields.put(item.substring(0, equals), item.substring(equals + 1));
                }
                long millis = Long.parseLong(fields.getOrDefault("millis", "0"));
                int objects = Integer.parseInt(fields.getOrDefault("objects", "0"));
                rows.add(String.format(Locale.ROOT, "{\"workers\": %d, \"objects\": %d, \"millis\": %d, \"lowestAvailableBytes\": %d, "
                    + "\"peakBuildBytes\": %d, \"peakJobBytes\": %d, \"memTotalBytes\": %d, \"peakProcesses\": %d}", jobs, objects, millis,
                    measured.minAvailable == Long.MAX_VALUE ? -1 : measured.minAvailable, measured.peakBuildBytes, measured.peakJobBytes,
                    measured.memTotal, measured.peakProcesses));
                String line = String.format(Locale.ROOT, "%d worker%s: %d objects in %s · lowest free %s · jobs peak %s", jobs,
                    jobs == 1 ? "" : "s", objects, BuildText.duration(millis),
                    measured.minAvailable == Long.MAX_VALUE ? "?" : BuildText.gib(measured.minAvailable), BuildText.gib(measured.peakBuildBytes));
                summary.append(summary.length() == 0 ? "" : "\n").append(line);
                status.detail(summary.toString());
                writeMeasurements(context, kit, folder, rows);
            }
            String text = "Worker measurement (" + MEASURE_OBJECTS + " objects of " + kit.label + "):\n" + summary;
            status.done(text);
            return new Result(writeMeasurements(context, kit, folder, rows), text);
        } catch (IOException | RuntimeException failure) {
            status.failed(failure.getMessage());
            throw failure;
        } finally {
            status.end();
        }
    }

    private static Path measurementFile;

    private static synchronized Path writeMeasurements(Context context, KitManifest kit, Path folder, List<String> rows) throws IOException {
        Path directory = Files.createDirectories(folder.resolve("measurements"));
        if (measurementFile == null || !measurementFile.startsWith(directory) || rows.size() == 1)
            measurementFile = directory.resolve(System.currentTimeMillis() + ".json");
        String text = "{\n  \"formatVersion\": 1,\n  \"scope\": \"azerrothmulti-worker-measurement\",\n  \"kitId\": \"" + kit.kitId
            + "\",\n  \"label\": " + BuildText.json(kit.label) + ",\n  \"device\": {\"model\": "
            + BuildText.json(Build.MANUFACTURER + " " + Build.MODEL) + ", \"cores\": " + cores() + ", \"sdk\": " + Build.VERSION.SDK_INT
            + "},\n  \"objectsPerRun\": " + MEASURE_OBJECTS + ",\n  \"networkSeal\": " + BuildText.json(sealState(folder.resolve("work")))
            + ",\n  \"runs\": [\n    " + String.join(",\n    ", rows) + "\n  ]\n}\n";
        Files.write(measurementFile, text.getBytes(StandardCharsets.UTF_8));
        return measurementFile;
    }

    /** The newest worker measurement's text, or null. */
    public static String latestMeasurement(Path root, KitManifest kit) {
        Path directory = folder(root, kit).resolve("measurements");
        List<Path> all = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, "*.json")) { for (Path entry : entries) all.add(entry); }
        catch (IOException none) { return null; }
        if (all.isEmpty()) return null;
        Collections.sort(all);
        try { return new String(Files.readAllBytes(all.get(all.size() - 1)), StandardCharsets.UTF_8); }
        catch (IOException unreadable) { return null; }
    }

    /**
     * The governor's sampling loop for one compile: memory from /proc/meminfo and Android, the jobs
     * holding slots from the slot folder, their memory from /proc, then the decision applied to
     * the slot folder (and a requeue, when memory drops sharply).
     */
    private static final class Governor implements Runnable {
        private final Context context;
        private final WorkerGovernor policy;
        private final BuildSlots slots;
        private final BuildJournal journal;
        private final Path journalFile, timeline;
        private final Measurements measured;
        private final long pageBytes;
        private final Deque<long[]> largestJobs = new ArrayDeque<>();
        private final Map<Long, Long> launcherStarts = new HashMap<>();
        private volatile boolean running = true;
        /** Set when the governor stops the build by itself (storage running out); the run loop ends it. */
        volatile String stopReason;
        private long storageAt = Long.MIN_VALUE;
        private Thread thread;
        private long threshold, thresholdAt = Long.MIN_VALUE, journalAt;
        private final long began = SystemClock.elapsedRealtime();

        Governor(Context context, WorkerGovernor policy, BuildSlots slots, BuildJournal journal, Path journalFile,
                Measurements measured, Path timeline) {
            this.context = context; this.policy = policy; this.slots = slots; this.journal = journal;
            this.journalFile = journalFile; this.measured = measured; this.timeline = timeline;
            long page = Os.sysconf(OsConstants._SC_PAGESIZE);
            this.pageBytes = page > 0 ? page : 4096;
        }

        void start() {
            thread = new Thread(this, "azm-worker-governor");
            thread.setDaemon(true);
            thread.start();
        }

        void finish() {
            running = false;
            if (thread != null) {
                thread.interrupt();
                try { thread.join(3000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }

        @Override public void run() {
            BuildStatus status = BuildStatus.CURRENT;
            if (policy != null)
                status.workers(policy.allowed(), policy.max(), WorkerGovernor.display(policy.allowed(), policy.max(), policy.state()), 0);
            while (running) {
                try {
                    tick(status);
                } catch (IOException | RuntimeException error) {
                    status.detail("Worker governor: " + error.getMessage());
                }
                try { Thread.sleep(1000); } catch (InterruptedException interrupted) { return; }
            }
        }

        private void tick(BuildStatus status) throws IOException {
            long now = SystemClock.elapsedRealtime();
            if (policy != null) {
                int setting = maxWorkers(context);
                if (setting != policy.max()) policy.setMax(setting);
            }
            if (storageAt == Long.MIN_VALUE || now - storageAt >= 10_000) {
                storageAt = now;
                long free = freeStorage(journalFile.getParent());
                measured.minFreeStorage = Math.min(measured.minFreeStorage, free);
                if (free < STORAGE_STOP_BYTES && stopReason == null) {
                    stopReason = "Stopped: only " + BuildText.gib(free) + " of storage is left. Free some space, then Resume; "
                        + "the finished objects are kept.";
                    status.storage(stopReason);
                } else if (free < STORAGE_WARN_BYTES) {
                    status.storage("Storage is low: " + BuildText.gib(free) + " left (the build stops below "
                        + BuildText.gib(STORAGE_STOP_BYTES) + ")");
                } else {
                    status.storage("");
                }
            }
            long[] memory = BuildText.memInfo(new String(Files.readAllBytes(Paths.get("/proc/meminfo")), StandardCharsets.US_ASCII));
            if (memory == null) return;
            if (thresholdAt == Long.MIN_VALUE || now - thresholdAt > 10_000) { threshold = memory(context).threshold; thresholdAt = now; }
            List<BuildSlots.Job> jobs = slots.jobs();
            ProcessTree tree = ProcessTree.read(Paths.get("/proc"), pageBytes);
            long[] jobBytes = new long[jobs.size()];
            long total = 0, largest = 0;
            for (int i = 0; i < jobs.size(); i++) {
                jobBytes[i] = tree.treeBytes(jobs.get(i).launcherPid);
                total += jobBytes[i];
                largest = Math.max(largest, jobBytes[i]);
            }
            largestJobs.addLast(new long[]{now, largest});
            while (!largestJobs.isEmpty() && now - largestJobs.peekFirst()[0] > JOB_WINDOW_MILLIS) largestJobs.removeFirst();
            long recentLargest = 0;
            for (long[] item : largestJobs) recentLargest = Math.max(recentLargest, item[1]);
            measured.memTotal = memory[0];
            measured.minAvailable = Math.min(measured.minAvailable, memory[1]);
            measured.peakBuildBytes = Math.max(measured.peakBuildBytes, total);
            measured.peakJobBytes = Math.max(measured.peakJobBytes, largest);
            // Every process the app has started (PRoot and the build below it): Android 12 and later stop
            // an app's child processes beyond its limit, so the receipt keeps the peak.
            int processes = tree.descendants(android.os.Process.myPid()).size();
            measured.peakProcesses = Math.max(measured.peakProcesses, processes);
            status.processes(processes);
            if (policy == null) {
                // Measuring: the worker count is fixed; only memory is recorded.
                int allowed = slots.allowed();
                status.workers(allowed, allowed, String.format(Locale.ROOT, "Workers: %d (fixed for this measurement)", allowed), jobs.size());
                status.memory(memory[1], total, slots.requeued());
                return;
            }
            WorkerGovernor.Decision decision = policy.update(new WorkerGovernor.Sample(now, memory[0], memory[1], threshold,
                recentLargest, jobBytes));
            if (decision.changed || slots.allowed() != decision.allowed) slots.setAllowed(decision.allowed);
            if (decision.requeueNewest && !jobs.isEmpty()) requeue(jobs.get(jobs.size() - 1), tree);
            measured.peakAllowed = Math.max(measured.peakAllowed, decision.allowed);
            if (decision.changed || decision.requeueNewest) {
                String row = String.format(Locale.ROOT, "%d\t%d\t%d\t%s\t%d\t%d%s", (now - began) / 1000, decision.allowed,
                    jobs.size(), decision.state.name(), memory[1] >> 20, total >> 20, decision.requeueNewest ? "\trequeue" : "");
                if (measured.timeline.size() < TIMELINE_LIMIT) measured.timeline.add(row);
                try { Files.write(timeline, (row + "\n").getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); }
                catch (IOException ignored) { /* the timeline is evidence only */ }
            }
            journal.lastAllowed = decision.allowed;
            if (now - journalAt > 10_000) {
                journalAt = now;
                journal.write(journalFile);
            }
            status.workers(decision.allowed, decision.max, decision.display(), jobs.size());
            status.memory(memory[1], total, slots.requeued());
        }

        /** Stops the newest job's compiler or linker; its launcher gives the slot back and runs it again. */
        private void requeue(BuildSlots.Job job, ProcessTree tree) throws IOException {
            ProcessTree.Process launcher = tree.get(job.launcherPid);
            if (launcher == null) return;
            Long known = launcherStarts.putIfAbsent(launcher.pid, launcher.startTicks);
            if (known != null && known != launcher.startTicks) return; // the id now belongs to another process
            slots.requeue(job.slot);
            for (ProcessTree.Process child : tree.descendants(launcher.pid)) android.os.Process.sendSignal((int) child.pid, OsConstants.SIGKILL);
            measured.requeues++;
            BuildStatus.CURRENT.detail("Memory dropped sharply: the newest job was stopped and requeued");
        }

        /** On a stop: every running job's processes end now; waiting jobs see the stop marker. */
        void stopAllJobs() {
            try {
                ProcessTree tree = ProcessTree.read(Paths.get("/proc"), pageBytes);
                for (BuildSlots.Job job : slots.jobs())
                    for (ProcessTree.Process child : tree.descendants(job.launcherPid))
                        android.os.Process.sendSignal((int) child.pid, OsConstants.SIGKILL);
            } catch (IOException | RuntimeException ignored) {
                // The PRoot stop below ends what remains.
            }
        }
    }

    /** New complete lines of a growing log, read from where the last call stopped. */
    private static final class LogTail {
        private final Path file;
        private long offset;
        private final StringBuilder partial = new StringBuilder();
        LogTail(Path file) { this.file = file; }
        List<String> lines() {
            List<String> lines = new ArrayList<>();
            try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
                long length = input.length();
                if (length < offset) offset = 0;
                long available = Math.min(length - offset, 4L << 20);
                if (available <= 0) return lines;
                byte[] bytes = new byte[(int) available];
                input.seek(offset);
                input.readFully(bytes);
                offset += available;
                partial.append(new String(bytes, StandardCharsets.UTF_8));
                int start = 0;
                for (int newline; (newline = partial.indexOf("\n", start)) >= 0; start = newline + 1)
                    lines.add(partial.substring(start, newline).replace("\r", ""));
                partial.delete(0, start);
                if (partial.length() > 65536) partial.setLength(0);
            } catch (IOException notYet) {
                // The log appears once the process writes.
            }
            return lines;
        }
    }

    /** The lines that explain a failed step: ninja's FAILED block or the script's error, and the tail of stderr. */
    private static String failureText(Path session, int exit) {
        List<String> out = tail(session.resolve("logs/stdout.log"), 400);
        StringBuilder text = new StringBuilder();
        int failed = -1;
        for (int i = 0; i < out.size(); i++) if (out.get(i).startsWith("FAILED:") || out.get(i).startsWith("azm: error:")) failed = i;
        if (failed >= 0) for (int i = failed; i < Math.min(out.size(), failed + 8); i++) text.append(out.get(i)).append('\n');
        List<String> err = tail(session.resolve("logs/stderr.log"), 6);
        for (String line : err) text.append(line).append('\n');
        // Revision 9: say where the build tried to reach; nothing was downloaded.
        List<String> network = tail(session.getParent().getParent().resolve("work/.azm/network.log"), 5);
        for (String line : network) {
            String[] parts = line.split("\t");
            if (parts.length >= 2) text.append("Blocked network access (no downloads during builds): ").append(parts[0]).append(' ')
                .append(parts[1]).append(parts.length > 2 ? " by " + parts[2] : "").append('\n');
        }
        String result = text.toString().trim();
        if (result.isEmpty()) result = "exit " + exit;
        return result.length() > 900 ? result.substring(result.length() - 900) : result;
    }

    private static List<String> tail(Path file, int lines) {
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            long length = input.length(), start = Math.max(0, length - 256 * 1024);
            byte[] bytes = new byte[(int) (length - start)];
            input.seek(start);
            input.readFully(bytes);
            String[] all = new String(bytes, StandardCharsets.UTF_8).split("\n");
            List<String> result = new ArrayList<>();
            for (int i = Math.max(0, all.length - lines); i < all.length; i++) result.add(all[i]);
            return result;
        } catch (IOException missing) {
            return Collections.emptyList();
        }
    }

    private static Path receipt(Context context, KitManifest kit, Path folder, Path work, BuildJournal journal, Measurements measured)
            throws IOException {
        Path receipts = Files.createDirectories(folder.resolve("receipts"));
        StringBuilder outputs = new StringBuilder();
        Path sums = work.resolve(".azm/outputs.sha256");
        if (Files.isRegularFile(sums, LinkOption.NOFOLLOW_LINKS)) {
            for (String line : new String(Files.readAllBytes(sums), StandardCharsets.UTF_8).split("\n")) {
                String[] parts = line.trim().split("\\s+", 2);
                if (parts.length != 2 || !parts[0].matches("[0-9a-f]{64}")) continue;
                outputs.append(outputs.length() == 0 ? "" : ",\n    ").append("{\"path\": ").append(BuildText.json(parts[1]))
                    .append(", \"sha256\": \"").append(parts[0]).append("\"}");
            }
        }
        StringBuilder steps = new StringBuilder();
        for (Map.Entry<BuildJournal.Step, BuildJournal.StepRecord> item : journal.steps.entrySet())
            steps.append(steps.length() == 0 ? "" : ", ").append(BuildText.json(item.getKey().id)).append(": ")
                .append(item.getValue().millis);
        StringBuilder timeline = new StringBuilder();
        for (String row : measured.timeline) timeline.append(timeline.length() == 0 ? "" : ",\n    ").append(BuildText.json(row));
        String text = "{\n  \"formatVersion\": 1,\n  \"scope\": \"azerrothmulti-on-device-server-build\",\n"
            + "  \"kitId\": \"" + kit.kitId + "\",\n  \"label\": " + BuildText.json(kit.label) + ",\n"
            + "  \"serverCommit\": \"" + kit.serverCommit + "\",\n"
            + "  \"environmentArchiveSha256\": \"" + kit.environment.archiveSha256 + "\",\n"
            + "  \"device\": {\"model\": " + BuildText.json(Build.MANUFACTURER + " " + Build.MODEL) + ", \"cores\": " + cores()
            + ", \"memTotalBytes\": " + measured.memTotal + ", \"sdk\": " + Build.VERSION.SDK_INT + "},\n"
            + "  \"maxWorkers\": " + journal.maxWorkers + ",\n  \"peakAllowedWorkers\": " + measured.peakAllowed + ",\n"
            + "  \"stepMillis\": {" + steps + "},\n  \"totalMillis\": " + journal.totalMillis() + ",\n"
            + "  \"interruptions\": " + journal.interruptions + ",\n  \"requeues\": " + measured.requeues + ",\n"
            + "  \"lowestAvailableBytes\": " + (measured.minAvailable == Long.MAX_VALUE ? -1 : measured.minAvailable) + ",\n"
            + "  \"peakBuildBytes\": " + measured.peakBuildBytes + ",\n  \"peakJobBytes\": " + measured.peakJobBytes + ",\n"
            + "  \"peakProcesses\": " + measured.peakProcesses + ",\n  \"compilePasses\": " + compilePasses(work) + ",\n"
            + "  \"lowestFreeStorageBytes\": " + (measured.minFreeStorage == Long.MAX_VALUE ? -1 : measured.minFreeStorage) + ",\n"
            + "  \"workBytes\": {\"src\": " + treeBytes(work.resolve("src")) + ", \"deps\": " + treeBytes(work.resolve("deps"))
            + ", \"build\": " + treeBytes(work.resolve("build")) + ", \"stage\": " + treeBytes(work.resolve("stage")) + "},\n"
            + "  \"workerTimeline\": [\n    " + timeline + "\n  ],\n"
            + "  \"workerTimelineColumns\": \"seconds, allowed, running, state, availableMiB, jobsMiB[, requeue]\",\n"
            + "  \"outputs\": [\n    " + outputs + "\n  ],\n"
            + "  \"networkAttemptsBlocked\": " + tail(work.resolve(".azm/network.log"), 100000).size() + ",\n"
            + "  \"networkSeal\": " + BuildText.json(sealState(work)) + ",\n"
            + "  \"networkUsed\": false,\n  \"gameplayQualified\": false\n}\n";
        Path receipt = receipts.resolve(System.currentTimeMillis() + ".json");
        Files.write(receipt, text.getBytes(StandardCharsets.UTF_8));
        return receipt;
    }

    /**
     * Whether the last step ran under the socket seal: "seccomp" (no process of the build could open an
     * Internet socket) or "unavailable: why" (the no-network library alone refused downloads).
     */
    static String sealState(Path work) {
        Path state = work.resolve(".azm/state/seal");
        try {
            String text = new String(Files.readAllBytes(state), StandardCharsets.UTF_8).trim();
            return text.length() > 300 ? text.substring(0, 300) : text;
        } catch (IOException unknown) {
            return "unknown";
        }
    }

    /** Bytes of the regular files under a folder (links not followed), or -1 when it cannot be read. */
    static long treeBytes(Path folder) {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return 0;
        long[] total = {0};
        try {
            Files.walkFileTree(folder, new java.nio.file.SimpleFileVisitor<Path>() {
                @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attributes) {
                    if (attributes.isRegularFile()) total[0] += attributes.size();
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException failure) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
            return total[0];
        } catch (IOException unreadable) {
            return -1;
        }
    }

    /** How many compile passes the last compile needed (azm-build writes a line per extra pass). */
    private static int compilePasses(Path work) {
        Path state = work.resolve(".azm/state/compile.passes");
        try { return Integer.parseInt(new String(Files.readAllBytes(state), StandardCharsets.US_ASCII).trim()); }
        catch (IOException | NumberFormatException unknown) { return 1; }
    }

    private static Path newSession(Path folder, String name) throws IOException {
        Path sessions = Files.createDirectories(folder.resolve("sessions"));
        return Files.createDirectory(sessions.resolve(System.currentTimeMillis() + "-" + name),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static void pruneSessions(Path sessions, int keep) {
        List<Path> all = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(sessions)) { for (Path entry : entries) all.add(entry); }
        catch (IOException ignored) { return; }
        Collections.sort(all);
        for (int i = 0; i < all.size() - keep; i++) try { delete(all.get(i)); } catch (IOException ignored) { /* best effort */ }
    }

    /** The journal as stored, without marking a running build as stopped (for readers that must not write). */
    public static BuildJournal peekJournal(Path root, KitManifest kit) {
        try { return BuildJournal.read(folder(root, kit).resolve("journal.json")); }
        catch (IOException unreadable) { return new BuildJournal(); }
    }

    /** "1,234 of 2,611 (47%)" from the newest step's output, or "" when it has no compile progress. */
    public static String lastProgress(Path root, KitManifest kit) {
        Path sessions = folder(root, kit).resolve("sessions");
        List<Path> all = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(sessions)) { for (Path entry : entries) all.add(entry); }
        catch (IOException none) { return ""; }
        Collections.sort(all);
        for (int i = all.size() - 1; i >= 0; i--) {
            List<String> lines = tail(all.get(i).resolve("logs/stdout.log"), 400);
            for (int j = lines.size() - 1; j >= 0; j--) {
                long[] ninja = BuildText.ninjaProgress(lines.get(j));
                if (ninja != null && ninja[1] > 0)
                    return String.format(Locale.ROOT, "%,d of %,d (%d%%)", ninja[0], ninja[1], ninja[0] * 100 / ninja[1]);
            }
        }
        return "";
    }

    /** One past build or measurement, newest first in {@link #history}. */
    public static final class Record {
        public final String kind, outcome;
        public final long finishedAt, millis, peakBuildBytes;
        public final int maxWorkers, passes, peakProcesses;
        Record(String kind, String outcome, long finishedAt, long millis, long peakBuildBytes, int maxWorkers, int passes, int peakProcesses) {
            this.kind = kind; this.outcome = outcome; this.finishedAt = finishedAt; this.millis = millis;
            this.peakBuildBytes = peakBuildBytes; this.maxWorkers = maxWorkers; this.passes = passes; this.peakProcesses = peakProcesses;
        }
    }

    /** Receipts of finished builds, newest first (at most {@code limit}). */
    public static List<Record> history(Path root, KitManifest kit, int limit) {
        Path receipts = folder(root, kit).resolve("receipts");
        List<Path> all = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(receipts, "*.json")) { for (Path entry : entries) all.add(entry); }
        catch (IOException none) { return Collections.emptyList(); }
        Collections.sort(all, Collections.reverseOrder());
        List<Record> records = new ArrayList<>();
        for (Path file : all) {
            if (records.size() >= limit) break;
            try {
                if (Files.size(file) > 256 * 1024) continue;
                Object value = io.github.russianranger.esteria.core.companion.CompanionJson.parse(
                    new String(Files.readAllBytes(file), StandardCharsets.UTF_8), 256 * 1024, "Receipt");
                if (!(value instanceof Map)) continue;
                @SuppressWarnings("unchecked") Map<String, Object> receipt = (Map<String, Object>) value;
                records.add(new Record("build", "built", Files.getLastModifiedTime(file).toMillis(),
                    number(receipt, "totalMillis"), number(receipt, "peakBuildBytes"), (int) number(receipt, "maxWorkers"),
                    (int) Math.max(1, number(receipt, "compilePasses")), (int) number(receipt, "peakProcesses")));
            } catch (IOException | RuntimeException unreadable) {
                // A receipt this version cannot read is left out of the history, not deleted.
            }
        }
        return records;
    }

    private static long number(Map<String, Object> object, String key) {
        Object value = object.get(key);
        return value instanceof Double ? Math.round((Double) value) : 0;
    }

    /** The newest receipt's text, or null. */
    public static String latestReceipt(Path root, KitManifest kit) {
        Path receipts = folder(root, kit).resolve("receipts");
        List<Path> all = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(receipts, "*.json")) { for (Path entry : entries) all.add(entry); }
        catch (IOException none) { return null; }
        if (all.isEmpty()) return null;
        Collections.sort(all);
        try { return new String(Files.readAllBytes(all.get(all.size() - 1)), StandardCharsets.UTF_8); }
        catch (IOException unreadable) { return null; }
    }

    // ---------------------------------------------------------------------------------------------
    // Using a build: the profile's server programs from this device, with a way back where there is one.

    /**
     * Where the active profile keeps the server programs built on this device that it runs, and the
     * pointer to them (absent: the bundled ones). Both are in the profile's own state, so each named
     * profile has its own choice and its copy parks and returns with it when profiles switch.
     */
    public static final String BUILT_SERVER = "state/built-server", PROGRAMS_POINTER = BUILT_SERVER + "/programs.json";
    static final String[] SERVER_PROGRAMS = {"bin/authserver", "bin/worldserver", "bin/dbimport"};
    static final String[] SERVER_CONFIGURATIONS = {"etc/authserver.conf.dist", "etc/worldserver.conf.dist", "etc/dbimport.conf.dist"};

    /**
     * Copies the finished build's server programs and their configuration templates into a folder the
     * profile mounts (with the source commit they were built from), and points the profile at it. A
     * recipe whose server the APK carries keeps its bundled programs installed ({@code bundledPrograms},
     * which also give the build the bundle's own source pin): {@link #useBundled} goes back to them.
     */
    public static String deploy(Context context, Path root, KitManifest kit, Path bundledPrograms, String profileRevision,
            io.github.russianranger.esteria.core.profile.ServerRecipe recipe) throws IOException {
        if (!kit.profile.equals(recipe.id) && !kit.kit.equals(recipe.kit)) throw new IOException("This kit builds another profile's server");
        if (!kit.serverCommit.equals(profileRevision))
            throw new IOException("This build is server commit " + kit.shortCommit() + "; this profile runs "
                + profileRevision.substring(0, Math.min(8, profileRevision.length())));
        Path folder = folder(root, kit);
        BuildJournal journal = BuildJournal.read(folder.resolve("journal.json"));
        if (!kit.kitId.equals(journal.kitId) || journal.next() != null) throw new IOException("Finish the build first");
        Path stage = folder.resolve("work/stage");
        Path lock = bundledPrograms == null ? null : bundledPrograms.resolve("provenance/sources.lock.json");
        if (lock != null && !Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Prepare the server first");
        requireStorage(root);
        Path deployed = Files.createDirectories(root.resolve(BUILT_SERVER));
        String id = Long.toString(System.currentTimeMillis());
        Path partial = deployed.resolve(id + ".partial"), target = deployed.resolve(id);
        delete(partial);
        StringBuilder files = new StringBuilder();
        for (String name : SERVER_PROGRAMS) files.append(copyInto(stage, partial, name, true, files.length() == 0));
        for (String name : SERVER_CONFIGURATIONS) files.append(copyInto(stage, partial, name, false, false));
        Path modules = stage.resolve("etc/modules");
        if (Files.isDirectory(modules, LinkOption.NOFOLLOW_LINKS)) {
            List<Path> confs = new ArrayList<>();
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(modules)) { for (Path entry : entries) confs.add(entry); }
            Collections.sort(confs);
            for (Path conf : confs)
                if (Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS)) files.append(copyInto(stage, partial, "etc/modules/" + conf.getFileName(), false, false));
        }
        Files.createDirectories(partial.resolve("provenance"));
        if (lock != null) Files.copy(lock, partial.resolve("provenance/sources.lock.json"));
        Files.write(partial.resolve("provenance/server.json"), ("{\"formatVersion\": 1, \"serverCommit\": \"" + kit.serverCommit
            + "\", \"questLogSlots\": " + recipe.questLogSlots + ", \"kitId\": \"" + kit.kitId + "\"}\n").getBytes(StandardCharsets.UTF_8));
        Files.move(partial, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        String pointer = "{\n  \"formatVersion\": 1,\n  \"kitId\": \"" + kit.kitId + "\",\n  \"serverCommit\": \"" + kit.serverCommit
            + "\",\n  \"folder\": " + BuildText.json(root.relativize(target).toString()) + ",\n  \"deployedAt\": "
            + System.currentTimeMillis() + ",\n  \"files\": {" + files + "\n  }\n}\n";
        Path file = root.resolve(PROGRAMS_POINTER);
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.createDirectories(file.getParent());
        Files.write(temporary, pointer.getBytes(StandardCharsets.UTF_8));
        Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(deployed)) {
            for (Path entry : entries) if (!entry.equals(target) && !entry.equals(file)) delete(entry);
        }
        return "This profile now runs the server built on this device (" + kit.shortCommit()
            + ")." + (lock == null ? "" : " The bundled server stays installed; Use the bundled server goes back.");
    }

    /** Back to the bundled (CI-built) server programs; the profile's copy of the build is removed. */
    public static void useBundled(Path root) throws IOException {
        Files.deleteIfExists(root.resolve(PROGRAMS_POINTER));
        delete(root.resolve(BUILT_SERVER));
    }

    /**
     * The folder of server programs built on this device that the profile should mount, or null when it
     * uses none (a recipe with a bundled server then runs that). The pointer must name this revision and every program must still be
     * there with its recorded size.
     */
    public static Path programsOverride(Path root, String serverRevision) throws IOException {
        Path file = root.resolve(PROGRAMS_POINTER);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        Object value = io.github.russianranger.esteria.core.companion.CompanionJson.parse(
            new String(Files.readAllBytes(file), StandardCharsets.UTF_8), 64 * 1024, "Server programs pointer");
        if (!(value instanceof Map)) throw new IOException("The record of the server built on this device is unreadable");
        @SuppressWarnings("unchecked") Map<String, Object> pointer = (Map<String, Object>) value;
        String commit = io.github.russianranger.esteria.core.companion.CompanionJson.string(pointer, "serverCommit");
        if (!commit.equals(serverRevision))
            throw new IOException("The server built on this device is another commit than this profile runs; use a build of " + serverRevision.substring(0, 8)
                + " (or the bundled server)");
        Path folder = root.resolve(io.github.russianranger.esteria.core.companion.CompanionJson.string(pointer, "folder")).normalize();
        if (!folder.startsWith(root.resolve(BUILT_SERVER)) || folder.equals(root.resolve(BUILT_SERVER))
                || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The server built on this device is missing; use the bundled server or deploy the build again");
        Object files = pointer.get("files");
        if (!(files instanceof Map)) throw new IOException("The record of the server built on this device is unreadable");
        for (String name : SERVER_PROGRAMS) {
            Object pin = ((Map<?, ?>) files).get(name);
            if (!(pin instanceof Map)) throw new IOException("The record of the server built on this device is unreadable");
            @SuppressWarnings("unchecked") long bytes = io.github.russianranger.esteria.core.companion.CompanionJson.whole((Map<String, Object>) pin, "bytes");
            Path program = folder.resolve(name);
            if (!Files.isRegularFile(program, LinkOption.NOFOLLOW_LINKS) || Files.size(program) != bytes)
                throw new IOException("The server built on this device changed (" + name + "); use the bundled server or deploy the build again");
        }
        return folder;
    }

    /** One line for the build screen: which server programs the profile runs. */
    public static String programsState(Path root, boolean bundled) {
        Path file = root.resolve(PROGRAMS_POINTER);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return bundled ? "This profile runs the bundled server (built by CI)." : "This profile has no server yet.";
        try {
            Object value = io.github.russianranger.esteria.core.companion.CompanionJson.parse(
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8), 64 * 1024, "Server programs pointer");
            @SuppressWarnings("unchecked") Map<String, Object> pointer = (Map<String, Object>) value;
            long at = io.github.russianranger.esteria.core.companion.CompanionJson.whole(pointer, "deployedAt");
            return "This profile runs the server built on this device ("
                + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(new java.util.Date(at)) + ").";
        } catch (IOException | RuntimeException unreadable) {
            return "The record of the server built on this device is unreadable; use the bundled server, or the build again.";
        }
    }

    private static String copyInto(Path stage, Path target, String name, boolean executable, boolean first) throws IOException {
        Path source = stage.resolve(name);
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The build has no " + name + "; build again");
        Path destination = target.resolve(name);
        Files.createDirectories(destination.getParent());
        Files.copy(source, destination);
        Files.setPosixFilePermissions(destination, PosixFilePermissions.fromString(executable ? "rwx------" : "rw-------"));
        if (!executable) return "";
        String digest;
        try { digest = io.github.russianranger.esteria.core.serverbuild.KitStore.sha256(destination); }
        catch (IOException unreadable) { throw new IOException("Could not read " + name, unreadable); }
        return (first ? "\n    " : ",\n    ") + BuildText.json(name) + ": {\"bytes\": " + Files.size(destination) + ", \"sha256\": \"" + digest + "\"}";
    }

    /**
     * Build evidence for the support bundle, bounded: each pinned kit's state, journal, newest receipt,
     * worker timeline and the tails of the newest step's logs. Paths inside the app only.
     */
    public static void supportFacts(Context context, Path root, Map<String, String> facts) {
        try {
            facts.put("build.cores", Integer.toString(cores()));
            facts.put("build.maxWorkers", Integer.toString(maxWorkers(context)));
            facts.put("build.suggestedMaxWorkers", Integer.toString(suggestedMax(context)));
            facts.put("build.esteriaPrograms", programsState(root, true));
            for (KitManifest kit : BuildKits.pinned(context)) {
                String prefix = "build." + kit.kit + ".";
                facts.put(prefix + "kitId", kit.kitId);
                facts.put(prefix + "label", kit.label);
                facts.put(prefix + "imported", Boolean.toString(BuildKits.store(root).installed(kit) != null));
                Path folder = folder(root, kit);
                facts.put(prefix + "journal", bounded(folder.resolve("journal.json"), 8000));
                facts.put(prefix + "networkSeal", sealState(folder.resolve("work")));
                String receipt = latestReceipt(root, kit);
                // Support facts keep 8 KB each: the receipt's head, and the newest worker changes.
                if (receipt != null) facts.put(prefix + "receipt", receipt.length() > 8000 ? receipt.substring(0, 8000) : receipt);
                String measurement = latestMeasurement(root, kit);
                if (measurement != null) facts.put(prefix + "measurement", measurement.length() > 8000 ? measurement.substring(0, 8000) : measurement);
                facts.put(prefix + "timeline", String.join("\n", tail(folder.resolve("timeline.tsv"), 60)));
                List<Path> sessions = new ArrayList<>();
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder.resolve("sessions"))) { for (Path entry : entries) sessions.add(entry); }
                catch (IOException none) { /* no build yet */ }
                Collections.sort(sessions);
                if (!sessions.isEmpty()) {
                    Path newest = sessions.get(sessions.size() - 1);
                    facts.put(prefix + "lastStep", newest.getFileName().toString());
                    facts.put(prefix + "lastStep.stdoutTail", String.join("\n", tail(newest.resolve("logs/stdout.log"), 60)));
                    facts.put(prefix + "lastStep.stderrTail", String.join("\n", tail(newest.resolve("logs/stderr.log"), 30)));
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            facts.put("build.inspection", "unavailable: " + unreadable.getMessage());
        }
    }

    private static String bounded(Path file, int maximum) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return "none";
            byte[] bytes = Files.readAllBytes(file);
            String text = new String(bytes, StandardCharsets.UTF_8);
            return text.length() > maximum ? text.substring(0, maximum) : text;
        } catch (IOException unreadable) { return "unreadable"; }
    }

    static ActivityManager.MemoryInfo memory(Context context) {
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        if (manager != null) manager.getMemoryInfo(info);
        return info;
    }

    /** Removes a folder this app made; links inside it are removed, never followed. */
    public static void deleteTree(Path path) throws IOException { delete(path); }

    static void delete(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(path)) { for (Path entry : entries) delete(entry); }
        }
        Files.deleteIfExists(path);
    }

    private static void sleep(long millis) throws IOException {
        try { Thread.sleep(millis); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException("Build interrupted", interrupted); }
    }
}
