package io.github.russianranger.esteria.core.source;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Untouched, hashed source inputs (AZERROTHMULTI.md, Phase 3). Each object is stored once under
 * {@code objects/<sha256>} and never changes; {@code index.json} records its size, its kind and
 * every origin it came from (a GitHub repository at an exact commit, an imported file's name, or a
 * download URL), and the family detected in it. Objects arrive through {@code incoming/}: hashed
 * while written, checked against an expected hash when one is known, synced, then renamed into
 * place. Adding the same bytes again only adds an origin.
 */
public final class SourceVault {
    public static final long MAX_OBJECT_BYTES = 4L << 30;
    private static final int MAX_INDEX = 1 << 20, MAX_OBJECTS = 512, MAX_ORIGINS = 16;

    /** Where an object came from. */
    public static final class Origin {
        public final String kind, repo, commit, path, fileName, url;
        private Origin(String kind, String repo, String commit, String path, String fileName, String url) {
            this.kind = kind; this.repo = repo; this.commit = commit; this.path = path; this.fileName = fileName; this.url = url;
        }
        /** A GitHub archive of {@code repo} at an exact commit; {@code path} is where a submodule sits in its parent ("" for a top source). */
        public static Origin github(String repo, String commit, String path) throws IOException {
            if (repo == null || !repo.matches("https://github[.]com/[A-Za-z0-9][A-Za-z0-9_.-]{0,99}/[A-Za-z0-9_.-]{1,100}"))
                throw new IOException("Use an HTTPS GitHub owner/repository URL");
            if (commit == null || !commit.matches("[0-9a-f]{40}")) throw new IOException("A source must name an exact 40-character commit");
            String where = path == null ? "" : path;
            if (where.length() > 400 || where.startsWith("/") || where.contains("..") || where.contains("\\") || where.contains("\n"))
                throw new IOException("Invalid submodule path");
            return new Origin("github", repo, commit, where, "", "");
        }
        /** A file the owner imported; only its name is kept (never where it was on the device). */
        public static Origin imported(String fileName) throws IOException {
            String name = fileName == null ? "" : fileName.replaceAll(".*[/\\\\]", "");
            if (name.isEmpty() || name.length() > 200 || name.chars().anyMatch(c -> c < 0x20)) name = "imported";
            return new Origin("import", "", "", "", name, "");
        }
        /** A download the source declares (fetched by the app, never by a build). */
        public static Origin download(String url) throws IOException {
            if (url == null || !url.startsWith("https://") || url.length() > 2000 || url.chars().anyMatch(c -> c < 0x21))
                throw new IOException("A download must be an HTTPS URL");
            return new Origin("download", "", "", "", "", url);
        }
        String json() {
            Map<String, String> fields = new TreeMap<>();
            fields.put("kind", kind);
            if (!repo.isEmpty()) fields.put("repo", repo);
            if (!commit.isEmpty()) fields.put("commit", commit);
            if (!path.isEmpty()) fields.put("path", path);
            if (!fileName.isEmpty()) fields.put("fileName", fileName);
            if (!url.isEmpty()) fields.put("url", url);
            StringBuilder text = new StringBuilder("{");
            for (Map.Entry<String, String> field : fields.entrySet())
                text.append(text.length() == 1 ? "" : ", ").append(quote(field.getKey())).append(": ").append(quote(field.getValue()));
            return text.append('}').toString();
        }
        boolean same(Origin other) { return json().equals(other.json()); }
        static Origin read(Map<String, Object> value) throws IOException {
            String kind = CompanionJson.string(value, "kind");
            switch (kind) {
                case "github": return github(CompanionJson.string(value, "repo"), CompanionJson.string(value, "commit"), CompanionJson.string(value, "path"));
                case "import": return imported(CompanionJson.string(value, "fileName"));
                case "download": return download(CompanionJson.string(value, "url"));
                default: throw new IOException("Unknown source origin");
            }
        }
    }

    /** One stored object. */
    public static final class Entry {
        public final String sha256, family, commit;
        public final long bytes, addedAt;
        public final List<Origin> origins;
        Entry(String sha256, long bytes, long addedAt, String family, String commit, List<Origin> origins) {
            this.sha256 = sha256; this.bytes = bytes; this.addedAt = addedAt; this.family = family; this.commit = commit;
            this.origins = Collections.unmodifiableList(new ArrayList<>(origins));
        }
    }

    private final Path folder;

    public SourceVault(Path folder) throws IOException {
        if (folder == null || !folder.isAbsolute()) throw new IOException("Absolute vault folder required");
        for (Path path : new Path[]{folder, folder.resolve("objects"), folder.resolve("incoming")}) {
            if (Files.isSymbolicLink(path)) throw new IOException("The source vault cannot be a symbolic link");
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        this.folder = folder;
    }

    public synchronized List<Entry> entries() throws IOException { return Collections.unmodifiableList(new ArrayList<>(load().values())); }

    /** The entry for an object, or null when the vault does not hold it. */
    public synchronized Entry get(String sha256) throws IOException {
        requireHash(sha256);
        return load().get(sha256);
    }

    /** The stored object (read-only use). */
    public synchronized Path object(String sha256) throws IOException {
        if (get(sha256) == null) throw new IOException("The source vault does not hold " + sha256.substring(0, 12));
        Path object = folder.resolve("objects").resolve(sha256);
        if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) throw new IOException("A vault object is missing: " + sha256.substring(0, 12));
        return object;
    }

    /**
     * Stores the stream's bytes (at most {@code maxBytes}), or adds {@code origin} to the object that
     * already holds them. With {@code expectedSha256} the bytes must have that hash.
     * {@code detect} classifies the finished file (family and commit), or may be null.
     */
    public synchronized Entry add(InputStream input, long maxBytes, String expectedSha256, Origin origin,
            Detector detect, BooleanSupplier cancelled) throws IOException {
        if (input == null || origin == null) throw new IOException("Source and origin required");
        if (expectedSha256 != null) requireHash(expectedSha256);
        long limit = Math.min(maxBytes, MAX_OBJECT_BYTES);
        Path partial = folder.resolve("incoming").resolve(UUID.randomUUID() + ".partial");
        MessageDigest digest = sha256();
        long total = 0;
        try {
            try (FileChannel channel = FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                 OutputStream output = java.nio.channels.Channels.newOutputStream(channel)) {
                byte[] buffer = new byte[1 << 16];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (cancelled != null && cancelled.getAsBoolean()) throw new java.io.InterruptedIOException("Source intake cancelled");
                    total += count;
                    if (total > limit) throw new IOException("The source is larger than " + (limit >> 20) + " MB");
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                }
                output.flush();
                channel.force(true);
            }
            if (total == 0) throw new IOException("The source is empty");
            String sha = hex(digest.digest());
            if (expectedSha256 != null && !expectedSha256.equals(sha))
                throw new IOException("The source's SHA-256 is " + sha.substring(0, 12) + "…, not the expected " + expectedSha256.substring(0, 12) + "…");
            Map<String, Entry> index = load();
            Entry existing = index.get(sha);
            Path object = folder.resolve("objects").resolve(sha);
            if (existing != null) {
                if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS) || Files.size(object) != existing.bytes)
                    throw new IOException("A vault object is damaged: " + sha.substring(0, 12) + "; nothing was added");
                if ("github".equals(origin.kind) && !existing.commit.isEmpty() && !existing.commit.equals(origin.commit))
                    throw new IOException("These bytes are commit " + existing.commit.substring(0, 12) + ", not the requested " + origin.commit.substring(0, 12));
                List<Origin> origins = new ArrayList<>(existing.origins);
                boolean known = false;
                for (Origin item : origins) known |= item.same(origin);
                if (!known && origins.size() < MAX_ORIGINS) origins.add(origin);
                Entry merged = new Entry(sha, existing.bytes, existing.addedAt, existing.family, existing.commit, origins);
                index.put(sha, merged);
                store(index);
                return merged;
            }
            if (index.size() >= MAX_OBJECTS) throw new IOException("The source vault holds " + MAX_OBJECTS + " objects; remove some first");
            // Classify before the object is placed, so a mismatch leaves nothing behind.
            String family = "", commit = "";
            if (detect != null) {
                SourceFamily.Result found = detect.detect(partial);
                if (found != null) { family = found.family == null ? "" : found.family; commit = found.commit == null ? "" : found.commit; }
            }
            if ("github".equals(origin.kind) && !commit.isEmpty() && !commit.equals(origin.commit))
                throw new IOException("The archive says commit " + commit.substring(0, 12) + ", not the requested " + origin.commit.substring(0, 12));
            Files.setPosixFilePermissions(partial, PosixFilePermissions.fromString("r--------"));
            if (Files.exists(object, LinkOption.NOFOLLOW_LINKS)) {
                // Left by an interrupted add before the index was written: keep it only if it is these bytes.
                if (!sha.equals(hashFile(object))) throw new IOException("An unindexed vault object differs from its name; nothing was added");
                Files.delete(partial);
            } else {
                Files.move(partial, object, StandardCopyOption.ATOMIC_MOVE);
            }
            sync(folder.resolve("objects"));
            List<Origin> origins = new ArrayList<>();
            origins.add(origin);
            Entry created = new Entry(sha, total, System.currentTimeMillis(), family, commit, origins);
            index.put(sha, created);
            store(index);
            return created;
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    /** The object holding a GitHub repository's archive at a commit (any submodule path), or null. */
    public synchronized Entry findGitHub(String repo, String commit) throws IOException {
        Origin wanted = Origin.github(repo, commit, "");
        for (Entry entry : load().values())
            for (Origin origin : entry.origins)
                if ("github".equals(origin.kind) && origin.repo.equalsIgnoreCase(wanted.repo) && origin.commit.equals(wanted.commit)) return entry;
        return null;
    }

    /** Records another origin for an object the vault already holds (a submodule used again elsewhere). */
    public synchronized Entry addOrigin(String sha256, Origin origin) throws IOException {
        requireHash(sha256);
        Map<String, Entry> index = load();
        Entry existing = index.get(sha256);
        if (existing == null) throw new IOException("The source vault does not hold " + sha256.substring(0, 12));
        if ("github".equals(origin.kind) && !existing.commit.isEmpty() && !existing.commit.equals(origin.commit))
            throw new IOException("These bytes are commit " + existing.commit.substring(0, 12) + ", not " + origin.commit.substring(0, 12));
        for (Origin item : existing.origins) if (item.same(origin)) return existing;
        if (existing.origins.size() >= MAX_ORIGINS) return existing;
        List<Origin> origins = new ArrayList<>(existing.origins);
        origins.add(origin);
        Entry merged = new Entry(sha256, existing.bytes, existing.addedAt, existing.family, existing.commit, origins);
        index.put(sha256, merged);
        store(index);
        return merged;
    }

    /**
     * Records a complete source set ({@code sets/<owner>_<name>_<commit>.json}): every object it names
     * must be in the vault, with the commit its archive records when it records one.
     */
    public synchronized void putSet(SourceSet set) throws IOException {
        Map<String, Entry> index = load();
        requireSetObject(index, set.object, set.commit);
        for (SourceSet.Part part : set.parts) requireSetObject(index, part.object, part.commit);
        Path sets = folder.resolve("sets");
        if (Files.isSymbolicLink(sets)) throw new IOException("The source vault's sets cannot be a symbolic link");
        if (!Files.isDirectory(sets, LinkOption.NOFOLLOW_LINKS))
            Files.createDirectories(sets, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path target = sets.resolve(set.fileName()), temporary = sets.resolve(set.fileName() + ".new");
        Files.deleteIfExists(temporary);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             OutputStream output = java.nio.channels.Channels.newOutputStream(channel)) {
            output.write(set.json().getBytes(StandardCharsets.UTF_8));
            output.flush();
            channel.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        sync(sets);
    }

    /** Every recorded source set, newest first; an unreadable set file stops the read (it is never skipped quietly). */
    public synchronized List<SourceSet> sets() throws IOException {
        Path sets = folder.resolve("sets");
        List<SourceSet> out = new ArrayList<>();
        if (!Files.isDirectory(sets, LinkOption.NOFOLLOW_LINKS)) return out;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(sets, "*.json")) {
            for (Path file : files) {
                if (out.size() >= MAX_OBJECTS) throw new IOException("Too many source sets");
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > SourceSet.MAX_JSON)
                    throw new IOException("Invalid source set " + file.getFileName());
                SourceSet set = SourceSet.read(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
                if (!set.fileName().equals(file.getFileName().toString())) throw new IOException("A source set is misnamed: " + file.getFileName());
                out.add(set);
            }
        }
        out.sort((a, b) -> Long.compare(b.createdAt, a.createdAt));
        return out;
    }

    /** Keeps a plan until its archives are all in the vault ({@code plans/<owner>_<name>_<commit>.json}). */
    public synchronized void putPlan(SourcePlan plan) throws IOException {
        Path plans = folder.resolve("plans");
        if (Files.isSymbolicLink(plans)) throw new IOException("The source vault's plans cannot be a symbolic link");
        if (!Files.isDirectory(plans, LinkOption.NOFOLLOW_LINKS))
            Files.createDirectories(plans, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path target = plans.resolve(plan.fileName()), temporary = plans.resolve(plan.fileName() + ".new");
        Files.deleteIfExists(temporary);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             OutputStream output = java.nio.channels.Channels.newOutputStream(channel)) {
            output.write(plan.json().getBytes(StandardCharsets.UTF_8));
            output.flush();
            channel.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        sync(plans);
    }

    /** Plans still waiting for archives, oldest first. */
    public synchronized List<SourcePlan> plans() throws IOException {
        Path plans = folder.resolve("plans");
        List<SourcePlan> out = new ArrayList<>();
        if (!Files.isDirectory(plans, LinkOption.NOFOLLOW_LINKS)) return out;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(plans, "*.json")) {
            for (Path file : files) {
                if (out.size() >= MAX_OBJECTS) throw new IOException("Too many source plans");
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > SourcePlan.MAX_JSON)
                    throw new IOException("Invalid source plan " + file.getFileName());
                SourcePlan plan = SourcePlan.read(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
                if (!plan.fileName().equals(file.getFileName().toString())) throw new IOException("A source plan is misnamed: " + file.getFileName());
                out.add(plan);
            }
        }
        out.sort((a, b) -> Long.compare(a.createdAt, b.createdAt));
        return out;
    }

    public synchronized void removePlan(SourcePlan plan) throws IOException {
        Files.deleteIfExists(folder.resolve("plans").resolve(plan.fileName()));
        sync(folder.resolve("plans"));
    }

    /**
     * Turns a plan into a set once every archive it needs is in the vault: one downloaded from that
     * repository at that commit, or an imported archive that records the commit (an archive that does
     * not record its commit cannot be checked, so it never counts). Each archive then gets the GitHub
     * origin the plan names, the set is written and the plan removed. Null while anything is missing.
     */
    public synchronized SourceSet complete(SourcePlan plan, long now) throws IOException {
        Map<String, Entry> index = load();
        List<SourcePlan.Part> parts = plan.parts();
        List<String> objects = new ArrayList<>();
        for (SourcePlan.Part part : parts) {
            Entry found = byCommit(index, part.repo, part.commit);
            if (found == null) return null;
            objects.add(found.sha256);
        }
        List<SourceSet.Part> submodules = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            SourcePlan.Part part = parts.get(i);
            addOrigin(objects.get(i), Origin.github(part.repo, part.commit, part.path));
            if (i > 0) submodules.add(new SourceSet.Part(part.path, part.repo, part.commit, objects.get(i)));
        }
        SourceSet set = new SourceSet(plan.repo, plan.commit, objects.get(0), now, submodules);
        putSet(set);
        removePlan(plan);
        return set;
    }

    /** What a plan still needs: the parts no stored archive satisfies yet. */
    public synchronized List<SourcePlan.Part> missing(SourcePlan plan) throws IOException {
        Map<String, Entry> index = load();
        List<SourcePlan.Part> out = new ArrayList<>();
        for (SourcePlan.Part part : plan.parts()) if (byCommit(index, part.repo, part.commit) == null) out.add(part);
        return out;
    }

    private static Entry byCommit(Map<String, Entry> index, String repo, String commit) {
        Entry recorded = null;
        for (Entry entry : index.values()) {
            if (!entry.commit.equals(commit)) continue;
            for (Origin origin : entry.origins)
                if ("github".equals(origin.kind) && origin.repo.equalsIgnoreCase(repo) && origin.commit.equals(commit)) return entry;
            if (recorded == null) recorded = entry;
        }
        return recorded;
    }

    private static void requireSetObject(Map<String, Entry> index, String sha256, String commit) throws IOException {
        Entry entry = index.get(sha256);
        if (entry == null) throw new IOException("A source set names an object the vault does not hold: " + sha256.substring(0, 12));
        if (!entry.commit.isEmpty() && !entry.commit.equals(commit))
            throw new IOException("A source set names commit " + commit.substring(0, 12) + " for an archive of " + entry.commit.substring(0, 12));
    }

    /** Hashes an object again; true when it still has its name's bytes. */
    public synchronized boolean verify(String sha256) throws IOException { return sha256.equals(hashFile(object(sha256))); }

    /** Classifies a stored archive; see {@link SourceFamily#detect(Path)}. */
    public interface Detector { SourceFamily.Result detect(Path archive) throws IOException; }

    // Index.

    private Map<String, Entry> load() throws IOException {
        Path file = folder.resolve("index.json");
        Map<String, Entry> entries = new TreeMap<>();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return entries;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_INDEX) throw new IOException("Invalid source vault index");
        Object value = CompanionJson.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), MAX_INDEX, "Source vault index");
        if (!(value instanceof Map)) throw new IOException("Invalid source vault index");
        @SuppressWarnings("unchecked") Map<String, Object> root = (Map<String, Object>) value;
        if (CompanionJson.integer(root, "formatVersion") != 1) throw new IOException("Unsupported source vault index");
        for (Map<String, Object> item : CompanionJson.objects(root, "objects")) {
            String sha = CompanionJson.string(item, "sha256");
            requireHash(sha);
            long bytes = CompanionJson.whole(item, "bytes");
            if (bytes <= 0 || bytes > MAX_OBJECT_BYTES) throw new IOException("Invalid source vault entry");
            String commit = CompanionJson.string(item, "commit");
            if (!commit.isEmpty() && !commit.matches("[0-9a-f]{40}")) throw new IOException("Invalid source vault commit");
            String family = CompanionJson.string(item, "family");
            if (!family.isEmpty() && !SourceFamily.FAMILIES.contains(family)) throw new IOException("Invalid source vault family");
            List<Origin> origins = new ArrayList<>();
            for (Map<String, Object> origin : CompanionJson.objects(item, "origins")) origins.add(Origin.read(origin));
            if (origins.isEmpty() || origins.size() > MAX_ORIGINS) throw new IOException("Invalid source vault origins");
            entries.put(sha, new Entry(sha, bytes, CompanionJson.whole(item, "addedAt"), family, commit, origins));
        }
        return entries;
    }

    private void store(Map<String, Entry> entries) throws IOException {
        StringBuilder text = new StringBuilder("{\n  \"formatVersion\": 1,\n  \"objects\": [");
        boolean first = true;
        for (Entry entry : entries.values()) {
            text.append(first ? "\n    " : ",\n    ").append("{\"sha256\": \"").append(entry.sha256).append("\", \"bytes\": ").append(entry.bytes)
                .append(", \"addedAt\": ").append(entry.addedAt);
            if (!entry.family.isEmpty()) text.append(", \"family\": ").append(quote(entry.family));
            if (!entry.commit.isEmpty()) text.append(", \"commit\": \"").append(entry.commit).append('"');
            text.append(", \"origins\": [");
            for (int i = 0; i < entry.origins.size(); i++) text.append(i == 0 ? "" : ", ").append(entry.origins.get(i).json());
            text.append("]}");
            first = false;
        }
        text.append(first ? "]\n}\n" : "\n  ]\n}\n");
        Path target = folder.resolve("index.json"), temporary = folder.resolve("index.json.new");
        Files.deleteIfExists(temporary);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             OutputStream output = java.nio.channels.Channels.newOutputStream(channel)) {
            output.write(text.toString().getBytes(StandardCharsets.UTF_8));
            output.flush();
            channel.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        sync(folder);
    }

    /** Removes incoming files an interrupted add left behind. */
    public synchronized int cleanIncoming() throws IOException {
        int removed = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder.resolve("incoming"), "*.partial")) {
            for (Path entry : entries) { Files.deleteIfExists(entry); removed++; }
        }
        return removed;
    }

    // Helpers.

    static void requireHash(String sha256) throws IOException {
        if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) throw new IOException("Invalid SHA-256");
    }

    private static MessageDigest sha256() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException missing) { throw new IOException("SHA-256 unavailable", missing); }
    }

    static String hashFile(Path file) throws IOException {
        MessageDigest digest = sha256();
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[1 << 16];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return out.toString();
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    private static void sync(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
        catch (IOException | UnsupportedOperationException ignored) {
            // Some Android filesystems refuse directory fsync; the rename itself is atomic.
        }
    }
}
