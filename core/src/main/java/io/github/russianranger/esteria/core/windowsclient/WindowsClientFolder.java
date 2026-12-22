package io.github.russianranger.esteria.core.windowsclient;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * A server's own Windows client in a linked folder: which program it is, what comes with it, and the owner's
 * word that this exact program may run. The folder is only read. The program runs as it is, with every library
 * beside it, inside the app's Wine; so the app asks once for each program, and again when it changes.
 */
public final class WindowsClientFolder {
    /** The record of the owner's word, kept with the profile (its state folder). */
    public static final String RECORD = "windows-client.properties";
    private static final long MAX_PROGRAM = 256L << 20;
    private static final int MAX_ENTRIES = 8192, MACHINE_X86 = 0x14c;
    /** Blizzard's own tools beside the client; never the client itself. */
    private static final Set<String> TOOLS = Set.of("launcher.exe", "repair.exe", "wowerror.exe", "backgrounddownloader.exe", "battle.net.exe",
        "uninstall.exe", "wow-patch.exe", "blizzardupdate.exe");

    public final Path folder, program;
    /** Programs and libraries beside the client, by name; they run with it. */
    public final List<String> programs, libraries;
    private WindowsClientFolder(Path folder, Path program, List<String> programs, List<String> libraries) {
        this.folder = folder; this.program = program; this.programs = programs; this.libraries = libraries;
    }

    /**
     * Finds the client program: Wow.exe, or {@code chosen}, or the only other 32-bit program there that is not a tool.
     * @throws IOException when the folder has none, or more than one candidate and no choice
     */
    public static WindowsClientFolder inspect(Path folder, String chosen) throws IOException {
        List<Path> executables = new ArrayList<>();
        Set<String> programs = new TreeSet<>(String.CASE_INSENSITIVE_ORDER), libraries = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        int count = 0; boolean data = false;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            for (Path entry : entries) {
                if (++count > MAX_ENTRIES) throw new IOException("The client folder holds too many files");
                String name = entry.getFileName().toString(), folded = name.toLowerCase(Locale.ROOT);
                if (folded.equals("data") && Files.isDirectory(entry)) data = true;
                if (!Files.isRegularFile(entry)) continue;
                if (folded.endsWith(".exe")) { executables.add(entry); programs.add(name); }
                else if (folded.endsWith(".dll")) libraries.add(name);
            }
        }
        if (!data) throw new IOException("The linked folder has no Data folder; link the client's own folder");
        Path program = null;
        List<Path> others = new ArrayList<>();
        for (Path entry : executables) {
            String name = entry.getFileName().toString();
            if (name.equalsIgnoreCase(chosen == null || chosen.isEmpty() ? "Wow.exe" : chosen)) program = entry;
            else if (!TOOLS.contains(name.toLowerCase(Locale.ROOT)) && machine(entry) == MACHINE_X86 && Files.size(entry) > (3L << 20)) others.add(entry);
        }
        if (program == null && (chosen == null || chosen.isEmpty()) && others.size() == 1) program = others.get(0);
        if (program == null) throw new IOException(chosen != null && !chosen.isEmpty() ? "The linked folder no longer has " + chosen
            : others.isEmpty() ? "The linked folder has no Wow.exe" : "The linked folder has several programs and no Wow.exe");
        if (!program.getFileName().toString().matches("[A-Za-z0-9_.()\\- ]{1,64}\\.[eE][xX][eE]")) throw new IOException("The client program has a name the app cannot start");
        int machine = machine(program);
        if (machine != MACHINE_X86) throw new IOException(program.getFileName() + (machine == 0 ? " is not a Windows program"
            : " is not a 32-bit client; the app runs 32-bit 3.3.5a clients"));
        programs.remove(program.getFileName().toString());
        return new WindowsClientFolder(folder, program, List.copyOf(programs), List.copyOf(libraries));
    }

    public String name() { return program.getFileName().toString(); }
    public long bytes() throws IOException { return Files.size(program); }

    /** The program's SHA-256; a client program is a few megabytes. */
    public String sha256() throws IOException {
        if (Files.size(program) > MAX_PROGRAM) throw new IOException("The client program is too large");
        try (InputStream input = Files.newInputStream(program)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] block = new byte[1 << 16];
            for (int count; (count = input.read(block)) != -1;) digest.update(block, 0, count);
            StringBuilder text = new StringBuilder(64);
            for (byte value : digest.digest()) text.append(String.format(Locale.ROOT, "%02x", value & 255));
            return text.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 unavailable", impossible); }
    }

    /** The PE machine of a program, or 0 when it is none. */
    static int machine(Path file) throws IOException {
        try (java.nio.channels.SeekableByteChannel channel = Files.newByteChannel(file)) {
            java.nio.ByteBuffer head = java.nio.ByteBuffer.allocate(64).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            while (head.hasRemaining() && channel.read(head) > 0) { }
            if (head.hasRemaining() || head.get(0) != 'M' || head.get(1) != 'Z') return 0;
            long header = head.getInt(60) & 0xffffffffL;
            if (header < 64 || header > channel.size() - 6) return 0;
            java.nio.ByteBuffer pe = java.nio.ByteBuffer.allocate(6).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            channel.position(header);
            while (pe.hasRemaining() && channel.read(pe) > 0) { }
            return pe.hasRemaining() || pe.getInt(0) != 0x4550 ? 0 : pe.getShort(4) & 0xffff;
        }
    }

    /** The owner's word for one program, or the empty word. */
    public static final class Allowed {
        public final String name, sha256;
        final long bytes, modified;
        private Allowed(String name, String sha256, long bytes, long modified) { this.name = name; this.sha256 = sha256; this.bytes = bytes; this.modified = modified; }
        public boolean none() { return sha256.isEmpty(); }
        /** Whether the folder's program is by name, size and time the allowed one; {@link #same} is the check before a start. */
        public boolean looksLike(WindowsClientFolder client) throws IOException {
            return !none() && client.name().equals(name) && client.bytes() == bytes && Files.getLastModifiedTime(client.program).toMillis() == modified;
        }
        public boolean same(WindowsClientFolder client, String digest) { return !none() && client.name().equals(name) && sha256.equals(digest); }
    }

    public static Allowed allowed(Path state) {
        Properties values = new Properties(); Path record = state.resolve(RECORD);
        try {
            if (!Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS) || Files.size(record) > 4096) return new Allowed("", "", 0, 0);
            try (InputStream input = Files.newInputStream(record)) { values.load(input); }
            String digest = values.getProperty("sha256", ""), name = values.getProperty("name", "");
            if (!digest.matches("[0-9a-f]{64}") || name.isEmpty()) return new Allowed("", "", 0, 0);
            return new Allowed(name, digest, Long.parseLong(values.getProperty("bytes", "0")), Long.parseLong(values.getProperty("modified", "0")));
        } catch (IOException | IllegalArgumentException unreadable) { return new Allowed("", "", 0, 0); }
    }

    /** Writes down that this program, by its digest as just shown to the owner, may run in this profile. */
    public static void allow(Path state, WindowsClientFolder client, String shown) throws IOException {
        String digest = client.sha256();
        if (!digest.equals(shown)) throw new IOException(client.name() + " changed since it was shown; check it again");
        String text = "name=" + client.name().replace("\\", "\\\\").replace(" ", "\\ ") + "\nbytes=" + client.bytes() + "\nmodified="
            + Files.getLastModifiedTime(client.program).toMillis() + "\nsha256=" + digest + "\n";
        Path pending = Files.createTempFile(state, ".windows-client", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.write(pending, text.getBytes(StandardCharsets.ISO_8859_1));
            Files.move(pending, state.resolve(RECORD), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(pending); }
    }

    /** What the owner is asked about, for the dialog: names and numbers, never where the folder is. */
    public String describe(String digest) throws IOException {
        StringBuilder text = new StringBuilder(name()).append(" · ").append(String.format(Locale.ROOT, "%.1f MB", bytes() / 1e6)).append("\nSHA-256 ").append(digest);
        if (!libraries.isEmpty()) text.append("\n\nLibraries beside it: ").append(few(libraries));
        if (!programs.isEmpty()) text.append("\nOther programs there: ").append(few(programs));
        return text.toString();
    }
    private static String few(List<String> names) {
        List<String> shown = names.size() > 12 ? names.subList(0, 12) : names;
        return String.join(", ", shown) + (names.size() > shown.size() ? " and " + (names.size() - shown.size()) + " more" : "");
    }

    /**
     * A realm's name as the runner takes it, "" for one it would not: 64 letters, digits, spaces and signs at
     * most, without the two signs that mean something in the client's settings. Without a name a client that
     * already has a character shows its realm list, with this one realm in it.
     */
    public static String realmName(String name) {
        if (name == null || name.isEmpty() || name.length() > 64) return "";
        for (int index = 0; index < name.length(); index++) {
            char sign = name.charAt(index);
            if (!Character.isLetterOrDigit(sign) && (sign < ' ' || sign > '~' || sign == '"' || sign == '\\')) return "";
        }
        return name;
    }

    /** The runner's arguments for this client; {@code account} and {@code realm} are the names to fill in, never a password. */
    public List<String> arguments(String digest, String account, String realm, String locale, String screen, int frameCap, String addOnsRoot, List<String> addOns) {
        List<String> result = new ArrayList<>(List.of("--client", GUEST_FOLDER, "--executable", name(), "--executable-sha256", digest,
            "--work", GUEST_WORK, "--layers", GUEST_LAYERS, "--locale", locale, "--screen", screen, "--frame-cap", Integer.toString(frameCap)));
        if (account != null && !account.isEmpty()) Collections.addAll(result, "--account", account);
        if (!realmName(realm).isEmpty()) result.add("--realm-name=" + realmName(realm));
        if (addOnsRoot != null) { Collections.addAll(result, "--addons", addOnsRoot); for (String name : addOns) Collections.addAll(result, "--addon", name); }
        return result;
    }
    /** Where the folder, the runner, its layers and its private work appear in the Wine filesystem. */
    public static final String GUEST_FOLDER = "/client-folder", GUEST_HELPERS = "/windows-helpers", GUEST_LAYERS = "/windows-layers", GUEST_WORK = "/work/windows-client";
}
