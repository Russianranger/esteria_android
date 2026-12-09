package io.github.russianranger.esteria.core.serverbuild;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Build kits on the device. {@code <root>/<kitId>/} holds exactly the files the kit's kit.json
 * lists, each checked by size and SHA-256 while it was written, plus kit.json and a completion
 * marker. A kit is imported from a ZIP (as GitHub serves the CI artifact, or as exported here);
 * an interrupted import keeps the files it already checked and resumes. Kits are never changed
 * after they are complete: builds mount them read-only in spirit and write elsewhere.
 */
public final class KitStore {
    public interface Progress { void update(String phase, String name, long done, long total); }
    public interface Cancellation { boolean cancelled(); }

    private static final String COMPLETE = ".complete", VERIFIED = ".verified", MANIFEST = "kit.json";
    private static final int BUFFER = 256 * 1024;
    private final Path root;

    public KitStore(Path root) throws IOException {
        this.root = root;
        Files.createDirectories(root);
        KitManifest.require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS), "Build kit storage is not a folder");
    }

    /** The complete kit folder for this manifest, or null. */
    public Path installed(KitManifest manifest) throws IOException {
        Path folder = root.resolve(manifest.kitId);
        Path marker = folder.resolve(COMPLETE);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return null;
        String recorded = new String(Files.readAllBytes(marker), StandardCharsets.US_ASCII).trim();
        if (!recorded.equals(manifest.rawSha256)) return null;
        for (Map.Entry<String, KitManifest.Pin> file : manifest.files.entrySet()) {
            Path path = folder.resolve(file.getKey());
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != file.getValue().bytes) return null;
        }
        return folder;
    }

    /** Checks every byte of a complete kit again (sizes and hashes). */
    public void verify(KitManifest manifest, Progress progress, Cancellation cancelled) throws IOException {
        Path folder = installed(manifest);
        KitManifest.require(folder != null, "The build kit is not imported");
        long done = 0;
        for (Map.Entry<String, KitManifest.Pin> file : manifest.files.entrySet()) {
            check(cancelled);
            String digest = hash(folder.resolve(file.getKey()), file.getValue().bytes, cancelled);
            KitManifest.require(digest.equals(file.getValue().sha256), "The stored build kit changed: " + file.getKey());
            done += file.getValue().bytes;
            progress.update("verify", file.getKey(), done, manifest.totalBytes);
        }
    }

    /**
     * Imports the kit from a ZIP file in app storage. Every file must be one the manifest lists, with
     * its exact size and hash; a kit.json in the ZIP must be byte-identical to the app's. A ZIP whose
     * files sit inside one top folder is accepted the same way.
     */
    public Path importZip(Path zip, KitManifest manifest, Progress progress, Cancellation cancelled) throws IOException {
        Path existing = installed(manifest);
        if (existing != null) return existing;
        Path stage = root.resolve(manifest.kitId + ".partial");
        Files.createDirectories(stage);
        Set<String> verified = readVerified(stage);
        Set<String> seen = new HashSet<>();
        long done = 0;
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            String prefix = commonPrefix(archive);
            for (Enumeration<? extends ZipEntry> entries = archive.entries(); entries.hasMoreElements();) {
                check(cancelled);
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String raw = entry.getName();
                KitManifest.require(raw.startsWith(prefix), "Unexpected file in the build kit: " + raw);
                String name = KitManifest.memberPath(raw.substring(prefix.length()));
                KitManifest.require(seen.add(name), "The build kit ZIP lists a file twice: " + name);
                if (MANIFEST.equals(name)) {
                    byte[] bytes;
                    try (InputStream in = archive.getInputStream(entry)) { bytes = readBounded(in, KitManifest.MAX_BYTES); }
                    KitManifest.require(Arrays.equals(bytes, manifest.raw),
                        "This is a different build kit: its kit.json is not the one this app version pins");
                    continue;
                }
                KitManifest.Pin pin = manifest.files.get(name);
                KitManifest.require(pin != null, "Unexpected file in the build kit: " + name);
                Path target = stage.resolve(name);
                if (verified.contains(name) && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.size(target) == pin.bytes) {
                    done += pin.bytes;
                    progress.update("import-cached", name, done, manifest.totalBytes);
                    continue;
                }
                Files.createDirectories(target.getParent());
                Path partial = target.resolveSibling(target.getFileName() + ".part");
                long base = done;
                try (InputStream in = archive.getInputStream(entry);
                     OutputStream out = Files.newOutputStream(partial, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                         StandardOpenOption.WRITE)) {
                    MessageDigest digest = sha256();
                    byte[] buffer = new byte[BUFFER];
                    long written = 0;
                    for (int count; (count = in.read(buffer)) != -1;) {
                        written += count;
                        KitManifest.require(written <= pin.bytes, "Build kit file is larger than pinned: " + name);
                        digest.update(buffer, 0, count);
                        out.write(buffer, 0, count);
                        if ((written & ((8 << 20) - 1)) < count) {
                            check(cancelled);
                            progress.update("import", name, base + written, manifest.totalBytes);
                        }
                    }
                    KitManifest.require(written == pin.bytes && hex(digest.digest()).equals(pin.sha256),
                        "Build kit file differs from the pinned kit: " + name);
                }
                Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                verified.add(name);
                Files.write(stage.resolve(VERIFIED), String.join("\n", verified).getBytes(StandardCharsets.UTF_8));
                done += pin.bytes;
                progress.update("import", name, done, manifest.totalBytes);
            }
        }
        for (String name : manifest.files.keySet())
            KitManifest.require(verified.contains(name), "The build kit ZIP is missing " + name);
        Files.write(stage.resolve(MANIFEST), manifest.raw);
        Files.deleteIfExists(stage.resolve(VERIFIED));
        Files.write(stage.resolve(COMPLETE), (manifest.rawSha256 + "\n").getBytes(StandardCharsets.US_ASCII));
        Path folder = root.resolve(manifest.kitId);
        if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) deleteTree(folder);
        Files.move(stage, folder, StandardCopyOption.ATOMIC_MOVE);
        return folder;
    }

    /** Writes the complete kit as a ZIP the import accepts (kit.json first, stored without compression). */
    public void exportZip(KitManifest manifest, OutputStream destination, Progress progress, Cancellation cancelled) throws IOException {
        Path folder = installed(manifest);
        KitManifest.require(folder != null, "The build kit is not imported");
        long done = 0;
        try (ZipOutputStream zip = new ZipOutputStream(destination)) {
            zip.setLevel(Deflater.NO_COMPRESSION);
            zip.putNextEntry(new ZipEntry(MANIFEST));
            zip.write(manifest.raw);
            zip.closeEntry();
            byte[] buffer = new byte[BUFFER];
            for (Map.Entry<String, KitManifest.Pin> file : manifest.files.entrySet()) {
                check(cancelled);
                zip.putNextEntry(new ZipEntry(file.getKey()));
                MessageDigest digest = sha256();
                long written = 0;
                try (InputStream in = Files.newInputStream(folder.resolve(file.getKey()))) {
                    for (int count; (count = in.read(buffer)) != -1;) {
                        digest.update(buffer, 0, count);
                        zip.write(buffer, 0, count);
                        written += count;
                        if ((written & ((8 << 20) - 1)) < count) {
                            check(cancelled);
                            progress.update("export", file.getKey(), done + written, manifest.totalBytes);
                        }
                    }
                }
                KitManifest.require(written == file.getValue().bytes && hex(digest.digest()).equals(file.getValue().sha256),
                    "The stored build kit changed: " + file.getKey());
                zip.closeEntry();
                done += written;
                progress.update("export", file.getKey(), done, manifest.totalBytes);
            }
        }
    }

    /** Removes kits other than these and abandoned partial imports. */
    public void retainOnly(Set<String> kitIds) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                String id = name.endsWith(".partial") ? name.substring(0, name.length() - 8) : name;
                if (!kitIds.contains(id) && name.matches("[0-9a-f]{64}(\\.partial)?")) deleteTree(entry);
            }
        }
    }

    private static String commonPrefix(ZipFile archive) throws IOException {
        boolean rootManifest = archive.getEntry(MANIFEST) != null;
        if (rootManifest) return "";
        String prefix = null;
        for (Enumeration<? extends ZipEntry> entries = archive.entries(); entries.hasMoreElements();) {
            String name = entries.nextElement().getName();
            int slash = name.indexOf('/');
            if (slash <= 0) return "";
            String first = name.substring(0, slash + 1);
            if (prefix == null) prefix = first;
            else if (!prefix.equals(first)) return "";
        }
        return prefix != null && archive.getEntry(prefix + MANIFEST) != null ? prefix : "";
    }

    private static Set<String> readVerified(Path stage) throws IOException {
        Set<String> names = new HashSet<>();
        Path list = stage.resolve(VERIFIED);
        if (Files.isRegularFile(list, LinkOption.NOFOLLOW_LINKS))
            for (String line : new String(Files.readAllBytes(list), StandardCharsets.UTF_8).split("\n")) if (!line.isEmpty()) names.add(line);
        return names;
    }

    private static byte[] readBounded(InputStream in, int maximum) throws IOException {
        byte[] out = new byte[0];
        byte[] buffer = new byte[16384];
        for (int count; (count = in.read(buffer)) != -1;) {
            KitManifest.require(out.length + count <= maximum, "Build kit manifest out of bounds");
            out = Arrays.copyOf(out, out.length + count);
            System.arraycopy(buffer, 0, out, out.length - count, count);
        }
        return out;
    }

    /** SHA-256 of a whole file. */
    public static String sha256(Path path) throws IOException { return hash(path, Files.size(path), null); }

    static String hash(Path path, long expected, Cancellation cancelled) throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[BUFFER];
        long total = 0;
        try (InputStream in = Files.newInputStream(path)) {
            for (int count; (count = in.read(buffer)) != -1;) {
                total += count;
                digest.update(buffer, 0, count);
                if ((total & ((8 << 20) - 1)) < count) check(cancelled);
            }
        }
        KitManifest.require(total == expected, "Build kit file size changed: " + path.getFileName());
        return hex(digest.digest());
    }

    private static void check(Cancellation cancelled) throws IOException {
        if (cancelled != null && cancelled.cancelled()) throw new java.io.InterruptedIOException("Stopped");
    }

    static void deleteTree(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(path)) { for (Path entry : entries) deleteTree(entry); }
        }
        Files.deleteIfExists(path);
    }

    private static MessageDigest sha256() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 unavailable", impossible); }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }
}
