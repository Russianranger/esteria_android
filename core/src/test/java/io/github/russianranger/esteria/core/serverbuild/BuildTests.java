package io.github.russianranger.esteria.core.serverbuild;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Host checks for on-device builds: the worker governor over synthetic memory timelines, kit
 * manifests, kit import (including a resumed and a wrong kit) and export, the slot folder the
 * guest launcher shares, /proc parsing, ninja and meminfo text, and the journal. No device, PRoot
 * or compiler is involved; tests/test_build_kit.py runs the guest scripts themselves.
 */
public final class BuildTests {
    private static void check(boolean value, String reason) { if (!value) throw new AssertionError(reason); }
    private interface Failing { void run() throws Exception; }
    private static void fails(Failing body, String expected) {
        try { body.run(); }
        catch (Exception error) {
            if (expected != null && (error.getMessage() == null || !error.getMessage().contains(expected)))
                throw new AssertionError("expected \"" + expected + "\", got " + error);
            return;
        }
        throw new AssertionError("accepted: " + expected);
    }

    static final long GIB = WorkerGovernor.GIB, MIB = WorkerGovernor.MIB;

    public static void main(String[] args) throws Exception {
        governorOpensJobsOverAboutThirtySeconds();
        governorScalesDownAndBackUp();
        governorRequeuesInASharpDrop();
        governorFollowsTheSetting();
        governorResumesOneLower();
        suggestedMaximum();
        manifestAndStore();
        slots();
        processes();
        text();
        journal();
        System.out.println("Build host checks passed");
    }

    private static WorkerGovernor.Sample sample(long t, long available, long... jobs) {
        return new WorkerGovernor.Sample(t, 12 * GIB, available, 600 * MIB, 0, jobs);
    }

    private static void governorOpensJobsOverAboutThirtySeconds() {
        WorkerGovernor governor = new WorkerGovernor(6);
        long[] jobs = new long[0];
        int reachedAt = -1;
        for (int second = 0; second <= 40; second++) {
            // Plenty of memory; each running job already at its full size.
            long[] running = new long[Math.min(governor.allowed(), 6)];
            java.util.Arrays.fill(running, GIB);
            WorkerGovernor.Decision decision = governor.update(sample(second * 1000L, 9 * GIB, running));
            if (decision.allowed == 6 && reachedAt < 0) reachedAt = second;
            jobs = running;
        }
        check(reachedAt >= 20 && reachedAt <= 30, "the maximum opens over about thirty seconds, reached at " + reachedAt);
        check(governor.state() == WorkerGovernor.State.FULL, "full at the maximum");
        check(governor.update(sample(41_000, 9 * GIB, jobs)).display().equals("Workers: 6 of 6"), "display at the maximum");
        // Opening stops where memory stops.
        WorkerGovernor tight = new WorkerGovernor(8);
        for (int second = 0; second < 60; second++) {
            long[] running = new long[tight.allowed()];
            java.util.Arrays.fill(running, 200 * MIB); // jobs that will still grow to the estimate
            tight.update(sample(second * 1000L, 4 * GIB, running));
        }
        check(tight.allowed() >= 2 && tight.allowed() <= 4, "memory limits the opening: " + tight.allowed());
        check(tight.state() == WorkerGovernor.State.SCALED_DOWN, "below the maximum because of memory");
        check(tight.update(sample(61_000, 4 * GIB, new long[tight.allowed()])).display().endsWith("· scaled down: memory"),
            "the reason shows");
    }

    private static void governorScalesDownAndBackUp() {
        WorkerGovernor governor = WorkerGovernor.resumed(6, 7);
        check(governor.allowed() == 6 && governor.state() == WorkerGovernor.State.FULL, "resume caps at the maximum");
        long t = 0;
        long[] six = {GIB, GIB, GIB, GIB, GIB, GIB};
        WorkerGovernor.Decision pressure = governor.update(sample(t, 700 * MIB, six));
        check(pressure.allowed == 5 && pressure.changed && !pressure.requeueNewest, "pressure takes one worker away: " + pressure.allowed);
        check(pressure.display().equals("Workers: 5 of 6 · scaled down: memory"), pressure.display());
        // Still short a second later: not another step yet (jobs need time to finish).
        check(governor.update(sample(t += 1000, 700 * MIB, six)).allowed == 5, "steps down at most every five seconds");
        check(governor.update(sample(t += 5000, 700 * MIB, six)).allowed == 4, "and again after five seconds");
        // Headroom returns: one worker back after about 45 seconds of it, not before.
        long[] four = {GIB, GIB, GIB, GIB};
        int allowed = 4;
        long recoveredAt = -1;
        for (int second = 1; second <= 200 && allowed < 6; second++) {
            WorkerGovernor.Decision decision = governor.update(sample(t + second * 1000L, 7 * GIB, four));
            if (decision.allowed > allowed && recoveredAt < 0) recoveredAt = second;
            allowed = decision.allowed;
        }
        check(recoveredAt >= 44 && recoveredAt <= 47, "first worker back after about 45 s of headroom: " + recoveredAt);
        check(allowed == 6 && governor.state() == WorkerGovernor.State.FULL, "back to the maximum");
        // Headroom that does not last restarts the wait.
        WorkerGovernor wavering = WorkerGovernor.resumed(6, 4);
        long u = 0;
        for (int i = 0; i < 30; i++) wavering.update(sample(u += 1000, 7 * GIB, four));
        wavering.update(sample(u += 1000, 2 * GIB, four));
        for (int i = 0; i < 30; i++) wavering.update(sample(u += 1000, 7 * GIB, four));
        check(wavering.allowed() == 3, "interrupted headroom does not count: " + wavering.allowed());
    }

    private static void governorRequeuesInASharpDrop() {
        WorkerGovernor governor = WorkerGovernor.resumed(6, 7);
        long[] five = {GIB, GIB, GIB, GIB, GIB};
        WorkerGovernor.Decision drop = governor.update(sample(0, 300 * MIB, five));
        check(drop.requeueNewest && drop.allowed == 4, "a sharp drop requeues the newest job and runs one fewer");
        check(!governor.update(sample(1000, 300 * MIB, new long[]{GIB, GIB, GIB, GIB})).requeueNewest, "requeues are spaced out");
        check(governor.update(sample(9000, 300 * MIB, new long[]{GIB, GIB, GIB, GIB})).requeueNewest, "again after the cooldown");
        WorkerGovernor single = WorkerGovernor.resumed(6, 2);
        check(!single.update(sample(0, 100 * MIB, GIB)).requeueNewest, "a single job is never cancelled");
    }

    private static void governorFollowsTheSetting() {
        WorkerGovernor governor = WorkerGovernor.resumed(6, 7);
        governor.setMax(3);
        check(governor.allowed() == 3 && governor.update(sample(0, 9 * GIB, GIB, GIB, GIB)).display().equals("Workers: 3 of 3"),
            "lowering the setting applies at once");
        governor.setMax(5);
        check(governor.state() == WorkerGovernor.State.STARTING, "raising it opens toward the new maximum");
        long t = 0;
        for (int second = 1; second <= 30; second++) {
            long[] running = new long[governor.allowed()];
            java.util.Arrays.fill(running, GIB);
            governor.update(sample(t += 1000, 9 * GIB, running));
        }
        check(governor.allowed() == 5, "reaches the new maximum: " + governor.allowed());
        fails(() -> governor.setMax(0), "Max allowed workers");
    }

    private static void governorResumesOneLower() {
        WorkerGovernor resumed = WorkerGovernor.resumed(6, 4);
        check(resumed.allowed() == 3 && resumed.state() == WorkerGovernor.State.SCALED_DOWN, "resumes one lower, shown as memory");
        check(WorkerGovernor.resumed(6, 1).allowed() == 1, "never below one");
    }

    private static void suggestedMaximum() {
        check(WorkerGovernor.suggestedMax(8, 16 * GIB, 600 * MIB) == WorkerGovernor.PROCESS_BUDGET_WORKERS,
            "16 GB and 8 cores: Android's child process limit, not the cores");
        check(WorkerGovernor.suggestedMax(4, 16 * GIB, 600 * MIB) == 4, "16 GB and 4 cores: every core");
        check(WorkerGovernor.expectedProcesses(WorkerGovernor.PROCESS_BUDGET_WORKERS, WorkerGovernor.PROCESS_BUDGET_WORKERS)
            < WorkerGovernor.PROCESS_LIMIT, "the suggested maximum stays under Android's limit");
        check(WorkerGovernor.expectedProcesses(8, 8) > WorkerGovernor.PROCESS_LIMIT, "8 workers can pass it");
        int twelve = WorkerGovernor.suggestedMax(8, 12 * GIB, 600 * MIB);
        check(twelve >= 5 && twelve <= 6, "12 GB: memory limits it: " + twelve);
        check(WorkerGovernor.suggestedMax(8, 4 * GIB, 600 * MIB) == 1, "4 GB: one");
        check(WorkerGovernor.jobEstimate(0) == GIB && WorkerGovernor.jobEstimate(100 * MIB) == 384 * MIB
            && WorkerGovernor.jobEstimate(2 * GIB) == 2 * GIB + GIB / 2 && WorkerGovernor.jobEstimate(10 * GIB) == 4 * GIB, "job estimate bounds");
    }

    // ---------------------------------------------------------------------------------------------

    static String sha(byte[] bytes) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(String.format(Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }

    static byte[] manifest(Map<String, byte[]> files, String environmentFile) throws Exception {
        Map<String, KitManifest.Pin> pins = new TreeMap<>();
        StringBuilder entries = new StringBuilder();
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            pins.put(file.getKey(), new KitManifest.Pin(file.getValue().length, sha(file.getValue())));
            entries.append(entries.length() == 0 ? "" : ", ").append(BuildText.json(file.getKey())).append(": {\"bytes\": ")
                .append(file.getValue().length).append(", \"sha256\": \"").append(sha(file.getValue())).append("\"}");
        }
        byte[] archive = files.get("environment/" + environmentFile);
        String json = "{\"formatVersion\": 1, \"scope\": \"azerrothmulti-build-kit\", \"kit\": \"esteria\", \"kitId\": \""
            + KitManifest.identity(pins) + "\", \"label\": \"Esteria server ccb64f09\", \"profile\": \"esteria-custom\", "
            + "\"family\": \"azerothcore\", \"networkDuringBuilds\": false, \"files\": {" + entries + "}, "
            + "\"environment\": {\"packageKey\": \"build-env-arm64\", \"archive\": {\"file\": \"" + environmentFile + "\", \"bytes\": "
            + archive.length + ", \"sha256\": \"" + sha(archive) + "\"}, \"archiveEntries\": 3, \"archiveFileBytes\": 10, "
            + "\"maximumPhysicalFileBytes\": 10, \"freshSetupFreeBytes\": 99, \"limits\": {\"entries\": 3, \"memberBytes\": 10, "
            + "\"fileBytes\": 10, \"pathBytes\": 4096, \"metadataBytes\": 16777216}, \"snapshot\": \"20261029T000000Z\", "
            + "\"baseImage\": \"ubuntu\", \"requiredFiles\": {\"usr/bin/cmake\": {\"bytes\": 5, \"sha256\": \"" + "1".repeat(64)
            + "\", \"elfMachine\": 183}}}, "
            + "\"source\": {\"archive\": \"s.tar.gz\", \"repositories\": [{\"path\": \".\", \"url\": \"https://github.com/Russianranger/EsteriaWoW.git\", "
            + "\"commit\": \"ccb64f091a3e73425e37d88b0a6e20af7b60f1da\"}]}, "
            + "\"downloads\": {\"declared\": [{\"form\": \"FetchContent\", \"content\": \"lua52\", \"urls\": [\"https://www.lua.org/ftp/lua-5.2.4.tar.gz\"], "
            + "\"declaredIn\": \"deps/lualib/lua/CMakeLists.txt\", \"line\": 40}], \"provided\": [{\"content\": \"lua52\", "
            + "\"url\": \"https://www.lua.org/ftp/lua-5.2.4.tar.gz\", \"file\": \"lua.tar.gz\", \"sha256\": \"" + sha(files.get("downloads/lua.tar.gz"))
            + "\"}]}, \"recipe\": {\"outputs\": [[\"bin/worldserver\", \"program\", \"--version\"]]}}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static void zip(Path target, Map<String, byte[]> files, byte[] manifest, String prefix) throws IOException {
        try (OutputStream out = Files.newOutputStream(target); ZipOutputStream zip = new ZipOutputStream(out)) {
            if (manifest != null) { zip.putNextEntry(new ZipEntry(prefix + "kit.json")); zip.write(manifest); zip.closeEntry(); }
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(prefix + file.getKey()));
                zip.write(file.getValue());
                zip.closeEntry();
            }
        }
    }

    private static void manifestAndStore() throws Exception {
        Map<String, byte[]> files = new TreeMap<>();
        files.put("environment/env.tar.gz", "environment".getBytes(StandardCharsets.UTF_8));
        files.put("source/s.tar.gz", "source".getBytes(StandardCharsets.UTF_8));
        files.put("downloads/lua.tar.gz", "lua".getBytes(StandardCharsets.UTF_8));
        files.put("recipe/configure.args", "-DX=1\n".getBytes(StandardCharsets.UTF_8));
        byte[] raw = manifest(files, "env.tar.gz");
        KitManifest kit = KitManifest.parse(raw);
        check(kit.files.size() == 4 && kit.shortCommit().equals("ccb64f09") && kit.environment.packageKey.equals("build-env-arm64"),
            "manifest fields");
        check(kit.providedDownloads.size() == 1 && kit.declaredDownloads.get(0)[2].equals("deps/lualib/lua/CMakeLists.txt:40"),
            "downloads are listed");
        check(kit.outputs.get(0).path.equals("bin/worldserver"), "outputs");
        fails(() -> KitManifest.parse(new String(raw, StandardCharsets.UTF_8).replace("\"bytes\": 3,", "\"bytes\": 4,")
            .getBytes(StandardCharsets.UTF_8)), "identity");
        fails(() -> KitManifest.parse(new String(raw, StandardCharsets.UTF_8).replace("\"networkDuringBuilds\": false", "\"networkDuringBuilds\": true")
            .getBytes(StandardCharsets.UTF_8)), "without network");
        fails(() -> KitManifest.memberPath("../x"), "Unsafe");
        fails(() -> KitManifest.memberPath("a//b"), "Unsafe");

        Path temporary = Files.createTempDirectory("azm-kit-test");
        try {
            KitStore store = new KitStore(temporary.resolve("kits"));
            check(store.installed(kit) == null, "nothing installed yet");
            // A wrong file stops the import; the files already checked are kept for the next try.
            Map<String, byte[]> wrong = new TreeMap<>(files);
            wrong.put("source/s.tar.gz", "sourcf".getBytes(StandardCharsets.UTF_8));   // same size, other bytes
            Path bad = temporary.resolve("bad.zip");
            zip(bad, wrong, raw, "");
            fails(() -> store.importZip(bad, kit, (p, n, d, t) -> { }, () -> false), "differs from the pinned kit");
            check(store.installed(kit) == null, "a failed import installs nothing");
            Path other = temporary.resolve("other.zip");
            zip(other, files, "{}".getBytes(StandardCharsets.UTF_8), "");
            fails(() -> store.importZip(other, kit, (p, n, d, t) -> { }, () -> false), "different build kit");
            Map<String, byte[]> extra = new TreeMap<>(files);
            extra.put("recipe/extra", new byte[1]);
            Path more = temporary.resolve("more.zip");
            zip(more, extra, null, "");
            fails(() -> store.importZip(more, kit, (p, n, d, t) -> { }, () -> false), "Unexpected file");
            // The GitHub artifact layout (files at the top) and a ZIP wrapped in one folder both import.
            Path good = temporary.resolve("good.zip");
            zip(good, files, raw, "azerrothmulti-build-kit/");
            int[] cached = {0};
            Path folder = store.importZip(good, kit, (phase, name, done, total) -> { if (phase.equals("import-cached")) cached[0]++; }, () -> false);
            check(cached[0] >= 1, "files checked by the failed import are not copied again");
            check(folder.equals(store.installed(kit)) && Files.readAllBytes(folder.resolve("kit.json")).length == raw.length, "installed");
            check(new String(Files.readAllBytes(folder.resolve("recipe/configure.args")), StandardCharsets.UTF_8).equals("-DX=1\n"), "files kept");
            store.verify(kit, (p, n, d, t) -> { }, () -> false);
            // Export writes what import accepts.
            ByteArrayOutputStream exported = new ByteArrayOutputStream();
            store.exportZip(kit, exported, (p, n, d, t) -> { }, () -> false);
            Path copy = temporary.resolve("exported.zip");
            Files.write(copy, exported.toByteArray());
            KitStore second = new KitStore(temporary.resolve("kits-2"));
            check(second.importZip(copy, kit, (p, n, d, t) -> { }, () -> false) != null, "an exported kit imports again");
            // A changed stored file is found by a full check and by export.
            Files.write(folder.resolve("source/s.tar.gz"), "SOURCE".getBytes(StandardCharsets.UTF_8));
            fails(() -> store.verify(kit, (p, n, d, t) -> { }, () -> false), "changed");
            fails(() -> store.exportZip(kit, new ByteArrayOutputStream(), (p, n, d, t) -> { }, () -> false), "changed");
            KitStore third = new KitStore(temporary.resolve("kits-3"));
            fails(() -> third.importZip(good, kit, (p, n, d, t) -> { }, () -> true), "Stopped");
            store.retainOnly(Collections.emptySet());
            check(store.installed(kit) == null, "retainOnly removes other kits");
        } finally {
            KitStore.deleteTree(temporary);
        }
    }

    private static void slots() throws Exception {
        Path temporary = Files.createTempDirectory("azm-slots-test");
        try {
            BuildSlots slots = new BuildSlots(temporary.resolve("slots"));
            Files.write(temporary.resolve("slots/job.3"), "999\n".getBytes(StandardCharsets.US_ASCII));
            Files.write(temporary.resolve("slots/stop"), new byte[0]);
            slots.prepare(2);
            check(slots.allowed() == 2 && slots.jobs().isEmpty() && !Files.exists(temporary.resolve("slots/stop")), "prepare clears");
            Files.write(temporary.resolve("slots/job.1"), "4242\n".getBytes(StandardCharsets.US_ASCII));
            Files.setLastModifiedTime(temporary.resolve("slots/job.1"), java.nio.file.attribute.FileTime.fromMillis(2000));
            Files.write(temporary.resolve("slots/job.0"), "4241\n".getBytes(StandardCharsets.US_ASCII));
            Files.setLastModifiedTime(temporary.resolve("slots/job.0"), java.nio.file.attribute.FileTime.fromMillis(1000));
            Files.write(temporary.resolve("slots/job.2"), "partial".getBytes(StandardCharsets.US_ASCII));
            List<BuildSlots.Job> jobs = slots.jobs();
            check(jobs.size() == 2 && jobs.get(0).launcherPid == 4241 && jobs.get(1).slot == 1, "jobs oldest first, unreadable skipped");
            slots.setAllowed(5);
            check(slots.allowed() == 5, "allowed written");
            slots.requeue(1);
            check(Files.exists(temporary.resolve("slots/requeue.1")), "requeue marker");
            Files.write(temporary.resolve("slots/requeued.log"), "requeued\nrequeued\n".getBytes(StandardCharsets.US_ASCII));
            check(slots.requeued() == 2, "requeues counted");
            fails(() -> slots.setAllowed(0), "Workers");
        } finally {
            KitStore.deleteTree(temporary);
        }
    }

    private static void processes() throws Exception {
        check(ProcessTree.parse("123 (cc1 plus) (x)) R 100 1 1 0 -1 0 0 0 0 0 5 6 0 0 20 0 1 0 777 1000 250 18446744073709551615",
            4096).residentBytes == 250 * 4096L, "a name with spaces and parentheses");
        Path proc = Files.createTempDirectory("azm-proc-test");
        try {
            String[][] rows = {{"100", "1", "dash"}, {"101", "100", "g++"}, {"102", "101", "cc1plus"}, {"103", "1", "other"}};
            long[] rss = {10, 20, 300, 40};
            for (int i = 0; i < rows.length; i++) {
                Path dir = proc.resolve(rows[i][0]);
                Files.createDirectories(dir);
                Files.write(dir.resolve("stat"), (rows[i][0] + " (" + rows[i][2] + ") S " + rows[i][1]
                    + " 1 1 0 -1 0 0 0 0 0 1 1 0 0 20 0 1 0 " + (500 + i) + " 1000 " + rss[i] + " 0").getBytes(StandardCharsets.UTF_8));
            }
            Files.createDirectories(proc.resolve("self"));
            Files.createDirectories(proc.resolve("104"));          // ended: no stat
            ProcessTree tree = ProcessTree.read(proc, 4096);
            check(tree.size() == 4, "readable processes: " + tree.size());
            check(tree.descendants(100).size() == 2 && tree.treeBytes(100) == (10 + 20 + 300) * 4096L, "job tree and its memory");
            check(tree.get(102).startTicks == 502 && tree.get(102).name.equals("cc1plus"), "fields");
        } finally {
            KitStore.deleteTree(proc);
        }
    }

    private static void text() {
        long[] progress = BuildText.ninjaProgress("[123/4567] Building CXX object src/server/game/CMakeFiles/game.dir/Entities/Player.cpp.o");
        check(progress != null && progress[0] == 123 && progress[1] == 4567, "ninja progress");
        check(BuildText.ninjaWhat("[1/2] Building CXX object src/a/b/Player.cpp.o").equals("Building CXX Player.cpp.o"), "ninja target");
        check(BuildText.ninjaProgress("azm: compiled") == null && BuildText.ninjaProgress("[5/3] x") == null, "other lines");
        long[] memory = BuildText.memInfo("MemTotal:       11845048 kB\nMemFree:  10 kB\nMemAvailable:    6000000 kB\n");
        check(memory != null && memory[0] == 11845048L * 1024 && memory[1] == 6000000L * 1024, "meminfo");
        check(BuildText.memInfo("MemTotal: 1 kB\n") == null, "MemAvailable required");
        check(BuildText.duration(3_725_000).equals("1 h 02 min") && BuildText.duration(65_000).equals("1 min 05 s"), "durations");
        check(BuildText.json("a\"b\\c\n\u0001").equals("\"a\\\"b\\\\c\\n\\u0001\""), "json strings");
    }

    private static void journal() throws Exception {
        Path temporary = Files.createTempDirectory("azm-journal-test");
        try {
            Path file = temporary.resolve("journal.json");
            BuildJournal journal = BuildJournal.read(file);
            check(!journal.started() && journal.next() == BuildJournal.Step.PREPARE, "a new journal");
            journal.kitId = "k";
            journal.label = "Esteria \"server\"";
            journal.maxWorkers = 6;
            journal.steps.get(BuildJournal.Step.PREPARE).status = "done";
            journal.steps.get(BuildJournal.Step.PREPARE).millis = 61_000;
            journal.steps.get(BuildJournal.Step.CONFIGURE).status = "running";
            journal.running = true;
            journal.lastAllowed = 4;
            journal.write(file);
            BuildJournal again = BuildJournal.read(file);
            check(again.label.equals("Esteria \"server\"") && again.maxWorkers == 6 && again.lastAllowed == 4, "round trip");
            check(again.recoverAfterRestart() && again.steps.get(BuildJournal.Step.CONFIGURE).status.equals("stopped")
                && again.interruptions == 1 && again.next() == BuildJournal.Step.CONFIGURE, "a running build found after a restart");
            check(!again.recoverAfterRestart(), "only once");
            check(again.summaryLines().get(0).contains("1 min 01 s"), "summary");
        } finally {
            KitStore.deleteTree(temporary);
        }
    }
}
