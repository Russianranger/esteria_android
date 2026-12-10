package io.github.russianranger.esteria.core.source;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Host checks for the source vault and family detection: objects are stored once by SHA-256 and
 * never change, an expected hash is enforced, the same bytes only add an origin, a GitHub archive
 * whose embedded commit differs is refused before anything is placed, the index survives a
 * reload, and archives shaped like GitHub's (a top folder, the commit in the ZIP comment or the
 * pax global header, GNU and pax long names) are classified by family. Temporary folders only.
 */
public final class SourceVaultTests {
    private static final String COMMIT = "ccb64f091a3e0123456789abcdef0123456789ab";
    private static final String OTHER = "0123456789abcdef0123456789abcdef01234567";

    public static void main(String[] args) throws Exception {
        familiesAreRecognised();
        vaultStoresOnceAndChecks();
        System.out.println("SourceVaultTests passed");
    }

    private static void familiesAreRecognised() throws Exception {
        Path folder = Files.createTempDirectory("source-family").toRealPath();
        Path acore = folder.resolve("acore.zip");
        Files.write(acore, zip("azerothcore-wotlk-" + COMMIT + "/", COMMIT, "acore.json", "src/server/apps/worldserver/Main.cpp"));
        SourceFamily.Result found = SourceFamily.detect(acore);
        check("azerothcore".equals(found.family) && COMMIT.equals(found.commit) && ("azerothcore-wotlk-" + COMMIT).equals(found.topFolder),
            "a GitHub ZIP of AzerothCore with its commit");
        Path trinity = folder.resolve("tc.tar.gz");
        Files.write(trinity, tarGz(COMMIT, "TrinityCore-" + COMMIT.substring(0, 7) + "/", "src/server/worldserver/Main.cpp",
            "sql/base/auth_database.sql", "README.md"));
        found = SourceFamily.detect(trinity);
        check("trinitycore".equals(found.family) && COMMIT.equals(found.commit), "a GitHub tar.gz of TrinityCore with its pax commit");
        Path mangos = folder.resolve("mangos.zip");
        Files.write(mangos, zip("", null, "src/mangosd/Main.cpp", "src/game/World.cpp"));
        found = SourceFamily.detect(mangos);
        check("cmangos".equals(found.family) && found.commit == null && found.topFolder == null, "CMaNGOS without a top folder or commit");
        Path other = folder.resolve("other.zip");
        Files.write(other, zip("thing/", "not a commit", "src/server/worldserver/Main.cpp"));
        found = SourceFamily.detect(other);
        check(found.family == null && found.commit == null, "half the markers are not a family");
        // A name longer than the 100-byte ustar field arrives as a GNU long name.
        String deep = "x".repeat(60) + "/" + "y".repeat(60) + "/acore.json";
        Path longName = folder.resolve("long.tar.gz");
        Files.write(longName, tarGz(null, "", deep));
        check(SourceFamily.detect(longName).members == 1, "a GNU long name is one member");
        Path plain = folder.resolve("plain.txt");
        Files.write(plain, "hello".getBytes(StandardCharsets.UTF_8));
        expectFailure(() -> SourceFamily.detect(plain), "ZIP or a .tar.gz");
    }

    private static void vaultStoresOnceAndChecks() throws Exception {
        Path folder = Files.createTempDirectory("source-vault").toRealPath().resolve("vault");
        SourceVault vault = new SourceVault(folder);
        byte[] archive = zip("azerothcore-wotlk-" + COMMIT + "/", COMMIT, "acore.json");
        SourceVault.Entry entry = vault.add(new ByteArrayInputStream(archive), 1 << 20, null,
            SourceVault.Origin.github("https://github.com/azerothcore/azerothcore-wotlk", COMMIT, ""), SourceFamily::detect, () -> false);
        check(entry.bytes == archive.length && entry.family.equals("azerothcore") && entry.commit.equals(COMMIT), "stored and classified");
        check(vault.verify(entry.sha256), "the object has its name's bytes");
        check(!Files.isWritable(vault.object(entry.sha256)) || isRoot(), "objects are read-only");
        SourceVault.Entry again = vault.add(new ByteArrayInputStream(archive), 1 << 20, entry.sha256,
            SourceVault.Origin.imported("/storage/emulated/0/Download/azerothcore.zip"), SourceFamily::detect, () -> false);
        check(again.sha256.equals(entry.sha256) && again.origins.size() == 2 && again.origins.get(1).fileName.equals("azerothcore.zip"),
            "the same bytes add an origin, and only the file's name is kept");
        check(vault.entries().size() == 1, "stored once");
        expectFailure(() -> vault.add(new ByteArrayInputStream(archive), 1 << 20, null,
            SourceVault.Origin.github("https://github.com/azerothcore/azerothcore-wotlk", OTHER, ""), SourceFamily::detect, () -> false),
            "not the requested");
        byte[] other = zip("x-" + OTHER + "/", OTHER, "acore.json");
        expectFailure(() -> vault.add(new ByteArrayInputStream(other), 1 << 20, null,
            SourceVault.Origin.github("https://github.com/azerothcore/azerothcore-wotlk", COMMIT, ""), SourceFamily::detect, () -> false),
            "The archive says commit");
        expectFailure(() -> vault.add(new ByteArrayInputStream(other), 1 << 20, entry.sha256,
            SourceVault.Origin.imported("x.zip"), null, () -> false), "not the expected");
        expectFailure(() -> vault.add(new ByteArrayInputStream(other), 10, null, SourceVault.Origin.imported("x.zip"), null, () -> false),
            "larger than");
        expectFailure(() -> vault.add(new ByteArrayInputStream(other), 1 << 20, null, SourceVault.Origin.imported("x.zip"), null, () -> true),
            "cancelled");
        check(vault.entries().size() == 1 && vault.cleanIncoming() == 0, "refused adds leave nothing behind");
        expectFailure(() -> SourceVault.Origin.github("https://github.com/a/b", "main", ""), "exact 40-character commit");
        expectFailure(() -> SourceVault.Origin.github("http://example.com/a/b", COMMIT, ""), "HTTPS GitHub");
        expectFailure(() -> SourceVault.Origin.download("http://www.lua.org/ftp/lua-5.2.4.tar.gz"), "HTTPS URL");
        SourceVault.Entry download = vault.add(new ByteArrayInputStream("lua".getBytes(StandardCharsets.UTF_8)), 1 << 20, null,
            SourceVault.Origin.download("https://www.lua.org/ftp/lua-5.2.4.tar.gz"), null, () -> false);
        SourceVault reloaded = new SourceVault(folder);
        check(reloaded.entries().size() == 2 && reloaded.get(download.sha256).origins.get(0).url.endsWith("lua-5.2.4.tar.gz")
            && reloaded.get(entry.sha256).origins.size() == 2, "the index survives a reload");
        // An object left by an interrupted add (placed, not indexed) is kept only if it has its name's bytes.
        Path stray = folder.resolve("objects").resolve(SourceVault.hashFile(writeTemp(other)));
        Files.write(stray, other);
        check(vault.add(new ByteArrayInputStream(other), 1 << 20, null, SourceVault.Origin.imported("y.zip"), null, () -> false).bytes
            == other.length, "an unindexed object with the right bytes is adopted");
    }

    // Archives shaped like GitHub's.

    private static byte[] zip(String top, String comment, String... names) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            if (comment != null) zip.setComment(comment);
            if (!top.isEmpty()) { zip.putNextEntry(new ZipEntry(top)); zip.closeEntry(); }
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(top + name));
                zip.write(("content of " + name).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** git archive's layout: a pax global header with the commit, then ustar members (GNU long names when needed). */
    private static byte[] tarGz(String commit, String top, String... names) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        if (commit != null) {
            byte[] pax = fix("comment=" + commit + "\n");
            raw.write(header("pax_global_header", pax.length, 'g'));
            raw.write(padded(pax));
        }
        if (!top.isEmpty()) raw.write(header(top, 0, '5'));
        for (String name : names) {
            String full = top + name;
            byte[] content = ("content of " + name).getBytes(StandardCharsets.UTF_8);
            if (full.length() > 99) {
                byte[] longName = (full + "\0").getBytes(StandardCharsets.UTF_8);
                raw.write(header("././@LongLink", longName.length, 'L'));
                raw.write(padded(longName));
                full = full.substring(0, 99);
            }
            raw.write(header(full, content.length, '0'));
            raw.write(padded(content));
        }
        raw.write(new byte[1024]);
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) { out.write(raw.toByteArray()); }
        return gz.toByteArray();
    }

    /** A pax record "LEN key=value\n" whose LEN counts itself. */
    private static byte[] fix(String record) {
        for (int digits = 1; digits < 5; digits++) {
            int length = digits + 1 + record.length();
            if (String.valueOf(length).length() == digits) return (length + " " + record).getBytes(StandardCharsets.UTF_8);
        }
        throw new IllegalStateException();
    }

    private static byte[] header(String name, long size, char type) {
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
        put(header, 100, String.format("%07o", 0644));
        put(header, 108, String.format("%07o", 0));
        put(header, 116, String.format("%07o", 0));
        put(header, 124, String.format("%011o", size));
        put(header, 136, String.format("%011o", 0));
        header[156] = (byte) type;
        put(header, 257, "ustar");
        put(header, 263, "00");
        for (int i = 148; i < 156; i++) header[i] = ' ';
        long sum = 0;
        for (byte b : header) sum += b & 0xff;
        put(header, 148, String.format("%06o", sum));
        header[154] = 0; header[155] = ' ';
        return header;
    }

    private static void put(byte[] target, int offset, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, target, offset, bytes.length);
    }

    private static byte[] padded(byte[] content) {
        byte[] out = new byte[(content.length + 511) / 512 * 512];
        System.arraycopy(content, 0, out, 0, content.length);
        return out;
    }

    private static Path writeTemp(byte[] bytes) throws IOException {
        Path file = Files.createTempFile("vault-bytes", ".bin");
        Files.write(file, bytes);
        return file;
    }

    private static boolean isRoot() { return "root".equals(System.getProperty("user.name")); }

    interface Action { void run() throws Exception; }

    private static void expectFailure(Action action, String text) throws Exception {
        try { action.run(); }
        catch (IOException expected) {
            check(expected.getMessage() != null && expected.getMessage().contains(text), "expected '" + text + "', got " + expected.getMessage());
            return;
        }
        throw new AssertionError("expected failure: " + text);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
