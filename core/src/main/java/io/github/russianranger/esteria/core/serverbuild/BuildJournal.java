package io.github.russianranger.esteria.core.serverbuild;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The record of one build folder, written after every change so a build Android stopped can be
 * shown and resumed: which steps finished and how long each took, whether a step was running
 * when the app went away, and the worker count at the last reading.
 */
public final class BuildJournal {
    public enum Step {
        PREPARE("prepare", "Unpack and patch the source"),
        CONFIGURE("configure", "Configure (CMake)"),
        COMPILE("compile", "Compile and link"),
        INSTALL("install", "Install into the stage"),
        CHECK("check", "Check the programs");
        public final String id, label;
        Step(String id, String label) { this.id = id; this.label = label; }
    }

    public static final class StepRecord {
        public String status = "pending";   // pending, running, done, failed, stopped
        public long millis, attempts;
        public String detail = "";
    }

    public String kitId = "", label = "";
    public long createdAt, updatedAt, interruptions;
    public int maxWorkers, lastAllowed;
    /** True while a step runs; still true when the app starts again means Android stopped the build. */
    public boolean running;
    public String result = "";
    public final Map<Step, StepRecord> steps = new LinkedHashMap<>();

    public BuildJournal() { for (Step step : Step.values()) steps.put(step, new StepRecord()); }

    public static BuildJournal read(Path file) throws IOException {
        BuildJournal journal = new BuildJournal();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return journal;
        byte[] raw = Files.readAllBytes(file);
        Object value = CompanionJson.parse(new String(raw, StandardCharsets.UTF_8), 64 * 1024, "Build journal");
        if (!(value instanceof Map)) throw new IOException("Build journal is not an object");
        @SuppressWarnings("unchecked") Map<String, Object> root = (Map<String, Object>) value;
        journal.kitId = CompanionJson.string(root, "kitId");
        journal.label = CompanionJson.string(root, "label");
        journal.createdAt = CompanionJson.whole(root, "createdAt");
        journal.updatedAt = CompanionJson.whole(root, "updatedAt");
        journal.interruptions = CompanionJson.whole(root, "interruptions");
        journal.maxWorkers = CompanionJson.integer(root, "maxWorkers");
        journal.lastAllowed = CompanionJson.integer(root, "lastAllowed");
        journal.running = CompanionJson.bool(root, "running");
        journal.result = CompanionJson.string(root, "result");
        Object steps = root.get("steps");
        if (steps instanceof Map) {
            @SuppressWarnings("unchecked") Map<String, Object> map = (Map<String, Object>) steps;
            for (Step step : Step.values()) {
                Object item = map.get(step.id);
                if (!(item instanceof Map)) continue;
                @SuppressWarnings("unchecked") Map<String, Object> record = (Map<String, Object>) item;
                StepRecord target = journal.steps.get(step);
                target.status = CompanionJson.string(record, "status");
                if (target.status.isEmpty()) target.status = "pending";
                target.millis = CompanionJson.whole(record, "millis");
                target.attempts = CompanionJson.whole(record, "attempts");
                target.detail = CompanionJson.string(record, "detail");
            }
        }
        return journal;
    }

    public synchronized void write(Path file) throws IOException {
        updatedAt = System.currentTimeMillis();
        StringBuilder out = new StringBuilder("{\n");
        out.append("  \"formatVersion\": 1,\n");
        out.append("  \"kitId\": ").append(BuildText.json(kitId)).append(",\n");
        out.append("  \"label\": ").append(BuildText.json(label)).append(",\n");
        out.append("  \"createdAt\": ").append(createdAt).append(",\n");
        out.append("  \"updatedAt\": ").append(updatedAt).append(",\n");
        out.append("  \"interruptions\": ").append(interruptions).append(",\n");
        out.append("  \"maxWorkers\": ").append(maxWorkers).append(",\n");
        out.append("  \"lastAllowed\": ").append(lastAllowed).append(",\n");
        out.append("  \"running\": ").append(running).append(",\n");
        out.append("  \"result\": ").append(BuildText.json(result)).append(",\n");
        out.append("  \"steps\": {");
        boolean first = true;
        for (Map.Entry<Step, StepRecord> item : steps.entrySet()) {
            StepRecord record = item.getValue();
            out.append(first ? "\n" : ",\n").append("    ").append(BuildText.json(item.getKey().id)).append(": {\"status\": ")
                .append(BuildText.json(record.status)).append(", \"millis\": ").append(record.millis).append(", \"attempts\": ")
                .append(record.attempts).append(", \"detail\": ").append(BuildText.json(record.detail)).append('}');
            first = false;
        }
        out.append("\n  }\n}\n");
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temporary, out.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The first step that is not done, or null when every step is. */
    public Step next() {
        for (Map.Entry<Step, StepRecord> item : steps.entrySet()) if (!"done".equals(item.getValue().status)) return item.getKey();
        return null;
    }

    public boolean started() {
        for (StepRecord record : steps.values()) if (!"pending".equals(record.status)) return true;
        return false;
    }

    public long totalMillis() {
        long total = 0;
        for (StepRecord record : steps.values()) total += record.millis;
        return total;
    }

    /** A step that was running when the app last stopped becomes "stopped" (Android ended the build). */
    public boolean recoverAfterRestart() {
        if (!running) return false;
        running = false;
        interruptions++;
        for (StepRecord record : steps.values()) if ("running".equals(record.status)) record.status = "stopped";
        result = "stopped by Android";
        return true;
    }

    public List<String> summaryLines() {
        List<String> lines = new ArrayList<>();
        for (Map.Entry<Step, StepRecord> item : steps.entrySet()) {
            StepRecord record = item.getValue();
            String time = record.millis > 0 ? " · " + BuildText.duration(record.millis) : "";
            lines.add(item.getKey().label + ": " + record.status + time + (record.detail.isEmpty() ? "" : " · " + record.detail));
        }
        return Collections.unmodifiableList(lines);
    }
}
