package io.github.russianranger.esteria.core.diagnostics;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Exports only explicitly supplied logs and public version/status facts, never database or config files. */
public final class SupportBundle {
    private SupportBundle() { }
    public static final int MAX_LOG_BYTES = 64 * 1024;
    /** The client's own interface, extension and graphics logs (Logs/GlueXML.log and so on), tails only;
     * UILoad.log is the Esteria client's interface load trace, WowClient_stall.log its stall watch reports. */
    public static final List<String> CLIENT_LOGS = List.of("GlueXML.log", "FrameXML.log", "Extensions.log", "gx.log", "RetailAssets.log",
            "UILoad.log", "WowClient_stall.log");
    public static final int MAX_LOG_FILES = 5 + 7 + SupportLogSelection.MAX_NAMES;
    public static final int MAX_FACTS = 256;
    public static final int MAX_METADATA_BYTES = 256 * 1024;
    public static String redact(String value) {
        return value.replaceAll("(?im)(\\bSQL(?:\\(p\\))?:[ \\t]*)[^\\r\\n]*\\b(?:account|password|session_?key|salt|verifier)\\b[^\\r\\n]*", "$1[redacted]")
                .replaceAll("(?im)(\\b(?:account|user)[ \\t]+)'[^'\\r\\n]*'", "$1'[redacted]'")
                .replaceAll("(?im)(\\b(?:account|user)[ \\t]+)[^ \\t\\r\\n]+(?=[ \\t]+(?:is using|tried to login|got banned|failed to authenticate))", "$1[redacted]")
                .replaceAll("(?im)(\\bClient[ \\t]+)'[^'\\r\\n]*'(?=[ \\t]+authenticated successfully)", "$1'[redacted]'")
                .replaceAll("(?im)([A-Za-z]*DatabaseInfo)([\"']?\\s*[=:]\\s*)([^\\r\\n]+)", "$1$2[redacted]")
                .replaceAll("(?im)(password|passwd|pwd|token|secret|authorization|cookie|account(?:name)?|username|session_?key|salt(?:hex)?|verifier(?:hex)?)([\"']?\\s*[=:]\\s*)([^\\r\\n]+)", "$1$2[redacted]")
                .replaceAll("(?i)(mysql|mariadb)://[^\\s@]+@", "$1://[redacted]@")
                .replaceAll("(?i)Bearer\\s+[A-Za-z0-9._~+/-]+=*", "Bearer [redacted]");
    }
    /** The service combines fixed launcher logs with individually validated owned roles.
     * Keep recent observations before static manifest/submodule inventory when the metadata budget fills. */
    public static void writeSession(OutputStream destination, Map<String,String> facts, Map<String,Path> logs) throws IOException {
        writeSession(destination,facts,logs,text->text);
    }
    /** {@code owners}: takes the owner's own words, profile names, out of the facts and the launcher's log, older lines too. */
    public static void writeSession(OutputStream destination, Map<String,String> given, Map<String,Path> logs, java.util.function.UnaryOperator<String> owners) throws IOException {
        Map<String,String> facts = new java.util.LinkedHashMap<>(given);
        facts.replaceAll((key,value) -> value == null ? "" : owners.apply(value));
        Map<String,String> selected = new java.util.LinkedHashMap<>();
        int bytes = 256; // Header and omitted-field count.
        for (boolean inventory : new boolean[]{false,true}) {
            for (Map.Entry<String,String> fact : facts.entrySet()) {
                String key = fact.getKey();
                boolean staticDetail = key.startsWith("runtime.manifest.") || key.contains(".submodule");
                if (staticDetail != inventory) continue;
                if (!key.matches("[a-zA-Z0-9._-]{1,64}")) throw new IOException("Invalid diagnostic field");
                String raw = fact.getValue() == null ? "" : fact.getValue();
                String value = raw.substring(0, Math.min(raw.length(),8192));
                String row = key + "=" + value + "\n";
                int size = Math.max(row.getBytes(StandardCharsets.UTF_8).length, redact(row).getBytes(StandardCharsets.UTF_8).length);
                if (selected.size() >= MAX_FACTS-1 || bytes+size > MAX_METADATA_BYTES) continue;
                selected.put(key,value);
                bytes += size;
            }
        }
        int omitted = facts.size()-selected.size();
        selected.put("support.omittedFacts",Integer.toString(omitted));
        write(destination,selected,logs,owners);
    }
    public static void write(OutputStream destination, Map<String, String> facts, Map<String, Path> logs) throws IOException {
        write(destination, facts, logs, text -> text);
    }
    private static void write(OutputStream destination, Map<String, String> facts, Map<String, Path> logs, java.util.function.UnaryOperator<String> owners) throws IOException {
        if (facts.size() > MAX_FACTS || logs.size() > MAX_LOG_FILES) throw new IOException("Support bundle entry limit exceeded");
        // All packaged providers, source pins and Android observations exceed 64
        // fields. Bound both their count and total UTF-8 size before opening ZIP.
        StringBuilder metadata = new StringBuilder("Esteria support bundle v1\nNo database or game data is included.\n");
        for (Map.Entry<String, String> fact : facts.entrySet()) {
            if (!fact.getKey().matches("[a-zA-Z0-9._-]{1,64}")) throw new IOException("Invalid diagnostic field");
            String value = fact.getValue() == null ? "" : fact.getValue();
            metadata.append(fact.getKey()).append('=').append(value.substring(0, Math.min(8192, value.length()))).append('\n');
            if (metadata.length() > MAX_METADATA_BYTES) throw new IOException("Support metadata size limit exceeded");
        }
        byte[] publicMetadata = redact(metadata.toString()).getBytes(StandardCharsets.UTF_8);
        if (publicMetadata.length > MAX_METADATA_BYTES) throw new IOException("Support metadata size limit exceeded");
        for (String name : logs.keySet())
            if (!name.matches("[a-zA-Z0-9._-]{1,80}\\.log")) throw new IOException("Invalid diagnostic log name");
        try (ZipOutputStream zip = new ZipOutputStream(destination, StandardCharsets.UTF_8)) {
            zip.putNextEntry(new ZipEntry("status.txt")); zip.write(publicMetadata); zip.closeEntry();
            for (Map.Entry<String, Path> log : logs.entrySet()) {
                Path path = log.getValue();
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                byte[] tail;
                boolean partialLine = false;
                // Reject a last-component link at open time as well as during
                // selection. Never follow a replaced log to another file.
                try (SeekableByteChannel input = Files.newByteChannel(path,Set.of(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS))) {
                    long size = input.size();
                    int count = (int) Math.min(size, MAX_LOG_BYTES);
                    long start = size - count;
                    if (start > 0) {ByteBuffer previous=ByteBuffer.allocate(1);input.position(start-1);
                        partialLine=input.read(previous)!=1||previous.array()[0]!='\n';}
                    ByteBuffer buffer=ByteBuffer.allocate(count);input.position(start);
                    while(buffer.hasRemaining()){int read=input.read(buffer);if(read<0)break;if(read==0)throw new IOException("Log read made no progress");}
                    tail=java.util.Arrays.copyOf(buffer.array(),buffer.position());
                }
                int begin = 0;
                // The missing beginning may contain the credential key. Never export an
                // unclassifiable partial first line when taking a bounded log tail.
                if (partialLine) { while (begin < tail.length && tail[begin++] != '\n') { } }
                String text = redact(new String(tail, begin, tail.length - begin, StandardCharsets.UTF_8));
                entry(zip, "logs/" + log.getKey(), log.getKey().equals("launcher.log") ? owners.apply(text) : text);
            }
        }
    }
    private static void entry(ZipOutputStream zip, String path, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        int start = Math.max(0, bytes.length - MAX_LOG_BYTES);
        // Redaction (and replacement of malformed UTF-8) can expand an input tail.
        // Keep complete lines at the end, with the same byte ceiling on the archive.
        if (start > 0 && bytes[start - 1] != '\n')
            while (start < bytes.length && bytes[start++] != '\n') { }
        zip.putNextEntry(new ZipEntry(path));
        zip.write(bytes, start, bytes.length - start);
        zip.closeEntry();
    }
}
