package io.github.russianranger.esteria.core.importer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import io.github.russianranger.esteria.core.runtime.ExclusiveFileLease;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Transactional file-level resume. Game generations are immutable after publication;
 * runtime state (WTF, saves, databases, logs) belongs outside this store.
 * Memory use is one 128 KiB copy buffer plus a bounded manifest, never whole assets.
 */
public final class GameDataImporter {
    public enum ImportKind { BASE_CLIENT, CONTENT_OVERLAY }
    public interface ProgressListener {
        void onProgress(String path, long completedBytes, long totalBytes, int completedFiles, int totalFiles);
        /** Relative detected root only; provider document identifiers remain opaque. */
        default void onDiagnostic(String phase, String detectedRoot, String path) { }
        /** Something the import or link accepted with a caveat the owner should see in the log. */
        default void onNote(String phase, String note) { }
    }
    public interface Cancellation { boolean isCancelled(); }
    /** An observed source document. IDs are opaque tokens, never destination paths. */
    public static final class InputEntry {
        public final String id, relativePath;
        public final long size, modifiedMillis;
        public InputEntry(String id, String relativePath, long size, long modifiedMillis) {
            this.id = id; this.relativePath = relativePath; this.size = size; this.modifiedMillis = modifiedMillis;
        }
    }
    /**
     * A seek-free folder/document adapter. The adapter must use MetadataBudget during inventory creation,
     * return only regular documents, and reject aliases/cycles/special documents.
     * snapshot is called exactly once. Each stream is opened/closed by this importer.
     * verifyUnchanged must reject an ID, name, type, size or known-mtime change;
     * verifySnapshot checks parent/root identities after all files. Unknown mtimes
     * (<=0) disable resume across operations; unknown file sizes are never accepted.
     */
    public interface InputSource {
        String identity();
        List<InputEntry> snapshot(Cancellation cancellation) throws IOException;
        InputStream open(InputEntry entry) throws IOException;
        void verifyUnchanged(InputEntry entry) throws IOException;
        void verifySnapshot(List<InputEntry> snapshot) throws IOException;
    }
    public static final Cancellation NEVER_CANCELLED = () -> false;
    public static final ProgressListener NO_PROGRESS = (p, b, t, n, f) -> {};
    public static class ImportCancelledException extends IOException {
        private static final long serialVersionUID = 1L;
        public ImportCancelledException() { this("Import cancelled; completed files are retained for resume"); }
        protected ImportCancelledException(String message) { super(message); }
    }
    public static final class ImportMemoryPressureException extends ImportCancelledException {
        private static final long serialVersionUID = 1L;
        public ImportMemoryPressureException() {
            super("Import paused because Android still reports low memory; completed files are retained. Retry the same source after memory recovers.");
        }
    }
    public static final class Result {
        public final Path gameDirectory;
        public final String generation;
        public final int copiedFiles, reusedFiles;
        public final long copiedBytes;
        Result(Path gameDirectory, String generation, int copiedFiles, int reusedFiles, long copiedBytes) {
            this.gameDirectory = gameDirectory; this.generation = generation; this.copiedFiles = copiedFiles; this.reusedFiles = reusedFiles; this.copiedBytes = copiedBytes;
        }
    }
    public static final class Limits {
        public final int maxFiles;
        public final long maxFileBytes, maxTotalBytes, maxMetadataBytes;
        public Limits(int maxFiles, long maxFileBytes, long maxTotalBytes) {
            this(maxFiles, maxFileBytes, maxTotalBytes, MetadataBudget.DEFAULT_MAX_BYTES);
        }
        public Limits(int maxFiles, long maxFileBytes, long maxTotalBytes, long maxMetadataBytes) {
            if (maxFiles < 1 || maxFileBytes < 1 || maxTotalBytes < maxFileBytes) throw new IllegalArgumentException("Invalid import limits");
            if (maxMetadataBytes < 1 || (maxMetadataBytes > MetadataBudget.DEFAULT_MAX_BYTES && maxMetadataBytes != MetadataBudget.UNBOUNDED))
                throw new IllegalArgumentException("Invalid metadata budget");
            this.maxFiles = maxFiles; this.maxFileBytes = maxFileBytes; this.maxTotalBytes = maxTotalBytes; this.maxMetadataBytes = maxMetadataBytes;
        }
        /**
         * No size, count or fixed-estimate cap: a client of any size is accepted when its file tree
         * is valid. Listing it is bounded only by the memory the app can actually use
         * ({@link HeapHeadroom}); copying an import, by the space the copy needs.
         */
        public static Limits defaults() { return new Limits(Integer.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, MetadataBudget.UNBOUNDED); }
        boolean metadataUnbounded() { return maxMetadataBytes == MetadataBudget.UNBOUNDED; }
    }
    /** Admission by the memory this process can actually use, not by a fixed size or count. */
    public static final class HeapHeadroom {
        private HeapHeadroom() { }
        /**
         * Throws when, after a collection, less stays free than an eighth of the heap limit, or a quarter
         * of it up to 32 MiB if that is more (32 MiB of a 256 MiB heap, 64 MiB of 512 MiB).
         */
        public static void require(String activity) throws IOException {
            Runtime runtime = Runtime.getRuntime();
            long maximum = runtime.maxMemory();
            if (maximum == Long.MAX_VALUE) return;
            long reserve = Math.max(maximum / 8, Math.min(32L << 20, maximum / 4));
            if (free(runtime, maximum) >= reserve) return;
            System.gc();
            if (free(runtime, maximum) >= reserve) return;
            throw new IOException("The app ran short of memory while " + activity + " (" + (maximum >> 20) +
                    " MiB available to it); close other apps and try again");
        }
        private static long free(Runtime runtime, long maximum) { return maximum - (runtime.totalMemory() - runtime.freeMemory()); }
    }
    /**
     * Conservative cap for all simultaneously live source/validation/journal bookkeeping.
     * Call before retaining a document during provider enumeration. This is an estimate
     * with generous object/string/map overhead, not a measurement of JVM heap bytes.
     */
    public static final class MetadataBudget {
        /** The largest fixed estimate a caller may ask for; the defaults ask for none. */
        public static final long DEFAULT_MAX_BYTES = 16L << 20;
        /** No fixed estimate: listing is bounded by the memory this process can actually use. */
        public static final long UNBOUNDED = Long.MAX_VALUE;
        private static final int HEADROOM_INTERVAL = 2048;
        private final long maximum;
        private long used;
        private int sinceHeadroom;
        public MetadataBudget() { this(UNBOUNDED); }
        public MetadataBudget(long maximum) {
            if (maximum < 1 || (maximum > DEFAULT_MAX_BYTES && maximum != UNBOUNDED)) throw new IllegalArgumentException("Invalid metadata budget");
            this.maximum = maximum;
        }
        public void add(String relativePath, String documentId, boolean directory) throws IOException {
            if (relativePath == null || documentId == null || relativePath.length() > 1024 || documentId.length() > 4096)
                throw new IOException("Source metadata contains an oversized name or document identity");
            int pathBytes = utf8Length(relativePath), idBytes = utf8Length(documentId);
            if (pathBytes > 1024 || idBytes > 4096) throw new IOException("Source metadata contains an oversized name or document identity");
            long cost = (directory ? 512L : 1024L) + pathBytes * 8L + idBytes * 6L;
            // Validation holds canonical and case-folded parent names/maps together.
            // Charging each parent again per file intentionally overestimates shared paths.
            int prefixBytes = 0;
            for (int at = 0; at < relativePath.length(); at++) {
                char value = relativePath.charAt(at);
                if (value == '/') cost += 256L + prefixBytes * 8L;
                int width = utf8Width(relativePath, at);
                prefixBytes += width;
                if (width == 4) at++; // One supplementary code point, two UTF-16 units.
            }
            reserve(cost);
        }
        void reserve(long bytes) throws IOException {
            if (bytes < 0 || bytes > maximum - used) throw new IOException("Source metadata exceeds the import memory budget (" + maximum + " estimated bytes); use a smaller content package");
            used += bytes;
            if (++sinceHeadroom >= HEADROOM_INTERVAL) { sinceHeadroom = 0; HeapHeadroom.require("listing the client's files"); }
        }
        public long estimatedBytes() { return used; }
    }
    private final Path root;
    private final Limits limits;
    private final ImportIoGovernor io;
    /** True when this filesystem accepted directory fsync; false means process-crash guarantees only. */
    public final boolean directorySyncSupported;

    public GameDataImporter(Path storeRoot) throws IOException { this(storeRoot, Limits.defaults(), ImportIoGovernor.unthrottled()); }
    public GameDataImporter(Path storeRoot, Limits limits) throws IOException { this(storeRoot, limits, ImportIoGovernor.unthrottled()); }
    public GameDataImporter(Path storeRoot, ImportIoGovernor governor) throws IOException { this(storeRoot, Limits.defaults(), governor); }
    public GameDataImporter(Path storeRoot, Limits limits, ImportIoGovernor governor) throws IOException {
        this.root = storeRoot.toAbsolutePath().normalize(); this.limits = limits; this.io = java.util.Objects.requireNonNull(governor);
        Files.createDirectories(root);
        rejectSymlinkAncestors(root);
        Files.createDirectories(root.resolve("generations"));
        rejectSymlinkAncestors(root.resolve("generations"));
        directorySyncSupported = probeDirectorySync(root);
    }

    public Path resolveCurrent() throws IOException {
        String id = currentId();
        if (id == null) return null;
        Path data = root.resolve("generations").resolve(id).resolve("data");
        rejectSymlinkAncestors(data);
        if (!Files.isRegularFile(data.getParent().resolve("complete"), LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Active game generation is incomplete");
        return data;
    }

    /** Earlier complete client copies the current client does not use, and the bytes removing them frees. */
    public static final class Unused {
        public final List<String> generations;
        public final long reclaimableBytes;
        Unused(List<String> generations, long reclaimableBytes) {
            this.generations = Collections.unmodifiableList(new ArrayList<>(generations)); this.reclaimableBytes = reclaimableBytes;
        }
    }
    private static final String RETIRING = "generations-removing";

    /**
     * Lists complete imported copies other than the current client and its overlay ancestors. Unfinished
     * imports stay for resume, linked folders hold no client bytes, and with no current client nothing
     * is listed. Bytes count each file once and leave out files the kept generations share by hard link.
     */
    public Unused unusedGenerations(Cancellation cancellation) throws IOException {
        if (cancellation == null) throw new IllegalArgumentException("Cancellation must not be null");
        try (ImportLock ignored = lock()) { return findUnused(cancellation); }
    }

    /**
     * Removes {@link #unusedGenerations}. Each is first renamed out of {@code generations/}, so an
     * interrupted removal never leaves a usable-looking copy; leftovers are finished on the next call.
     */
    public Unused removeUnusedGenerations(Cancellation cancellation) throws IOException {
        if (cancellation == null) throw new IllegalArgumentException("Cancellation must not be null");
        try (ImportLock ignored = lock()) {
            Path retiring = root.resolve(RETIRING);
            if (Files.exists(retiring, LinkOption.NOFOLLOW_LINKS)) deleteTree(retiring, cancellation);
            Unused unused = findUnused(cancellation);
            if (unused.generations.isEmpty()) return unused;
            createDirectoriesDurably(retiring); rejectSymlinkAncestors(retiring);
            for (String id : unused.generations) {
                checkCancelled(cancellation);
                Files.move(root.resolve("generations").resolve(id), retiring.resolve(id), StandardCopyOption.ATOMIC_MOVE);
            }
            syncDirectory(root.resolve("generations")); syncDirectory(retiring);
            deleteTree(retiring, cancellation);
            syncDirectory(root);
            return unused;
        }
    }

    private Unused findUnused(Cancellation cancellation) throws IOException {
        String current = currentId();
        if (current == null) return new Unused(Collections.emptyList(), 0);
        resolveCurrent();
        Path generations = root.resolve("generations");
        Set<String> keep = new HashSet<>();
        for (String at = current; at != null; ) {
            if (!keep.add(at) || keep.size() > 32) throw new IOException("Invalid client generation ancestry");
            Path parent = generations.resolve(at).resolve("base-ready");
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) break;
            if (!Files.isRegularFile(parent, LinkOption.NOFOLLOW_LINKS) || Files.size(parent) > 66) throw new IOException("Invalid client generation parent");
            at = new String(Files.readAllBytes(parent), StandardCharsets.US_ASCII).trim();
            if (!at.matches("[0-9a-f]{64}")) throw new IOException("Invalid client generation parent");
        }
        List<String> unused = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(generations)) {
            for (Path entry : entries) {
                checkCancelled(cancellation);
                String name = entry.getFileName().toString();
                if (!name.matches("[0-9a-f]{64}") || keep.contains(name) || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!Files.isRegularFile(entry.resolve("complete"), LinkOption.NOFOLLOW_LINKS) || LinkedClient.isLinked(entry)) continue;
                unused.add(name);
            }
        }
        Collections.sort(unused);
        Set<Object> kept = new HashSet<>();
        for (String id : keep) fileKeys(generations.resolve(id), kept, null, cancellation);
        long[] bytes = {0};
        Set<Object> counted = new HashSet<>();
        for (String id : unused) fileKeys(generations.resolve(id), counted, (key, size) -> {
            if (key == null || !kept.contains(key)) bytes[0] = Math.addExact(bytes[0], size);
        }, cancellation);
        return new Unused(unused, bytes[0]);
    }

    private interface FileBytes { void add(Object key, long size); }
    /** Walks regular files without following links; reports each new file key (or every file when keys are unavailable). */
    private static void fileKeys(Path directory, Set<Object> seen, FileBytes bytes, Cancellation cancellation) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                checkCancelled(cancellation);
                if (!attributes.isRegularFile()) return FileVisitResult.CONTINUE;
                Object key = attributes.fileKey();
                if ((key == null || seen.add(key)) && bytes != null) bytes.add(key, attributes.size());
                return FileVisitResult.CONTINUE;
            }
        });
    }
    private static void deleteTree(Path directory, Cancellation cancellation) throws IOException {
        rejectSymlinkAncestors(directory);
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                checkCancelled(cancellation); Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir); return FileVisitResult.CONTINUE;
            }
        });
    }

    public Result importFolder(Path folder, ImportKind kind, ProgressListener listener, Cancellation cancellation) throws IOException {
        Path source = folder.toAbsolutePath().normalize();
        if (root.startsWith(source) || source.startsWith(root)) throw new IOException("Source and destination must not contain each other");
        rejectSymlinkAncestors(source);
        try (ImportLock ignored = lock()) {
            FolderSource input = new FolderSource(source);
            return importSource(input, kind, listener, cancellation);
        }
    }

    public Result importZip(Path archive, ImportKind kind, ProgressListener listener, Cancellation cancellation) throws IOException {
        Path source = archive.toAbsolutePath().normalize();
        rejectSymlinkAncestors(source);
        try (ImportLock ignored = lock()) {
            ZipSafety.inspect(source, limits.maxFiles, limits.maxMetadataBytes, cancellation);
            try (ZipSource input = new ZipSource(source)) { return importSource(input, kind, listener, cancellation); }
        }
    }

    /** Direct streaming from SAF or another bounded document provider; no ZIP copy is required. */
    public Result importSource(InputSource source, ImportKind kind, ProgressListener listener, Cancellation cancellation) throws IOException {
        if (source == null) throw new IllegalArgumentException("Input source must not be null");
        try (ImportLock ignored = lock()) { return importSource(new ExternalSource(source), kind, listener, cancellation); }
    }

    /**
     * Records a base client folder in place instead of copying it (see {@link LinkedClient}).
     * Inventory, client-root discovery, layout and header checks and the SHA-256 journal are
     * the same as an import; an interrupted check resumes from the journal. The folder is
     * only read. {@code volume} is a short label for messages, such as the SD card's name.
     */
    public Result linkFolder(Path folder, String volume, ProgressListener listener, Cancellation cancellation) throws IOException {
        if (folder == null || listener == null || cancellation == null) throw new IllegalArgumentException("Link arguments must not be null");
        Path source = folder.toAbsolutePath().normalize();
        if (root.startsWith(source) || source.startsWith(root)) throw new IOException("Source and destination must not contain each other");
        rejectSymlinkAncestors(source);
        if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS) || !source.toRealPath().equals(source))
            throw new IOException("Link the client folder through its real storage path, not a shortcut");
        String label = volume == null || volume.isEmpty() ? "storage" : volume;
        if (label.length() > 120) label = label.substring(0, 120);
        try (ImportLock ignored = lock()) {
            ImportContext context = new ImportContext(listener);
            try { return performLink(new FolderSource(source), label, listener, cancellation, context); }
            catch (ImportCancelledException cancelled) { throw cancelled; }
            catch (IOException failure) {
                if (failure instanceof LinkedClient.Unavailable) throw failure;
                throw new IOException("Linking client folder failed; phase=" + context.phase + "; detectedRoot=" + context.detectedRoot +
                    "; observedPath=" + (context.entry == null ? "unavailable" : context.entry.original) + ": " + failure.getMessage(), failure);
            }
        }
    }

    private Result performLink(FolderSource source, String volume, ProgressListener listener, Cancellation cancellation, ImportContext context) throws IOException {
        checkCancelled(cancellation);
        io.checkpoint(cancellation);
        context.phase("inventory", null);
        List<Entry> entries = source.entries(cancellation);
        if (entries.isEmpty()) throw new IOException("No files to link");
        context.phase("source-path-validation", null);
        validateEntries(entries);
        context.phase("root-discovery", null);
        context.detectedRoot = stripClientWrapper(entries);
        Path clientRoot = context.detectedRoot.equals(".") ? source.source : source.source.resolve(context.detectedRoot).normalize();
        rejectSymlinkAncestors(clientRoot);
        context.phase("server-data-check", null);
        boolean serverData = keepUsableServerData(entries, clientRoot, listener, context);
        context.phase("layout-validation", null);
        ContentPackageLayout.inspect(() -> entries.stream().map(entry -> {
            context.entry = entry; listener.onDiagnostic(context.phase, context.detectedRoot, entry.path); return entry.path;
        }).iterator(), false);
        context.phase("base-layout-validation", null);
        GameDataVerifier.verifyBaseLayout(() -> entries.stream().map(entry -> entry.path).iterator());
        // Settings, caches, logs, screenshots and realm lists are client-written, and Esteria keeps its
        // own copies in app storage. Leaving them out lets another emulator (for example Winlator)
        // use the same folder without invalidating the link.
        entries.removeIf(entry -> LinkedClient.clientWritten(entry.path));
        if (entries.isEmpty()) throw new IOException("No client files to link");
        entries.sort(Comparator.comparing(e -> e.path));
        if (!clientRoot.startsWith(source.source) || !clientRoot.toRealPath().equals(clientRoot)) throw new IOException("Linked client root must be an ordinary folder");
        for (Entry entry : entries) if (!source.source.resolve(entry.original).normalize().equals(clientRoot.resolve(entry.path).normalize()))
            throw new IOException("This folder layout needs an import; its files do not map directly below the client root");
        // The view's binds are settled before any file is read, so a layout problem shows in seconds,
        // not after the whole client was checked.
        Set<String> names = new HashSet<>();
        for (Entry entry : entries) names.add(entry.path);
        context.phase("link-view-plan", null);
        LinkedClient.Cover cover = LinkedClient.coverAny(clientRoot, names, cancellation);
        if (cover.wholeFolders) listener.onNote(context.phase,
                "whole-folder view: " + cover.binds.size() + " binds; client-written files show through them");
        // The basic client and every archive header are checked before the long read, so a missing
        // or broken base file is reported in seconds. Other archives belong to the client that reads
        // them: one this check does not recognise is noted and kept. The executable is never checked.
        context.phase("header-check", null);
        GameDataVerifier.verifyBaseClient(clientRoot);
        HeaderNotes unrecognised = new HeaderNotes(listener, context.phase);
        for (Entry entry : entries) {
            checkCancelled(cancellation);
            context.entry = entry;
            unrecognised.check(clientRoot.resolve(entry.path), entry.path);
        }
        unrecognised.finish();
        context.entry = null;
        // What the map step will meet, recorded before the long read: names and sizes only.
        List<String> layoutPaths = new ArrayList<>(entries.size()); List<Long> layoutSizes = new ArrayList<>(entries.size());
        for (Entry entry : entries) { layoutPaths.add(entry.path); layoutSizes.add(entry.size); }
        listener.onNote("link-summary", ClientLayoutSummary.describe(layoutPaths, layoutSizes, unrecognised.reasons));
        MessageDigest identity = sha256();
        identity.update(("esteria-link-v1\n" + ImportKind.BASE_CLIENT + "\n" + clientRoot + "\n").getBytes(StandardCharsets.UTF_8));
        for (Entry entry : entries) identity.update((entry.path + "\0" + entry.size + "\0" + entry.modified + "\n").getBytes(StandardCharsets.UTF_8));
        String sourceId = hex(identity.digest());
        Path current = resolveCurrent();
        if (current != null && LinkedClient.isLinked(current.getParent()) && matchesCompletedSource(current.getParent().resolve("complete"), sourceId)) {
            LinkedClient.read(current.getParent()).verifyAvailable(cancellation);
            return new Result(current, currentId(), 0, entries.size(), 0);
        }
        identity.update((sourceId + "\nlinked").getBytes(StandardCharsets.UTF_8));
        String id = hex(identity.digest());
        Path generation = root.resolve("generations").resolve(id), data = generation.resolve("data");
        createDirectoriesDurably(generation);
        rejectSymlinkAncestors(generation);
        syncDirectory(root.resolve("generations"));
        Path journal = generation.resolve("journal.tsv");
        Map<String, Saved> saved = readJournal(journal);
        // Files unchanged since the current link of this same folder keep their checked fingerprint,
        // so linking again after a patch reads only the new or changed files.
        Map<String, LinkedClient.FileState> inherited = Collections.emptyMap();
        if (current != null && LinkedClient.isLinked(current.getParent())) {
            LinkedClient previous = LinkedClient.read(current.getParent());
            if (previous.root.equals(clientRoot)) inherited = previous.files();
        }
        long total = 0, completed = 0;
        for (Entry entry : entries) total += entry.size;
        int finished = 0;
        byte[] buffer = new byte[128 * 1024];
        for (Entry entry : entries) {
            context.phase("in-place-verification", entry);
            checkCancelled(cancellation);
            Path file = safeTarget(clientRoot, entry.path);
            Saved previous = saved.remove(entry.path);
            if (previous != null && previous.size == entry.size && previous.modified == entry.modified) {
                completed += entry.size; finished++;
                listener.onProgress(entry.path, completed, total, finished, entries.size());
                continue;
            }
            LinkedClient.FileState known = inherited.get(entry.path);
            if (known != null && known.size == entry.size && known.modified == entry.modified) {
                appendJournal(journal, entry.path, entry.size, entry.modified, known.sha256);
                completed += entry.size; finished++;
                listener.onProgress(entry.path, completed, total, finished, entries.size());
                continue;
            }
            source.verifyUnchanged(entry);
            MessageDigest digest = sha256(); long bytes = 0, reportAt = 0;
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    checkCancelled(cancellation);
                    if (bytes > entry.size - read) throw new IOException("Source grew while it was checked: " + entry.path);
                    digest.update(buffer, 0, read); bytes += read;
                    io.read(read, cancellation);
                    long now = System.nanoTime();
                    if (now - reportAt > 200_000_000L) { listener.onProgress(entry.path, completed + bytes, total, finished, entries.size()); reportAt = now; }
                }
            }
            if (bytes != entry.size) throw new IOException("Truncated or changed source: " + entry.path);
            context.phase("file-verification", entry);
            source.verifyUnchanged(entry);
            // Base archives must still open; other unrecognised archives were noted at header-check.
            GameDataVerifier.clientHeaderNote(file, entry.path);
            // A selection catalog in another format belongs to the client that reads it; it is kept.
            try { EsteriaCatalogVerifier.verifyKnown(file, entry.path); }
            catch (IOException other) { listener.onNote(context.phase, entry.path + " kept: " + other.getMessage()); }
            appendJournal(journal, entry.path, entry.size, entry.modified, hex(digest.digest()));
            completed += bytes; finished++;
            listener.onProgress(entry.path, completed, total, finished, entries.size());
        }
        context.phase("final-validation", null);
        checkCancelled(cancellation);
        // Only linked files must stay unchanged; client-written folders beside them may change.
        for (Entry entry : entries) { checkCancelled(cancellation); source.verifyUnchanged(entry); }
        GameDataVerifier.verifyBaseClient(clientRoot);
        if (serverData) ContentPackageLayout.validateFinal(clientRoot);
        context.phase("link-view", null);
        LinkedClient.writeSkeleton(data, cover.binds);
        syncDirectory(generation);
        atomicWrite(generation.resolve(LinkedClient.RECORD), LinkedClient.record(volume, clientRoot, cover.binds, cover.wholeFolders));
        LinkedClient linked = LinkedClient.read(generation);
        linked.verifyAvailable(cancellation);
        // A report for the stock profile; a custom client that the stock check cannot read is still linked.
        String report;
        try { report = StockClientCompatibility.inspect(clientRoot, "enUS", linked::visible).toText(); }
        catch (ImportCancelledException cancelled) { throw cancelled; }
        catch (IOException unreadable) {
            report = "Stock compatibility inspection did not complete: " + unreadable.getMessage() + "\n";
            listener.onNote(context.phase, "stock compatibility report incomplete: " + unreadable.getMessage());
        }
        atomicWrite(generation.resolve(StockClientCompatibility.REPORT_NAME), report);
        context.phase("promotion", null);
        atomicWrite(generation.resolve("complete"), "format=1\nclientBuild=12340\nrequest=" + id + "\nsource=" + sourceId + "\ndirectorySync=" + directorySyncSupported + "\ncontentCompatibility=unqualified\n");
        atomicWrite(root.resolve("current"), id + "\n");
        return new Result(data, id, 0, entries.size(), 0);
    }

    /**
     * A client folder may carry an {@code EsteriaServerData/} package made for another server or
     * setup. That is server data, not client data: when it does not validate, the link leaves it
     * out (unseen and unchecked) instead of refusing the client. Returns whether it is kept.
     */
    private static boolean keepUsableServerData(List<Entry> entries, Path clientRoot, ProgressListener listener, ImportContext context) throws IOException {
        List<String> names = new ArrayList<>();
        for (Entry entry : entries) if (ContentPackageLayout.reserved(entry.path)) names.add(entry.path);
        if (names.isEmpty()) return false;
        try {
            ContentPackageLayout.inspect(names, false);
            ContentPackageLayout.validateFinal(clientRoot);
            return true;
        } catch (ImportCancelledException cancelled) {
            throw cancelled;
        } catch (IOException unusable) {
            entries.removeIf(entry -> ContentPackageLayout.reserved(entry.path));
            listener.onNote(context.phase, ContentPackageLayout.SERVER_DIRECTORY + " left out: " + unusable.getMessage());
            return false;
        }
    }

    /**
     * Activates a filtered view of a linked client, the linked counterpart of re-importing a
     * stock selection. Hashes come from the base journal after its files are re-checked; no
     * client bytes are copied.
     */
    Result linkSelection(LinkedClient base, Set<String> selected, String selectionIdentity, ProgressListener listener, Cancellation cancellation) throws IOException {
        if (base == null || selected == null || selectionIdentity == null || listener == null || cancellation == null)
            throw new IllegalArgumentException("Linked selection arguments must not be null");
        try (ImportLock ignored = lock()) {
            Path current = resolveCurrent();
            if (current == null || !current.equals(base.skeleton)) throw new IOException("Linked client changed before stock selection");
            base.verifyAvailable(cancellation);
            java.util.SortedMap<String, LinkedClient.FileState> files = new java.util.TreeMap<>();
            for (String name : selected) {
                LinkedClient.FileState state = base.files().get(name);
                if (state == null) throw new IOException("Stock selection names a file outside the linked client: " + name);
                files.put(name, state);
            }
            GameDataVerifier.verifyBaseLayout(files.keySet());
            MessageDigest identity = sha256();
            identity.update(("esteria-link-selection-v1\n" + selectionIdentity + "\n" + base.id + "\n" + base.root + "\n").getBytes(StandardCharsets.UTF_8));
            long total = 0;
            for (Map.Entry<String, LinkedClient.FileState> entry : files.entrySet()) {
                LinkedClient.FileState state = entry.getValue(); total += state.size;
                identity.update((entry.getKey() + "\0" + state.size + "\0" + state.modified + "\0" + state.sha256 + "\n").getBytes(StandardCharsets.UTF_8));
            }
            String sourceId = hex(identity.digest());
            if (matchesCompletedSource(current.getParent().resolve("complete"), sourceId)) return new Result(current, currentId(), 0, files.size(), 0);
            identity.update((sourceId + "\nlinked").getBytes(StandardCharsets.UTF_8));
            String id = hex(identity.digest());
            if (id.equals(currentId())) return new Result(resolveCurrent(), id, 0, files.size(), 0);
            Path generation = root.resolve("generations").resolve(id), data = generation.resolve("data");
            createDirectoriesDurably(generation);
            rejectSymlinkAncestors(generation);
            syncDirectory(root.resolve("generations"));
            StringBuilder journal = new StringBuilder();
            for (Map.Entry<String, LinkedClient.FileState> entry : files.entrySet()) journal.append(LinkedClient.journalRecord(entry.getKey(), entry.getValue()));
            atomicWrite(generation.resolve("journal.tsv"), journal.toString());
            List<LinkedClient.Bind> binds = LinkedClient.cover(base.root, files.keySet(), cancellation);
            LinkedClient.writeSkeleton(data, binds);
            syncDirectory(generation);
            Set<String> directories = LinkedClient.ancestors(files.keySet());
            atomicWrite(generation.resolve(StockClientCompatibility.REPORT_NAME), StockClientCompatibility.inspect(base.root, "enUS",
                name -> name.isEmpty() || files.containsKey(name) || directories.contains(name)).toText());
            atomicWrite(generation.resolve(LinkedClient.RECORD), LinkedClient.record(base.volume, base.root, binds));
            LinkedClient.read(generation).verifyAvailable(cancellation);
            listener.onProgress("", total, total, files.size(), files.size());
            atomicWrite(generation.resolve("complete"), "format=1\nclientBuild=12340\nrequest=" + id + "\nsource=" + sourceId + "\ndirectorySync=" + directorySyncSupported + "\ncontentCompatibility=unqualified\n");
            atomicWrite(root.resolve("current"), id + "\n");
            return new Result(data, id, 0, files.size(), 0);
        }
    }

    private Result importSource(Source source, ImportKind kind, ProgressListener listener, Cancellation cancellation) throws IOException {
        if (kind == null || listener == null || cancellation == null) throw new IllegalArgumentException("Import arguments must not be null");
        ImportContext context = new ImportContext(listener);
        try { return performImport(source, kind, listener, cancellation, context); }
        catch (ImportCancelledException cancelled) { throw cancelled; }
        catch (IOException failure) {
            throw new IOException("Import " + source.route() + " " + kind + " failed; phase=" + context.phase +
                    "; detectedRoot=" + context.detectedRoot + "; observedPath=" + (context.entry == null ? "unavailable" : context.entry.original) +
                    "; normalizedPath=" + (context.entry == null ? "unavailable" : context.entry.path) + ": " + failure.getMessage(), failure);
        }
    }

    private Result performImport(Source source, ImportKind kind, ProgressListener listener, Cancellation cancellation, ImportContext context) throws IOException {
        checkCancelled(cancellation);
        io.checkpoint(cancellation);
        context.phase("inventory", null);
        List<Entry> entries = source.entries(cancellation);
        if (entries.isEmpty()) throw new IOException("No files to import");
        // Validate the complete bounded source before discarding harmless ZIP
        // metadata. Malicious aliases/collisions cannot hide outside the client.
        context.phase("source-path-validation", null);
        validateEntries(entries);
        if (kind == ImportKind.BASE_CLIENT) {
            context.phase("root-discovery", null);
            context.detectedRoot = stripClientWrapper(entries);
        } else context.detectedRoot = ".";
        context.phase("layout-validation", null);
        boolean replaceServerData = ContentPackageLayout.inspect(() -> entries.stream().map(entry -> {
            context.entry = entry; listener.onDiagnostic(context.phase, context.detectedRoot, entry.path); return entry.path;
        }).iterator(), kind == ImportKind.CONTENT_OVERLAY);
        context.phase("base-layout-validation", null);
        if (kind == ImportKind.BASE_CLIENT) GameDataVerifier.verifyBaseLayout(() -> entries.stream().map(entry -> entry.path).iterator());
        entries.sort(Comparator.comparing(e -> e.path));
        Path current = resolveCurrent();
        String base = kind == ImportKind.CONTENT_OVERLAY ? currentId() : "base";
        if (kind == ImportKind.CONTENT_OVERLAY && current == null) throw new IOException("Import a base client before custom content");
        // Overlays seed from the base generation's own files; a linked base has only mount points.
        if (kind == ImportKind.CONTENT_OVERLAY && LinkedClient.isLinked(current.getParent()))
            throw new IOException("Custom content needs an imported base client; a linked client folder is never modified");
        MessageDigest identity = sha256();
        // Reserved server packages replace their entire namespace. A distinct
        // identity cannot resume legacy staging which inherited an older one.
        identity.update(((replaceServerData ? "esteria-import-v2-server-data-replacement\n" : "esteria-import-v1\n") + kind + "\n" + source.identity() + "\n").getBytes(StandardCharsets.UTF_8));
        boolean mappedSource = entries.stream().anyMatch(entry -> !entry.path.equals(entry.original));
        // A wrapper change can preserve logical names, size and mtime while
        // selecting different physical documents. Bind the original relative
        // mapping without interpreting document IDs or exposing them in logs.
        // Direct-path imports retain their existing resume fingerprint.
        if (mappedSource) identity.update("relative-source-mapping-v1\n".getBytes(StandardCharsets.UTF_8));
        for (Entry entry : entries) identity.update((entry.path + "\0" + entry.size + "\0" + entry.modified + "\0" + entry.crc + "\n").getBytes(StandardCharsets.UTF_8));
        if (mappedSource) for (Entry entry : entries) identity.update((entry.path + "\0" + entry.original + "\n").getBytes(StandardCharsets.UTF_8));
        String sourceId = hex(identity.digest());
        if (current != null && matchesCompletedSource(current.getParent().resolve("complete"), sourceId)) return new Result(current, currentId(), 0, entries.size(), 0);
        identity.update((sourceId + "\n" + base).getBytes(StandardCharsets.UTF_8));
        String id = hex(identity.digest());
        Path generation = root.resolve("generations").resolve(id), data = generation.resolve("data");
        if (id.equals(currentId())) return new Result(resolveCurrent(), id, 0, entries.size(), 0);
        createDirectoriesDurably(data);
        rejectSymlinkAncestors(data);
        syncDirectory(root.resolve("generations")); syncDirectory(generation);
        Path journal = generation.resolve("journal.tsv");
        Map<String, Saved> saved = readJournal(journal);
        if (kind == ImportKind.CONTENT_OVERLAY && !Files.exists(generation.resolve("base-ready"))) {
            seedBase(current, data, cancellation, replaceServerData);
            atomicWrite(generation.resolve("base-ready"), base + "\n");
        }
        if (kind == ImportKind.CONTENT_OVERLAY) canonicalizeOverlayPaths(data, entries);
        long total = 0, remaining = 0;
        for (Entry entry : entries) { total += entry.size; if (!reusable(data, entry, saved.get(entry.path))) remaining += entry.size; }
        long reserve = 64L << 20;
        if (root.toFile().getUsableSpace() < remaining + reserve) throw new IOException("Not enough free storage for staged import (needs " + (remaining + reserve) + " bytes)");
        long completed = 0, copiedBytes = 0;
        int copied = 0, reused = 0, finished = 0;
        byte[] buffer = new byte[128 * 1024];
        ByteBuffer block = ByteBuffer.wrap(buffer);
        HeaderNotes unrecognised = new HeaderNotes(listener, "file-verification");
        for (Entry entry : entries) {
            context.phase("staging", entry);
            checkCancelled(cancellation);
            Path target = safeTarget(data, entry.path);
            if (reusable(data, entry, saved.remove(entry.path))) {
                completed += entry.size; reused++; finished++;
                listener.onProgress(entry.path, completed, total, finished, entries.size());
                continue;
            }
            createDirectoriesDurably(target.getParent()); rejectSymlinkAncestors(target.getParent());
            Path partial = target.resolveSibling(target.getFileName() + ".esteria-part");
            if (Files.isSymbolicLink(partial) || Files.isSymbolicLink(target)) throw new IOException("Symlink in import destination");
            MessageDigest digest = sha256(); CRC32 crc = new CRC32(); long bytes = 0;
            try (InputStream input = source.open(entry); FileChannel output = FileChannel.open(partial, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                ImportIoGovernor.Transfer transfer = io.begin(partial, output, 0, cancellation);
                int read;
                long reportAt = 0;
                while ((read = input.read(buffer)) != -1) {
                    checkCancelled(cancellation);
                    if (bytes > entry.size - read) throw new IOException("Source grew beyond declared length: " + entry.path);
                    block.clear(); block.limit(read);
                    while (block.hasRemaining()) output.write(block);
                    digest.update(buffer, 0, read); crc.update(buffer, 0, read); bytes += read;
                    transfer.wrote(read);
                    long now = System.nanoTime();
                    if (now - reportAt > 200_000_000L) { listener.onProgress(entry.path, completed + bytes, total, finished, entries.size()); reportAt = now; }
                }
                if (bytes != entry.size || (entry.crc >= 0 && crc.getValue() != entry.crc)) throw new IOException("Truncated or corrupt source: " + entry.path);
                transfer.finish();
            } catch (IOException | RuntimeException failure) { Files.deleteIfExists(partial); throw failure; }
            context.phase("file-verification", entry);
            source.verifyUnchanged(entry);
            if (kind == ImportKind.BASE_CLIENT) {
                // As for a link: a whole client keeps archives and catalogs this check does not recognise.
                unrecognised.check(partial, entry.path);
                try { EsteriaCatalogVerifier.verifyKnown(partial, entry.path); }
                catch (IOException other) { listener.onNote(context.phase, entry.path + " kept: " + other.getMessage()); }
            } else GameDataVerifier.verifyKnownFile(partial, entry.path);
            Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(target.getParent());
            long modified = Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toMillis();
            appendJournal(journal, entry.path, entry.size, modified, hex(digest.digest()));
            copied++; copiedBytes += bytes; completed += bytes; finished++;
            listener.onProgress(entry.path, completed, total, finished, entries.size());
        }
        unrecognised.finish();
        context.phase("final-validation", null);
        checkCancelled(cancellation);
        source.verifyUnchanged(null);
        GameDataVerifier.verifyBaseClient(data);
        ContentPackageLayout.validateFinal(data);
        // This records exact structural evidence while the source/import lease is
        // retained. It deliberately does not call header checks content proof;
        // selected-locale preparation and runtime authentication remain gates.
        atomicWrite(generation.resolve(StockClientCompatibility.REPORT_NAME),
            StockClientCompatibility.inspect(data, "enUS").toText());
        // No active pointer is changed until every file and the whole client satisfy the checks.
        context.phase("promotion", null);
        atomicWrite(generation.resolve("complete"), "format=1\nclientBuild=12340\nrequest=" + id + "\nsource=" + sourceId + "\ndirectorySync=" + directorySyncSupported + "\ncontentCompatibility=unqualified\n");
        atomicWrite(root.resolve("current"), id + "\n");
        return new Result(data, id, copied, reused, copiedBytes);
    }

    private void seedBase(Path source, Path destination, Cancellation cancellation, boolean replaceServerData) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            // Allocate only if hard links are unavailable, then reuse the
            // bounded transfer storage across sequential fallback copies.
            private byte[] buffer;
            private ByteBuffer block;
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                checkCancelled(cancellation); if (attributes.isSymbolicLink()) throw new IOException("Symlink in active data");
                if (replaceServerData && !dir.equals(source) && ContentPackageLayout.reserved(source.relativize(dir).toString().replace('\\', '/'))) return FileVisitResult.SKIP_SUBTREE;
                Path target = destination.resolve(source.relativize(dir)); createDirectoriesDurably(target); rejectSymlinkAncestors(target); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                checkCancelled(cancellation); if (!attributes.isRegularFile() || attributes.isSymbolicLink()) throw new IOException("Nonregular active data");
                if (replaceServerData && ContentPackageLayout.reserved(source.relativize(file).toString().replace('\\', '/'))) return FileVisitResult.CONTINUE;
                Path target = destination.resolve(source.relativize(file));
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) != attributes.size()) throw new IOException("Invalid resumed base file");
                    return FileVisitResult.CONTINUE;
                }
                try { Files.createLink(target, file); }
                catch (UnsupportedOperationException | IOException noLinks) {
                    if (buffer == null) { buffer = new byte[128 * 1024]; block = ByteBuffer.wrap(buffer); }
                    Path partial = target.resolveSibling(target.getFileName() + ".esteria-seed");
                    if (Files.isSymbolicLink(partial)) throw new IOException("Symlink seed destination");
                    try {
                        try (InputStream input = Files.newInputStream(file); FileChannel output = FileChannel.open(partial, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                            ImportIoGovernor.Transfer transfer = io.begin(partial, output, 0, cancellation);
                            int read;
                            while ((read = input.read(buffer)) != -1) {
                                checkCancelled(cancellation);
                                block.clear(); block.limit(read); while (block.hasRemaining()) output.write(block);
                                transfer.wrote(read);
                            }
                            transfer.finish();
                        }
                        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
                    } finally { Files.deleteIfExists(partial); }
                }
                syncDirectory(target.getParent());
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void canonicalizeOverlayPaths(Path data, List<Entry> entries) throws IOException {
        Map<String, String> names = new HashMap<>();
        MetadataBudget budget = new MetadataBudget(limits.maxMetadataBytes);
        try (java.util.stream.Stream<Path> paths = Files.walk(data)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                String relative = data.relativize(path).toString().replace('\\', '/');
                budget.add(relative, "", Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS));
                names.put(relative.toLowerCase(Locale.ROOT), relative);
                if (names.size() > limits.maxFiles * 2L) throw new IOException("Combined content manifest is too large");
            }
        }
        for (Entry entry : entries) {
            String canonical = names.get(entry.path.toLowerCase(Locale.ROOT));
            if (canonical != null) { if (Files.isDirectory(data.resolve(canonical))) throw new IOException("Overlay file conflicts with directory"); entry.path = canonical; continue; }
            int slash = entry.path.lastIndexOf('/');
            while (slash > 0) {
                String prefix = entry.path.substring(0, slash), existing = names.get(prefix.toLowerCase(Locale.ROOT));
                if (existing != null) {
                    if (!Files.isDirectory(data.resolve(existing))) throw new IOException("Overlay directory conflicts with file");
                    entry.path = existing + entry.path.substring(slash); break;
                }
                slash = entry.path.lastIndexOf('/', slash - 1);
            }
        }
    }

    private void validateEntries(List<Entry> entries) throws IOException {
        if (entries.size() > limits.maxFiles) throw new IOException("Too many import files");
        Map<String, Boolean> paths = new HashMap<>(); Map<String, String> spelling = new HashMap<>(); long total = 0;
        MetadataBudget budget = new MetadataBudget(limits.maxMetadataBytes);
        for (Entry entry : entries) {
            budget.add(entry.path, "", false);
            entry.path = validatePath(entry.path);
            if (entry.path.toLowerCase(Locale.ROOT).endsWith(".esteria-part") || entry.path.toLowerCase(Locale.ROOT).endsWith(".esteria-seed")) throw new IOException("Reserved staging filename");
            if (entry.size < 0 || entry.size > limits.maxFileBytes || entry.size > limits.maxTotalBytes - total) throw new IOException("Import size limit exceeded");
            total += entry.size;
            String key = entry.path.toLowerCase(Locale.ROOT);
            if (paths.containsKey(key)) throw new IOException("Duplicate or conflicting path: " + entry.path);
            paths.put(key, true);
            int slash = key.lastIndexOf('/');
            while (slash > 0) {
                String parent = key.substring(0, slash);
                if (Boolean.TRUE.equals(paths.get(parent))) throw new IOException("File/directory collision: " + entry.path);
                String actual = entry.path.substring(0, slash), previous = spelling.putIfAbsent(parent, actual);
                if (previous != null && !previous.equals(actual)) throw new IOException("Conflicting directory capitalization: " + entry.path);
                paths.put(parent, false); slash = parent.lastIndexOf('/');
            }
            if (paths.size() > limits.maxFiles * 2L) throw new IOException("Import directory manifest is too large");
        }
    }

    private static String stripClientWrapper(List<Entry> entries) throws IOException {
        // Search only already-enumerated descendants of the granted source.
        // No filesystem parent lookup or document-ID path interpretation occurs.
        List<String> candidates = new ArrayList<>(), complete = new ArrayList<>();
        boolean dataOnly = false;
        for (Entry entry : entries) {
            String path = entry.path;
            if (path.equalsIgnoreCase("common.mpq") || dataOnlyLocale(path)) dataOnly = true;
            // A client root holds Data/common.MPQ; Wow.exe is a second anchor, never a requirement,
            // because custom clients bring their own executables.
            String prefix = clientRootFor(path);
            if (prefix == null || metadataPath(path) || candidates.contains(prefix)) continue;
            if (prefix.chars().filter(character -> character == '/').count() > 8)
                throw new IOException("Client root discovery exceeds eight enclosing folders: " + entry.path);
            if (candidates.size() >= 128) throw new IOException("Too many possible client roots in selected source");
            candidates.add(prefix);
            // Iterate relative names lazily. The original inventory remains
            // authoritative without retaining a second lowercase set and a
            // full substring list for every candidate root.
            try { GameDataVerifier.verifyBaseLayout(relativePaths(entries, prefix)); complete.add(prefix); }
            catch (IOException incomplete) { /* Use exact missing-data reason after unique root selection. */ }
        }
        // A client may carry copies of Data in its own subfolders; the folder that contains every
        // other candidate is the client. Separate clients side by side remain ambiguous.
        String prefix = outermost(complete);
        if (prefix == null && !complete.isEmpty()) throw new IOException("Ambiguous selected source contains multiple complete clients: " + roots(complete) + "; select exactly one client folder (the one containing Data)");
        if (prefix == null) prefix = outermost(candidates);
        if (prefix == null && !candidates.isEmpty()) throw new IOException("Ambiguous selected source contains multiple possible clients: " + roots(candidates) + "; select exactly one client folder (the one containing Data)");
        if (prefix == null) {
            if (dataOnly)
                throw new IOException("Selected source appears to be Data itself. Select its parent client folder; ordinary MPQs remain inside Data");
            throw new IOException("No client found in the selected folder; choose the client folder that contains Data with common.MPQ (or its complete ZIP)");
        }
        for (Entry entry : entries) if (!entry.path.startsWith(prefix) && !metadataPath(entry.path) && !wrapperDocument(entry.path))
            throw new IOException("Observed path '" + entry.path + "' is outside detected client root '" + (prefix.isEmpty() ? "." : prefix) + "'; select the client folder itself (the one containing Data)");
        String selected = prefix;
        entries.removeIf(entry -> !entry.path.startsWith(selected) || metadataPath(entry.path));
        for (Entry entry : entries) entry.path = entry.path.substring(prefix.length());
        return prefix.isEmpty() ? "." : prefix.substring(0, prefix.length() - 1);
    }
    /** The candidate folder that contains every other candidate, or null (none, or side by side). */
    private static String outermost(List<String> candidates) {
        String outer = null;
        for (String candidate : candidates) if (outer == null || candidate.length() < outer.length()) outer = candidate;
        if (outer == null) return null;
        for (String candidate : candidates) if (!candidate.startsWith(outer)) return null;
        return outer;
    }
    /** Notes the archives a whole client keeps unrecognised: the first few by name, then how many in all. */
    private static final class HeaderNotes {
        private static final int NAMED = 16;
        private final ProgressListener listener;
        private final String phase;
        private int count;
        final Map<String, String> reasons = new LinkedHashMap<>();
        HeaderNotes(ProgressListener listener, String phase) { this.listener = listener; this.phase = phase; }
        void check(Path file, String path) throws IOException {
            String reason = GameDataVerifier.clientHeaderNote(file, path);
            if (reason == null) return;
            reasons.put(path, reason);
            if (++count <= NAMED)
                listener.onNote(phase, path + " kept as this client's own archive; its header is not one this check reads (" + reason + ")");
        }
        void finish() {
            if (count > NAMED) listener.onNote(phase, count + " archives kept as this client's own in all; " + (count - NAMED) + " more than named above");
        }
    }
    /** The client root a path anchors ("" for the selection itself), or null: X/Data/common.MPQ or X/Wow.exe. */
    private static String clientRootFor(String path) {
        for (String anchor : new String[]{"Data/common.MPQ", "Wow.exe"}) {
            int at = path.length() - anchor.length();
            if (at >= 0 && path.regionMatches(true, at, anchor, 0, anchor.length()) && (at == 0 || path.charAt(at - 1) == '/'))
                return path.substring(0, at);
        }
        return null;
    }
    private static Iterable<String> relativePaths(List<Entry> entries, String prefix) {
        return () -> new Iterator<String>() {
            private int at;
            private Entry next;
            public boolean hasNext() {
                while (next == null && at < entries.size()) {
                    Entry candidate = entries.get(at++);
                    if (candidate.path.startsWith(prefix)) next = candidate;
                }
                return next != null;
            }
            public String next() {
                if (!hasNext()) throw new java.util.NoSuchElementException();
                String value = next.path.substring(prefix.length()); next = null; return value;
            }
        };
    }
    private static boolean dataOnlyLocale(String path) {
        if (path.length() != 20 || path.charAt(4) != '/' ||
                !path.regionMatches(true, 5, "locale-", 0, 7) ||
                !path.regionMatches(true, 0, path, 12, 4) ||
                !path.regionMatches(true, 16, ".mpq", 0, 4)) return false;
        for (int at = 0; at < 4; at++) {
            char value = path.charAt(at);
            if (!((value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z'))) return false;
        }
        return true;
    }
    private static void observeSourceSpelling(Map<String, String> spelling, String path) throws IOException {
        String current = path;
        while (!current.isEmpty()) {
            String previous = spelling.putIfAbsent(current.toLowerCase(Locale.ROOT), current);
            if (previous != null && !previous.equals(current)) throw new IOException("Conflicting source capitalization: " + path + " (" + previous + ")");
            int slash = current.lastIndexOf('/');
            if (slash < 0) break;
            current = current.substring(0, slash);
        }
    }
    private static String roots(List<String> roots) {
        List<String> labels = new ArrayList<>();
        for (String root : roots) labels.add(root.isEmpty() ? "." : root.substring(0, root.length() - 1));
        return String.join(", ", labels);
    }
    private static boolean metadataPath(String path) {
        for (String component : path.split("/"))
            if (component.equalsIgnoreCase("__MACOSX") || component.equalsIgnoreCase(".DS_Store") || component.startsWith("._")) return true;
        return false;
    }
    private static boolean wrapperDocument(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return name.matches("(?:readme|license|licence|copying)(?:[._-][a-z0-9._-]+)?");
    }

    static String validatePath(String path) throws IOException {
        if (path.isEmpty() || utf8Length(path) > 1024 || path.startsWith("/") || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0) throw new IOException("Unsafe import path: " + path);
        for (int i = 0; i < path.length(); i++) if (path.charAt(i) < 32 || path.charAt(i) == 127) throw new IOException("Control character in import path");
        String[] components = path.split("/", -1);
        if (components.length > 32) throw new IOException("Import path is too deeply nested");
        for (String component : components) if (component.isEmpty() || component.equals(".") || component.equals("..") || component.endsWith(".") || component.endsWith(" ")) throw new IOException("Unsafe import path: " + path);
        return path;
    }
    private static Path safeTarget(Path base, String path) throws IOException {
        Path target = base.resolve(validatePath(path)).normalize();
        if (!target.startsWith(base)) throw new IOException("Import path escapes destination"); return target;
    }
    private static void rejectSymlinkAncestors(Path path) throws IOException {
        for (Path at = path; at != null; at = at.getParent()) if (Files.isSymbolicLink(at)) throw new IOException("Symlink path is not permitted: " + at);
    }
    private static boolean reusable(Path data, Entry entry, Saved saved) throws IOException {
        if (saved == null || saved.size != entry.size) return false;
        Path target = safeTarget(data, entry.path);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return false;
        return Files.size(target) == saved.size && Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toMillis() == saved.modified;
    }
    private static void checkCancelled(Cancellation cancellation) throws ImportCancelledException { if (cancellation.isCancelled() || Thread.currentThread().isInterrupted()) throw new ImportCancelledException(); }
    private String currentId() throws IOException {
        Path pointer = root.resolve("current");
        if (!Files.exists(pointer, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(pointer, LinkOption.NOFOLLOW_LINKS) || Files.size(pointer) > 80) throw new IOException("Invalid active generation pointer");
        String id = new String(Files.readAllBytes(pointer), StandardCharsets.UTF_8).trim();
        if (!id.matches("[0-9a-f]{64}")) throw new IOException("Invalid active generation ID"); return id;
    }
    private void atomicWrite(Path target, String content) throws IOException {
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        if (Files.isSymbolicLink(temporary) || Files.isSymbolicLink(target)) throw new IOException("Symlink metadata path");
        try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer data = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8)); while (data.hasRemaining()) out.write(data); out.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        syncDirectory(target.getParent());
    }
    private static boolean matchesCompletedSource(Path complete, String sourceId) throws IOException {
        if (!Files.isRegularFile(complete, LinkOption.NOFOLLOW_LINKS) || Files.size(complete) > 1024) return false;
        String text = new String(Files.readAllBytes(complete), StandardCharsets.UTF_8);
        return text.contains("\nsource=" + sourceId + "\n");
    }
    private static boolean probeDirectorySync(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); return true; }
        catch (IOException | UnsupportedOperationException unavailable) { return false; }
    }
    private void syncDirectory(Path directory) throws IOException {
        if (directorySyncSupported) try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
    }
    private void createDirectoriesDurably(Path directory) throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            rejectSymlinkAncestors(directory);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Import directory conflicts with a file");
            return;
        }
        createDirectoriesDurably(directory.getParent());
        Files.createDirectory(directory); syncDirectory(directory.getParent());
    }
    private Map<String, Saved> readJournal(Path path) throws IOException {
        Map<String, Saved> entries = new HashMap<>();
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return entries;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                (!limits.metadataUnbounded() && Files.size(path) > Math.min(limits.maxFiles * 2048L, limits.maxMetadataBytes * 2)))
            throw new IOException("Invalid or excessive import journal");
        MetadataBudget budget = new MetadataBudget(limits.maxMetadataBytes);
        try (BufferedReader in = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line; while ((line = boundedLine(in)) != null) {
                try {
                    String[] parts = line.split("\t"); if (parts.length != 4 || !isDigest(parts[3])) continue;
                    String name = validatePath(new String(Base64.getDecoder().decode(parts[0]), StandardCharsets.UTF_8));
                    if (!entries.containsKey(name)) budget.add(name, "", false);
                    entries.put(name, new Saved(Long.parseLong(parts[1]), Long.parseLong(parts[2])));
                    if (entries.size() > limits.maxFiles) throw new IOException("Excessive import journal entries");
                } catch (IllegalArgumentException ignored) { /* Incomplete last record is safely recopied. */ }
            }
        }
        return entries;
    }
    private static String boundedLine(BufferedReader in) throws IOException {
        StringBuilder line = new StringBuilder(); int value;
        while ((value = in.read()) != -1) {
            if (value == '\n') return line.toString();
            if (line.length() >= 2048) throw new IOException("Invalid long import journal record");
            line.append((char) value);
        }
        // A record interrupted before its newline is not committed.
        return null;
    }
    private static void appendJournal(Path path, String name, long size, long modified, String sha) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("Symlink import journal");
        // A leading newline isolates any partially written last record after process death.
        String record = "\n" + Base64.getEncoder().encodeToString(name.getBytes(StandardCharsets.UTF_8)) + "\t" + size + "\t" + modified + "\t" + sha + "\n";
        try (FileChannel out = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            ByteBuffer data = ByteBuffer.wrap(record.getBytes(StandardCharsets.UTF_8)); while (data.hasRemaining()) out.write(data); out.force(true);
        }
    }
    private ImportLock lock() throws IOException {
        Path lockPath = root.resolve("import.lock"); if (Files.isSymbolicLink(lockPath)) throw new IOException("Symlink lock path");
        return new ImportLock(ExclusiveFileLease.acquire(lockPath,"Another import is active or lock unavailable"));
    }
    private static MessageDigest sha256() { try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); } }
    private static String hex(byte[] value) {
        char[] out = new char[value.length * 2];
        final String digits = "0123456789abcdef";
        for (int at = 0; at < value.length; at++) {
            int unsigned = value[at] & 255;
            out[at * 2] = digits.charAt(unsigned >>> 4); out[at * 2 + 1] = digits.charAt(unsigned & 15);
        }
        return new String(out);
    }
    private static boolean isDigest(String value) {
        if (value.length() != 64) return false;
        for (int at = 0; at < value.length(); at++) {
            char unit = value.charAt(at);
            if (!((unit >= '0' && unit <= '9') || (unit >= 'a' && unit <= 'f'))) return false;
        }
        return true;
    }
    private static int utf8Width(String value, int at) {
        char unit = value.charAt(at);
        if (unit < 0x80) return 1;
        if (unit < 0x800) return 2;
        if (Character.isHighSurrogate(unit) && at + 1 < value.length() && Character.isLowSurrogate(value.charAt(at + 1))) return 4;
        // StandardCharsets.UTF_8 replaces an unmatched surrogate with one '?'.
        return Character.isSurrogate(unit) ? 1 : 3;
    }
    private static int utf8Length(String value) {
        int bytes = 0;
        for (int at = 0; at < value.length(); at++) {
            int width = utf8Width(value, at); bytes += width;
            if (width == 4) at++;
        }
        return bytes;
    }
    private static void updateLength(MessageDigest digest, int length) {
        digest.update((byte) (length >>> 24)); digest.update((byte) (length >>> 16));
        digest.update((byte) (length >>> 8)); digest.update((byte) length);
    }
    private static final class Saved { final long size, modified; Saved(long s, long m) { size = s; modified = m; } }
    private static final class ImportLock implements AutoCloseable { final ExclusiveFileLease lease; ImportLock(ExclusiveFileLease lease) { this.lease=lease; } public void close() throws IOException { lease.close(); } }
    private static final class Entry {
        String path; final String original; final long size, modified, crc; final InputEntry document;
        Entry(String path, long size, long modified, long crc) { this(path, size, modified, crc, null); }
        Entry(String path, long size, long modified, long crc, InputEntry document) {
            this.path = path; this.original = path; this.size = size; this.modified = modified; this.crc = crc; this.document = document;
        }
    }
    private static final class ImportContext {
        final ProgressListener listener; String phase = "initialization", detectedRoot = "undetected"; Entry entry;
        ImportContext(ProgressListener listener) { this.listener = listener; }
        void phase(String phase, Entry entry) { this.phase = phase; this.entry = entry; listener.onDiagnostic(phase, detectedRoot, entry == null ? "" : entry.path); }
    }
    private interface Source {
        List<Entry> entries(Cancellation cancellation) throws IOException;
        String identity();
        default String route() { return "document"; }
        InputStream open(Entry entry) throws IOException;
        void verifyUnchanged(Entry entry) throws IOException;
    }
    private final class ExternalSource implements Source {
        private final InputSource input;
        private List<InputEntry> snapshot;
        private String sourceIdentity;
        private Cancellation cancellation;
        ExternalSource(InputSource input) { this.input = input; }
        public List<Entry> entries(Cancellation cancellation) throws IOException {
            this.cancellation = cancellation;
            String identity = input.identity();
            if (identity == null || identity.isEmpty() || utf8Length(identity) > 4096) throw new IOException("Invalid document source identity");
            List<InputEntry> observed = input.snapshot(cancellation);
            if (observed == null || observed.size() > limits.maxFiles) throw new IOException("Invalid or excessive document inventory");
            if (observed.size() > limits.maxMetadataBytes / 1024) throw new IOException("Source metadata exceeds the import memory budget; use a smaller content package");
            List<InputEntry> owned = new ArrayList<>(observed.size());
            MetadataBudget budget = new MetadataBudget(limits.maxMetadataBytes);
            Set<String> ids = new HashSet<>();
            List<Entry> result = new ArrayList<>(observed.size());
            boolean resumeSafe = true;
            for (InputEntry entry : observed) {
                checkCancelled(cancellation);
                if (entry == null || entry.id == null || entry.id.isEmpty() || utf8Length(entry.id) > 4096 || !ids.add(entry.id))
                    throw new IOException("Duplicate or invalid document ID");
                if (entry.relativePath == null) throw new IOException("Document relative path is missing");
                budget.add(entry.relativePath, entry.id, false);
                validatePath(entry.relativePath);
                if (entry.size < 0) throw new IOException("Document size is unknown: " + entry.relativePath);
                if (entry.modifiedMillis <= 0) resumeSafe = false;
                owned.add(entry); result.add(new Entry(entry.relativePath, entry.size, entry.modifiedMillis, -1, entry));
            }
            owned.sort(Comparator.comparing(entry -> entry.relativePath));
            snapshot = Collections.unmodifiableList(owned);
            MessageDigest identityHash = sha256();
            for (InputEntry entry : snapshot) {
                byte[] path = entry.relativePath.getBytes(StandardCharsets.UTF_8), id = entry.id.getBytes(StandardCharsets.UTF_8);
                updateLength(identityHash, path.length); identityHash.update(path);
                updateLength(identityHash, id.length); identityHash.update(id);
            }
            sourceIdentity = identity + "\ndocuments=" + hex(identityHash.digest());
            if (!resumeSafe) sourceIdentity += "\nunversioned=" + UUID.randomUUID();
            return result;
        }
        public String identity() { return sourceIdentity; }
        public InputStream open(Entry entry) throws IOException {
            verifyUnchanged(entry);
            InputStream stream = input.open(entry.document);
            if (stream == null) throw new IOException("Document stream is unavailable: " + entry.path);
            return stream;
        }
        public void verifyUnchanged(Entry entry) throws IOException {
            checkCancelled(cancellation);
            if (entry == null) {
                for (InputEntry original : snapshot) { checkCancelled(cancellation); input.verifyUnchanged(original); }
                input.verifySnapshot(snapshot);
            } else input.verifyUnchanged(entry.document);
        }
    }
    private final class FolderSource implements Source {
        final Path source;
        List<Entry> snapshot;
        final Map<Path, Long> directoryTimes = new HashMap<>();
        Cancellation cancellation;
        FolderSource(Path source) { this.source = source; }
        public String identity() { return source.toString(); }
        public String route() { return "folder"; }
        public List<Entry> entries(Cancellation cancellation) throws IOException {
            this.cancellation = cancellation;
            List<Entry> entries = new ArrayList<>();
            MetadataBudget budget = new MetadataBudget(limits.maxMetadataBytes);
            Map<String, String> spelling = new HashMap<>();
            if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Client source is not a folder");
            Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                    checkCancelled(cancellation);
                    if (directoryTimes.size() >= limits.maxFiles) throw new IOException("Too many source directories");
                    String relative = source.relativize(directory).toString().replace('\\', '/');
                    if (!relative.isEmpty()) { validatePath(relative); observeSourceSpelling(spelling, relative); }
                    budget.add(relative, "", true);
                    directoryTimes.put(directory, attributes.lastModifiedTime().toMillis());
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    checkCancelled(cancellation);
                    if (!attributes.isRegularFile() || attributes.isSymbolicLink()) throw new IOException("Source symlinks and special files are forbidden");
                    if (entries.size() >= limits.maxFiles) throw new IOException("Too many source files");
                    String relative = source.relativize(file).toString().replace('\\', '/');
                    validatePath(relative);
                    observeSourceSpelling(spelling, relative);
                    budget.add(relative, "", false);
                    entries.add(new Entry(relative, attributes.size(), attributes.lastModifiedTime().toMillis(), -1));
                    return FileVisitResult.CONTINUE;
                }
            });
            snapshot = new ArrayList<>(entries);
            return entries;
        }
        public InputStream open(Entry entry) throws IOException { verifyUnchanged(entry); return Files.newInputStream(source.resolve(entry.original), LinkOption.NOFOLLOW_LINKS); }
        public void verifyUnchanged(Entry entry) throws IOException {
            if (entry == null) {
                for (Entry file : snapshot) { checkCancelled(cancellation); verifyUnchanged(file); }
                for (Map.Entry<Path, Long> directory : directoryTimes.entrySet()) {
                    checkCancelled(cancellation);
                    rejectSymlinkAncestors(directory.getKey());
                    if (Files.getLastModifiedTime(directory.getKey(), LinkOption.NOFOLLOW_LINKS).toMillis() != directory.getValue()) throw new IOException("Source directory changed during import");
                }
                return;
            }
            Path path = source.resolve(entry.original); rejectSymlinkAncestors(path);
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() != entry.size || attrs.lastModifiedTime().toMillis() != entry.modified) throw new IOException("Source changed during import: " + entry.path);
        }
    }
    private final class ZipSource implements Source, AutoCloseable {
        final Path source; final ZipFile zip; final long length, modified;
        ZipSource(Path source) throws IOException { this.source = source; length = Files.size(source); modified = Files.getLastModifiedTime(source).toMillis(); zip = new ZipFile(source.toFile()); }
        public String identity() { return source + "\n" + length + "\n" + modified; }
        public String route() { return "ZIP"; }
        public List<Entry> entries(Cancellation cancellation) throws IOException {
            List<Entry> entries = new ArrayList<>(); Set<String> allNames = new HashSet<>();
            Map<String, String> spelling = new HashMap<>();
            MetadataBudget budget = new MetadataBudget(limits.maxMetadataBytes);
            Enumeration<? extends ZipEntry> iterator = zip.entries();
            while (iterator.hasMoreElements()) {
                checkCancelled(cancellation);
                ZipEntry file = iterator.nextElement();
                String name = file.getName(); String checked = file.isDirectory() ? name.substring(0, name.length() - 1) : name;
                budget.add(checked, "", file.isDirectory());
                validatePath(checked);
                observeSourceSpelling(spelling, checked);
                if (!allNames.add(checked.toLowerCase(Locale.ROOT))) throw new IOException("Duplicate ZIP entry: " + name);
                if (allNames.size() > limits.maxFiles) throw new IOException("Too many ZIP entries");
                if (!file.isDirectory()) entries.add(new Entry(name, file.getSize(), file.getTime(), file.getCrc()));
            }
            return entries;
        }
        public InputStream open(Entry entry) throws IOException { return zip.getInputStream(zip.getEntry(entry.original)); }
        public void verifyUnchanged(Entry entry) throws IOException {
            if (Files.size(source) != length || Files.getLastModifiedTime(source).toMillis() != modified) throw new IOException("ZIP changed during import");
        }
        public void close() throws IOException { zip.close(); }
    }
}
