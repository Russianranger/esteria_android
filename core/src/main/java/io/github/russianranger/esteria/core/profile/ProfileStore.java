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
 * Which named profile is active, and a crash-safe switch between them.
 *
 * <p>The active profile's private state stays at the app's usual paths, so every reader and
 * guard keeps its canonical-storage rules. Switching parks each component of the current
 * profile under {@code profiles/<slot>/} with one rename, then moves the target's parked
 * components back. Nothing is copied or deleted. A journal records the phase; an interrupted
 * switch is finished from that phase before anything else reads the storage. A component found
 * at both a live and a parked path is never merged or overwritten: the switch stops and both
 * copies stay for review.
 *
 * <p>Profiles are the {@link ProfileRegistry}'s named slots p1 to p5. Storage from the two-profile
 * launcher (selection format 1, parking by template id) is adopted once, before anything else:
 * Stock 3.3.5a becomes p1 and Esteria custom p2, their parked folders are renamed to the slots,
 * and the selection is rewritten last, so an interrupted adoption simply runs again.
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
    private static final Set<String> SELECTION_KEYS = new TreeSet<>(Arrays.asList("format", "active"));
    /** The two-profile launcher's parking names and the slots they become. */
    private static final String[][] ADOPTED = {{ServerProfile.STOCK.id, "p1"}, {ServerProfile.ESTERIA.id, "p2"}};
    private static final int MAX_SMALL_FILE = 4096;

    private final Path root;
    private final Hook hook;
    private final ProfileRegistry registry;

    public ProfileStore(Path root) throws IOException { this(root, (phase, component) -> { }); }

    ProfileStore(Path root, Hook hook) throws IOException {
        if (root == null || !root.isAbsolute() || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ||
                !root.toRealPath().equals(root)) throw new IOException("Canonical private storage required for profiles");
        this.root = root; this.hook = hook;
        this.registry = new ProfileRegistry(root);
    }

    /** The registry as stored now (read-only use; {@link #list()} and the operations below adopt older storage first). */
    public ProfileRegistry registry() { return registry; }

    /** Every named profile, after finishing an interrupted switch and adopting older storage. */
    public synchronized List<ProfileRegistry.Profile> list() throws IOException {
        recover();
        return registry.list();
    }

    public synchronized ProfileRegistry.Profile rename(String slot, String name) throws IOException {
        recover();
        return registry.rename(slot, name);
    }

    /** The active named profile; finishes an interrupted switch (and adopts older storage) first. */
    public synchronized ProfileRegistry.Profile activeProfile() throws IOException {
        recover();
        return registry.get(selectedSlot());
    }

    /** The active profile's server template. */
    public synchronized ServerProfile active() throws IOException { return activeProfile().template(); }

    /**
     * The active profile's template for a reader outside the session service, such as a settings
     * screen: it never moves anything, so it refuses while a switch journal waits for recover().
     * Storage the session service has not adopted yet reads as its older selection.
     */
    public synchronized ServerProfile peek() throws IOException {
        if (exists(root.resolve(JOURNAL))) throw new IOException("A server profile switch is still being finished");
        Properties selection = selection();
        if (selection == null) return ServerProfile.STOCK;
        if ("1".equals(selection.getProperty("format"))) return ServerProfile.byId(selection.getProperty("active"));
        return registry.get(selection.getProperty("active")).template();
    }

    /** The active profile for the same readers; null while the storage has no named profiles yet. */
    public synchronized ProfileRegistry.Profile peekProfile() throws IOException {
        if (exists(root.resolve(JOURNAL))) throw new IOException("A server profile switch is still being finished");
        Properties selection = selection();
        return selection == null || "1".equals(selection.getProperty("format")) ? null : registry.get(selection.getProperty("active"));
    }

    /** True when a switch journal is present (an interrupted switch that recover() finishes). */
    public synchronized boolean switchPending() { return exists(root.resolve(JOURNAL)); }

    /** Components of a profile that are currently parked (empty for the active profile). */
    public synchronized List<String> parked(String slot) throws IOException {
        requireSlot(slot);
        List<String> found = new ArrayList<>();
        for (String component : COMPONENTS) if (exists(parked(slot, component))) found.add(component);
        return found;
    }

    /** True when anything is stored for this slot: its live state while active, its parked folder otherwise. */
    public synchronized boolean hasFiles(String slot) throws IOException {
        requireSlot(slot);
        Path folder = root.resolve(PARKING).resolve(slot);
        if (exists(folder)) {
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return true;
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) { if (entries.iterator().hasNext()) return true; }
        }
        if (registry.registered(slot) && slot.equals(selectedSlotOrNull()))
            for (String component : COMPONENTS) if (exists(root.resolve(component))) return true;
        return false;
    }

    /**
     * True when a profile's parked component holds any file. Folders alone hold nothing: a reader that
     * found no client creates the empty client store, and switching away parks it with the profile.
     */
    public synchronized boolean parkedHasFiles(String slot, String component) throws IOException {
        requireSlot(slot);
        if (!COMPONENTS.contains(component)) throw new IOException("Unknown profile component");
        return holdsFiles(parked(slot, component));
    }

    /** A new named profile in the first slot that is free (no registration and no files). */
    public synchronized ProfileRegistry.Profile create(String name, String family, String client) throws IOException {
        recover();
        return registry.create(name, family, client, "", "", slot -> {
            try { return hasFiles(slot); } catch (IOException unreadable) { return true; }
        });
    }

    /** Forgets an inactive profile that keeps no files (a profile with files needs a backup first). */
    public synchronized void remove(String slot, Guard guard) throws IOException {
        if (guard == null) throw new IOException("Idle guard required");
        guard.requireIdle();
        recover();
        ProfileRegistry.Profile profile = registry.get(slot);
        if (slot.equals(selectedSlot())) throw new IOException(profile.name + " is the active profile; switch to another first");
        if (hasFiles(slot)) throw new IOException(profile.name + " keeps files (a client, database, world or settings); "
            + "it can be removed once backups exist, so nothing is lost by accident");
        registry.remove(slot);
        Path folder = root.resolve(PARKING).resolve(slot);
        if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { Files.delete(folder); sync(folder.getParent()); }
    }

    /**
     * Gives one component of the active profile (its client, say, linked to the wrong profile) to another
     * profile that has none: one rename into that profile's parking, nothing copied. Switching to it
     * then brings it back to the usual paths.
     */
    public synchronized void moveToProfile(String component, String target, Guard guard) throws IOException {
        if (!COMPONENTS.contains(component)) throw new IOException("Unknown profile component");
        if (guard == null) throw new IOException("Idle guard required");
        requireSlot(target);
        guard.requireIdle();
        recover();
        ProfileRegistry.Profile to = registry.get(target);
        String from = selectedSlot();
        if (from.equals(target)) throw new IOException("Choose another profile than the active one");
        Path live = live(component), parked = parked(target, component);
        requireNotLink(live); requireNotLink(parked);
        if (!exists(live)) throw new IOException("The active profile has no " + component + " to give");
        if (exists(parked)) {
            if (holdsFiles(parked)) throw new IOException(to.name + " already has its own " + component + "; nothing was moved");
            // Empty folders only (see parkedHasFiles): nothing to keep, and the component can take their place.
            removeEmptyTree(parked);
        }
        move(live, parked);
        hook.moved("giving", component);
    }

    /** Switches to the profile in {@code target}; a no-op when it is already active. */
    public synchronized ProfileRegistry.Profile activate(String target, Guard guard) throws IOException {
        if (target == null || guard == null) throw new IOException("Profile and idle guard required");
        requireSlot(target);
        guard.requireIdle();
        recover();
        ProfileRegistry.Profile to = registry.get(target);
        String from = selectedSlot();
        if (from.equals(target)) return to;
        for (String component : COMPONENTS) {
            Path live = live(component), parked = parked(from, component);
            requireNotLink(live); requireNotLink(parked); requireNotLink(parked(target, component));
            if (exists(live) && exists(parked))
                throw new IOException("Parked files for " + registry.get(from).name + " already exist at " + PARKING + "/" + from +
                        "/" + component + "; nothing was switched");
        }
        writeJournal("2", from, target, "parking");
        finish(from, target, "parking", "2");
        return to;
    }

    /**
     * Finishes an interrupted switch from its recorded phase, then adopts storage from the
     * two-profile launcher if this is the first start of this version.
     */
    public synchronized void recover() throws IOException {
        Path journal = root.resolve(JOURNAL);
        if (exists(journal)) {
            Properties values = read(journal);
            String format = values.getProperty("format");
            if (!values.stringPropertyNames().equals(JOURNAL_KEYS) || !("1".equals(format) || "2".equals(format)))
                throw new IOException("Unsupported profile switch journal; nothing was moved");
            String from = values.getProperty("from"), to = values.getProperty("to"), phase = values.getProperty("phase");
            if ("1".equals(format)) { ServerProfile.byId(from); ServerProfile.byId(to); }
            else { requireSlot(from); requireSlot(to); registry.get(to); }
            if (from.equals(to) || !Arrays.asList("parking", "restoring").contains(phase))
                throw new IOException("Invalid profile switch journal; nothing was moved");
            finish(from, to, phase, format);
        }
        adopt();
    }

    /** Storage from the two-profile launcher (or none yet): register p1 and p2, rename their parking, select last. */
    private void adopt() throws IOException {
        Properties selection = selection();
        if (selection != null && "2".equals(selection.getProperty("format"))) {
            if (!registry.registered(selection.getProperty("active"))) throw new IOException("The selected profile has no registration");
            return;
        }
        String active = selection == null ? ServerProfile.STOCK.id : selection.getProperty("active");
        ServerProfile.byId(active);
        registry.initializeDefaults();
        for (String[] adopted : ADOPTED) {
            Path older = root.resolve(PARKING).resolve(adopted[0]), slot = root.resolve(PARKING).resolve(adopted[1]);
            requireNotLink(older); requireNotLink(slot);
            if (!exists(older)) continue;
            if (exists(slot)) {
                if (!emptyDirectory(slot)) throw new IOException("Both " + PARKING + "/" + adopted[0] + " and " + PARKING + "/" +
                    adopted[1] + " hold files; nothing was adopted and both are kept for review");
                Files.delete(slot);
            }
            move(older, slot);
            hook.moved("adopting", adopted[0]);
        }
        writeSmall(root.resolve(SELECTION), "format=2\nactive=" + (ServerProfile.ESTERIA.id.equals(active) ? "p2" : "p1") + "\n");
    }

    private void finish(String from, String to, String phase, String format) throws IOException {
        if (phase.equals("parking")) {
            for (String component : COMPONENTS) {
                Path live = live(component), parked = parked(from, component);
                if (!exists(live)) continue;
                if (exists(parked))
                    throw new IOException("Both live and parked " + component + " exist for " + from +
                            "; the switch stopped and both copies are kept");
                move(live, parked);
                hook.moved("parking", component);
            }
            writeJournal(format, from, to, "restoring");
        }
        for (String component : COMPONENTS) {
            Path live = live(component), parked = parked(to, component);
            if (!exists(parked)) continue;
            if (exists(live))
                throw new IOException("Both live and parked " + component + " exist for " + to +
                        "; the switch stopped and both copies are kept");
            move(parked, live);
            hook.moved("restoring", component);
        }
        writeSmall(root.resolve(SELECTION), "format=" + format + "\nactive=" + to + "\n");
        Files.delete(root.resolve(JOURNAL));
        sync(root);
        removeEmptyParking(to);
    }

    /** The selection record, or null when nothing was ever selected. */
    private Properties selection() throws IOException {
        Path file = root.resolve(SELECTION);
        if (!exists(file)) return null;
        Properties values = read(file);
        String format = values.getProperty("format");
        if (!values.stringPropertyNames().equals(SELECTION_KEYS) || !("1".equals(format) || "2".equals(format)))
            throw new IOException("Unsupported profile selection");
        return values;
    }

    private String selectedSlot() throws IOException {
        Properties values = selection();
        if (values == null || !"2".equals(values.getProperty("format"))) throw new IOException("Profile storage was not adopted");
        String slot = values.getProperty("active");
        requireSlot(slot);
        return slot;
    }

    private String selectedSlotOrNull() {
        try {
            Properties values = selection();
            return values != null && "2".equals(values.getProperty("format")) ? values.getProperty("active") : null;
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static void requireSlot(String slot) throws IOException {
        if (!ProfileRegistry.SLOTS.contains(slot)) throw new IOException("Unknown profile slot");
    }

    private Path live(String component) { return root.resolve(component); }
    private Path parked(String name, String component) { return root.resolve(PARKING).resolve(name).resolve(component); }

    private static boolean emptyDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return false;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) { return !entries.iterator().hasNext(); }
    }

    /** True when anything but folders is inside (a link counts as a file); past 4096 entries it says true. */
    private static boolean holdsFiles(Path path) throws IOException {
        if (!exists(path)) return false;
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return true;
        int seen = 0;
        try (java.util.stream.Stream<Path> walk = Files.walk(path)) {
            for (java.util.Iterator<Path> entries = walk.iterator(); entries.hasNext(); ) {
                if (!Files.isDirectory(entries.next(), LinkOption.NOFOLLOW_LINKS) || ++seen > 4096) return true;
            }
        }
        return false;
    }

    /** Deletes a tree of empty folders, deepest first; a file found on the way stops it with nothing lost. */
    private void removeEmptyTree(Path path) throws IOException {
        List<Path> folders = new ArrayList<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(path)) { walk.forEach(folders::add); }
        folders.sort((a, b) -> Integer.compare(b.getNameCount(), a.getNameCount()));
        for (Path folder : folders) {
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected only empty folders in " + path.getFileName());
            Files.delete(folder);
        }
        sync(path.getParent());
    }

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

    private void removeEmptyParking(String name) throws IOException {
        Path base = root.resolve(PARKING).resolve(name);
        for (Path directory : Arrays.asList(base.resolve("runtimes"), base)) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) continue;
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
                if (entries.iterator().hasNext()) continue;
            }
            Files.delete(directory);
            sync(directory.getParent());
        }
    }

    private void writeJournal(String format, String from, String to, String phase) throws IOException {
        writeSmall(root.resolve(JOURNAL), "format=" + format + "\nfrom=" + from + "\nto=" + to + "\nphase=" + phase + "\n");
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

    static void sync(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
        catch (IOException | UnsupportedOperationException ignored) {
            // Some Android filesystems refuse directory fsync; the rename itself is still atomic.
        }
    }
}
