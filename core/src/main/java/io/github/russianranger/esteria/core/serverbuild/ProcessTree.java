package io.github.russianranger.esteria.core.serverbuild;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A snapshot of the processes visible in /proc (on Android, the app's own): parent, start time and
 * resident memory of each, so a build job's compiler and linker processes can be measured and,
 * under memory pressure, stopped.
 */
public final class ProcessTree {
    public static final class Process {
        public final long pid, parent, startTicks, residentBytes;
        public final String name;
        Process(long pid, long parent, long startTicks, long residentBytes, String name) {
            this.pid = pid; this.parent = parent; this.startTicks = startTicks; this.residentBytes = residentBytes; this.name = name;
        }
    }

    private final Map<Long, Process> processes;
    private final Map<Long, List<Long>> children = new HashMap<>();

    private ProcessTree(Map<Long, Process> processes) {
        this.processes = processes;
        for (Process process : processes.values()) children.computeIfAbsent(process.parent, key -> new ArrayList<>()).add(process.pid);
    }

    /** Reads every /proc/[pid]/stat it can; processes that end meanwhile are skipped. */
    public static ProcessTree read(Path proc, long pageBytes) throws IOException {
        Map<Long, Process> found = new HashMap<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(proc)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.isEmpty() || name.length() > 10 || !name.chars().allMatch(Character::isDigit)) continue;
                try {
                    Process process = parse(new String(Files.readAllBytes(entry.resolve("stat")), StandardCharsets.UTF_8), pageBytes);
                    if (process != null && process.pid == Long.parseLong(name)) found.put(process.pid, process);
                } catch (IOException | RuntimeException gone) {
                    // Ended or not ours to read.
                }
            }
        }
        return new ProcessTree(found);
    }

    /** One /proc/[pid]/stat line; the name may hold spaces and parentheses, so fields count from the last ')'. */
    static Process parse(String stat, long pageBytes) {
        int open = stat.indexOf('('), close = stat.lastIndexOf(')');
        if (open <= 0 || close < open) return null;
        String[] fields = stat.substring(close + 1).trim().split("\\s+");
        if (fields.length < 22) return null;
        long pid = Long.parseLong(stat.substring(0, open).trim());
        // After the name: state(0) ppid(1) ... starttime(19) vsize(20) rss(21), as in proc(5).
        return new Process(pid, Long.parseLong(fields[1]), Long.parseLong(fields[19]), Long.parseLong(fields[21]) * pageBytes,
            stat.substring(open + 1, close));
    }

    public Process get(long pid) { return processes.get(pid); }

    /** Every process below this one (not the process itself). */
    public List<Process> descendants(long pid) {
        List<Process> found = new ArrayList<>();
        Deque<Long> pending = new ArrayDeque<>(children.getOrDefault(pid, Collections.emptyList()));
        while (!pending.isEmpty() && found.size() < 4096) {
            Process process = processes.get(pending.pop());
            if (process == null) continue;
            found.add(process);
            pending.addAll(children.getOrDefault(process.pid, Collections.emptyList()));
        }
        return found;
    }

    /** Resident bytes of a process and everything below it. */
    public long treeBytes(long pid) {
        Process root = processes.get(pid);
        long total = root == null ? 0 : root.residentBytes;
        for (Process process : descendants(pid)) total += process.residentBytes;
        return total;
    }

    public int size() { return processes.size(); }
}
