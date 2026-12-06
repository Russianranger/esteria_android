package io.github.russianranger.esteria.core.diagnostics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Real temporary procfs/sysfs-shaped trees and a real ring file. No device, Android API or guest process is used. */
public final class MemoryFlightRecorderTests {
    private static void check(boolean value, String reason) { if (!value) throw new AssertionError(reason); }
    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.US_ASCII));
    }
    /** A stat line in the kernel's layout: utime/stime are fields 14/15, starttime is field 22. */
    private static String stat(int pid, String comm, long start) {
        StringBuilder line = new StringBuilder().append(pid).append(" (").append(comm).append(") S 1");
        for (int field = 5; field <= 21; field++) line.append(" 0");
        line.append(' ').append(start).append(" 0 0\n");
        return line.toString();
    }
    private static void process(Path proc, int pid, String argv0, long start, long residentPages) throws IOException {
        write(proc.resolve(pid + "/stat"), stat(pid, "x", start));
        write(proc.resolve(pid + "/cmdline"), argv0 + "\0--private-argument\0");
        write(proc.resolve(pid + "/statm"), "900000 " + residentPages + " 100 10 0 5000 0\n");
    }
    private static void memory(Path proc, long free, long some, long full) throws IOException {
        write(proc.resolve("meminfo"), "MemTotal:       15620000 kB\nMemFree:        " + free + " kB\nMemAvailable:    9000000 kB\n" +
            "Cached:          6000000 kB\nSwapFree:        3500000 kB\nAnonPages:       4000000 kB\nShmem:            200000 kB\n");
        write(proc.resolve("pressure/memory"), "some avg10=1.20 avg60=0.40 avg300=0.10 total=" + some +
            "\nfull avg10=0.90 avg60=0.30 avg300=0.05 total=" + full + "\n");
    }
    private static void remove(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
        }
    }

    private static void lines(Path root) throws IOException {
        Path proc = root.resolve("proc"), sys = root.resolve("sys"), ring = root.resolve("flight.txt");
        memory(proc, 1000000, 5_000_000, 2_000_000);
        write(sys.resolve("class/kgsl/kgsl/page_alloc"), "104857600\n");
        process(proc, 100, "/system/bin/app_process64", 1, 25600);
        process(proc, 200, "/esteria-server-programs/bin/worldserver", 2, 600000);
        process(proc, 300, "C:\\Wow\\WowClient64.exe", 3, 51200);
        process(proc, 400, "/usr/sbin/mysqld", 4, 74240);
        process(proc, 500, "/usr/bin/Xtigervnc", 5, 6144);
        process(proc, 600, "/secret/place/tool", 6, 256);
        write(proc.resolve("self/stat"), "not a process\n");
        AtomicLong now = new AtomicLong(1796538784181L);
        try (MemoryFlightRecorder recorder = new MemoryFlightRecorder(proc, sys, 100, 4, ring, now::get)) {
            recorder.record("startup");
            List<String> written = MemoryFlightRecorder.read(ring);
            check(written.size() == 1, "one line");
            check(written.get(0).equals("0 06:33:04.181 startup free 976 avail 8789 file 5859 anon 3906 shmem 195 swapfree 3417 gpu 100 stall some - full - |"
                + " worldserver 2343 mysqld 290 wine-client 200 app 100 rest 25"), "first line: " + written.get(0));

            // 180 ms of partial and 150 ms of complete stall since the last line; free memory fell.
            memory(proc, 300000, 5_180_000, 2_150_000);
            // The wine-client PID is reused by another program: its role is read again.
            process(proc, 300, "/opt/wine/bin/wineserver", 30, 2048);
            Files.delete(proc.resolve("600/statm"));
            now.addAndGet(250);
            recorder.record("client");
            written = MemoryFlightRecorder.read(ring);
            check(written.size() == 2 && written.get(1).equals("1 06:33:04.431 client free 292 avail 8789 file 5859 anon 3906 shmem 195 swapfree 3417 gpu 100 stall some 180 full 150 |"
                + " worldserver 2343 mysqld 290 app 100 xserver 24 rest 8"), "second line: " + written.get(1));

            // Missing sources are written as missing, and an odd stage name is not copied.
            Files.delete(proc.resolve("meminfo"));
            Files.delete(proc.resolve("pressure/memory"));
            Files.delete(sys.resolve("class/kgsl/kgsl/page_alloc"));
            recorder.record("Not A Stage /x");
            written = MemoryFlightRecorder.read(ring);
            check(written.get(2).startsWith("2 06:33:04.431 unknown free - avail - file - anon - shmem - swapfree - gpu - stall some - full - |"), "missing: " + written.get(2));

            // The ring keeps the newest SLOTS lines, oldest first.
            memory(proc, 1000000, 6_000_000, 3_000_000);
            for (int index = 3; index < MemoryFlightRecorder.SLOTS + 5; index++) { now.addAndGet(250); recorder.record("closing"); }
            written = MemoryFlightRecorder.read(ring);
            check(written.size() == MemoryFlightRecorder.SLOTS, "ring size");
            check(written.get(0).startsWith("5 ") && written.get(written.size() - 1).startsWith((MemoryFlightRecorder.SLOTS + 4) + " "), "ring order");
            check(Files.size(ring) == (long) MemoryFlightRecorder.SLOTS * MemoryFlightRecorder.SLOT_BYTES, "fixed size");
            for (String line : written) {
                check(line.length() < MemoryFlightRecorder.SLOT_BYTES && !line.contains("/x") && !line.contains("secret") && !line.contains("private")
                    && !line.contains("\\") && !line.contains("/"), "no paths or arguments: " + line);
            }
            recorder.close();
            recorder.record("client");
            check(MemoryFlightRecorder.read(ring).size() == MemoryFlightRecorder.SLOTS, "closed recorder writes nothing");
        }
        // A new recorder starts an empty ring in the same file.
        try (MemoryFlightRecorder recorder = new MemoryFlightRecorder(proc, sys, 100, 4, ring, () -> 0L)) {
            check(MemoryFlightRecorder.read(ring).isEmpty(), "a new ring replaces the old one");
            recorder.record("startup");
            check(MemoryFlightRecorder.read(ring).get(0).startsWith("0 00:00:00.000 startup"), "epoch time");
        }
        check(MemoryFlightRecorder.read(root.resolve("missing.txt")).isEmpty(), "missing ring");
        write(root.resolve("junk.txt"), "garbage\n");
        check(MemoryFlightRecorder.read(root.resolve("junk.txt")).isEmpty(), "a file without slots");
        check(MemoryFlightRecorder.total("some avg10=0.00 total=77\nfull avg10=0.00 total=12\n", "full") == 12
            && MemoryFlightRecorder.total("some avg10=0.00\n", "some") == -1 && MemoryFlightRecorder.total(null, "some") == -1, "PSI totals");
    }

    private static void killerPolicy() {
        java.util.Map<String, String> policy = LowMemoryKillerPolicy.parse("[ro.lmk.psi_complete_stall_ms]: [700]\n" +
            "[ro.lmk.kill_heaviest_task]: [true]\n[ro.lmk.swap_util_max]: [90]\n[ro.config.low_ram]: [false]\n" +
            "[persist.device_config.lmkd_native.thrashing_limit_critical]: [300]\n[sys.lmk.minfree_levels]: [18432:0,23040:100]\n" +
            "[ro.product.model]: [AYN Thor]\n[persist.sys.timezone]: [America/Chicago]\n[ro.lmk.debug]: [odd value]\n" +
            "[ro.lmk.critical_upgrade]: [false]\ngarbage line\n");
        check(policy.toString().equals("{persist.device_config.lmkd_native.thrashing_limit_critical=300, ro.config.low_ram=false, " +
            "ro.lmk.critical_upgrade=false, ro.lmk.kill_heaviest_task=true, ro.lmk.psi_complete_stall_ms=700, ro.lmk.swap_util_max=90, " +
            "sys.lmk.minfree_levels=18432:0,23040:100}"), "only lmkd names with plain values: " + policy);
        StringBuilder many = new StringBuilder();
        for (int index = 0; index < 100; index++) many.append("[ro.lmk.setting").append(index).append("]: [1]\n");
        check(LowMemoryKillerPolicy.parse(many.toString()).size() == LowMemoryKillerPolicy.MAX_ENTRIES && LowMemoryKillerPolicy.parse(null).isEmpty(),
            "bounded");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("esteria-memory-flight");
        try {
            lines(root);
        } finally {
            remove(root);
        }
        killerPolicy();
        System.out.println("Memory flight recorder passed: line fields, stall deltas, role by fixed name, PID reuse, missing sources, ring order and bound, low-memory killer policy names; no device or Android run");
    }
}
