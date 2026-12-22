package io.github.russianranger.esteria.runtime;

import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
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
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The active profile's backups of accounts and characters, as the guest helper makes them
 * (runtime/server_backup.py): one folder each with backup.json, the compressed dumps and the app's own
 * account record. This class lists them for the preview, deletes one, and moves one out of and into the
 * app as a single ZIP. It never reads a dump and never touches the database; restoring is
 * {@link EsteriaServer#restore}.
 */
public final class CharacterBackups {
    static final String FOLDER = "state/backups", SCOPE = "azerrothmulti-character-backup";
    private static final int MAX_MANIFEST = 1 << 20;
    private static final long MAX_FILE = 8L << 30;
    private static final Set<String> DATABASES = new HashSet<>(Arrays.asList("acore_auth", "acore_characters", "acore_playerbots"));

    /** One character as the preview shows it. */
    public static final class Person {
        public final String name;
        public final int race, characterClass, level;
        public final long playedSeconds, money;
        public final boolean mine;
        Person(JSONObject row) throws JSONException {
            name = row.getString("name"); race = row.getInt("race"); characterClass = row.getInt("class"); level = row.getInt("level");
            playedSeconds = row.optLong("playedSeconds"); money = row.optLong("money"); mine = row.optBoolean("mine");
        }
    }

    /** One backup's manifest. */
    public static final class Backup {
        public final String id, reason, recipe, serverRevision;
        public final long createdAtMillis, bytes;
        public final int characterCount, accountCount;
        public final List<Person> characters;
        /** File name to {bytes, sha256}. */
        final Map<String, Object[]> files = new TreeMap<>();
        Backup(String id, JSONObject manifest) throws IOException, JSONException {
            this.id = id;
            if (manifest.getInt("formatVersion") != 1 || !SCOPE.equals(manifest.getString("scope"))) throw new IOException("This is not a backup this version reads");
            reason = manifest.getString("reason"); recipe = manifest.getString("recipe"); serverRevision = manifest.getString("serverRevision");
            if (!serverRevision.matches("[0-9a-f]{40}") || !reason.matches("[a-z-]{1,24}") || !recipe.matches("|[a-z0-9][a-z0-9.-]{1,39}"))
                throw new IOException("This is not a backup this version reads");
            createdAtMillis = manifest.getLong("createdAt") * 1000;
            characterCount = manifest.getInt("characterCount"); accountCount = manifest.getInt("accountCount");
            long total = 0;
            JSONObject databases = manifest.getJSONObject("databases");
            for (Iterator<String> names = databases.keys(); names.hasNext();) {
                String name = names.next();
                if (!DATABASES.contains(name)) throw new IOException("The backup holds an unknown database");
                total += pin(databases.getJSONObject(name), name + ".sql.gz");
            }
            if (!databases.has("acore_auth") || !databases.has("acore_characters")) throw new IOException("The backup is incomplete");
            if (!manifest.isNull("account")) total += pin(manifest.getJSONObject("account"), "account.json");
            bytes = total;
            JSONArray rows = manifest.getJSONArray("characters");
            List<Person> people = new ArrayList<>();
            for (int i = 0; i < Math.min(rows.length(), 60); i++) people.add(new Person(rows.getJSONObject(i)));
            characters = Collections.unmodifiableList(people);
        }
        private long pin(JSONObject row, String name) throws IOException, JSONException {
            long bytes = row.getLong("bytes");
            String sha256 = row.getString("sha256");
            if (!name.equals(row.getString("file")) || bytes < 1 || bytes > MAX_FILE || !sha256.matches("[0-9a-f]{64}")) throw new IOException("The backup's file list is invalid");
            files.put(name, new Object[]{bytes, sha256});
            return bytes;
        }
        /** Made by the app before a server update or a restore (the oldest of these are removed as new ones come). */
        public boolean automatic() { return reason.startsWith("before-"); }
    }

    private final Path folder;

    public CharacterBackups(Path root) { folder = root.resolve("state/server-work").resolve(FOLDER); }

    /** Every backup of the active profile, newest first; one that no longer reads is left out and stays on disk. */
    public List<Backup> list() throws IOException {
        List<Backup> backups = new ArrayList<>();
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return backups;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            for (Path entry : entries) {
                if (!valid(entry.getFileName().toString()) || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) continue;
                try { backups.add(read(entry)); } catch (IOException unreadable) { /* listed only when it can be restored */ }
            }
        }
        backups.sort((a, b) -> b.createdAtMillis != a.createdAtMillis ? Long.compare(b.createdAtMillis, a.createdAtMillis) : b.id.compareTo(a.id));
        return backups;
    }

    private static boolean valid(String id) { return id != null && id.matches("[0-9]{8}-[0-9]{6}-[0-9a-f]{8}"); }

    public Backup get(String id) throws IOException {
        if (!valid(id) || !Files.isDirectory(folder.resolve(id), LinkOption.NOFOLLOW_LINKS)) throw new IOException("This backup is no longer there");
        return read(folder.resolve(id));
    }

    private static Backup read(Path entry) throws IOException {
        Path manifest = entry.resolve("backup.json");
        if (!EsteriaProfileSetup.regular(manifest) || Files.size(manifest) > MAX_MANIFEST) throw new IOException("The backup has no readable manifest");
        try { return new Backup(entry.getFileName().toString(), new JSONObject(new String(Files.readAllBytes(manifest), StandardCharsets.UTF_8))); }
        catch (JSONException error) { throw new IOException("The backup has no readable manifest", error); }
    }

    public void delete(String id) throws IOException {
        get(id);
        io.github.russianranger.esteria.serverbuild.ServerBuild.deleteTree(folder.resolve(id));
    }

    /** One backup as a ZIP: its manifest first, then its files as they are (already compressed). */
    public void export(String id, OutputStream output, RuntimeWork.Cancellation cancelled) throws IOException {
        Backup backup = get(id);
        ZipOutputStream zip = new ZipOutputStream(output);
        zip.setLevel(0);
        List<String> names = new ArrayList<>(Collections.singletonList("backup.json"));
        names.addAll(backup.files.keySet());
        byte[] block = new byte[1 << 16];
        for (String name : names) {
            Path file = folder.resolve(id).resolve(name);
            if (!EsteriaProfileSetup.regular(file)) throw new IOException("The backup is incomplete: " + name);
            zip.putNextEntry(new ZipEntry("azerrothmulti-backup/" + name));
            try (InputStream input = Files.newInputStream(file)) {
                for (int count; (count = input.read(block)) != -1;) {
                    if (cancelled != null && cancelled.isCancelled()) throw new RuntimeWork.CancelledException();
                    zip.write(block, 0, count);
                }
            }
            zip.closeEntry();
        }
        zip.finish();
        zip.flush();
    }

    /** Adds an exported backup: every file must be the one its manifest names, for this profile's server recipe. */
    public Backup add(InputStream input, String recipe, RuntimeWork.Cancellation cancelled) throws IOException {
        Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path staging = folder.resolve(".import-" + UUID.randomUUID());
        Files.createDirectory(staging, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            Set<String> allowed = new HashSet<>(Arrays.asList("backup.json", "account.json", "acore_auth.sql.gz", "acore_characters.sql.gz", "acore_playerbots.sql.gz"));
            Map<String, Object[]> found = new TreeMap<>();
            ZipInputStream zip = new ZipInputStream(input);
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                if (entry.isDirectory()) continue;
                String name = entry.getName().substring(entry.getName().lastIndexOf('/') + 1);
                if (!allowed.contains(name) || found.containsKey(name)) throw new IOException("This file is not an exported backup");
                found.put(name, store(zip, staging.resolve(name), name.equals("backup.json") ? MAX_MANIFEST : MAX_FILE, cancelled));
            }
            if (!found.containsKey("backup.json")) throw new IOException("This file is not an exported backup");
            JSONObject manifest;
            try { manifest = new JSONObject(new String(Files.readAllBytes(staging.resolve("backup.json")), StandardCharsets.UTF_8)); }
            catch (JSONException error) { throw new IOException("This file is not an exported backup", error); }
            Backup backup;
            String id = String.format(Locale.ROOT, "%1$tY%1$tm%1$td-%1$tH%1$tM%1$tS-%2$s", java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")),
                UUID.randomUUID().toString().substring(0, 8));
            try { backup = new Backup(id, manifest); } catch (JSONException error) { throw new IOException("This file is not an exported backup", error); }
            if (!backup.recipe.isEmpty() && !backup.recipe.equals(recipe)) throw new IOException("This backup belongs to another server (" + backup.recipe + ")");
            found.remove("backup.json");
            if (!found.keySet().equals(backup.files.keySet())) throw new IOException("The backup is incomplete");
            for (Map.Entry<String, Object[]> file : backup.files.entrySet())
                if (!Arrays.equals(file.getValue(), found.get(file.getKey()))) throw new IOException("The backup is damaged: " + file.getKey());
            // It is the owner's copy now, never one the app removes by itself.
            try { manifest.put("reason", "imported").put("id", id); } catch (JSONException impossible) { throw new IOException(impossible); }
            Files.write(staging.resolve("backup.json"), manifest.toString().getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(staging.resolve("backup.json"), PosixFilePermissions.fromString("rw-------"));
            Files.move(staging, folder.resolve(id), StandardCopyOption.ATOMIC_MOVE);
            return get(id);
        } catch (IOException | RuntimeException failed) {
            io.github.russianranger.esteria.serverbuild.ServerBuild.deleteTree(staging);
            throw failed;
        }
    }

    private static Object[] store(InputStream input, Path target, long maximum, RuntimeWork.Cancellation cancelled) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new IOException(impossible); }
        long bytes = 0;
        byte[] block = new byte[1 << 16];
        try (OutputStream output = Files.newOutputStream(target)) {
            for (int count; (count = input.read(block)) != -1;) {
                if (cancelled != null && cancelled.isCancelled()) throw new RuntimeWork.CancelledException();
                bytes += count;
                if (bytes > maximum) throw new IOException("The backup file is too large");
                digest.update(block, 0, count);
                output.write(block, 0, count);
            }
        }
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
        StringBuilder text = new StringBuilder(64);
        for (byte value : digest.digest()) text.append(String.format(Locale.ROOT, "%02x", value & 255));
        return new Object[]{bytes, text.toString()};
    }
}
