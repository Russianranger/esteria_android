package io.github.russianranger.esteria.core.serverbuild;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * A build kit's kit.json (tools/build_kit.py): every file with its size and SHA-256, the build
 * environment's install plan, the source pins and the recipe. The app ships the kit.json of each
 * kit it can build; an imported kit must match it file for file.
 *
 * <p>Two more kinds share the format. The toolchain kit (tools/toolchain_kit.py) has the environment and the
 * downloads modules declare, and no source: {@link #toolchainOnly()}. A kit made on the device from a stored source
 * (runtime/source_kit.py) names the kit whose environment it uses, which stays there: {@link #toolchainKitId}.
 */
public final class KitManifest {
    public static final int MAX_BYTES = 512 * 1024;
    public static final String ENVIRONMENT_PREFIX = "environment/";
    public static final String SCOPE = "azerrothmulti-build-kit", TOOLCHAIN_SCOPE = "azerrothmulti-toolchain-kit";

    /** Size and SHA-256 of one file. */
    public static final class Pin {
        public final long bytes;
        public final String sha256;
        public Pin(long bytes, String sha256) throws IOException {
            require(bytes >= 0 && bytes <= (16L << 30) && sha256 != null && sha256.matches("[0-9a-f]{64}"), "Invalid kit file pin");
            this.bytes = bytes;
            this.sha256 = sha256;
        }
        @Override public boolean equals(Object other) {
            return other instanceof Pin && ((Pin) other).bytes == bytes && ((Pin) other).sha256.equals(sha256);
        }
        @Override public int hashCode() { return sha256.hashCode() ^ Long.hashCode(bytes); }
    }

    /** A program or file the recipe installs and the check step verifies. */
    public static final class Output {
        public final String path, kind, option;
        Output(String path, String kind, String option) { this.path = path; this.kind = kind; this.option = option; }
    }

    /** The environment archive's install plan (RuntimePackagePlan inputs). */
    public static final class Environment {
        public final String packageKey, archiveFile, archiveSha256, snapshot, baseImage;
        public final long archiveBytes, entries, fileBytes, freshSetupFreeBytes, physicalBytes;
        public final int limitEntries, limitPathBytes;
        public final long limitMemberBytes, limitFileBytes, limitMetadataBytes;
        /** Path, then {bytes, sha256, elfMachine}. */
        public final Map<String, Object[]> requiredFiles;
        Environment(Map<String, Object> value) throws IOException {
            packageKey = text(value, "packageKey");
            require(packageKey.matches("[a-z0-9][a-z0-9-]{0,63}"), "Invalid build environment package");
            Map<String, Object> archive = object(value, "archive");
            archiveFile = text(archive, "file");
            require(archiveFile.matches("[A-Za-z0-9._-]{1,128}"), "Invalid build environment archive name");
            archiveBytes = whole(archive, "bytes");
            archiveSha256 = hash(archive, "sha256");
            entries = whole(value, "archiveEntries");
            fileBytes = whole(value, "archiveFileBytes");
            physicalBytes = whole(value, "maximumPhysicalFileBytes");
            freshSetupFreeBytes = whole(value, "freshSetupFreeBytes");
            Map<String, Object> limits = object(value, "limits");
            limitEntries = (int) whole(limits, "entries");
            limitMemberBytes = whole(limits, "memberBytes");
            limitFileBytes = whole(limits, "fileBytes");
            limitPathBytes = (int) whole(limits, "pathBytes");
            limitMetadataBytes = whole(limits, "metadataBytes");
            snapshot = text(value, "snapshot");
            baseImage = text(value, "baseImage");
            Map<String, Object[]> required = new TreeMap<>();
            for (Map.Entry<String, Object> item : object(value, "requiredFiles").entrySet()) {
                require(item.getValue() instanceof Map, "Invalid build environment tool pin");
                @SuppressWarnings("unchecked") Map<String, Object> pin = (Map<String, Object>) item.getValue();
                required.put(item.getKey(), new Object[]{whole(pin, "bytes"), hash(pin, "sha256"), (int) whole(pin, "elfMachine")});
            }
            require(!required.isEmpty() && required.size() <= 64, "Build environment tool pins are required");
            requiredFiles = Collections.unmodifiableMap(required);
        }
    }

    public final byte[] raw;
    public final String rawSha256, kit, kitId, label, profile, family;
    public final Map<String, Pin> files;
    public final Environment environment;
    public final String sourceArchive, serverCommit, serverUrl;
    public final List<String[]> repositories;
    public final List<Output> outputs;
    /** Downloads the source declares: {content, url-or-repository, where}; and those the kit provides. */
    public final List<String[]> declaredDownloads, providedDownloads;
    public final long totalBytes;
    /** The CI run that built the kit (where to download it), or "". */
    public final String provenanceRun;
    /** The kit whose build environment this one uses, for a kit made on the device; "" when it brings its own. */
    public final String toolchainKitId;
    /** What identifies the server's version (its commit; with modules of their own a hash over all of them); "" for a toolchain. */
    public final String serverRevision;
    /** For a kit made on the device: the recipe it was made with, the client layout and map formats of its source, and the declared downloads it lacks. */
    public final String recipeSha256;
    /** When the server's commit was made ("2026-12-17 07:11:23 -0600"), or "". */
    public final String sourceDate;
    public final Map<String, String> sourceFacts;
    public final List<String> missingDownloads;

    private KitManifest(byte[] raw, Map<String, Object> root) throws IOException {
        this.raw = raw.clone();
        rawSha256 = sha256(raw);
        boolean toolchain = TOOLCHAIN_SCOPE.equals(text(root, "scope"));
        require(whole(root, "formatVersion") == 1 && (toolchain || SCOPE.equals(text(root, "scope"))), "Not an AzeRRothMulti build kit");
        require(Boolean.FALSE.equals(root.get("networkDuringBuilds")), "A build kit must build without network");
        kit = text(root, "kit");
        require(kit.matches("[a-z0-9][a-z0-9-]{0,31}"), "Invalid kit name");
        kitId = hashText(text(root, "kitId"));
        label = text(root, "label");
        profile = toolchain ? "" : text(root, "profile");
        family = text(root, "family");
        Map<String, Pin> pins = new TreeMap<>();
        long total = 0;
        for (Map.Entry<String, Object> item : object(root, "files").entrySet()) {
            require(item.getValue() instanceof Map, "Invalid kit file pin");
            @SuppressWarnings("unchecked") Map<String, Object> pin = (Map<String, Object>) item.getValue();
            String name = memberPath(item.getKey());
            Pin value = new Pin(whole(pin, "bytes"), hash(pin, "sha256"));
            pins.put(name, value);
            total += value.bytes;
        }
        require(!pins.isEmpty() && pins.size() <= 256, "A build kit lists its files");
        files = Collections.unmodifiableMap(pins);
        totalBytes = total;
        require(identity(files).equals(kitId), "Build kit identity differs from its files");
        environment = new Environment(object(root, "environment"));
        Pin archive = files.get(ENVIRONMENT_PREFIX + environment.archiveFile);
        require(archive != null && archive.bytes == environment.archiveBytes && archive.sha256.equals(environment.archiveSha256),
            "Build environment archive differs from its plan");
        toolchainKitId = root.containsKey("toolchain") ? hashText(text(object(root, "toolchain"), "kitId")) : "";
        require(!toolchain || toolchainKitId.isEmpty(), "A toolchain brings its own environment");
        Map<String, Object> source = toolchain ? Collections.<String, Object>emptyMap() : object(root, "source");
        sourceArchive = toolchain ? "" : text(source, "archive");
        require(toolchain || files.containsKey("source/" + sourceArchive), "Build kit source archive is missing");
        List<String[]> repos = new ArrayList<>();
        String commit = "", url = "";
        for (Map<String, Object> repo : toolchain ? Collections.<Map<String, Object>>emptyList() : objects(source, "repositories")) {
            String path = text(repo, "path"), repoUrl = text(repo, "url"), repoCommit = text(repo, "commit");
            require(repoCommit.matches("[0-9a-f]{40}"), "Build kit sources must be exact commits");
            repos.add(new String[]{path, repoUrl, repoCommit});
            if (".".equals(path)) { commit = repoCommit; url = repoUrl; }
        }
        require(toolchain || !commit.isEmpty(), "Build kit names its server commit");
        repositories = Collections.unmodifiableList(repos);
        serverCommit = commit;
        serverUrl = url;
        serverRevision = root.containsKey("serverRevision") ? text(root, "serverRevision") : commit;
        require(toolchain ? serverRevision.isEmpty() : serverRevision.matches("[0-9a-f]{40}"), "Build kit names its server version");
        Map<String, String> facts = new TreeMap<>();
        for (String group : new String[]{"layout", "mapFormats"}) if (source.get(group) instanceof Map)
            for (Map.Entry<String, Object> fact : object(source, group).entrySet())
                facts.put(fact.getKey(), fact.getValue() instanceof Double ? Long.toString(Math.round((Double) fact.getValue())) : String.valueOf(fact.getValue()));
        sourceFacts = Collections.unmodifiableMap(facts);
        recipeSha256 = source.containsKey("recipeSha256") ? hash(source, "recipeSha256") : "";
        sourceDate = source.get("revision") instanceof Map ? io.github.russianranger.esteria.core.companion.CompanionJson.string(object(source, "revision"), "date") : "";
        List<Output> out = new ArrayList<>();
        Object rows = Collections.emptyList();
        if (!toolchain) {
            Object recipe = root.get("recipe");
            require(recipe instanceof Map, "Build kit recipe is missing");
            rows = castMap(recipe).get("outputs");
            require(rows instanceof List, "Build kit recipe lists its outputs");
        }
        for (Object row : (List<?>) rows) {
            require(row instanceof List && ((List<?>) row).size() == 3, "Invalid build kit output");
            List<?> cells = (List<?>) row;
            String path = String.valueOf(cells.get(0)), kind = String.valueOf(cells.get(1)), option = String.valueOf(cells.get(2));
            require(("program".equals(kind) || "file".equals(kind)) && memberPath(path).equals(path), "Invalid build kit output");
            out.add(new Output(path, kind, option));
        }
        require(toolchain || !out.isEmpty(), "Build kit recipe lists its outputs");
        outputs = Collections.unmodifiableList(out);
        Map<String, Object> downloads = object(root, "downloads");
        List<String[]> declared = new ArrayList<>(), provided = new ArrayList<>();
        for (Map<String, Object> item : objects(downloads, "declared")) {
            Object urls = item.get("urls");
            String where = urls instanceof List && !((List<?>) urls).isEmpty() ? String.valueOf(((List<?>) urls).get(0))
                : CompanionJson.string(item, "gitRepository");
            // The fourth is the SHA-256 the source declares for it, or "".
            String hash = CompanionJson.string(item, "urlHash").replaceFirst("^SHA256=", "").toLowerCase(java.util.Locale.ROOT);
            declared.add(new String[]{CompanionJson.string(item, "content"), where,
                CompanionJson.string(item, "declaredIn") + ":" + (long) CompanionJson.number(item, "line"), hash.matches("[0-9a-f]{64}") ? hash : ""});
        }
        for (Map<String, Object> item : objects(downloads, "provided")) {
            String file = "downloads/" + text(item, "file");
            Pin pin = files.get(file);
            require(pin != null && pin.sha256.equals(hash(item, "sha256")), "A provided download is not pinned in the kit");
            provided.add(new String[]{text(item, "content"), text(item, "url"), file});
        }
        List<String> missing = new ArrayList<>();
        if (downloads.get("missing") instanceof List) for (Object item : (List<?>) downloads.get("missing")) missing.add(String.valueOf(item));
        missingDownloads = Collections.unmodifiableList(missing);
        declaredDownloads = Collections.unmodifiableList(declared);
        providedDownloads = Collections.unmodifiableList(provided);
        Object provenance = root.get("provenance");
        long run = provenance instanceof Map ? CompanionJson.whole(castMap(provenance), "workflowRun") : 0;
        provenanceRun = run > 0 ? Long.toString(run) : "";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) { return (Map<String, Object>) value; }

    public String provenanceRun() { return provenanceRun; }
    /** The declared downloads this kit lacks that can be fetched and checked: {name, address, SHA-256}. */
    public List<String[]> fetchable() {
        List<String[]> rows = new ArrayList<>();
        for (String[] item : declaredDownloads)
            if (missingDownloads.contains(item[0]) && item[1].startsWith("https://") && !item[3].isEmpty()) rows.add(new String[]{item[0], item[1], item[3]});
        return rows;
    }
    /** The build environment on its own: servers from stored sources are built with it, and it builds none itself. */
    public boolean toolchainOnly() { return serverCommit.isEmpty(); }
    /** Made on this device from a stored source; its environment archive stays in the kit it names. */
    public boolean madeHere() { return !toolchainKitId.isEmpty(); }
    /** True for a file that lies in the toolchain's folder instead of this kit's. */
    boolean elsewhere(String name) { return madeHere() && name.startsWith(ENVIRONMENT_PREFIX); }

    public static KitManifest parse(byte[] raw) throws IOException {
        require(raw != null && raw.length > 0 && raw.length <= MAX_BYTES, "Build kit manifest out of bounds");
        Object value = CompanionJson.parse(new String(raw, StandardCharsets.UTF_8), MAX_BYTES, "Build kit manifest");
        require(value instanceof Map, "Build kit manifest is not an object");
        @SuppressWarnings("unchecked") Map<String, Object> root = (Map<String, Object>) value;
        return new KitManifest(raw, root);
    }

    /** The same identity as tools/build_kit.py kit_identity(). */
    public static String identity(Map<String, Pin> files) throws IOException {
        StringBuilder text = new StringBuilder("azerrothmulti-build-kit-v1\n");
        for (Map.Entry<String, Pin> item : new TreeMap<>(files).entrySet())
            text.append(item.getKey()).append('\t').append(item.getValue().bytes).append('\t').append(item.getValue().sha256).append('\n');
        return sha256(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** The version as screens show it: the server's commit, with a mark when modules of their own belong to it. */
    public String shortCommit() {
        return toolchainOnly() ? "" : serverCommit.substring(0, 8) + (serverRevision.equals(serverCommit) ? "" : "+" + serverRevision.substring(0, 4));
    }

    /** Relative kit paths: no absolute, empty, dot or backslash parts. */
    public static String memberPath(String value) throws IOException {
        require(value != null && !value.isEmpty() && value.length() <= 512 && !value.startsWith("/") && value.indexOf('\\') < 0, "Unsafe kit path");
        for (String part : value.split("/", -1)) require(!part.isEmpty() && !".".equals(part) && !"..".equals(part), "Unsafe kit path");
        for (int i = 0; i < value.length(); i++) require(value.charAt(i) >= 32 && value.charAt(i) != 127, "Unsafe kit path");
        return value;
    }

    static String sha256(byte[] bytes) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(String.format(Locale.ROOT, "%02x", b & 255));
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 unavailable", impossible); }
    }

    private static String hashText(String value) throws IOException {
        require(value.matches("[0-9a-f]{64}"), "Invalid build kit hash");
        return value;
    }
    private static String hash(Map<String, Object> map, String key) throws IOException { return hashText(text(map, key)); }
    private static String text(Map<String, Object> map, String key) throws IOException {
        Object value = map.get(key);
        require(value instanceof String, "Build kit manifest: " + key + " is missing");
        return (String) value;
    }
    private static long whole(Map<String, Object> map, String key) throws IOException {
        Object value = map.get(key);
        require(value instanceof Double, "Build kit manifest: " + key + " is missing");
        double number = (Double) value;
        require(number >= 0 && number <= 9e15 && number == Math.rint(number), "Build kit manifest: " + key + " is not a whole number");
        return (long) number;
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Map<String, Object> map, String key) throws IOException {
        Object value = map.get(key);
        require(value instanceof Map, "Build kit manifest: " + key + " is missing");
        return (Map<String, Object>) value;
    }
    private static List<Map<String, Object>> objects(Map<String, Object> map, String key) throws IOException {
        require(map.get(key) instanceof List, "Build kit manifest: " + key + " is missing");
        return CompanionJson.objects(map, key);
    }
    static void require(boolean ok, String reason) throws IOException { if (!ok) throw new IOException(reason); }
}
