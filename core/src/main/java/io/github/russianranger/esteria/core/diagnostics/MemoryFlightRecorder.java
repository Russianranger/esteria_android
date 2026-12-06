package io.github.russianranger.esteria.core.diagnostics;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Memory readings several times a second in a fixed ring of text lines in one file, written without fsync:
 * when Android's low-memory killer ends the app, the lines already written survive (the kernel keeps the
 * written pages), so the seconds before the kill can be read at the next start. v48 was killed 0.3 s after a
 * regular reading that showed 9 GiB available, so the regular samples cannot show what happened.
 *
 * <p>A line holds system memory from /proc/meminfo (free, available, file cache, anonymous, shared memory,
 * free swap), the memory stall accumulated since the previous line from the /proc/pressure/memory totals
 * (some and full, ms), KGSL GPU pages, and the resident memory of the processes this app can see (its own) by
 * fixed role, largest first. No paths, names or arguments are written.
 */
public final class MemoryFlightRecorder implements Closeable {
    public static final int SLOTS = 40, SLOT_BYTES = 256, MAX_PROCESSES = 128, SHOWN_ROLES = 4;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final Path proc, sys;
    private final int selfPid;
    private final long pageKib;
    private final LongSupplier wallClock;
    private final FileChannel ring;
    /** pid -> start time and role, so a role is resolved once per process and a reused pid is noticed. */
    private Map<Integer, Object[]> known = new HashMap<>();
    private long sequence, someUs = -1, fullUs = -1;
    private boolean closed;

    /** Starts an empty ring in {@code file}, replacing what was there. */
    public MemoryFlightRecorder(Path proc, Path sys, int selfPid, long pageKib, Path file, LongSupplier wallClock) throws IOException {
        if (proc == null || sys == null || file == null || wallClock == null || pageKib <= 0) throw new IllegalArgumentException("Flight roots required");
        this.proc = proc; this.sys = sys; this.selfPid = selfPid; this.pageKib = pageKib; this.wallClock = wallClock;
        ring = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
    }

    /** Writes one line into the next slot. Never throws: a reading that fails is written as missing. */
    public synchronized void record(String stage) {
        if (closed) return;
        try {
            String text = line(stage);
            byte[] slot = new byte[SLOT_BYTES];
            java.util.Arrays.fill(slot, (byte) ' ');
            byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(bytes, 0, slot, 0, Math.min(bytes.length, SLOT_BYTES - 1));
            slot[SLOT_BYTES - 1] = '\n';
            ring.write(ByteBuffer.wrap(slot), (sequence % SLOTS) * SLOT_BYTES);
            sequence++;
        } catch (IOException | RuntimeException unavailable) {
            // Diagnostics never affect the session.
        }
    }

    String line(String stage) {
        StringBuilder line = new StringBuilder(SLOT_BYTES);
        line.append(sequence).append(' ').append(TIME.format(Instant.ofEpochMilli(wallClock.getAsLong()))).append(' ')
            .append(stage == null || !stage.matches("[a-z-]{1,24}") ? "unknown" : stage);
        String info = ThermalTelemetry.text(proc.resolve("meminfo"));
        for (String[] field : new String[][]{{"free", "MemFree:"}, {"avail", "MemAvailable:"}, {"file", "Cached:"},
                {"anon", "AnonPages:"}, {"shmem", "Shmem:"}, {"swapfree", "SwapFree:"}}) {
            Long kib = info == null ? null : ThermalTelemetry.statusKib(info, field[1]);
            line.append(' ').append(field[0]).append(' ').append(kib == null ? "-" : Long.toString(kib / 1024));
        }
        Long gpu = ThermalTelemetry.number(sys.resolve("class/kgsl/kgsl/page_alloc"));
        line.append(" gpu ").append(gpu == null || gpu < 0 ? "-" : Long.toString(gpu / (1024 * 1024)));
        String pressure = ThermalTelemetry.text(proc.resolve("pressure/memory"));
        long some = total(pressure, "some"), full = total(pressure, "full");
        line.append(" stall some ").append(some < 0 || someUs < 0 ? "-" : Long.toString((some - someUs) / 1000))
            .append(" full ").append(full < 0 || fullUs < 0 ? "-" : Long.toString((full - fullUs) / 1000));
        someUs = some; fullUs = full;
        line.append(" |");
        List<Map.Entry<String, Long>> roles = new ArrayList<>(residentByRole().entrySet());
        roles.sort(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()));
        long rest = 0;
        for (int index = 0; index < roles.size(); index++) {
            if (index < SHOWN_ROLES) line.append(' ').append(roles.get(index).getKey()).append(' ').append(roles.get(index).getValue() / 1024);
            else rest += roles.get(index).getValue();
        }
        if (roles.size() > SHOWN_ROLES) line.append(" rest ").append(rest / 1024);
        return line.toString();
    }

    /** Resident KiB of each role over the processes visible in proc (on Android: this app's own). */
    private Map<String, Long> residentByRole() {
        Map<Integer, Object[]> current = new HashMap<>();
        Map<String, Long> result = new HashMap<>();
        for (Path directory : ThermalTelemetry.children(proc, "", 4 * MAX_PROCESSES)) {
            String name = directory.getFileName().toString();
            if (!name.matches("[0-9]{1,9}")) continue;
            if (current.size() >= MAX_PROCESSES) break;
            int pid = Integer.parseInt(name);
            long[] stat = ThermalTelemetry.parseStat(ThermalTelemetry.text(directory.resolve("stat")));
            if (stat == null) continue;
            Object[] previous = known.get(pid);
            String role = previous != null && (long) previous[0] == stat[1] ? (String) previous[1]
                : ThermalTelemetry.role(ThermalTelemetry.argumentZero(directory.resolve("cmdline")), pid == selfPid);
            current.put(pid, new Object[]{stat[1], role});
            String statm = ThermalTelemetry.text(directory.resolve("statm"));
            if (statm == null) continue;
            String[] fields = statm.trim().split(" +");
            if (fields.length < 2) continue;
            Long pages = ThermalTelemetry.leadingNumber(fields[1], 12);
            if (pages != null) result.merge(role, pages * pageKib, Long::sum);
        }
        known = current;
        return result;
    }

    /** The cumulative "total=" stall in microseconds of one PSI line, or -1. */
    static long total(String lines, String kind) {
        if (lines == null) return -1;
        for (String line : lines.split("\n")) {
            if (!line.startsWith(kind + " ")) continue;
            int at = line.indexOf("total=");
            if (at < 0) return -1;
            Long value = ThermalTelemetry.leadingNumber(line.substring(at + 6), 18);
            return value == null ? -1 : value;
        }
        return -1;
    }

    /** The ring's lines, oldest first; empty when the file is missing or holds none. */
    public static List<String> read(Path file) {
        List<String> lines = new ArrayList<>();
        byte[] bytes;
        try {
            if (Files.size(file) > (long) SLOTS * SLOT_BYTES) return lines;
            bytes = Files.readAllBytes(file);
        } catch (IOException | RuntimeException unavailable) {
            return lines;
        }
        List<long[]> order = new ArrayList<>();
        List<String> found = new ArrayList<>();
        for (int at = 0; at + SLOT_BYTES <= bytes.length; at += SLOT_BYTES) {
            String slot = new String(bytes, at, SLOT_BYTES - 1, StandardCharsets.US_ASCII).trim();
            int space = slot.indexOf(' ');
            if (space <= 0 || !slot.substring(0, space).matches("[0-9]{1,18}") || !slot.matches("[ -~]+")) continue;
            order.add(new long[]{Long.parseLong(slot.substring(0, space)), found.size()});
            found.add(slot);
        }
        order.sort(Comparator.comparingLong(entry -> entry[0]));
        for (long[] entry : order) lines.add(found.get((int) entry[1]));
        return lines;
    }

    @Override
    public synchronized void close() {
        closed = true;
        try { ring.close(); } catch (IOException ignored) { /* nothing to keep */ }
    }
}
