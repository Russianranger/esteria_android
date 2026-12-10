package io.github.russianranger.esteria.core.serverbuild;

import java.util.Locale;

/**
 * "Max allowed workers": how many compile and link jobs a build may run at once, decided about
 * once a second from the device's memory.
 *
 * <p>A build starts at the maximum: the jobs open in quick succession over about 30 seconds while
 * there is room for one more. Under memory pressure the count scales down (running jobs finish,
 * no new ones start); in a sharp drop the newest job is also cancelled and requeued. It scales
 * back up one worker at a time after about 45 seconds of headroom. Memory is judged as what is
 * available minus what the running jobs are still expected to take: a job that has just started
 * is counted at the size jobs reach, not at its current size.
 *
 * <p>Pure policy: the app samples /proc and applies the decision through the slot files.
 */
public final class WorkerGovernor {
    public enum State {
        /** Opening jobs toward the maximum. */
        STARTING,
        /** At the maximum. */
        FULL,
        /** Below the maximum because memory was short. */
        SCALED_DOWN,
        /** Below the maximum and climbing back after headroom. */
        SCALING_UP
    }

    public static final long MIB = 1L << 20, GIB = 1L << 30;
    public static final long DEFAULT_JOB_BYTES = GIB, MIN_JOB_BYTES = 384 * MIB, MAX_JOB_BYTES = 4 * GIB;
    public static final long RAMP_MILLIS = 30_000, HEADROOM_MILLIS = 45_000, STEP_DOWN_MILLIS = 5_000, EMERGENCY_COOLDOWN_MILLIS = 8_000;

    /** One reading of the device and the build's jobs. */
    public static final class Sample {
        public final long nowMillis, memTotal, memAvailable, lowMemoryThreshold, largestJobBytes;
        /** Resident bytes of each running job (its compiler or linker processes together). */
        public final long[] jobBytes;
        public Sample(long nowMillis, long memTotal, long memAvailable, long lowMemoryThreshold, long largestJobBytes, long[] jobBytes) {
            if (memTotal <= 0 || memAvailable < 0 || lowMemoryThreshold < 0 || largestJobBytes < 0 || jobBytes == null)
                throw new IllegalArgumentException("Invalid memory sample");
            this.nowMillis = nowMillis; this.memTotal = memTotal; this.memAvailable = memAvailable;
            this.lowMemoryThreshold = lowMemoryThreshold; this.largestJobBytes = largestJobBytes; this.jobBytes = jobBytes.clone();
        }
    }

    /** What to do now. */
    public static final class Decision {
        public final int allowed, max, running;
        public final State state;
        /** Cancel and requeue the newest running job: memory dropped too far to wait for jobs to finish. */
        public final boolean requeueNewest;
        public final boolean changed;
        public final long reserveBytes, jobEstimateBytes, projectedBytes;
        Decision(int allowed, int max, int running, State state, boolean requeueNewest, boolean changed,
                 long reserveBytes, long jobEstimateBytes, long projectedBytes) {
            this.allowed = allowed; this.max = max; this.running = running; this.state = state; this.requeueNewest = requeueNewest;
            this.changed = changed; this.reserveBytes = reserveBytes; this.jobEstimateBytes = jobEstimateBytes; this.projectedBytes = projectedBytes;
        }
        /** "Workers: 3 of 6 · scaled down: memory". */
        public String display() { return WorkerGovernor.display(allowed, max, state); }
    }

    private int max, allowed;
    private State state;
    private long lastIncrease = Long.MIN_VALUE, lastDecrease = Long.MIN_VALUE, lastEmergency = Long.MIN_VALUE,
        headroomSince = Long.MIN_VALUE;

    /** A new build: starts with one worker and opens the rest over about 30 seconds. */
    public WorkerGovernor(int maxAllowed) {
        this(maxAllowed, 1, State.STARTING);
    }

    private WorkerGovernor(int maxAllowed, int allowed, State state) {
        if (maxAllowed < 1 || maxAllowed > 64) throw new IllegalArgumentException("Max allowed workers must be 1 to 64");
        this.max = maxAllowed;
        this.allowed = Math.max(1, Math.min(allowed, maxAllowed));
        this.state = this.allowed == max ? State.FULL : state;
    }

    /** A build resumed after Android stopped it: one worker fewer than it had, then the usual recovery. */
    public static WorkerGovernor resumed(int maxAllowed, int lastAllowed) {
        int start = Math.max(1, Math.min(maxAllowed, lastAllowed - 1));
        return new WorkerGovernor(maxAllowed, start, start < maxAllowed ? State.SCALED_DOWN : State.FULL);
    }

    public int max() { return max; }
    public int allowed() { return allowed; }
    public State state() { return state; }

    /** The person changed "Max allowed workers" during the build. */
    public void setMax(int maxAllowed) {
        if (maxAllowed < 1 || maxAllowed > 64) throw new IllegalArgumentException("Max allowed workers must be 1 to 64");
        max = maxAllowed;
        if (allowed >= max) { allowed = max; state = State.FULL; }
        else if (state == State.FULL) state = State.STARTING;
    }

    /** The memory the device should keep free while building. */
    public static long reserve(long memTotal, long lowMemoryThreshold) {
        return Math.max(Math.max(lowMemoryThreshold + 256 * MIB, memTotal * 6 / 100), 768 * MIB);
    }

    /** What one more job is expected to need: the largest job seen, with a margin, within bounds. */
    public static long jobEstimate(long largestJobBytes) {
        if (largestJobBytes <= 0) return DEFAULT_JOB_BYTES;
        return Math.max(MIN_JOB_BYTES, Math.min(MAX_JOB_BYTES, largestJobBytes + largestJobBytes / 4));
    }

    public Decision update(Sample sample) {
        long now = sample.nowMillis;
        int running = sample.jobBytes.length;
        long reserve = reserve(sample.memTotal, sample.lowMemoryThreshold);
        long estimate = jobEstimate(sample.largestJobBytes);
        long growth = 0;
        for (long bytes : sample.jobBytes) growth += Math.max(0, estimate - Math.max(0, bytes));
        long projected = sample.memAvailable - growth;
        int before = allowed;
        boolean requeue = false;
        long critical = Math.max(384 * MIB, reserve / 2);

        if (sample.memAvailable < critical && running >= 2 && since(lastEmergency, now) >= EMERGENCY_COOLDOWN_MILLIS) {
            // Too little memory to wait for jobs to finish: give one back now.
            requeue = true;
            lastEmergency = now;
            allowed = Math.max(1, Math.min(allowed, running - 1));
            lastDecrease = now;
            headroomSince = Long.MIN_VALUE;
            state = State.SCALED_DOWN;
        } else if (projected < reserve && allowed > 1 && since(lastDecrease, now) >= STEP_DOWN_MILLIS) {
            // Short of memory: run one job fewer than are running now (or than allowed, if fewer run).
            allowed = Math.max(1, Math.min(allowed, Math.max(running, 1)) - 1);
            lastDecrease = now;
            headroomSince = Long.MIN_VALUE;
            state = State.SCALED_DOWN;
        } else if (allowed < max) {
            boolean room = projected - reserve >= estimate;
            if (state == State.STARTING) {
                long step = Math.max(1000, RAMP_MILLIS / Math.max(1, max));
                if (!room) {
                    // Opening stops where memory stops; from here only lasting headroom brings more.
                    state = State.SCALED_DOWN;
                    headroomSince = Long.MIN_VALUE;
                } else if (since(lastIncrease, now) >= step) {
                    allowed++;
                    lastIncrease = now;
                }
            } else {
                boolean headroom = projected - reserve >= estimate + estimate / 2;
                if (!headroom) headroomSince = Long.MIN_VALUE;
                else if (headroomSince == Long.MIN_VALUE) headroomSince = now;
                else if (since(headroomSince, now) >= HEADROOM_MILLIS) {
                    allowed++;
                    lastIncrease = now;
                    headroomSince = now;
                    state = State.SCALING_UP;
                }
            }
        }
        if (allowed >= max) { allowed = max; state = State.FULL; headroomSince = Long.MIN_VALUE; }
        return new Decision(allowed, max, running, state, requeue, allowed != before, reserve, estimate, projected);
    }

    /** Milliseconds since an event, or forever when it never happened. */
    private static long since(long event, long now) { return event == Long.MIN_VALUE ? Long.MAX_VALUE : now - event; }

    public static String display(int allowed, int max, State state) {
        String base = String.format(Locale.ROOT, "Workers: %d of %d", allowed, max);
        switch (state) {
            case STARTING: return base + " · starting";
            case SCALED_DOWN: return base + " · scaled down: memory";
            case SCALING_UP: return base + " · scaling back up";
            default: return base;
        }
    }

    /**
     * Android 12 and later stop an app's child processes beyond 32 in all (its "phantom process"
     * limit). A build runs PRoot, the build script and Ninja, then for each of Ninja's jobs two
     * shells (Ninja's and the slot launcher) plus the compiler driver and the compiler while it
     * compiles, or a flock while it waits: 3 + 3 * workers + running jobs, 27 at 6 workers.
     */
    public static final int PROCESS_LIMIT = 32, PROCESS_BUDGET_WORKERS = 6;

    /** The processes a build is expected to run at this maximum (and this many compiling). */
    public static int expectedProcesses(int maxWorkers, int running) {
        return 3 + 3 * maxWorkers + Math.min(running, maxWorkers);
    }

    /**
     * A sensible maximum for this device: every core, but no more jobs than memory can hold at
     * once, and few enough that the build stays under Android's limit on child processes. The
     * person may choose more (up to the cores); stopped jobs then run again in the next pass.
     */
    public static int suggestedMax(int cores, long memTotal, long lowMemoryThreshold) {
        long room = memTotal - reserve(memTotal, lowMemoryThreshold) - 2 * GIB; // the app, PRoot, Android
        int byMemory = (int) Math.max(1, Math.min(64, room / (DEFAULT_JOB_BYTES + DEFAULT_JOB_BYTES / 2)));
        return Math.max(1, Math.min(Math.min(Math.max(1, cores), byMemory), PROCESS_BUDGET_WORKERS));
    }
}
