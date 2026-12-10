package io.github.russianranger.esteria.core.source;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Which server family a source archive holds, from its member names alone (nothing is unpacked or
 * run), and the commit GitHub writes into its archives: the ZIP comment, or the pax global header's
 * {@code comment} record of a tar.gz. A single top folder (GitHub's {@code repo-commit/}) is ignored.
 *
 * <ul>
 * <li>{@code azerothcore}: {@code acore.json}, or the worldserver app with {@code data/sql/base}.</li>
 * <li>{@code trinitycore}: {@code src/server/worldserver} with {@code sql/base/auth_database.sql}.</li>
 * <li>{@code cmangos}: {@code src/mangosd} with {@code src/game}.</li>
 * </ul>
 */
public final class SourceFamily {
    public static final List<String> FAMILIES = Collections.unmodifiableList(Arrays.asList("azerothcore", "trinitycore", "cmangos"));
    private static final int MAX_MEMBERS = 400_000, MAX_NAME = 4096, MAX_PAX = 1 << 20;

    /** What an archive holds: the family (null when not recognised), its commit (null when not recorded) and member count. */
    public static final class Result {
        public final String family, commit, topFolder;
        public final int members;
        Result(String family, String commit, String topFolder, int members) {
            this.family = family; this.commit = commit; this.topFolder = topFolder; this.members = members;
        }
        public String label() {
            if (family == null) return "not a server this app recognises";
            switch (family) {
                case "azerothcore": return "AzerothCore";
                case "trinitycore": return "TrinityCore";
                default: return "CMaNGOS";
            }
        }
    }

    private SourceFamily() { }

    /** Reads a ZIP or a gzip-compressed tar. */
    public static Result detect(Path archive) throws IOException {
        if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Not a file: " + archive.getFileName());
        byte[] magic = new byte[4];
        try (InputStream input = Files.newInputStream(archive)) {
            int read = readUpTo(input, magic);
            if (read < 2) throw new IOException("The source archive is too short");
        }
        if (magic[0] == 'P' && magic[1] == 'K') return zip(archive);
        if ((magic[0] & 0xff) == 0x1f && (magic[1] & 0xff) == 0x8b) {
            try (InputStream input = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive), 1 << 16), 1 << 16)) {
                return tar(input);
            }
        }
        throw new IOException("Choose a ZIP or a .tar.gz source archive");
    }

    private static Result zip(Path archive) throws IOException {
        Names names = new Names();
        String comment;
        try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8)) {
            comment = zip.getComment();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) names.add(entries.nextElement().getName());
        }
        return names.result(commit(comment));
    }

    /** ustar with GNU long names and pax path/comment records. */
    static Result tar(InputStream input) throws IOException {
        Names names = new Names();
        byte[] header = new byte[512];
        String longName = null, paxPath = null, globalCommit = null;
        while (true) {
            if (!full(input, header)) break;
            boolean zero = true;
            for (byte b : header) if (b != 0) { zero = false; break; }
            if (zero) break;
            String name = text(header, 0, 100);
            String prefix = text(header, 345, 155);
            if (!prefix.isEmpty() && "ustar".equals(text(header, 257, 5).trim())) name = prefix + "/" + name;
            long size = octal(header, 124, 12);
            char type = (char) header[156];
            if (type == 'g' || type == 'x') {
                if (size > MAX_PAX) throw new IOException("A tar extended header is too large");
                byte[] records = new byte[(int) size];
                if (!full(input, records)) throw new EOFException("The tar archive ends inside a header");
                skip(input, pad(size) - size);
                String path = pax(records, "path"), comment = pax(records, "comment");
                if (type == 'x') paxPath = path;
                else if (comment != null) globalCommit = commit(comment.trim());
                continue;
            }
            if (type == 'L') {
                if (size > MAX_NAME) throw new IOException("A tar long name is too long");
                byte[] bytes = new byte[(int) size];
                if (!full(input, bytes)) throw new EOFException("The tar archive ends inside a long name");
                skip(input, pad(size) - size);
                longName = text(bytes, 0, bytes.length);
                continue;
            }
            if (longName != null) name = longName;
            if (paxPath != null) name = paxPath;
            longName = null; paxPath = null;
            names.add(name);
            skip(input, pad(size));
        }
        return names.result(globalCommit);
    }

    /** Member names, a common top folder, and the family markers seen. */
    private static final class Names {
        private int count;
        private String top;
        private boolean single = true;
        private final java.util.List<String> all = new java.util.ArrayList<>();

        void add(String raw) throws IOException {
            if (++count > MAX_MEMBERS) throw new IOException("The archive has more than " + MAX_MEMBERS + " members");
            String name = raw.replace('\\', '/');
            while (name.startsWith("./")) name = name.substring(2);
            if (name.isEmpty() || name.length() > MAX_NAME) return;
            all.add(name);
            int slash = name.indexOf('/');
            String first = slash < 0 ? name : name.substring(0, slash);
            if (slash < 0 && !name.endsWith("/")) { if (!name.equals("pax_global_header")) single = false; }
            else if (top == null) top = first;
            else if (!top.equals(first)) single = false;
        }

        /**
         * The family with the names as they are, or else below the single top folder (GitHub's
         * repo-commit/); an archive whose only top folder is part of the layout (src/) stays as it is.
         */
        Result result(String commit) {
            String family = family("");
            if (family != null) return new Result(family, commit, null, count);
            String prefix = single && top != null ? top + "/" : null;
            String below = prefix == null ? null : family(prefix);
            return new Result(below, commit, prefix == null ? null : top, count);
        }

        private String family(String prefix) {
            boolean acore = false, acoreApp = false, acoreSql = false, tcWorld = false, tcAuth = false, mangosd = false, mangosGame = false;
            for (String name : all) {
                if (!name.startsWith(prefix)) continue;
                String path = name.substring(prefix.length());
                acore |= path.equals("acore.json");
                acoreApp |= path.startsWith("src/server/apps/worldserver/");
                acoreSql |= path.startsWith("data/sql/base/");
                tcWorld |= path.startsWith("src/server/worldserver/");
                tcAuth |= path.equals("sql/base/auth_database.sql");
                mangosd |= path.startsWith("src/mangosd/");
                mangosGame |= path.startsWith("src/game/");
            }
            return acore || (acoreApp && acoreSql) ? "azerothcore" : tcWorld && tcAuth ? "trinitycore"
                : mangosd && mangosGame ? "cmangos" : null;
        }
    }

    private static String commit(String comment) {
        if (comment == null) return null;
        String value = comment.trim();
        return value.matches("[0-9a-f]{40}") ? value : null;
    }

    /** The value of a pax record ("LEN key=value\n"), or null. */
    private static String pax(byte[] records, String key) {
        String text = new String(records, StandardCharsets.UTF_8);
        int at = 0;
        while (at < text.length()) {
            int space = text.indexOf(' ', at);
            if (space < 0) return null;
            int length;
            try { length = Integer.parseInt(text.substring(at, space)); } catch (NumberFormatException invalid) { return null; }
            if (length <= 0 || at + length > text.length()) return null;
            String record = text.substring(space + 1, at + length);
            if (record.endsWith("\n")) record = record.substring(0, record.length() - 1);
            int equals = record.indexOf('=');
            if (equals > 0 && record.substring(0, equals).equals(key)) return record.substring(equals + 1);
            at += length;
        }
        return null;
    }

    private static long pad(long size) { return (size + 511) / 512 * 512; }

    /** Reads until the buffer is full or the stream ends (InputStream.readNBytes is Android 13+). */
    private static int readUpTo(InputStream input, byte[] buffer) throws IOException {
        int total = 0;
        while (total < buffer.length) {
            int read = input.read(buffer, total, buffer.length - total);
            if (read < 0) break;
            total += read;
        }
        return total;
    }

    private static boolean full(InputStream input, byte[] buffer) throws IOException {
        int read = readUpTo(input, buffer);
        if (read == 0) return false;
        if (read < buffer.length) throw new EOFException("The tar archive is cut short");
        return true;
    }

    private static void skip(InputStream input, long count) throws IOException {
        long left = count;
        byte[] buffer = new byte[8192];
        while (left > 0) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, left));
            if (read < 0) throw new EOFException("The tar archive is cut short");
            left -= read;
        }
    }

    private static String text(byte[] bytes, int offset, int length) {
        int end = offset;
        while (end < offset + length && end < bytes.length && bytes[end] != 0) end++;
        return new String(bytes, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static long octal(byte[] bytes, int offset, int length) throws IOException {
        if ((bytes[offset] & 0x80) != 0) throw new IOException("Base-256 tar sizes are not supported");
        String value = text(bytes, offset, length).trim();
        if (value.isEmpty()) return 0;
        try {
            long size = Long.parseLong(value, 8);
            if (size < 0 || size > SourceVault.MAX_OBJECT_BYTES) throw new IOException("Invalid tar member size");
            return size;
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid tar member size");
        }
    }
}
