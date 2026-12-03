package io.github.russianranger.esteria.core.profile;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which server profile is active, and a crash-safe switch between them.
 *
 * The active profile's private state stays at the app's usual paths, so every reader and
 * guard keeps its canonical-storage rules. Switching parks each component of the current
 * profile under {@code profiles/<id>/} with one rename, then moves the target's parked
 * components back. Nothing is copied or deleted. A journal records the phase; an
 * interrupted switch is finished from that phase before anything else reads the storage.
 * A component found at both a live and a parked path is never merged or overwritten: the
 * switch stops and both copies stay for review.
 */
public final class ProfileStore {
    public interface Guard { void requireIdle() throws IOException; }
    /** Test hook: called after each completed move. */
    interface Hook { void moved(String phase, String component) throws IOException; }

    static final String SELECTION = "profile-selection.properties", JOURNAL = "profile-switch.properties",
            PARKING = "profiles";
    /** Profile-owned state, relative to the app's private files directory. */
    public static final List<String> COMPONENTS = Collections.unmodifiableList(Arrays.asList(
            "game", "state", "db", "server-data-work",
            "runtimes/server-programs-arm64", "runtimes/server-content-arm64", "runtimes/server-extractors-arm64",
            "runtimes/server-data-tools-arm64", "runtimes/client-arm64"));
    private static final Set<String> JOURNAL_KEYS = new TreeSet<>(Arrays.asList("format", "from", "to", "phase"));
    private static final int MAX_SMALL_FILE = 4096;

    private final Path root;
    private final Hook hook;

    public ProfileStore(Path root) throws IOException { this(root, (phase, component) -> { }); }

    ProfileStore(Path root, Hook hook) throws IOException {
        if (root == null || !root.isAbsolute() || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ||
                !root.toRealPath().equals(root)) throw new IOException("Canonical private storage required for profiles");
        this.root = root; this.hook = hook;
    }

    /** The active profile; finishes an interrupted switch first. Stock when nothing was ever selected. */
    public synchronized ServerProfile active() throws IOException {
        recover();
        return selected();
    }

    /**
     * The active profile for a reader outside the session service, such as a settings screen: it
     * never moves anything, so it refuses while a switch journal waits for recover().
     */
    public synchronized ServerProfile peek() throws IOException {
        if (exists(root.resolve(JOURNAL))) throw new IOException("A server profile switch is still being finished");
        return selected();
    }

    /** True when a switch journal is present (an interrupted switch that recover() finishes). */
    public synchronized boolean switchPending() { return exists(root.resolve(JOURNAL)); }

    /** Components of a profile that are currently parked (empty for the active profile). */
    public synchronized List<String> parked(ServerProfile profile) {
        List<String> found = new ArrayList<>();
        for (String component : COMPONENTS) if (exists(parked(profile, component))) found.add(component);
        return found;
    }

    /** Switches to {@code target}; a no-op when it is already active. */
    public synchronized ServerProfile activate(ServerProfile target, Guard guard) throws IOException {
        if (target == null || guard == null) throw new IOException("Profile and idle guard required");
        guard.requireIdle();
        recover();
        ServerProfile from = selected();
        if (from == target) return target;
        for (String component : COMPONENTS) {
            Path live = live(component), parked = parked(from, component);
            requireNotLink(live); requireNotLink(parked); requireNotLink(parked(target, component));
            if (exists(live) && exists(parked))
                throw new IOException("Parked files for " + from.label + " already exist at " + PARKING + "/" + from.id +
                        "/" + component + "; nothing was switched");
        }
        writeJournal(from, target, "parking");
        finish(from, target, "parking");
        return target;
    }

    /** Finishes an interrupted switch from its recorded phase. */
    public synchronized void recover() throws IOException {
        Path journal = root.resolve(JOURNAL);
        if (!exists(journal)) return;
        Properties values = read(journal);
        if (!values.stringPropertyNames().equals(JOURNAL_KEYS) || !"1".equals(values.getProperty("format")))
            throw new IOException("Unsupported profile switch journal; nothing was moved");
        ServerProfile from = ServerProfile.byId(values.getProperty("from")), to = ServerProfile.byId(values.getProperty("to"));
        String phase = values.getProperty("phase");
        if (from == to || !Arrays.asList("parking", "restoring").contains(phase))
            throw new IOException("Invalid profile switch journal; nothing was moved");
        finish(from, to, phase);
    }

    private void finish(ServerProfile from, ServerProfile to, String phase) throws IOException {
        if (phase.equals("parking")) {
            for (String component : COMPONENTS) {
                Path live = live(component), parked = parked(from, component);
                if (!exists(live)) continue;
                if (exists(parked))
                    throw new IOException("Both live and parked " + component + " exist for " + from.label +
                            "; the switch stopped and both copies are kept");
                move(live, parked);
                hook.moved("parking", component);
            }
            writeJournal(from, to, "restoring");
        }
        for (String component : COMPONENTS) {
            Path live = live(component), parked = parked(to, component);
            if (!exists(parked)) continue;
            if (exists(live))
                throw new IOException("Both live and parked " + component + " exist for " + to.label +
                        "; the switch stopped and both copies are kept");
            move(parked, live);
            hook.moved("restoring", component);
        }
        writeSmall(root.resolve(SELECTION), "format=1\nactive=" + to.id + "\n");
        Files.delete(root.resolve(JOURNAL));
        sync(root);
        removeEmptyParking(to);
    }

    private ServerProfile selected() throws IOException {
        Path selection = root.resolve(SELECTION);
        if (!exists(selection)) return ServerProfile.STOCK;
        Properties values = read(selection);
        if (!values.stringPropertyNames().equals(new TreeSet<>(Arrays.asList("format", "active"))) ||
                !"1".equals(values.getProperty("format"))) throw new IOException("Unsupported profile selection");
        return ServerProfile.byId(values.getProperty("active"));
    }

    private Path live(String component) { return root.resolve(component); }
    private Path parked(ServerProfile profile, String component) { return root.resolve(PARKING).resolve(profile.id).resolve(component); }

    private void move(Path from, Path to) throws IOException {
        Path parent = to.getParent();
        createDirectories(parent);
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        sync(from.getParent()); sync(parent);
    }

    private void createDirectories(Path directory) throws IOException {
        List<Path> missing = new ArrayList<>();
        for (Path current = directory; !exists(current); current = current.getParent()) {
            if (!current.startsWith(root) || current.equals(root)) throw new IOException("Profile path left private storage");
            missing.add(current);
        }
        Collections.reverse(missing);
        for (Path next : missing) {
            Files.createDirectory(next, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            sync(next.getParent());
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Profile parking path is not a directory");
    }

    private void removeEmptyParking(ServerProfile profile) throws IOException {
        Path base = root.resolve(PARKING).resolve(profile.id);
        for (Path directory : Arrays.asList(base.resolve("runtimes"), base)) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) continue;
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
                if (entries.iterator().hasNext()) continue;
            }
            Files.delete(directory);
            sync(directory.getParent());
        }
    }

    private void writeJournal(ServerProfile from, ServerProfile to, String phase) throws IOException {
        writeSmall(root.resolve(JOURNAL), "format=1\nfrom=" + from.id + "\nto=" + to.id + "\nphase=" + phase + "\n");
    }

    private void writeSmall(Path target, String text) throws IOException {
        Path temporary = target.resolveSibling(target.getFileName() + ".new");
        Files.deleteIfExists(temporary);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             OutputStream output = java.nio.channels.Channels.newOutputStream(channel)) {
            output.write(text.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            channel.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        sync(root);
    }

    private static Properties read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_SMALL_FILE)
            throw new IOException("Invalid profile record");
        Properties values = new Properties();
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { values.load(input); }
        return values;
    }

    private static void requireNotLink(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("Profile storage cannot be a symbolic link: " + path.getFileName());
    }

    private static boolean exists(Path path) { return Files.exists(path, LinkOption.NOFOLLOW_LINKS); }

    private static void sync(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
        catch (IOException | UnsupportedOperationException ignored) {
            // Some Android filesystems refuse directory fsync; the rename itself is still atomic.
        }
    }
}
