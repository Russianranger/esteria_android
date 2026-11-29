package io.github.russianranger.esteria.core.importer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A short, bounded description of a whole client's layout for the support log: what sits at the root,
 * how Data is organised (archive files, folder archives, locale folders, loose folders) and the facts
 * that decide whether the map extractors can read it. Names and sizes only; nothing here is a check.
 */
final class ClientLayoutSummary {
    static final int MAX_BYTES = 8192;
    /** The ordered extractor planner's bounds: entries under Data, and files inside folder archives. */
    private static final int EXTRACTOR_ENTRIES = 100_000, EXTRACTOR_FOLDER_FILES = 100_000;
    private ClientLayoutSummary() {}

    private static final class Group { long files, bytes; }

    /** {@code paths} relative to the client root; {@code unrecognised} maps archive paths to the reason. */
    static String describe(List<String> paths, List<Long> sizes, Map<String, String> unrecognised) {
        long totalBytes = 0;
        Map<String, Group> top = new TreeMap<>(), dataFolders = new TreeMap<>();
        Map<String, Long> rootFiles = new TreeMap<>(), dataArchives = new TreeMap<>();
        Set<String> dataDirectories = new HashSet<>();
        long dataFiles = 0, folderArchiveFiles = 0, unsafe = 0;
        List<String> unsafeExamples = new ArrayList<>();
        for (int i = 0; i < paths.size(); i++) {
            String path = paths.get(i); long size = sizes.get(i); totalBytes += size;
            int slash = path.indexOf('/');
            if (slash < 0) { rootFiles.put(path, size); continue; }
            add(top, path.substring(0, slash), size);
            if (!path.substring(0, slash).equalsIgnoreCase("Data")) continue;
            dataFiles++;
            for (int at = path.indexOf('/', slash + 1); at > 0; at = path.indexOf('/', at + 1)) dataDirectories.add(path.substring(0, at).toLowerCase(Locale.ROOT));
            String rest = path.substring(slash + 1);
            int next = rest.indexOf('/');
            if (next < 0) dataArchives.put(rest, size);
            else {
                String folder = rest.substring(0, next), inner = rest.substring(next + 1);
                add(dataFolders, folder, size);
                // Locale archives (patch-enUS-4.MPQ and the like) are listed with the Data files.
                if (inner.indexOf('/') < 0 && folder.matches("[a-zA-Z]{4}") && inner.toLowerCase(Locale.ROOT).endsWith(".mpq")) dataArchives.put(rest, size);
            }
            if (insideFolderArchive(path)) folderArchiveFiles++;
            if (!extractorName(path)) { unsafe++; if (unsafeExamples.size() < 5) unsafeExamples.add(path); }
        }
        StringBuilder out = new StringBuilder();
        out.append("client layout: ").append(paths.size()).append(" files, ").append(size(totalBytes)).append('\n');
        out.append("root files:");
        int shown = 0;
        for (Map.Entry<String, Long> file : rootFiles.entrySet()) {
            if (shown++ == 24) { out.append(" … ").append(rootFiles.size() - 24).append(" more"); break; }
            out.append(' ').append(file.getKey()).append(" (").append(size(file.getValue())).append(')');
        }
        out.append('\n').append("top-level folders:");
        appendGroups(out, top, 16, "/");
        out.append('\n').append("Data files and locale archives: ").append(dataArchives.size()).append('\n');
        shown = 0;
        for (Map.Entry<String, Long> archive : dataArchives.entrySet()) {
            if (out.length() > MAX_BYTES - 1024) { out.append("  … summary bounded\n"); break; }
            if (shown++ == 48) { out.append("  … ").append(dataArchives.size() - 48).append(" more\n"); break; }
            String reason = unrecognised.get("Data/" + archive.getKey());
            out.append("  ").append(archive.getKey()).append(' ').append(size(archive.getValue()))
                .append(reason == null ? "" : " (kept; header not read: " + reason + ")").append('\n');
        }
        out.append("Data folders:");
        Map<String, Group> labelled = new TreeMap<>();
        for (Map.Entry<String, Group> folder : dataFolders.entrySet()) {
            String name = folder.getKey(), kind;
            if (ContentPackageLayout.isEffectiveClientProvider("Data/" + name)) kind = "folder archive";
            else if (name.matches("[a-zA-Z]{4}")) kind = "locale";
            else kind = "loose, outside archives";
            labelled.put(name + "/ [" + kind + "]", folder.getValue());
        }
        appendGroups(out, labelled, 24, "");
        out.append('\n');
        long entries = 1 + dataDirectories.size() + dataFiles;
        out.append("map extractor inputs: at least ").append(entries).append(" entries under Data (planner bound ").append(EXTRACTOR_ENTRIES)
            .append("); ").append(folderArchiveFiles).append(" files in folder archives (bound ").append(EXTRACTOR_FOLDER_FILES)
            .append("); ").append(unsafe).append(" Data names outside the extractors' ASCII name rule");
        if (!unsafeExamples.isEmpty()) out.append(", for example ").append(String.join(", ", unsafeExamples));
        out.append('\n');
        if (unrecognised.size() > 0) out.append(unrecognised.size()).append(" archives kept with headers this check does not read\n");
        if (out.length() > MAX_BYTES) { out.setLength(MAX_BYTES - 24); out.append("\n… summary bounded\n"); }
        return out.toString();
    }

    private static void add(Map<String, Group> groups, String name, long size) {
        Group group = groups.computeIfAbsent(name, ignored -> new Group());
        group.files++; group.bytes += size;
    }

    private static void appendGroups(StringBuilder out, Map<String, Group> groups, int limit, String suffix) {
        List<Map.Entry<String, Group>> ordered = new ArrayList<>(groups.entrySet());
        ordered.sort((a, b) -> Long.compare(b.getValue().bytes, a.getValue().bytes));
        int shown = 0;
        for (Map.Entry<String, Group> group : ordered) {
            if (shown++ == limit || out.length() > MAX_BYTES - 1536) { out.append(" … ").append(ordered.size() - shown + 1).append(" more"); break; }
            out.append(shown == 1 ? " " : "; ").append(group.getKey()).append(suffix).append(' ')
                .append(group.getValue().files).append(" files ").append(size(group.getValue().bytes));
        }
        if (ordered.isEmpty()) out.append(" none");
    }

    /** A file below Data/patch-*.MPQ/ or Data/&lt;locale&gt;/patch-&lt;locale&gt;-*.MPQ/ as a folder. */
    private static boolean insideFolderArchive(String path) {
        String[] parts = path.split("/");
        return (parts.length > 2 && ContentPackageLayout.isEffectiveClientProvider(parts[0] + "/" + parts[1])) ||
            (parts.length > 3 && ContentPackageLayout.isEffectiveClientProvider(parts[0] + "/" + parts[1] + "/" + parts[2]));
    }

    /** The extractor planner's name rule: printable ASCII without backslash or colon, at most 259 bytes. */
    static boolean extractorName(String path) {
        if (path.isEmpty() || path.length() > 259 || path.startsWith("/")) return false;
        for (int i = 0; i < path.length(); i++) {
            char value = path.charAt(i);
            if (value < 32 || value >= 127 || value == '\\' || value == ':') return false;
        }
        for (String part : path.split("/", -1)) if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        return true;
    }

    static String size(long bytes) {
        if (bytes >= 1L << 30) return String.format(Locale.ROOT, "%.1f GiB", bytes / (double) (1L << 30));
        if (bytes >= 1L << 20) return String.format(Locale.ROOT, "%.1f MiB", bytes / (double) (1L << 20));
        if (bytes >= 1L << 10) return String.format(Locale.ROOT, "%.1f KiB", bytes / (double) (1L << 10));
        return bytes + " B";
    }
}
