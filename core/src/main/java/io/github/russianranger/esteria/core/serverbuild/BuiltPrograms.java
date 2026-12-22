package io.github.russianranger.esteria.core.serverbuild;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Which server programs built on this device a profile runs, and which version it ran before them. The record
 * and the folders it names are in the profile's own state, so they park and return with it. A profile without a
 * record runs the server the app carries, when its recipe has one.
 *
 * <p>The version before stays until the next one replaces it: going back to it is possible while the database has
 * not moved on for good (runtime/server_backup.py keeps the undo copy of an update until the new servers ran once).
 */
public final class BuiltPrograms {
    public static final String FOLDER = "state/built-server", RECORD = FOLDER + "/programs.json";
    private static final int MAX_BYTES = 128 * 1024;

    /** One version of a profile's server: the bundled one, or programs copied from a build on this device. */
    public static final class Version {
        public final boolean bundled;
        /** The kit it was built from, the server's commit, its version (with modules, a hash over all of them) and that commit's date. */
        public final String kitId, commit, revision, date;
        /** What the profile names as its source while it runs this: both "" for the server the app carries. */
        public final String repo, ref;
        /** False for a record from before v13, which does not say what the profile names. */
        public final boolean chosen;
        /** Below the app's files, "" for the bundled server. */
        public final String folder;
        public final long at;
        /** Program → its size and SHA-256. */
        public final Map<String, KitManifest.Pin> files;

        public Version(boolean bundled, String kitId, String commit, String revision, String date, String repo, String ref, String folder, long at,
                Map<String, KitManifest.Pin> files) {
            this.bundled = bundled; this.kitId = kitId; this.commit = commit; this.revision = revision; this.date = date == null ? "" : date;
            this.chosen = ref != null; this.repo = repo == null ? "" : repo; this.ref = ref == null ? "" : ref; this.folder = folder; this.at = at;
            this.files = Collections.unmodifiableMap(new TreeMap<>(files));
        }

        /** The server the app carries, at the version it had when it was replaced. */
        public static Version bundled(String revision, String date) {
            return new Version(true, "", revision, revision, date, "", "", "", 0, Collections.<String, KitManifest.Pin>emptyMap());
        }

        public String shortRevision() { return revision.substring(0, Math.min(8, revision.length())); }

        private String json(String indent) {
            StringBuilder text = new StringBuilder("{\n");
            if (bundled) text.append(indent).append("  \"bundled\": true,\n");
            text.append(indent).append("  \"kitId\": \"").append(kitId).append("\",\n").append(indent).append("  \"serverCommit\": \"").append(commit)
                .append("\",\n").append(indent).append("  \"serverRevision\": \"").append(revision).append("\",\n").append(indent).append("  \"sourceDate\": ")
                .append(BuildText.json(date)).append(",\n");
            if (chosen) text.append(indent).append("  \"repo\": ").append(BuildText.json(repo)).append(",\n").append(indent)
                .append("  \"ref\": ").append(BuildText.json(ref)).append(",\n");
            text.append(indent).append("  \"folder\": ").append(BuildText.json(folder))
                .append(",\n").append(indent).append("  \"deployedAt\": ").append(at).append(",\n").append(indent).append("  \"files\": {");
            int count = 0;
            for (Map.Entry<String, KitManifest.Pin> file : files.entrySet())
                text.append(count++ == 0 ? "\n" : ",\n").append(indent).append("    ").append(BuildText.json(file.getKey())).append(": {\"bytes\": ")
                    .append(file.getValue().bytes).append(", \"sha256\": \"").append(file.getValue().sha256).append("\"}");
            return text.append(count == 0 ? "}" : "\n" + indent + "  }").toString();
        }
    }

    /** What the profile runs, or null for the server the app carries (or none yet); and what it ran before, or null. */
    public final Version current, previous;

    private BuiltPrograms(Version current, Version previous) { this.current = current; this.previous = previous; }

    public static BuiltPrograms read(Path root) throws IOException {
        Path file = root.resolve(RECORD);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return new BuiltPrograms(null, null);
        if (Files.size(file) > MAX_BYTES) throw unreadable();
        Object value = CompanionJson.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), MAX_BYTES, "Server programs record");
        if (!(value instanceof Map)) throw unreadable();
        @SuppressWarnings("unchecked") Map<String, Object> record = (Map<String, Object>) value;
        try {
            Version current = version(record), previous = null;
            if (record.get("previous") instanceof Map) {
                @SuppressWarnings("unchecked") Map<String, Object> before = (Map<String, Object>) record.get("previous");
                previous = version(before);
            }
            if (current.bundled) throw unreadable();
            return new BuiltPrograms(current, previous);
        } catch (IllegalArgumentException | ClassCastException invalid) { throw unreadable(); }
    }

    private static IOException unreadable() { return new IOException("The record of the server built on this device is unreadable"); }

    /** Records from before v13 name no version, source or date: their commit is their version, and the profile's choice is unknown. */
    private static Version version(Map<String, Object> record) throws IOException {
        String commit = CompanionJson.string(record, "serverCommit"), revision = text(record, "serverRevision", commit), folder = text(record, "folder", "");
        boolean bundled = Boolean.TRUE.equals(record.get("bundled"));
        if (!revision.matches("[0-9a-f]{40}") || !bundled && !folder.matches("\\Q" + FOLDER + "\\E/[0-9]{1,20}")) throw unreadable();
        Map<String, KitManifest.Pin> files = new TreeMap<>();
        if (record.get("files") instanceof Map) for (Map.Entry<?, ?> row : ((Map<?, ?>) record.get("files")).entrySet()) {
            @SuppressWarnings("unchecked") Map<String, Object> pin = (Map<String, Object>) row.getValue();
            files.put(String.valueOf(row.getKey()), new KitManifest.Pin(CompanionJson.whole(pin, "bytes"), text(pin, "sha256", "")));
        }
        return new Version(bundled, text(record, "kitId", ""), commit, revision, text(record, "sourceDate", ""), text(record, "repo", ""),
            text(record, "ref", null), folder, CompanionJson.whole(record, "deployedAt"), files);
    }

    private static String text(Map<String, Object> record, String name, String missing) {
        Object value = record.get(name);
        return value instanceof String ? (String) value : missing;
    }

    /**
     * The folder of programs to mount for the version the profile runs, or null when it uses none built here. Every
     * program must still be there with its recorded size.
     */
    public Path programs(Path root, String revision, String... required) throws IOException {
        if (current == null) return null;
        if (!current.revision.equals(revision))
            throw new IOException("The server built on this device is another version (" + current.shortRevision() + ") than this profile names ("
                + revision.substring(0, Math.min(8, revision.length())) + "). Use a build of that version");
        Path folder = root.resolve(current.folder);
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The server built on this device is missing; use the build again");
        for (String name : required) {
            KitManifest.Pin pin = current.files.get(name);
            if (pin == null) throw unreadable();
            Path program = folder.resolve(name);
            if (!Files.isRegularFile(program, LinkOption.NOFOLLOW_LINKS) || Files.size(program) != pin.bytes)
                throw new IOException("The server built on this device changed (" + name + "); use the build again");
        }
        return folder;
    }

    /**
     * Records that the profile runs {@code next} from now on (its folder is complete), after {@code before}: null when it
     * ran nothing. Building the same version again keeps the version before it. Other folders of programs are removed.
     */
    public static BuiltPrograms use(Path root, Version next, Version before) throws IOException {
        BuiltPrograms old;
        try { old = read(root); } catch (IOException unreadable) { old = new BuiltPrograms(null, null); }
        Version previous = before != null && before.revision.equals(next.revision) ? old.previous : before;
        if (previous != null && previous.revision.equals(next.revision)) previous = null;
        write(root, next, previous);
        return new BuiltPrograms(next, previous);
    }

    /** The profile runs the version before again; the one it leaves is forgotten. Returns it. */
    public Version back(Path root) throws IOException {
        if (previous == null) throw new IOException("There is no earlier version to go back to");
        if (previous.bundled) clear(root);
        else write(root, previous, null);
        return previous;
    }

    /** Back to the server the app carries, or to none: the record first, then the programs. */
    public static void clear(Path root) throws IOException {
        Files.deleteIfExists(root.resolve(RECORD));
        KitStore.deleteTree(root.resolve(FOLDER));
    }

    private static void write(Path root, Version current, Version previous) throws IOException {
        String text = current.json("").replaceFirst("^\\{\n", "{\n  \"formatVersion\": 1,\n") + (previous == null ? "" : ",\n  \"previous\": " + previous.json("  ") + "\n  }") + "\n}\n";
        Path file = root.resolve(RECORD), temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.createDirectories(file.getParent());
        Files.write(temporary, text.getBytes(StandardCharsets.UTF_8));
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(file.getParent())) {
            for (Path entry : entries) {
                String name = FOLDER + "/" + entry.getFileName();
                if (!entry.equals(file) && !name.equals(current.folder) && (previous == null || !name.equals(previous.folder))) KitStore.deleteTree(entry);
            }
        }
    }

    // ---------------------------------------------------------------- databases only go forward

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xx", Locale.ROOT);

    /** Seconds of a commit date as a kit records it ("2026-12-17 07:11:23 -0600"), or -1 when there is none. */
    public static long seconds(String date) {
        try { return date == null || date.isEmpty() ? -1 : OffsetDateTime.parse(date.trim(), DATE).toEpochSecond(); }
        catch (RuntimeException unknown) { return -1; }
    }

    /** True when {@code date} lies before {@code than}: a database of the later version cannot serve the earlier one. False when either is unknown. */
    public static boolean older(String date, String than) {
        long first = seconds(date), second = seconds(than);
        return first >= 0 && second >= 0 && first < second;
    }
}
