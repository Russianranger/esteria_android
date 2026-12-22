package io.github.russianranger.esteria.core.source;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * What the start of a stored source says about it: when it was committed (git gives every member of an
 * archive its commit's time) and the folder everything is in, which GitHub names after the repository.
 */
public final class SourceHead {
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xx", Locale.ROOT).withZone(ZoneOffset.UTC);

    /** "2026-12-17 13:11:23 +0000", as build kits write it, or "" when the archive does not say. */
    public final String date;
    /** The archive's top folder, or "". */
    public final String folder;

    private SourceHead(long seconds, String name) {
        date = seconds > 0 ? FORMAT.format(Instant.ofEpochSecond(seconds)) : "";
        int slash = name.indexOf('/');
        folder = slash > 0 ? name.substring(0, slash) : "";
    }

    public static SourceHead read(Path archive) {
        try (InputStream input = new BufferedInputStream(Files.newInputStream(archive), 1 << 16)) {
            input.mark(8);
            int first = input.read(), second = input.read();
            input.reset();
            if (first == 'P' && second == 'K') {
                try (ZipInputStream zip = new ZipInputStream(input)) {
                    ZipEntry entry = zip.getNextEntry();
                    if (entry != null) return new SourceHead(entry.getLastModifiedTime() == null ? -1 : entry.getLastModifiedTime().toMillis() / 1000, entry.getName());
                }
            } else if (first == 0x1f && second == 0x8b) {
                try (GZIPInputStream tar = new GZIPInputStream(input)) {
                    // git's archives start with a header of their own (the commit), whose size is in its header.
                    for (int skipped = 0; skipped < 4; skipped++) {
                        byte[] header = block(tar);
                        if (header == null) break;
                        char type = (char) header[156];
                        if (type != 'g' && type != 'x') return new SourceHead(octal(header, 136, 11), text(header, 0, 100));
                        for (long blocks = (octal(header, 124, 11) + 511) / 512; blocks > 0; blocks--) if (block(tar) == null) break;
                    }
                }
            }
        } catch (IOException | RuntimeException unreadable) { /* It says nothing. */ }
        return new SourceHead(-1, "");
    }

    /** True when the folder is one GitHub's archive of this repository (owner/name or its address) would have. */
    public boolean isOf(String repository) {
        String name = repository.substring(repository.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return !name.isEmpty() && folder.toLowerCase(Locale.ROOT).startsWith(name + "-");
    }

    private static byte[] block(InputStream input) throws IOException {
        byte[] block = new byte[512];
        int read = 0;
        for (int count; read < block.length && (count = input.read(block, read, block.length - read)) > 0;) read += count;
        return read == block.length ? block : null;
    }

    private static long octal(byte[] block, int offset, int length) { return Long.parseLong(text(block, offset, length).trim(), 8); }

    private static String text(byte[] block, int offset, int length) {
        int end = offset;
        while (end < offset + length && block[end] != 0) end++;
        return new String(block, offset, end - offset, StandardCharsets.UTF_8);
    }
}
