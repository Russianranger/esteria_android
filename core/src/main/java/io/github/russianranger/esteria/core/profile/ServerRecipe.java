package io.github.russianranger.esteria.core.profile;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A server recipe: everything this app needs to know about one AzerothCore server, as data. The app
 * ships some (config/server-recipes, in the APK under server-recipes/) and imports others as files, so
 * a new server needs no new app version. The guest helper reads the same document with the same rules
 * (runtime/server_recipe.py); this class checks it before anything is stored or offered.
 */
public final class ServerRecipe {
    public static final String SCOPE = "azerrothmulti-server-recipe", SELECTION_SCOPE = "azerrothmulti-server-selection";
    public static final int MAX_BYTES = 256 * 1024;
    /** How the server runs: AzerothCore's own programs from a recipe, or the app's original stock setup. */
    public static final String AZEROTHCORE = "azerothcore", STOCK_ENGINE = "stock";
    /** Which client plays on it: this app's native one, or the server's own Windows client from the linked folder. */
    public static final String OWN_CLIENT = "own", WINDOWS_CLIENT = "windows";

    private static final List<String> FIELDS = Arrays.asList("formatVersion", "scope", "id", "label", "summary", "engine", "source", "programs",
        "content", "compatibility", "clients", "world", "database", "configuration", "notes", "build");
    private static final List<String> DBC = Arrays.asList("snapshot", "client", "folder", "official-v20"),
        TERRAIN = Arrays.asList("client", "folder", "stock-profile", "official-v20"),
        COLLATIONS = Arrays.asList("utf8mb4_general_ci", "utf8mb4_unicode_ci", "utf8mb4_0900_ai_ci"),
        DATABASES = Arrays.asList("acore_auth", "acore_characters", "acore_world", "acore_playerbots");
    static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9.-]{1,39}");
    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}"),
        COMMIT = Pattern.compile("[0-9a-f]{40}"),
        FILE = Pattern.compile("(authserver|worldserver)\\.conf|modules/[A-Za-z0-9_.-]{1,96}\\.conf"),
        KEY = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.\\-]{0,127}"), VARIABLE = Pattern.compile("AC_[A-Z0-9_]{1,120}"),
        INCLUDE = Pattern.compile("(?:[A-Za-z0-9_.\\-]+|\\*)(?:/(?:[A-Za-z0-9_.\\-]+|\\*)){0,7}"),
        PLACE_FROM = Pattern.compile("[A-Za-z0-9_.\\-*]+(?:/[A-Za-z0-9_.\\-*]+){0,11}"),
        PLACE_TO = Pattern.compile("[A-Za-z0-9_.\\-]+(?:/[A-Za-z0-9_.\\-]+){0,11}"),
        MODULE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.\\-]{0,63}"),
        OPTION = Pattern.compile("-D([A-Za-z_][A-Za-z0-9_]{0,63})=(.{0,400})"),
        PATCH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.\\-]{0,90}\\.patch"),
        FOLDER = Pattern.compile("\\.|[A-Za-z0-9_.\\-]+(?:/[A-Za-z0-9_.\\-]+){0,11}"),
        SCHEMA = Pattern.compile("[A-Za-z0-9_]{1,64}"),
        SQL_FILE = Pattern.compile("(?:data/sql|modules/[A-Za-z0-9_.\\-]+)(?:/[A-Za-z0-9_.\\-]+){1,8}\\.sql"),
        PLACEHOLDER = Pattern.compile("\\{([a-z]+)(?::([a-z_0-9]+))?\\}");

    /** What the build steps themselves decide; a recipe's options leave these alone (runtime/server_recipe.py, OWN_OPTIONS). */
    private static final Set<String> OWN_OPTIONS = new HashSet<>(Arrays.asList("CMAKE_BUILD_TYPE", "CMAKE_INSTALL_PREFIX", "CMAKE_C_COMPILER",
        "CMAKE_CXX_COMPILER", "CMAKE_TOOLCHAIN_FILE", "CMAKE_C_COMPILER_LAUNCHER", "CMAKE_CXX_COMPILER_LAUNCHER", "CMAKE_C_LINKER_LAUNCHER",
        "CMAKE_CXX_LINKER_LAUNCHER", "GIT_EXECUTABLE", "CONF_DIR", "BUILD_TESTING"));

    /** A module the server's own repository does not hold: a repository of its own, at an exact commit. */
    public static final class Module {
        public final String name, repository, commit;
        Module(String name, String repository, String commit) { this.name = name; this.repository = repository; this.commit = commit; }
        /** Where it stands below the server's source. */
        public String path() { return "modules/" + name; }
    }

    public final String id, label, summary, engine, repository, commit;
    /** Modules from repositories of their own, in the recipe's order. */
    public final List<Module> modules;
    /** Names of the patches the recipe carries for its source. */
    public final List<String> patches;
    /** "bundle" (the APK carries it) or "build" (built on this device from the kit it names, when it names one). */
    public final String programsFrom, kit;
    /** "bundle" or "source" (unpacked from the stored source the programs were built from). */
    public final String contentFrom;
    public final List<String> include, clientKinds, dbcSources, terrainSources, notes;
    public final int questLogSlots, containerSlots;
    public final String defaultClient, collation;
    /** The document exactly as shipped or imported. */
    public final String json;

    private ServerRecipe(String json, Map<String, Object> document) throws IOException {
        this.json = json;
        for (String key : document.keySet()) if (!FIELDS.contains(key)) throw invalid("unknown field " + key);
        if (whole(document, "formatVersion", 1, 1) != 1 || !SCOPE.equals(document.get("scope"))) throw invalid("this is not a server recipe this version reads");
        id = matching(document, "id", ID);
        label = text(document, "label", 40, false);
        summary = text(document, "summary", 240, true);
        engine = choice(document, "engine", Arrays.asList(AZEROTHCORE, STOCK_ENGINE));
        Map<String, Object> source = object(document, "source", "repository", "commit", "modules?");
        repository = text(source, "repository", 140, true);
        commit = text(source, "commit", 40, true);
        if (!repository.isEmpty() && !REPOSITORY.matcher(repository).matches()) throw invalid("invalid repository");
        if (!commit.isEmpty() && !COMMIT.matcher(commit).matches()) throw invalid("a commit is its 40 hexadecimal digits");
        modules = modules(source.get("modules"));
        patches = build(document);
        Map<String, Object> programs = object(document, "programs", "from", "kit?");
        programsFrom = choice(programs, "from", Arrays.asList("bundle", "build"));
        kit = programs.containsKey("kit") ? matching(programs, "kit", ID) : "";
        Map<String, Object> content = object(document, "content", "from", "include?", "place?");
        contentFrom = choice(content, "from", Arrays.asList("bundle", "source"));
        include = content.containsKey("include") ? strings(content, "include", 64) : Collections.emptyList();
        for (String item : include) if (!INCLUDE.matcher(item).matches() || Arrays.asList(item.split("/")).contains("..")) throw invalid("invalid content paths");
        if ("source".equals(contentFrom) && include.isEmpty()) throw invalid("content from the source names its folders");
        if (content.containsKey("place")) {
            Object place = content.get("place");
            if (!(place instanceof Map) || ((Map<?, ?>) place).size() > 32) throw invalid("invalid placed content");
            for (Map.Entry<?, ?> row : ((Map<?, ?>) place).entrySet())
                if (!(row.getValue() instanceof String) || !below((String) row.getValue(), PLACE_FROM) || !below(String.valueOf(row.getKey()), PLACE_TO))
                    throw invalid("invalid placed content");
        }
        Map<String, Object> compatibility = object(document, "compatibility", "clientBuild", "questLogSlots", "containerSlots");
        whole(compatibility, "clientBuild", 12340, 12340);
        questLogSlots = whole(compatibility, "questLogSlots", 1, 2048);
        containerSlots = whole(compatibility, "containerSlots", 1, 512);
        Map<String, Object> clients = object(document, "clients", "kinds", "default");
        clientKinds = some(clients, "kinds", Arrays.asList(OWN_CLIENT, WINDOWS_CLIENT));
        defaultClient = choice(clients, "default", clientKinds);
        Map<String, Object> world = object(document, "world", "dbc", "terrain");
        dbcSources = some(world, "dbc", DBC);
        terrainSources = some(world, "terrain", TERRAIN);
        Map<String, Object> database = object(document, "database", "collation", "aliases?", "skip?");
        collation = choice(database, "collation", COLLATIONS);
        aliases(database.get("aliases"));
        if (database.containsKey("skip"))
            for (String name : strings(database, "skip", 256))
                if (!SQL_FILE.matcher(name).matches() || Arrays.asList(name.split("/")).contains("..")) throw invalid("invalid skipped SQL file " + name);
        configuration(document.get("configuration"));
        notes = document.containsKey("notes") ? strings(document, "notes", 32) : Collections.emptyList();
        for (String note : notes) if (note.length() > 1000 || !printable(note)) throw invalid("invalid notes");
    }

    /** A recipe document, checked as a whole; anything it does not know is refused. */
    public static ServerRecipe parse(String json) throws IOException {
        Object value = CompanionJson.parse(json, MAX_BYTES, "Server recipe");
        if (!(value instanceof Map)) throw invalid("the file is not a JSON object");
        @SuppressWarnings("unchecked") Map<String, Object> document = (Map<String, Object>) value;
        return new ServerRecipe(json, document);
    }

    /**
     * What identifies this server's version when its source is at this commit: the commit itself, or with modules of
     * their own a hash over that and theirs (runtime/server_recipe.py, Recipe.revision).
     */
    public String revision(String commit) throws IOException {
        if (commit == null || !COMMIT.matcher(commit).matches()) throw new IOException("Choose the source " + label + " is built from first (Setup → step 1)");
        if (modules.isEmpty()) return commit;
        List<Module> sorted = new ArrayList<>(modules);
        sorted.sort((a, b) -> a.name.compareTo(b.name));
        StringBuilder text = new StringBuilder("azerrothmulti-server-revision-v1\n").append(commit).append('\n');
        for (Module module : sorted)
            text.append(module.name).append('\t').append(module.repository.toLowerCase(java.util.Locale.ROOT)).append('\t').append(module.commit).append('\n');
        try {
            StringBuilder hash = new StringBuilder();
            for (byte value : java.security.MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                hash.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
            return hash.substring(0, 40);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 unavailable", impossible); }
    }

    public boolean stockEngine() { return STOCK_ENGINE.equals(engine); }
    public boolean bundled() { return "bundle".equals(programsFrom); }
    public boolean ownClient() { return clientKinds.contains(OWN_CLIENT); }
    public boolean windowsClient() { return clientKinds.contains(WINDOWS_CLIENT); }
    /** The layout every 3.3.5a client and an unmodified AzerothCore server have. */
    public boolean standardLayout() { return questLogSlots == 25 && containerSlots == 36; }

    /** The document the guest helper takes with every server command: this recipe and the exact revision that runs. */
    public String selection(String serverRevision) throws IOException {
        if (serverRevision == null || !COMMIT.matcher(serverRevision).matches()) throw new IOException("The profile's server revision is unknown");
        return "{\"formatVersion\": 1, \"scope\": \"" + SELECTION_SCOPE + "\", \"serverRevision\": \"" + serverRevision + "\", \"recipe\": " + json.trim() + "}\n";
    }

    private static boolean below(String path, Pattern pattern) {
        return pattern.matcher(path).matches() && !Arrays.asList(path.split("/")).contains("..");
    }

    private static List<Module> modules(Object value) throws IOException {
        if (value == null) return Collections.emptyList();
        if (!(value instanceof List) || ((List<?>) value).size() > 64) throw invalid("invalid modules");
        List<Module> rows = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Object row : (List<?>) value) {
            Map<String, Object> module = object(Collections.singletonMap("module", row), "module", "name", "repository", "commit");
            String name = matching(module, "name", MODULE);
            if (name.replace(".", "").isEmpty() || !names.add(name.toLowerCase(java.util.Locale.ROOT))) throw invalid("a module is named twice, or badly");
            rows.add(new Module(name, matching(module, "repository", REPOSITORY), matching(module, "commit", COMMIT)));
        }
        return Collections.unmodifiableList(rows);
    }

    /** The recipe's CMake options and patches, checked; the guest reads them from the document. Returns the patches' names. */
    private static List<String> build(Map<String, Object> document) throws IOException {
        if (!document.containsKey("build")) return Collections.emptyList();
        Map<String, Object> build = object(document, "build", "options?", "patches?");
        Set<String> options = new HashSet<>();
        if (build.containsKey("options")) for (String option : strings(build, "options", 64)) {
            Matcher found = OPTION.matcher(option);
            if (!found.matches() || !printable(option) || OWN_OPTIONS.contains(found.group(1)) || found.group(1).startsWith("FETCHCONTENT_"))
                throw invalid("build option not allowed: " + option.substring(0, Math.min(80, option.length())));
            if (!options.add(found.group(1))) throw invalid("a build option is set twice");
        }
        List<String> names = new ArrayList<>();
        Object patches = build.get("patches");
        if (patches == null) return names;
        if (!(patches instanceof List) || ((List<?>) patches).size() > 64) throw invalid("invalid patches");
        long bytes = 0;
        for (Object row : (List<?>) patches) {
            Map<String, Object> patch = object(Collections.singletonMap("patch", row), "patch", "name", "directory", "text");
            String name = matching(patch, "name", PATCH);
            Object directory = patch.get("directory"), text = patch.get("text");
            if (!(directory instanceof String) || !below((String) directory, FOLDER) || !(text instanceof String) || !((String) text).endsWith("\n")
                    || !printable(((String) text).replace("\n", "").replace("\t", "").replace("\r", "")) || names.contains(name))
                throw invalid("a patch has a name of its own, a directory and its text");
            bytes += ((String) text).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes > 128 << 10) throw invalid("the patches are too large");
            names.add(name);
        }
        return Collections.unmodifiableList(names);
    }

    /** Database names in the server's SQL that stand for one of the app's four (its author's own database). */
    private static void aliases(Object value) throws IOException {
        if (value == null) return;
        if (!(value instanceof Map) || ((Map<?, ?>) value).size() > 32) throw invalid("invalid database aliases");
        for (Map.Entry<?, ?> alias : ((Map<?, ?>) value).entrySet()) {
            String name = String.valueOf(alias.getKey());
            if (!SCHEMA.matcher(name).matches() || DATABASES.contains(name) || !DATABASES.contains(alias.getValue())) throw invalid("invalid database alias " + name);
        }
    }

    private static void configuration(Object value) throws IOException {
        if (!(value instanceof Map) || ((Map<?, ?>) value).size() > 128) throw invalid("configuration maps files to settings");
        int count = 0;
        for (Map.Entry<?, ?> file : ((Map<?, ?>) value).entrySet()) {
            String name = String.valueOf(file.getKey());
            boolean environment = "environment".equals(name);
            if (!environment && !FILE.matcher(name).matches() || !(file.getValue() instanceof Map)) throw invalid("configuration names no such file: " + name);
            for (Map.Entry<?, ?> setting : ((Map<?, ?>) file.getValue()).entrySet()) {
                String key = String.valueOf(setting.getKey());
                if (++count > 512 || !(setting.getValue() instanceof String) || !(environment ? VARIABLE : KEY).matcher(key).matches()) throw invalid("invalid setting " + key);
                String text = (String) setting.getValue();
                if (text.length() > 1024 || !printable(text)) throw invalid("invalid setting " + key);
                for (Matcher found = PLACEHOLDER.matcher(text); found.find();) {
                    boolean folder = Arrays.asList("content", "data", "state").contains(found.group(1)) && found.group(2) == null;
                    if (!folder && !("db".equals(found.group(1)) && DATABASES.contains(found.group(2)))) throw invalid("unknown placeholder " + found.group());
                }
            }
        }
    }

    private static IOException invalid(String reason) { return new IOException("Server recipe: " + reason); }

    private static boolean printable(String text) {
        return text.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
            || Character.getType(c) == Character.SURROGATE || Character.getType(c) == Character.UNASSIGNED || c == 0x2028 || c == 0x2029);
    }

    /** An object holding exactly these fields; a name ending in "?" may be absent. */
    private static Map<String, Object> object(Map<String, Object> parent, String name, String... fields) throws IOException {
        Object value = parent.get(name);
        if (!(value instanceof Map)) throw invalid(name + " is missing");
        @SuppressWarnings("unchecked") Map<String, Object> object = new LinkedHashMap<>((Map<String, Object>) value);
        Set<String> known = new HashSet<>();
        for (String field : fields) {
            boolean optional = field.endsWith("?");
            String key = optional ? field.substring(0, field.length() - 1) : field;
            known.add(key);
            if (!optional && !object.containsKey(key)) throw invalid(name + " has no " + key);
        }
        for (String key : object.keySet()) if (!known.contains(key)) throw invalid("unknown field " + name + "." + key);
        return object;
    }

    private static String text(Map<String, Object> object, String key, int maximum, boolean empty) throws IOException {
        Object value = object.get(key);
        if (!(value instanceof String) || ((String) value).length() > maximum || !printable((String) value) || !empty && ((String) value).trim().isEmpty())
            throw invalid("invalid " + key);
        return (String) value;
    }

    private static String matching(Map<String, Object> object, String key, Pattern pattern) throws IOException {
        String value = text(object, key, 200, false);
        if (!pattern.matcher(value).matches()) throw invalid("invalid " + key);
        return value;
    }

    private static String choice(Map<String, Object> object, String key, List<String> allowed) throws IOException {
        String value = text(object, key, 60, false);
        if (!allowed.contains(value)) throw invalid(key + " must be one of " + String.join(", ", allowed));
        return value;
    }

    private static List<String> strings(Map<String, Object> object, String key, int maximum) throws IOException {
        Object value = object.get(key);
        if (!(value instanceof List) || ((List<?>) value).size() > maximum) throw invalid("invalid " + key);
        List<String> result = new ArrayList<>();
        for (Object item : (List<?>) value) {
            if (!(item instanceof String)) throw invalid("invalid " + key);
            result.add((String) item);
        }
        return Collections.unmodifiableList(result);
    }

    private static List<String> some(Map<String, Object> object, String key, List<String> allowed) throws IOException {
        List<String> chosen = strings(object, key, allowed.size());
        if (chosen.isEmpty() || new HashSet<>(chosen).size() != chosen.size() || !allowed.containsAll(chosen))
            throw invalid(key + " must list some of " + String.join(", ", allowed));
        return chosen;
    }

    private static int whole(Map<String, Object> object, String key, int low, int high) throws IOException {
        Object value = object.get(key);
        if (!(value instanceof Double) || (Double) value != Math.rint((Double) value) || (Double) value < low || (Double) value > high) throw invalid("invalid " + key);
        return ((Double) value).intValue();
    }

    @Override public String toString() { return id; }
}
