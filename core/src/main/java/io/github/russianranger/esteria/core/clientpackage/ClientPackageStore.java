package io.github.russianranger.esteria.core.clientpackage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Imported client packages, one folder each under {@code client-packages/} by their identity, shared by every
 * profile. A package is stored only with every file matching its descriptor, and runs only once its owner has
 * allowed exactly that identity. Which one a profile plays with is in the profile's own state.
 */
public final class ClientPackageStore {
    public static final String FOLDER = "client-packages", CHOICE = "state/client-package";
    private static final String ALLOWED = ".allowed", COMPLETE = ".complete";
    private final Path folder;

    public ClientPackageStore(Path root) { folder = root.resolve(FOLDER); }

    /** Every complete package, newest first; one that no longer reads is left out. */
    public List<ClientPackage> list() throws IOException {
        List<ClientPackage> packages = new ArrayList<>();
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return packages;
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> found = Files.newDirectoryStream(folder)) { for (Path entry : found) if (regular(entry.resolve(COMPLETE))) entries.add(entry); }
        entries.sort((a, b) -> Long.compare(time(b.resolve(COMPLETE)), time(a.resolve(COMPLETE))));
        for (Path entry : entries) try { packages.add(get(entry.getFileName().toString())); } catch (IOException unreadable) { /* Imported again when it is wanted. */ }
        return packages;
    }

    private static long time(Path path) { try { return Files.getLastModifiedTime(path).toMillis(); } catch (IOException gone) { return 0; } }

    /** A stored package with all its files there, by identity. */
    public ClientPackage get(String id) throws IOException {
        if (id == null || !id.matches("[0-9a-f]{64}")) throw new IOException("Invalid client package");
        Path place = folder.resolve(id), descriptor = place.resolve(ClientPackage.DESCRIPTOR);
        if (!regular(place.resolve(COMPLETE)) || !regular(descriptor) || Files.size(descriptor) > ClientPackage.MAX_DESCRIPTOR)
            throw new IOException("The client package " + id.substring(0, 12) + " is not on this device; import it again");
        ClientPackage found = ClientPackage.parse(Files.readAllBytes(descriptor));
        if (!found.id.equals(id)) throw new IOException("The client package " + id.substring(0, 12) + " changed; import it again");
        for (Map.Entry<String, ClientPackage.Pin> file : found.files.entrySet()) {
            Path path = place.resolve(file.getKey());
            if (!regular(path) || Files.size(path) != file.getValue().bytes) throw new IOException("The client package " + id.substring(0, 12) + " is incomplete; import it again");
        }
        return found;
    }

    public Path folder(ClientPackage chosen) { return folder.resolve(chosen.id); }

    /** Takes in a package ZIP: every file is hashed against the descriptor, and nothing else may be in it. */
    public ClientPackage add(Path zip, BooleanSupplier cancelled) throws IOException {
        Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            String prefix = prefix(archive);
            ZipEntry entry = archive.getEntry(prefix + ClientPackage.DESCRIPTOR);
            if (entry == null) throw new IOException("This ZIP is not a client package: it has no " + ClientPackage.DESCRIPTOR);
            byte[] raw;
            try (InputStream input = archive.getInputStream(entry)) { raw = bounded(input); }
            ClientPackage added = ClientPackage.parse(raw);
            try { return get(added.id); } catch (IOException missing) { /* It is new here. */ }
            Set<String> names = new HashSet<>();
            for (Enumeration<? extends ZipEntry> entries = archive.entries(); entries.hasMoreElements();) {
                ZipEntry each = entries.nextElement();
                if (!each.isDirectory() && !names.add(each.getName())) throw new IOException("The ZIP holds " + each.getName() + " twice");
            }
            names.remove(prefix + ClientPackage.DESCRIPTOR);
            Path stage = folder.resolve(added.id + ".partial");
            deleteTree(stage);
            Files.createDirectory(stage, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            try {
                for (Map.Entry<String, ClientPackage.Pin> file : added.files.entrySet()) {
                    if (!names.remove(prefix + file.getKey())) throw new IOException("The client package lacks " + file.getKey());
                    Path target = stage.resolve(file.getKey());
                    Files.createDirectories(target.getParent());
                    copy(archive, archive.getEntry(prefix + file.getKey()), target, file.getValue(), cancelled);
                }
                if (!names.isEmpty()) throw new IOException("The client package holds files it does not list: " + names.iterator().next());
                Files.write(stage.resolve(ClientPackage.DESCRIPTOR), raw);
                Files.write(stage.resolve(COMPLETE), (added.id + "\n").getBytes(StandardCharsets.US_ASCII));
                deleteTree(folder.resolve(added.id));
                Files.move(stage, folder.resolve(added.id), StandardCopyOption.ATOMIC_MOVE);
            } finally { deleteTree(stage); }
            return added;
        }
    }

    private static void copy(ZipFile archive, ZipEntry entry, Path target, ClientPackage.Pin pin, BooleanSupplier cancelled) throws IOException {
        MessageDigest digest = ClientPackage.sha256();
        long total = 0;
        try (InputStream input = archive.getInputStream(entry); OutputStream output = Files.newOutputStream(target)) {
            byte[] block = new byte[1 << 16];
            for (int count; (count = input.read(block)) != -1;) {
                if (cancelled != null && cancelled.getAsBoolean()) throw new java.io.InterruptedIOException("Stopped");
                total += count;
                if (total > pin.bytes) break;
                digest.update(block, 0, count); output.write(block, 0, count);
            }
        }
        if (total != pin.bytes || !ClientPackage.hex(digest.digest()).equals(pin.sha256)) throw new IOException("The client package's " + target.getFileName() + " differs from its descriptor");
    }

    /** True once the owner has allowed exactly this package. */
    public boolean allowed(ClientPackage chosen) { return regular(folder.resolve(chosen.id).resolve(ALLOWED)); }

    public void allow(ClientPackage chosen) throws IOException { Files.write(folder.resolve(chosen.id).resolve(ALLOWED), (chosen.id + "\n").getBytes(StandardCharsets.US_ASCII)); }

    public void remove(ClientPackage chosen) throws IOException { deleteTree(folder.resolve(chosen.id)); }

    // ---------------------------------------------------------------- a profile's choice

    /** The package the active profile plays with, or null for the client that comes with the app. An exception says why the chosen one cannot be used. */
    public static ClientPackage chosen(Path root) throws IOException {
        Path choice = root.resolve(CHOICE);
        if (!regular(choice)) return null;
        ClientPackageStore store = new ClientPackageStore(root);
        ClientPackage chosen = store.get(new String(Files.readAllBytes(choice), StandardCharsets.US_ASCII).trim());
        if (!store.allowed(chosen)) throw new IOException("Allow the client package " + chosen.id.substring(0, 12) + " first (Setup → step 2)");
        return chosen;
    }

    /** {@code chosen}: null for the client that comes with the app. */
    public static void choose(Path root, ClientPackage chosen) throws IOException {
        Path choice = root.resolve(CHOICE);
        if (chosen == null) { Files.deleteIfExists(choice); return; }
        if (!new ClientPackageStore(root).allowed(chosen)) throw new IOException("Allow this client package first");
        Files.createDirectories(choice.getParent());
        Path temporary = choice.resolveSibling(choice.getFileName() + ".new");
        Files.write(temporary, (chosen.id + "\n").getBytes(StandardCharsets.US_ASCII));
        Files.move(temporary, choice, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String prefix(ZipFile archive) {
        if (archive.getEntry(ClientPackage.DESCRIPTOR) != null) return "";
        List<? extends ZipEntry> entries = Collections.list(archive.entries());
        String first = entries.isEmpty() ? "" : entries.get(0).getName();
        int slash = first.indexOf('/');
        return slash > 0 && archive.getEntry(first.substring(0, slash + 1) + ClientPackage.DESCRIPTOR) != null ? first.substring(0, slash + 1) : "";
    }

    private static byte[] bounded(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] block = new byte[8192];
        for (int count; (count = input.read(block)) != -1;) {
            if (output.size() + count > ClientPackage.MAX_DESCRIPTOR) throw new IOException("The client package's descriptor is too large");
            output.write(block, 0, count);
        }
        return output.toByteArray();
    }

    private static boolean regular(Path path) { return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS); }

    private static void deleteTree(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(path)) { for (Path entry : entries) deleteTree(entry); }
        }
        Files.deleteIfExists(path);
    }
}
