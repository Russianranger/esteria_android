package io.github.russianranger.esteria.core.clientpackage;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * A build of this app's own client that did not come with the app: the bundle a client build makes, imported as a
 * ZIP. Its descriptor (client-bundle.json) names the server layout the client speaks and pins every file; the
 * descriptor's SHA-256 is the package's identity, and what its owner allows.
 *
 * <p>Two kinds exist: a client with its own shader translator, and one that uses the app's, which then must be the
 * very translator it was checked against. A package of a kind this app version does not know is refused by name, so
 * a later client can bring a new kind without being mistaken for one of these.
 */
public final class ClientPackage {
    public static final String DESCRIPTOR = "client-bundle.json", SCOPE = "esteria-client-bundle";
    public static final int MAX_DESCRIPTOR = 256 << 10;
    private static final long MAX_FILE = 512L << 20;
    private static final int MAX_FILES = 32;

    public static final class Pin {
        public final long bytes;
        public final String sha256;
        Pin(long bytes, String sha256) { this.bytes = bytes; this.sha256 = sha256; }
    }

    /** SHA-256 of the descriptor: what identifies the package everywhere. */
    public final String id;
    /** The build it is of, its source revision, and the pin of that source's inputs. */
    public final String profile, clientRevision, sourceLockSha256;
    public final int questLogSlots, containerSlots;
    /** The Wine runtime it was linked for; the app's must be that one. */
    public final String wineArchiveSha256;
    /** The shader translator it goes with, and whether the package brings it. */
    public final String toolsRevision, toolsInputLock, toolsManifest;
    public final boolean ownTranslator;
    public final Map<String, Pin> files;
    public final long totalBytes;

    private ClientPackage(byte[] raw) throws IOException {
        if (raw.length > MAX_DESCRIPTOR) throw new IOException("The client package's descriptor is too large");
        id = hex(sha256().digest(raw));
        Object parsed = CompanionJson.parse(new String(raw, StandardCharsets.UTF_8), MAX_DESCRIPTOR, "Client package");
        if (!(parsed instanceof Map)) throw new IOException("This is not a client package");
        @SuppressWarnings("unchecked") Map<String, Object> root = (Map<String, Object>) parsed;
        String scope = CompanionJson.string(root, "scope");
        if (!SCOPE.equals(scope) || CompanionJson.whole(root, "formatVersion") != 1)
            throw new IOException("This app version cannot run this kind of client package (" + (scope.isEmpty() ? "it names none" : scope + ", format " + CompanionJson.whole(root, "formatVersion"))
                + "). A newer version of the app may");
        profile = name(root, "profile");
        clientRevision = matching(root, "clientRevision", "[0-9a-f]{40}");
        sourceLockSha256 = matching(root, "sourceLockSha256", "[0-9a-f]{64}");
        wineArchiveSha256 = matching(root, "requiredWineArchiveSha256", "[0-9a-f]{64}");
        Map<String, Object> protocol = object(root, "protocol"), tools = object(root, "shaderTools");
        if (CompanionJson.integer(protocol, "build") != 12340) throw new IOException("The client package is for another game version");
        questLogSlots = CompanionJson.integer(protocol, "quest_slots");
        containerSlots = CompanionJson.integer(protocol, "container_slots");
        if (questLogSlots < 1 || questLogSlots > 10_000 || containerSlots < 1 || containerSlots > 1_000) throw new IOException("The client package names no server layout");
        toolsRevision = matching(tools, "clientRevision", "[0-9a-f]{40}");
        toolsInputLock = matching(tools, "inputLockSha256", "[0-9a-f]{64}");
        toolsManifest = matching(tools, "toolManifestSha256", "[0-9a-f]{64}");
        Map<String, Pin> pins = new TreeMap<>();
        long total = 0;
        for (Map.Entry<String, Object> file : object(root, "files").entrySet()) {
            if (!file.getKey().matches("(client-runtime|shader-tools)/[A-Za-z0-9][A-Za-z0-9_.-]{0,80}")) throw new IOException("The client package has a file where none belongs: " + file.getKey());
            if (!(file.getValue() instanceof Map)) throw new IOException("The client package does not pin " + file.getKey());
            @SuppressWarnings("unchecked") Map<String, Object> pin = (Map<String, Object>) file.getValue();
            long bytes = CompanionJson.whole(pin, "bytes");
            if (bytes < 1 || bytes > MAX_FILE) throw new IOException("The client package's " + file.getKey() + " has no plausible size");
            pins.put(file.getKey(), new Pin(bytes, matching(pin, "sha256", "[0-9a-f]{64}")));
            total += bytes;
        }
        for (String name : new String[]{"client-runtime/client-arm64.archive", "client-runtime/provider.json"})
            if (!pins.containsKey(name)) throw new IOException("The client package has no " + name);
        ownTranslator = pins.containsKey("shader-tools/provider.json");
        if (pins.size() > MAX_FILES || ownTranslator && (!pins.containsKey("shader-tools/shader-tools-arm64.archive") || !pins.containsKey("shader-tools/bundle.json")))
            throw new IOException("The client package's file list is incomplete");
        files = Collections.unmodifiableMap(pins);
        totalBytes = total;
    }

    public static ClientPackage parse(byte[] raw) throws IOException {
        try { return new ClientPackage(raw); }
        catch (IllegalArgumentException | ClassCastException invalid) { throw new IOException("This is not a client package", invalid); }
    }

    public boolean fits(int quests, int containers) { return questLogSlots == quests && containerSlots == containers; }

    /** "esteria-custom client f54f5c1 (1000 quests, bags of 254)". */
    public String label() {
        return (profile.equals("esteria-custom") ? "Esteria" : profile.equals("standard-client") ? "Standard" : profile) + " client " + clientRevision.substring(0, 7)
            + " (" + questLogSlots + " quests, bags of " + containerSlots + ")";
    }

    private static String name(Map<String, Object> object, String key) throws IOException { return matching(object, key, "[a-z0-9][a-z0-9-]{0,40}"); }

    private static String matching(Map<String, Object> object, String key, String pattern) throws IOException {
        String value = CompanionJson.string(object, key);
        if (!value.matches(pattern)) throw new IOException("The client package has no valid " + key);
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Map<String, Object> root, String key) throws IOException {
        if (!(root.get(key) instanceof Map)) throw new IOException("The client package has no " + key);
        return (Map<String, Object>) root.get(key);
    }

    static MessageDigest sha256() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 unavailable", impossible); }
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(String.format(Locale.ROOT, "%02x", value & 255));
        return out.toString();
    }
}
