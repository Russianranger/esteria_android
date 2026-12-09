package io.github.russianranger.esteria.core.serverbuild;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * The worker slot folder shared with the guest launcher (assets build-kit/guest/azm-slot):
 * {@code allowed} is how many slots jobs may take, {@code job.N} names the launcher holding slot
 * N, {@code requeue.N} asks that job to run again after the app stops it, {@code stop} ends every
 * waiting job, and {@code requeued.log} gets a line per requeue.
 */
public final class BuildSlots {
    /** A job holding a slot: the launcher's process id and when it took the slot. */
    public static final class Job {
        public final int slot;
        public final long launcherPid, sinceMillis;
        Job(int slot, long launcherPid, long sinceMillis) { this.slot = slot; this.launcherPid = launcherPid; this.sinceMillis = sinceMillis; }
    }

    private final Path dir;

    public BuildSlots(Path dir) throws IOException {
        this.dir = dir;
        Files.createDirectories(dir);
    }

    public Path folder() { return dir; }

    /** Before a compile starts: no stale jobs, markers or stop, and the starting count. */
    public void prepare(int allowed) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.equals("stop") || name.startsWith("requeue.") || name.startsWith("job.") || name.startsWith("err."))
                    Files.deleteIfExists(entry);
            }
        }
        setAllowed(allowed);
    }

    public void setAllowed(int allowed) throws IOException {
        if (allowed < 1 || allowed > 64) throw new IllegalArgumentException("Workers must be 1 to 64");
        Path temporary = dir.resolve("allowed.tmp");
        Files.write(temporary, (allowed + "\n").getBytes(StandardCharsets.US_ASCII));
        Files.move(temporary, dir.resolve("allowed"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public int allowed() throws IOException {
        Path file = dir.resolve("allowed");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return 0;
        try { return Integer.parseInt(new String(Files.readAllBytes(file), StandardCharsets.US_ASCII).trim()); }
        catch (NumberFormatException invalid) { return 0; }
    }

    /** Waiting jobs give up (exit 75) instead of starting; running ones are stopped by the caller. */
    public void stop() throws IOException { Files.write(dir.resolve("stop"), new byte[0]); }

    /** Jobs that hold a slot now, oldest first. */
    public List<Job> jobs() throws IOException {
        List<Job> jobs = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir, "job.*")) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                int slot;
                long pid;
                try {
                    slot = Integer.parseInt(name.substring(4));
                    pid = Long.parseLong(new String(Files.readAllBytes(entry), StandardCharsets.US_ASCII).trim());
                    jobs.add(new Job(slot, pid, Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis()));
                } catch (NumberFormatException | java.nio.file.NoSuchFileException finishedMeanwhile) {
                    // The job ended between the listing and the read, or was still writing its file.
                }
            }
        }
        jobs.sort((a, b) -> a.sinceMillis != b.sinceMillis ? Long.compare(a.sinceMillis, b.sinceMillis) : Integer.compare(a.slot, b.slot));
        return jobs;
    }

    /** Asks the job in this slot to give its slot back and run again once the caller stops it. */
    public void requeue(int slot) throws IOException { Files.write(dir.resolve("requeue." + slot), new byte[0]); }

    public int requeued() throws IOException {
        Path log = dir.resolve("requeued.log");
        if (!Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS)) return 0;
        int lines = 0;
        for (byte b : Files.readAllBytes(log)) if (b == '\n') lines++;
        return lines;
    }
}
