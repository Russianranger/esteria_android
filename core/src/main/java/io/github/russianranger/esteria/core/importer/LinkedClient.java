package io.github.russianranger.esteria.core.importer;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A build 12340 client whose files stay in a folder the user chose, for example on
 * an SD card, instead of being copied into app storage.
 *
 * <p>The generation in app storage keeps the usual {@code complete} marker and the
 * SHA-256 {@code journal.tsv}; every file was hashed and header-checked in place.
 * Its {@code data/} directory holds only mount points. A helper's PRoot launch binds the
 * journal's files from the folder over those mount points, so guest helpers see the
 * selected files and no other file in the folder (a whole-directory bind may also show
 * empty folders). The game reads through its launch view, which links the files in Data,
 * in Data's locale folders and in Fonts one by one and deeper folders whole
 * ({@link #launchEntry}). Java readers use {@link ImportedClientView} for the same
 * filtered view. Esteria writes nothing to the linked folder: client state (settings,
 * caches, logs, screenshots, realm lists) stays in app storage.</p>
 */
public final class LinkedClient {
    public static final String RECORD = "linked.tsv";
    /**
     * PRoot binds per helper launch: two process arguments each, within the launcher's argument
     * bounds. A whole-directory bind covers any number of files, so this limits layout shapes, not
     * client size; a layout that needs more falls back to whole folders (see {@link #wholeFolders}).
     */
    public static final int MAX_BINDS = 512;
    private static final String HEADER = "esteria-linked-client=1";
    private static final String WHOLE_FOLDERS = "whole-folders";
    private static final long MAX_RECORD_BYTES = 1L << 20;
    // No file-count cap: journals and directory listings are bounded by the memory the app can use.
    private static final int HEADROOM_INTERVAL = 4096;

    /** One host path that PRoot binds over its mount point, as a whole directory or one file. */
    public static final class Bind {
        public final String path;
        public final boolean directory;
        Bind(String path, boolean directory) { this.path = path; this.directory = directory; }
    }

    /** The folder is missing or no longer matches what was checked. The message is user-facing. */
    public static final class Unavailable extends IOException {
        Unavailable(String message) { super(message); }
    }

    static final class FileState {
        final long size, modified;
        final String sha256;
        FileState(long size, long modified, String sha256) { this.size = size; this.modified = modified; this.sha256 = sha256; }
    }

    public final Path generation, skeleton, root;
    public final String id, volume;
    /**
     * True when the exact view needed more than {@link #MAX_BINDS} binds, so folders are bound whole
     * although they hold client-written files (settings, caches, realm lists). Those then show in
     * the guest; Java readers and the journal still see only the linked files.
     */
    public final boolean wholeFolders;
    private final SortedMap<String, FileState> files;
    private final Set<String> directories;
    private final List<Bind> binds;

    private LinkedClient(Path generation, Path root, String volume, SortedMap<String, FileState> files, List<Bind> binds) {
        this(generation, root, volume, files, binds, false);
    }
    private LinkedClient(Path generation, Path root, String volume, SortedMap<String, FileState> files, List<Bind> binds, boolean wholeFolders) {
        this.generation = generation; this.skeleton = generation.resolve("data"); this.root = root;
        this.id = generation.getFileName().toString(); this.volume = volume; this.wholeFolders = wholeFolders;
        this.files = Collections.unmodifiableSortedMap(files);
        this.directories = Collections.unmodifiableSet(ancestors(files.keySet()));
        this.binds = Collections.unmodifiableList(binds);
    }

    /** The binds of a new link and whether they had to fall back to whole folders. */
    public static final class Cover {
        public final List<Bind> binds;
        public final boolean wholeFolders;
        Cover(List<Bind> binds, boolean wholeFolders) { this.binds = binds; this.wholeFolders = wholeFolders; }
    }

    /**
     * Client-written paths that are never part of a link: settings, caches, logs, screenshots, crash
     * reports and realm lists. Esteria keeps its own in app storage, and another emulator may write
     * them in the same folder without invalidating the link.
     */
    public static boolean clientWritten(String path) {
        String folded = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        int slash = folded.indexOf('/');
        String top = slash < 0 ? folded : folded.substring(0, slash);
        if (slash >= 0 && (top.equals("wtf") || top.equals("cache") || top.equals("logs") || top.equals("screenshots") || top.equals("errors")))
            return true;
        String name = folded.substring(folded.lastIndexOf('/') + 1);
        return (name.equals("realmlist.wtf") || name.equals("realmlistbn.wtf")) && (slash < 0 || top.equals("data"));
    }

    public static boolean isLinked(Path generation) {
        return generation != null && Files.isRegularFile(generation.resolve(RECORD), LinkOption.NOFOLLOW_LINKS);
    }

    /** The linked record for a generation's {@code data} directory, or null for an ordinary import. */
    public static LinkedClient forData(Path data) throws IOException {
        if (data == null || data.getParent() == null || !data.getFileName().toString().equals("data")) return null;
        return isLinked(data.getParent()) ? read(data.getParent()) : null;
    }

    public static LinkedClient read(Path generation) throws IOException {
        Path record = generation.resolve(RECORD);
        if (!Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS) || Files.size(record) > MAX_RECORD_BYTES)
            throw new IOException("Invalid linked client record");
        if (!generation.getFileName().toString().matches("[0-9a-f]{64}")) throw new IOException("Invalid linked client generation");
        List<String> lines = Files.readAllLines(record, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !lines.get(0).equals(HEADER)) throw new IOException("Unsupported linked client record");
        String volume = null; Path root = null; List<Bind> binds = new ArrayList<>(); Set<String> seen = new TreeSet<>();
        boolean wholeFolders = false, view = false;
        for (int at = 1; at < lines.size(); at++) {
            String line = lines.get(at);
            if (line.isEmpty()) continue;
            String[] parts = line.split("\t", -1);
            if (parts.length == 2 && parts[0].equals("volume") && volume == null) volume = decode(parts[1]);
            else if (parts.length == 2 && parts[0].equals("root") && root == null) {
                Path value = Paths.get(decode(parts[1]));
                if (!value.isAbsolute() || !value.normalize().equals(value)) throw new IOException("Linked client root must be absolute");
                root = value;
            } else if (parts.length == 2 && parts[0].equals("view") && parts[1].equals(WHOLE_FOLDERS) && !view) {
                view = true; wholeFolders = true;
            } else if (parts.length == 3 && parts[0].equals("bind") && (parts[1].equals("d") || parts[1].equals("f"))) {
                String path = GameDataImporter.validatePath(decode(parts[2]));
                if (!seen.add(path)) throw new IOException("Duplicate linked client bind");
                binds.add(new Bind(path, parts[1].equals("d")));
            } else throw new IOException("Invalid linked client record line");
        }
        if (volume == null || root == null || binds.isEmpty() || binds.size() > MAX_BINDS) throw new IOException("Incomplete linked client record");
        SortedMap<String, FileState> files = readJournal(generation.resolve("journal.tsv"));
        if (files.isEmpty()) throw new IOException("Linked client journal is empty");
        LinkedClient linked = new LinkedClient(generation, root, volume, files, binds, wholeFolders);
        linked.requireCovered();
        return linked;
    }

    public List<Bind> binds() { return binds; }
    SortedMap<String, FileState> files() { return files; }
    public Set<String> fileNames() { return files.keySet(); }

    /**
     * Top-level entries a game launch view links into: the Data and Fonts folders and root Esteria
     * catalogs, with the names recorded in the selection. The launch view decides what of them the
     * client sees (see {@link #launchEntry}), so a launch can bind these whole whatever else they hold.
     */
    public Set<String> launchEntries() {
        return launchTops();
    }

    /**
     * The binds a helper that reads only the client's archives needs (shader translation, map
     * extraction): those under {@link #launchEntries}, which {@link #verifyLaunchAvailable} checks.
     * Binds elsewhere in the folder (the game's programs, other tools' files, files a user saved
     * there) are left out, so a change there neither stops nor reaches such a helper.
     */
    public List<Bind> archiveBinds() {
        Set<String> tops = launchTops();
        List<Bind> selected = new ArrayList<>();
        for (Bind bind : binds) if (tops.contains(top(bind.path))) selected.add(bind);
        return Collections.unmodifiableList(selected);
    }

    private Set<String> launchTops() {
        Set<String> entries = new TreeSet<>();
        for (String name : files.keySet()) {
            int slash = name.indexOf('/');
            String top = slash < 0 ? name : name.substring(0, slash);
            if (slash > 0 && (top.equalsIgnoreCase("Data") || top.equalsIgnoreCase("Fonts"))) entries.add(top);
            else if (slash < 0 && catalog(name)) entries.add(name);
        }
        return entries;
    }

    /** Data's locale folders, where the launch view writes its own realm lists; lower case. */
    private static final Set<String> DATA_LOCALES = new TreeSet<>(java.util.Arrays.asList(
        "dede", "encn", "engb", "enus", "entw", "eses", "esmx", "frfr", "kokr", "ruru", "zhcn", "zhtw"));

    /**
     * Where a launch view of a linked folder places a selected file (paths relative to the client
     * root, with '/'): the file itself when the view links it on its own, which covers the files in
     * Data, in Data's locale folders and in Fonts, and root catalogs; the folder the view links whole
     * when the file lies deeper; or null when a launch does not read it. The client reads a folder
     * linked whole as it is in the linked folder, as it does on Windows, so a large custom client
     * (tens of thousands of loose files under Data) costs a launch a few links, not one per file.
     */
    public static String launchEntry(String path) {
        String[] parts = path.split("/", -1);
        if (parts.length == 1) return catalog(path) ? path : null;
        boolean data = parts[0].equalsIgnoreCase("Data");
        if (!data && !parts[0].equalsIgnoreCase("Fonts")) return null;
        if (parts.length == 2) return path;
        if (data && dataLocale(parts[1])) return parts.length == 3 ? path : parts[0] + "/" + parts[1] + "/" + parts[2];
        return parts[0] + "/" + parts[1];
    }

    /**
     * How a launch view lays out this selection, from the journal alone (no folder access): the
     * number of files linked one by one and the folders linked whole with their file counts, the
     * first 16 by name. For the launcher log and the support bundle.
     */
    public String launchSummary() {
        int separate = 0;
        SortedMap<String, Integer> whole = new TreeMap<>();
        for (String name : files.keySet()) {
            String at = launchEntry(name);
            if (at == null) continue;
            if (at.equals(name)) separate++;
            else whole.merge(at, 1, Integer::sum);
        }
        StringBuilder text = new StringBuilder().append(separate).append(separate == 1 ? " file" : " files")
            .append(" linked one by one; ").append(whole.size()).append(whole.size() == 1 ? " folder" : " folders").append(" linked whole");
        int shown = 0;
        for (Map.Entry<String, Integer> folder : whole.entrySet()) {
            if (shown++ == 16) { text.append(", and ").append(whole.size() - 16).append(" more"); break; }
            text.append(shown == 1 ? ": " : ", ").append(folder.getKey()).append(" (").append(folder.getValue()).append(folder.getValue() == 1 ? " file)" : " files)");
        }
        return text.toString();
    }

    /**
     * The AddOn folder a selected file under {@code Interface/AddOns} belongs to, which a launch view
     * that loads loose AddOns links whole, or null. Blizzard folders are left out: at every start the
     * client moves loose Blizzard AddOns aside (renaming them and deleting older renamed copies),
     * which through a link would change the linked folder. Files directly in AddOns are not AddOns.
     */
    public static String addOnEntry(String path) {
        String[] parts = path.split("/", -1);
        if (parts.length < 4 || !parts[0].equalsIgnoreCase("Interface") || !parts[1].equalsIgnoreCase("AddOns")) return null;
        String name = parts[2];
        if (name.isEmpty() || name.startsWith(".") || name.toLowerCase(java.util.Locale.ROOT).startsWith("blizzard")) return null;
        return parts[0] + "/" + parts[1] + "/" + name;
    }

    /** The loose AddOn folders in the selection ({@link #addOnEntry}), with their recorded names. */
    public SortedSet<String> addOnFolders() {
        SortedSet<String> folders = new TreeSet<>();
        for (String name : files.keySet()) {
            String folder = addOnEntry(name);
            if (folder != null) folders.add(folder);
        }
        return folders;
    }

    /**
     * The selection's top-level entries with their file counts, largest first (at most 24), from the
     * journal alone: for the support bundle, which keeps the folder's own path out.
     */
    public String topLevelSummary() {
        Map<String, Integer> counts = new TreeMap<>();
        for (String name : files.keySet()) counts.merge(top(name), 1, Integer::sum);
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> {
            int larger = Integer.compare(b.getValue(), a.getValue());
            return larger != 0 ? larger : a.getKey().compareTo(b.getKey());
        });
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            if (i == 24) { text.append(", and ").append(entries.size() - 24).append(" more"); break; }
            Map.Entry<String, Integer> entry = entries.get(i);
            if (i > 0) text.append(", ");
            text.append(entry.getKey());
            if (directories.contains(entry.getKey())) text.append(" (").append(entry.getValue()).append(entry.getValue() == 1 ? " file)" : " files)");
        }
        return text.toString();
    }

    /** A locale folder name in Data (enUS, deDE, ...), in any capitalization. */
    public static boolean dataLocale(String name) { return DATA_LOCALES.contains(name.toLowerCase(java.util.Locale.ROOT)); }

    private static boolean catalog(String name) { return name.matches("(?i)Esteria[A-Za-z0-9_.-]*\\.bin"); }

    /** A folder the archive readers open as an archive (Data/patch-Z.MPQ/, Data/enUS/x.MPQ/). */
    private static boolean folderArchive(String folder) { return folder.toLowerCase(java.util.Locale.ROOT).endsWith(".mpq"); }

    /** A selected file, or a directory that holds one. Paths are relative to the client root, with '/'. */
    public boolean visible(String relative) {
        return relative.isEmpty() || files.containsKey(relative) || directories.contains(relative);
    }

    public Path host(String relative) throws IOException {
        Path path = root.resolve(GameDataImporter.validatePath(relative)).normalize();
        if (!path.startsWith(root) || path.equals(root)) throw new IOException("Linked client path escapes its folder");
        return path;
    }

    /**
     * Full check, for helpers that read any selected file: the folder is present at its
     * recorded real path, every journal file has its recorded size and modification time,
     * and no new file has appeared inside a directory that PRoot binds whole (that would
     * expose it). It costs a lookup per file; a launch uses {@link #verifyLaunchAvailable}.
     */
    public void verifyAvailable(GameDataImporter.Cancellation cancellation) throws IOException {
        requireRoot();
        for (Map.Entry<String, FileState> entry : files.entrySet()) {
            check(cancellation);
            requireUnchanged(entry.getKey(), entry.getValue());
        }
        for (Bind bind : binds) {
            Path host = host(bind.path);
            BasicFileAttributes attributes;
            try { attributes = Files.readAttributes(host, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (IOException missing) { throw changed(bind.path + " is missing"); }
            if (bind.directory != attributes.isDirectory() || (!bind.directory && !attributes.isRegularFile()))
                throw changed(bind.path + " changed type");
            if (bind.directory && !complete(host, bind.path, files.keySet(), wholeFolders, cancellation))
                throw changed("new or unexpected files appeared in " + bind.path);
        }
    }

    /**
     * {@link #verifyAvailable} for what a game launch and the archive readers depend on, laid out as
     * {@link #launchEntry} places it: every file the launch view links on its own and every file in a
     * folder archive has its recorded size and modification time, each folder linked whole is still a
     * folder, and no new file has appeared beside the linked files or in a folder archive where a
     * helper binds those folders whole. Loose folders linked whole (for example a custom client's
     * tens of thousands of Retail files) are the client's own to read and are not walked: on an SD
     * card behind Android's shared-storage daemon each lookup costs milliseconds, and walking them
     * took minutes on every start.
     */
    public void verifyLaunchAvailable(GameDataImporter.Cancellation cancellation) throws IOException {
        requireRoot();
        Set<String> whole = new TreeSet<>(), separate = new TreeSet<>();
        for (Map.Entry<String, FileState> entry : files.entrySet()) {
            String name = entry.getKey(), at = launchEntry(name);
            if (at == null) continue;
            if (!at.equals(name)) {
                whole.add(at);
                if (!folderArchive(at)) continue;
            }
            check(cancellation);
            requireUnchanged(name, entry.getValue());
        }
        for (String directory : directories) {
            int slash = directory.indexOf('/');
            if (slash < 0 ? directory.equalsIgnoreCase("Data") || directory.equalsIgnoreCase("Fonts")
                    : directory.indexOf('/', slash + 1) < 0 && directory.substring(0, slash).equalsIgnoreCase("Data") && dataLocale(directory.substring(slash + 1)))
                separate.add(directory);
        }
        for (String folder : whole) {
            check(cancellation);
            BasicFileAttributes attributes;
            try { attributes = Files.readAttributes(host(folder), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (IOException missing) { throw changed(folder + " is missing"); }
            if (!attributes.isDirectory()) throw changed(folder + " is no longer a folder");
        }
        Set<String> tops = launchEntries();
        for (Bind bind : binds) {
            if (!tops.contains(top(bind.path))) continue;
            check(cancellation);
            BasicFileAttributes attributes;
            try { attributes = Files.readAttributes(host(bind.path), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (IOException missing) { throw changed(bind.path + " is missing"); }
            if (bind.directory != attributes.isDirectory() || (!bind.directory && !attributes.isRegularFile()))
                throw changed(bind.path + " changed type");
            if (!bind.directory) continue;
            for (String folder : separate)
                if (inside(folder, bind.path)) requireNoNewFiles(folder, cancellation);
            for (String folder : whole)
                if (folderArchive(folder) && inside(folder, bind.path) && !complete(host(folder), folder, files.keySet(), true, cancellation))
                    throw changed("new or unexpected files appeared in " + folder);
        }
    }

    private static boolean inside(String path, String folder) { return path.equals(folder) || path.startsWith(folder + "/"); }

    /**
     * A folder whose files the launch view links one by one (Data, a locale folder, Fonts) holds no
     * file outside the selection, apart from client-written ones, and no new locale folder or folder
     * archive with files in it: helpers that bind it whole would read those. New loose folders are
     * not linked into the launch view and do not matter here.
     */
    private void requireNoNewFiles(String folder, GameDataImporter.Cancellation cancellation) throws IOException {
        boolean data = folder.equalsIgnoreCase("Data");
        for (Path child : sortedChildren(host(folder))) {
            check(cancellation);
            String name = child.getFileName().toString(), path = folder + "/" + name;
            if (files.containsKey(path) || directories.contains(path) || clientWritten(path)) continue;
            BasicFileAttributes attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory()) throw changed("new or unexpected files appeared in " + folder);
            if ((folderArchive(name) || (data && dataLocale(name))) && holdsFile(child, cancellation))
                throw changed("new or unexpected files appeared in " + folder);
        }
    }

    private static boolean holdsFile(Path directory, GameDataImporter.Cancellation cancellation) throws IOException {
        final boolean[] found = {false};
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) throws IOException {
                check(cancellation);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                found[0] = true;
                return FileVisitResult.TERMINATE;
            }
        });
        return found[0];
    }

    private void requireRoot() throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
        try { if (!root.toRealPath().equals(root)) throw changed("the folder was moved or replaced by a link"); }
        catch (Unavailable already) { throw already; }
        catch (IOException missing) { throw unavailable(); }
    }

    private void requireUnchanged(String name, FileState state) throws IOException {
        BasicFileAttributes attributes;
        try { attributes = Files.readAttributes(host(name), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (IOException missing) { throw changed(name + " is missing"); }
        if (!attributes.isRegularFile()) throw changed(name + " is no longer an ordinary file");
        if (attributes.size() != state.size || attributes.lastModifiedTime().toMillis() != state.modified)
            throw changed(name + " was modified");
    }

    private static String top(String path) {
        int slash = path.indexOf('/');
        return slash < 0 ? path : path.substring(0, slash);
    }

    private Unavailable unavailable() {
        return new Unavailable("The linked client folder is not available: " + root + " (" + volume + "). " +
            "Insert the SD card or storage that holds it, then try again. Your saves and settings are unchanged.");
    }
    private Unavailable changed(String reason) {
        return new Unavailable("The linked client folder changed since it was checked: " + reason + ". " +
            "Link the folder again so Esteria can check it. Your saves and settings are unchanged.");
    }

    // ---- Record, cover and skeleton, used by GameDataImporter when it links or selects ----

    static String record(String volume, Path root, List<Bind> binds) { return record(volume, root, binds, false); }
    static String record(String volume, Path root, List<Bind> binds, boolean wholeFolders) {
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        out.append("volume\t").append(encode(volume)).append('\n');
        out.append("root\t").append(encode(root.toString())).append('\n');
        if (wholeFolders) out.append("view\t").append(WHOLE_FOLDERS).append('\n');
        for (Bind bind : binds) out.append("bind\t").append(bind.directory ? 'd' : 'f').append('\t').append(encode(bind.path)).append('\n');
        return out.toString();
    }

    /**
     * The smallest set of binds that exposes {@code selected} and no other file: a directory
     * is bound whole when every file below it is selected (empty folders inside do not matter);
     * otherwise its selected children are bound one by one. The root itself is never bound.
     */
    static List<Bind> cover(Path root, Set<String> selected, GameDataImporter.Cancellation cancellation) throws IOException {
        List<Bind> binds = cover(root, selected, false, cancellation);
        if (binds.size() > MAX_BINDS) throw new IOException("This folder needs more than " + MAX_BINDS + " separate links; import it instead");
        return binds;
    }
    /**
     * A new link's binds: the exact view when it fits {@link #MAX_BINDS}, otherwise whole folders that
     * may also show client-written files. Only a layout with more top-level items than that is refused.
     */
    static Cover coverAny(Path root, Set<String> selected, GameDataImporter.Cancellation cancellation) throws IOException {
        List<Bind> exact = cover(root, selected, false, cancellation);
        if (exact.size() <= MAX_BINDS) return new Cover(exact, false);
        List<Bind> whole = cover(root, selected, true, cancellation);
        if (whole.size() > MAX_BINDS)
            throw new IOException("This folder has more than " + MAX_BINDS + " separate items to link at its top level; import it instead");
        return new Cover(whole, true);
    }
    private static List<Bind> cover(Path root, Set<String> selected, boolean wholeFolders, GameDataImporter.Cancellation cancellation) throws IOException {
        Set<String> directories = ancestors(selected);
        List<Bind> binds = new ArrayList<>();
        cover(root, "", selected, directories, binds, wholeFolders, cancellation);
        // An exact cover stops early once it is too large; only a cover that is used is checked.
        if (binds.size() <= MAX_BINDS) new LinkedClient(root, root, "", sortedFiles(selected), binds).requireCovered();
        return binds;
    }
    private static void cover(Path root, String relative, Set<String> selected, Set<String> directories, List<Bind> binds,
            boolean wholeFolders, GameDataImporter.Cancellation cancellation) throws IOException {
        Path directory = relative.isEmpty() ? root : root.resolve(relative);
        for (Path child : sortedChildren(directory)) {
            check(cancellation);
            if (!wholeFolders && binds.size() > MAX_BINDS) return;  // the caller falls back to whole folders
            String name = child.getFileName().toString(), path = relative.isEmpty() ? name : relative + "/" + name;
            BasicFileAttributes attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            boolean wanted = selected.contains(path) || directories.contains(path);
            if (!wanted) continue;
            if (attributes.isSymbolicLink() || attributes.isOther()) throw new IOException("Linked client folder contains a link or special file: " + path);
            if (attributes.isRegularFile()) {
                if (!selected.contains(path)) throw new IOException("Linked client path changed type: " + path);
                binds.add(new Bind(path, false));
            } else if (attributes.isDirectory()) {
                if (selected.contains(path)) throw new IOException("Linked client path changed type: " + path);
                if (complete(child, path, selected, wholeFolders, cancellation)) binds.add(new Bind(path, true));
                else cover(root, path, selected, directories, binds, wholeFolders, cancellation);
            }
        }
    }

    /**
     * True when {@code directory} holds exactly the selected files below {@code relative} and no other
     * file, apart from client-written files when {@code clientWritten} allows them.
     */
    private static boolean complete(Path directory, String relative, Set<String> selected, boolean clientWritten,
            GameDataImporter.Cancellation cancellation) throws IOException {
        String prefix = relative + "/";
        int expected = 0;
        for (String name : selected) if (name.startsWith(prefix)) expected++;
        final int[] found = {0};
        final boolean[] exact = {true};
        final java.util.ArrayDeque<int[]> open = new java.util.ArrayDeque<>();
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) throws IOException {
                check(cancellation);
                if (attributes.isSymbolicLink()) { exact[0] = false; return FileVisitResult.TERMINATE; }
                open.push(new int[]{0});
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                check(cancellation);
                String name = prefix + directory.relativize(path).toString().replace('\\', '/');
                if (!attributes.isRegularFile() || attributes.isSymbolicLink()) { exact[0] = false; return FileVisitResult.TERMINATE; }
                if (!selected.contains(name)) {
                    if (clientWritten && clientWritten(name)) return FileVisitResult.CONTINUE;
                    exact[0] = false; return FileVisitResult.TERMINATE;
                }
                found[0]++;
                if (!open.isEmpty()) open.peek()[0]++;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                if (failure != null) throw failure;
                // An empty folder is harmless to the client and the tools, and large clients have
                // many; it no longer splits a directory into one bind per file.
                int count = open.pop()[0];
                if (!open.isEmpty()) open.peek()[0] += count;
                return FileVisitResult.CONTINUE;
            }
        });
        return exact[0] && found[0] == expected && expected > 0;
    }

    /** Creates real directories and empty placeholders for every bind under {@code skeleton}. */
    static void writeSkeleton(Path skeleton, List<Bind> binds) throws IOException {
        Files.createDirectories(skeleton);
        if (Files.isSymbolicLink(skeleton) || !Files.isDirectory(skeleton, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid linked client skeleton");
        for (Bind bind : binds) {
            Path target = skeleton.resolve(bind.path).normalize();
            if (!target.startsWith(skeleton) || target.equals(skeleton)) throw new IOException("Linked client bind escapes its skeleton");
            for (Path at = target.getParent(); at != null && !at.equals(skeleton); at = at.getParent())
                if (Files.isSymbolicLink(at)) throw new IOException("Symlink in linked client skeleton");
            Files.createDirectories(target.getParent());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                boolean directory = Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS);
                if (Files.isSymbolicLink(target) || directory != bind.directory || (!directory && Files.size(target) != 0))
                    throw new IOException("Linked client skeleton conflicts with " + bind.path);
            } else if (bind.directory) Files.createDirectory(target);
            else Files.createFile(target);
        }
    }

    private void requireCovered() throws IOException {
        for (String name : files.keySet()) {
            boolean covered = false;
            for (Bind bind : binds)
                if (bind.directory ? name.startsWith(bind.path + "/") : name.equals(bind.path)) { covered = true; break; }
            if (!covered) throw new IOException("Linked client file is not covered by its record: " + name);
        }
        for (Bind bind : binds) if (!bind.directory && !files.containsKey(bind.path)) throw new IOException("Linked client bind has no journal entry: " + bind.path);
    }

    // ---- Journal and helpers ----

    /** Parses the importer journal: base64 path, size, modified, sha256; later records win. */
    static SortedMap<String, FileState> readJournal(Path journal) throws IOException {
        if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid linked client journal");
        SortedMap<String, FileState> files = new TreeMap<>();
        try (BufferedReader in = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length != 4 || !parts[3].matches("[0-9a-f]{64}")) throw new IOException("Invalid linked client journal record");
                try {
                    String name = GameDataImporter.validatePath(decode(parts[0]));
                    files.put(name, new FileState(Long.parseLong(parts[1]), Long.parseLong(parts[2]), parts[3]));
                } catch (NumberFormatException invalid) { throw new IOException("Invalid linked client journal record", invalid); }
                if (files.size() % HEADROOM_INTERVAL == 0) GameDataImporter.HeapHeadroom.require("reading the linked client's file list");
            }
        }
        return files;
    }
    static String journalRecord(String name, FileState state) {
        return "\n" + encode(name) + "\t" + state.size + "\t" + state.modified + "\t" + state.sha256 + "\n";
    }
    private static SortedMap<String, FileState> sortedFiles(Set<String> names) {
        SortedMap<String, FileState> result = new TreeMap<>();
        for (String name : names) result.put(name, new FileState(0, 0, ""));
        return result;
    }
    static Set<String> ancestors(Set<String> files) {
        Set<String> result = new TreeSet<>();
        for (String name : files) for (int slash = name.lastIndexOf('/'); slash > 0; slash = name.lastIndexOf('/', slash - 1)) result.add(name.substring(0, slash));
        return result;
    }
    private static List<Path> sortedChildren(Path directory) throws IOException {
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path child : stream) {
                children.add(child);
                if (children.size() % HEADROOM_INTERVAL == 0) GameDataImporter.HeapHeadroom.require("listing a linked client folder");
            }
        }
        children.sort((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
        return children;
    }
    private static void check(GameDataImporter.Cancellation cancellation) throws IOException {
        if ((cancellation != null && cancellation.isCancelled()) || Thread.currentThread().isInterrupted()) throw new GameDataImporter.ImportCancelledException();
    }
    private static String encode(String value) { return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)); }
    private static String decode(String value) throws IOException {
        try { return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException invalid) { throw new IOException("Invalid linked client record encoding", invalid); }
    }
}
