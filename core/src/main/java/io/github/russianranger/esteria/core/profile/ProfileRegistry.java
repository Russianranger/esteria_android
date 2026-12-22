package io.github.russianranger.esteria.core.profile;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The named profiles, up to five. Each sits in a fixed slot, p1 to p5, that never changes with its
 * name, and records the server template it was made from ({@link ServerProfile}, one server recipe),
 * the client it plays with, a stable identity, and the source repository and exact commit its server is
 * built from (empty while the profile follows the source its template pins).
 *
 * <p>The registry is {@value #FILE} in private storage, replaced atomically, with the keys of
 * Trasc's world profiles: {@code pN.name}, {@code pN.uuid}, {@code pN.family}, {@code pN.client},
 * {@code pN.repo}, {@code pN.ref}. A profile's files are not the registry's business:
 * {@link ProfileStore} parks and restores them by slot. Templates travel as the same JSON as
 * Trasc's world templates: {@code {"version": 1, "name", "family", "client"[, "repo", "ref"]}},
 * public settings only.
 */
public final class ProfileRegistry {
    public static final List<String> SLOTS = Collections.unmodifiableList(Arrays.asList("p1", "p2", "p3", "p4", "p5"));
    public static final String FILE = "named-profiles.properties";
    /** The client each built-in template pairs with. */
    public static final String STOCK_CLIENT = "stock-3.3.5a", ESTERIA_CLIENT = "esteria";
    public static final int MAX_NAME_CODE_POINTS = 40, TEMPLATE_MAX_BYTES = 16 * 1024;
    private static final List<String> FIELDS = Arrays.asList("name", "uuid", "family", "client", "repo", "ref");
    private static final Set<String> TEMPLATE_FIELDS = new HashSet<>(Arrays.asList("version", "name", "family", "client", "repo", "ref"));
    private static final int MAX_FILE = 16 * 1024;

    /** One named profile. */
    public static final class Profile {
        public final String slot, name, uuid, family, client, repo, ref;

        Profile(String slot, String name, String uuid, String family, String client, String repo, String ref) {
            this.slot = slot; this.name = name; this.uuid = uuid; this.family = family; this.client = client;
            this.repo = repo; this.ref = ref;
        }

        /** The server template the profile was made from; {@link ServerProfile#missing()} when its recipe is gone. */
        public ServerProfile template() { return ServerProfile.stored(family); }

        /** True when the profile runs the server the app carries: its recipe has one and it names no other source. */
        public boolean bundledServer() throws IOException { return ref.isEmpty() && template().recipe().bundled(); }

        /** The exact commit of the server's source: the profile's own choice, else the one its recipe pins; "" when neither names one. */
        public String sourceCommit() throws IOException { return ref.isEmpty() ? template().recipe().commit : ref; }

        /** The version the profile's server is ({@link ServerRecipe#revision}); "" while no commit is named. */
        public String serverRevision() throws IOException {
            String commit = sourceCommit();
            return commit.isEmpty() ? "" : template().recipe().revision(commit);
        }

        /** Where the server's source comes from: the profile's own choice, else the recipe's; "" when neither says. */
        public String sourceRepository() throws IOException {
            if (!repo.isEmpty()) return repo;
            String recipe = template().recipe().repository;
            return recipe.isEmpty() ? "" : "https://github.com/" + recipe;
        }

        /** True when the profile plays with its linked folder's own Windows client. */
        public boolean windowsClient() { return ServerRecipe.WINDOWS_CLIENT.equals(client); }

        @Override public String toString() { return slot; }
    }

    /** A template read from a file: what "Add profile" fills in, before the person names it. */
    public static final class Template {
        public final String name, family, client, repo, ref;
        Template(String name, String family, String client, String repo, String ref) {
            this.name = name; this.family = family; this.client = client; this.repo = repo; this.ref = ref;
        }
    }

    private final Path root;

    public ProfileRegistry(Path root) throws IOException {
        if (root == null || !root.isAbsolute() || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ||
                !root.toRealPath().equals(root)) throw new IOException("Canonical private storage required for profiles");
        this.root = root;
    }

    /** True once the registry has been written (by the first start of this version). */
    public synchronized boolean exists() { return Files.exists(root.resolve(FILE), LinkOption.NOFOLLOW_LINKS); }

    /** Every registered profile, in slot order. */
    public synchronized List<Profile> list() throws IOException {
        Properties values = load();
        List<Profile> profiles = new ArrayList<>();
        for (String slot : SLOTS) if (values.containsKey(slot + ".name")) profiles.add(profile(values, slot));
        return Collections.unmodifiableList(profiles);
    }

    public synchronized Profile get(String slot) throws IOException {
        requireSlot(slot);
        Properties values = load();
        if (!values.containsKey(slot + ".name")) throw new IOException("There is no profile in slot " + slot);
        return profile(values, slot);
    }

    public synchronized boolean registered(String slot) throws IOException {
        requireSlot(slot);
        return load().containsKey(slot + ".name");
    }

    /**
     * The first start of this version, or storage from the two-profile launcher: Stock 3.3.5a in p1
     * and Esteria custom in p2, as the switcher offered them before. Nothing when the registry exists.
     */
    synchronized void initializeDefaults() throws IOException {
        if (exists()) return;
        Properties values = new Properties();
        put(values, "p1", ServerProfile.STOCK.label, ServerProfile.STOCK.id, STOCK_CLIENT, "", "");
        put(values, "p2", ServerProfile.ESTERIA.label, ServerProfile.ESTERIA.id, ESTERIA_CLIENT, "", "");
        store(values);
    }

    /**
     * A new profile in the first free slot. A slot is free when no profile is registered in it and
     * {@code slotHasFiles} says nothing is stored for it (files without a registration are never
     * adopted or overwritten).
     */
    public synchronized Profile create(String name, String family, String client, String repo, String ref,
            Predicate<String> slotHasFiles) throws IOException {
        String cleanName = name == null ? "" : name.trim();
        String cleanRepo = repo == null ? "" : repo.trim(), cleanRef = ref == null ? "" : ref.trim();
        validateName(cleanName);
        validateRecipe(family, client, cleanRepo, cleanRef);
        Properties values = load();
        boolean filesWithoutProfile = false;
        for (String slot : SLOTS) {
            if (values.containsKey(slot + ".name")) continue;
            if (slotHasFiles.test(slot)) { filesWithoutProfile = true; continue; }
            Properties next = copy(values);
            put(next, slot, cleanName, family, client, cleanRepo, cleanRef);
            validate(next);
            store(next);
            return profile(next, slot);
        }
        if (filesWithoutProfile) throw new IOException("The free profile slots hold files that belong to no profile; nothing was created");
        throw new IOException("All " + SLOTS.size() + " profiles are in use");
    }

    /**
     * A text as a log or a support bundle may hold it: a profile's name is its owner's own word, so its slot stands in
     * its place. A name that is only its server's label says nothing about the owner and stays.
     */
    public static String withoutNames(String text, Iterable<Profile> profiles) {
        String result = text;
        for (Profile profile : profiles)
            if (result != null && result.contains(profile.name) && !profile.name.equals(profile.template().label))
                result = result.replaceAll("(?<![\\p{L}\\p{N}])" + java.util.regex.Pattern.quote(profile.name) + "(?![\\p{L}\\p{N}])", "[" + profile.slot + "]");
        return result;
    }

    /** Which client the profile plays with: one of the kinds its template offers. */
    public synchronized Profile chooseClient(String slot, String client) throws IOException {
        Profile current = get(slot);
        validateRecipe(current.family, client, current.repo, current.ref);
        Properties next = load();
        next.setProperty(slot + ".client", client);
        validate(next);
        store(next);
        return new Profile(slot, current.name, current.uuid, current.family, client, current.repo, current.ref);
    }

    /** The source and exact commit the profile's server is built from; empty for the one its template pins. */
    public synchronized Profile chooseSource(String slot, String repo, String ref) throws IOException {
        Profile current = get(slot);
        validateRecipe(current.family, current.client, repo, ref);
        Properties next = load();
        for (String[] field : new String[][]{{"repo", repo}, {"ref", ref}}) {
            if (field[1].isEmpty()) next.remove(slot + "." + field[0]); else next.setProperty(slot + "." + field[0], field[1]);
        }
        validate(next);
        store(next);
        return new Profile(slot, current.name, current.uuid, current.family, current.client, repo, ref);
    }

    public synchronized Profile rename(String slot, String name) throws IOException {
        Profile current = get(slot);
        String cleanName = name == null ? "" : name.trim();
        validateName(cleanName);
        Properties next = load();
        next.setProperty(slot + ".name", cleanName);
        validate(next);
        store(next);
        return new Profile(slot, cleanName, current.uuid, current.family, current.client, current.repo, current.ref);
    }

    /** Forgets a profile; the caller has checked that it is not active and keeps no files. */
    public synchronized void remove(String slot) throws IOException {
        get(slot);
        Properties next = load();
        for (String field : FIELDS) next.remove(slot + "." + field);
        if (next.isEmpty()) throw new IOException("The last profile cannot be removed");
        validate(next);
        store(next);
    }

    // Names, recipes and templates.

    /** One line of 1 to 40 characters, no control or formatting characters. */
    public static void validateName(String name) throws IOException {
        if (name == null || !name.equals(name.trim()) || name.isEmpty() ||
                name.codePointCount(0, name.length()) > MAX_NAME_CODE_POINTS || name.length() > 2 * MAX_NAME_CODE_POINTS)
            throw new IOException("Choose a profile name of 1 to " + MAX_NAME_CODE_POINTS + " characters");
        if (name.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT ||
                Character.getType(c) == Character.SURROGATE || Character.getType(c) == Character.UNASSIGNED ||
                c == 0x2028 || c == 0x2029))
            throw new IOException("Choose a single-line profile name");
    }

    /**
     * A template, a client it plays with and a source that go together. The stock template always runs the
     * app's pinned server, so it names no source. The Esteria template runs the server the app carries, or
     * another commit of the same repository built on the device; the others name the source their server is
     * built from, always by its exact commit.
     */
    public static void validateRecipe(String family, String client, String repo, String ref) throws IOException {
        ServerProfile template;
        try { template = ServerProfile.byId(family); }
        catch (IOException unknown) { throw new IOException("Choose a server template this app offers"); }
        if (template == ServerProfile.STOCK || template == ServerProfile.ESTERIA) {
            if (!(template.isStock() ? STOCK_CLIENT : ESTERIA_CLIENT).equals(client))
                throw new IOException("Choose a client the " + template.label + " template supports");
            boolean pinned = (repo == null || repo.isEmpty()) && (ref == null || ref.isEmpty());
            if (pinned) return;
            if (template.isStock()) throw new IOException("The " + template.label + " template uses the app's pinned source revision");
            validateSource(repo, ref);
            if (!repo.equalsIgnoreCase("https://github.com/" + template.recipe().repository))
                throw new IOException("The " + template.label + " template builds " + template.recipe().repository + " only");
            return;
        }
        if (!template.recipe().clientKinds.contains(client)) throw new IOException("Choose a client the " + template.label + " template supports");
        validateSource(repo, ref);
    }

    private static void validateSource(String repo, String ref) throws IOException {
        boolean none = (repo == null || repo.isEmpty()) && (ref == null || ref.isEmpty());
        if (!none && (repo == null || !repo.matches("https://github\\.com/[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
                || ref == null || !ref.matches("[0-9a-f]{40}")))
            throw new IOException("Name a GitHub repository and an exact commit");
    }

    /** The client a new profile of this template starts with. */
    public static String defaultClient(ServerProfile template) throws IOException {
        return template == ServerProfile.STOCK ? STOCK_CLIENT : template == ServerProfile.ESTERIA ? ESTERIA_CLIENT : template.recipe().defaultClient;
    }

    /** The profile's public settings as a template file (Trasc's world template format). */
    public static String templateJson(Profile profile) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("name", profile.name);
        fields.put("family", profile.family);
        fields.put("client", profile.client);
        if (!profile.repo.isEmpty()) fields.put("repo", profile.repo);
        if (!profile.ref.isEmpty()) fields.put("ref", profile.ref);
        StringBuilder text = new StringBuilder("{\n  \"version\": 1");
        for (Map.Entry<String, String> field : fields.entrySet())
            text.append(",\n  ").append(quote(field.getKey())).append(": ").append(quote(field.getValue()));
        return text.append("\n}\n").toString();
    }

    /** A template file, checked: strict UTF-8 JSON, known fields only, version 1, a valid recipe. */
    public static Template readTemplate(InputStream input) throws IOException {
        if (input == null) throw new IOException("Cannot open the profile template");
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[2048];
        for (int count; (count = input.read(chunk)) != -1;) {
            if (bytes.size() + count > TEMPLATE_MAX_BYTES) throw new IOException("Choose a profile template smaller than 16 KiB");
            bytes.write(chunk, 0, count);
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
        } catch (CharacterCodingException invalid) {
            throw new IOException("Choose a UTF-8 profile template");
        }
        Object value = CompanionJson.parse(text, TEMPLATE_MAX_BYTES, "Profile template");
        if (!(value instanceof Map)) throw new IOException("Choose a JSON profile template");
        @SuppressWarnings("unchecked") Map<String, Object> object = (Map<String, Object>) value;
        for (String key : object.keySet()) if (!TEMPLATE_FIELDS.contains(key)) throw new IOException("Unknown field in the profile template: " + key);
        Object version = object.get("version");
        if (!(version instanceof Double) || (Double) version != 1.0) throw new IOException("Choose a version 1 profile template");
        String name = text(object, "name", false), family = text(object, "family", false), client = text(object, "client", false);
        String repo = text(object, "repo", true), ref = text(object, "ref", true);
        validateName(name);
        validateRecipe(family, client, repo, ref);
        return new Template(name, family, client, repo, ref);
    }

    private static String text(Map<String, Object> object, String key, boolean optional) throws IOException {
        if (optional && !object.containsKey(key)) return "";
        Object value = object.get(key);
        if (!(value instanceof String)) throw new IOException("Expected text for the template field " + key);
        return (String) value;
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    // Storage.

    private static void requireSlot(String slot) throws IOException {
        if (!SLOTS.contains(slot)) throw new IOException("Unknown profile slot");
    }

    private static void put(Properties values, String slot, String name, String family, String client, String repo, String ref) {
        values.setProperty(slot + ".name", name);
        values.setProperty(slot + ".uuid", UUID.randomUUID().toString());
        values.setProperty(slot + ".family", family);
        values.setProperty(slot + ".client", client);
        if (!repo.isEmpty()) values.setProperty(slot + ".repo", repo);
        if (!ref.isEmpty()) values.setProperty(slot + ".ref", ref);
    }

    private static Profile profile(Properties values, String slot) {
        return new Profile(slot, values.getProperty(slot + ".name"), values.getProperty(slot + ".uuid"),
            values.getProperty(slot + ".family"), values.getProperty(slot + ".client"),
            values.getProperty(slot + ".repo", ""), values.getProperty(slot + ".ref", ""));
    }

    private static String nameKey(String name) { return Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT); }

    /** Every key known, every registered slot complete and valid, names and identities unique. */
    static void validate(Properties values) throws IOException {
        if (values.size() > SLOTS.size() * FIELDS.size()) throw new IOException("Too many profile properties");
        for (Object key : values.keySet()) {
            if (!(key instanceof String) || !((String) key).matches("p[1-5][.](name|uuid|family|client|repo|ref)") ||
                    !(values.get(key) instanceof String)) throw new IOException("Unknown profile property");
        }
        Set<String> names = new HashSet<>(), uuids = new HashSet<>();
        for (String slot : SLOTS) {
            String prefix = slot + ".";
            if (values.stringPropertyNames().stream().noneMatch(key -> key.startsWith(prefix))) continue;
            String name = values.getProperty(prefix + "name");
            validateName(name);
            if (!names.add(nameKey(name))) throw new IOException("Choose a name no other profile uses");
            String uuid = values.getProperty(prefix + "uuid", "");
            if (!uuid.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}") || !uuids.add(uuid))
                throw new IOException("Invalid profile identity");
            String family = values.getProperty(prefix + "family"), client = values.getProperty(prefix + "client");
            if (family == null || !ServerRecipe.ID.matcher(family).matches()) throw new IOException("Invalid profile template");
            String repo = values.getProperty(prefix + "repo", ""), ref = values.getProperty(prefix + "ref", "");
            // A profile outlives its recipe: it stays listed (and refuses to run) until the recipe is back.
            if (!ServerProfile.stored(family).missing()) validateRecipe(family, client, repo, ref);
            else if (!ServerRecipe.OWN_CLIENT.equals(client) && !ServerRecipe.WINDOWS_CLIENT.equals(client)) throw new IOException("Invalid profile client");
            else validateSource(repo, ref);
        }
    }

    private Properties load() throws IOException {
        Path file = root.resolve(FILE);
        Properties values = new Properties();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return values;
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE)
            throw new IOException("Invalid profile registry");
        try (InputStream input = Files.newInputStream(file)) {
            values.load(new java.io.InputStreamReader(input, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid profile registry", malformed);
        }
        validate(values);
        return values;
    }

    private static Properties copy(Properties values) {
        Properties copy = new Properties();
        copy.putAll(values);
        return copy;
    }

    private void store(Properties values) throws IOException {
        validate(values);
        StringBuilder text = new StringBuilder("# AzeRRothMulti named profiles (slot.field=value)\n");
        for (String key : new TreeSet<>(values.stringPropertyNames()))
            text.append(escape(key)).append('=').append(escape(values.getProperty(key))).append('\n');
        Path target = root.resolve(FILE), temporary = root.resolve(FILE + ".new");
        Files.deleteIfExists(temporary);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             OutputStream output = java.nio.channels.Channels.newOutputStream(channel)) {
            output.write(text.toString().getBytes(StandardCharsets.UTF_8));
            output.flush();
            channel.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        ProfileStore.sync(root);
    }

    /** Properties escaping for UTF-8 files: backslash, separators, leading space and line breaks. */
    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\': out.append("\\\\"); break;
                case '=': out.append("\\="); break;
                case ':': out.append("\\:"); break;
                case '#': out.append("\\#"); break;
                case '!': out.append("\\!"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case ' ': out.append(i == 0 ? "\\ " : " "); break;
                default: out.append(c);
            }
        }
        return out.toString();
    }
}
