package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.core.profile.ServerProfile;
import io.github.russianranger.esteria.core.server.ServerConfigFile;
import io.github.russianranger.esteria.core.server.ServerConfigOverrides;
import io.github.russianranger.esteria.core.server.ServerConfigRules;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The owner's server settings: where the active profile's rendered configuration is, the reviewed policy,
 * the saved choices, and the document the next server session reads. The rendered files themselves are never
 * changed. Saved choices live in the profile-owned {@code state}, so each profile keeps its own. */
public final class ServerSettingsStore {
    private static final String PREFERENCES = "server-settings", WORK = "work";
    private static final Pattern GENERATION = Pattern.compile("generations/[0-9a-f]{64}");
    public static final String DOCUMENT = "world-overrides.json";
    /** Where the Esteria profile's guest helper renders its configuration (runtime/esteria_server.py configure). */
    static final String ESTERIA_CONFIGURATION = "state/server-work/state/config";
    private static final Map<ServerProfile, ServerConfigRules> cachedRules = new ConcurrentHashMap<>();

    private ServerSettingsStore() { }

    /** Called when a verified server session begins, so settings can be browsed without starting one. */
    static void rememberWork(Context context, Path work) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString(WORK, work.toString()).apply();
    }

    public static Path saved(Context context) {
        return context.getFilesDir().toPath().resolve("state/server-settings/world-settings.tsv");
    }

    public static ServerConfigOverrides overrides(Context context) throws IOException {
        return ServerConfigOverrides.read(saved(context));
    }

    /**
     * The directory with the active profile's worldserver.conf and modules/*.conf, or null before there is one:
     * the stock session's active generation (written at its first start), or the configuration the Esteria
     * profile's Prepare writes (and every Esteria start renders again), so no server needs to run to read it.
     */
    public static Path configurations(Context context, ServerProfile profile) throws IOException {
        return profile.isStock() ? activeGeneration(context) : esteriaConfiguration(context);
    }

    /** Esteria's rendered configuration, or null before Setup → Prepare wrote it. */
    static Path esteriaConfiguration(Context context) throws IOException {
        Path root = context.getFilesDir().getCanonicalFile().toPath(), config = root.resolve(ESTERIA_CONFIGURATION);
        if (!Files.isDirectory(config, LinkOption.NOFOLLOW_LINKS) || !config.toRealPath().equals(config)) return null;
        return Files.isRegularFile(config.resolve("worldserver.conf"), LinkOption.NOFOLLOW_LINKS) ? config : null;
    }

    /** The active configuration generation, or null before the local world has started once. */
    public static Path activeGeneration(Context context) throws IOException {
        String remembered = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(WORK, null);
        if (remembered == null) return null;
        Path root = context.getFilesDir().getCanonicalFile().toPath(), work = Paths.get(remembered);
        if (!work.isAbsolute() || !work.normalize().equals(work) || !work.startsWith(root) || work.equals(root)) return null;
        Path current = work.resolve("state/config/current");
        if (!Files.isSymbolicLink(current)) return null;
        String target = Files.readSymbolicLink(current).toString();
        if (!GENERATION.matcher(target).matches()) return null;
        Path generation = work.resolve("state/config").resolve(target);
        if (!Files.isDirectory(generation, LinkOption.NOFOLLOW_LINKS) || !generation.toRealPath().equals(generation)) return null;
        return generation;
    }

    /** worldserver.conf, then playerbots, then the other module files, by name. */
    public static List<String> files(Path generation, ServerConfigRules rules) throws IOException {
        List<String> names = new ArrayList<>();
        if (Files.isRegularFile(generation.resolve("worldserver.conf"), LinkOption.NOFOLLOW_LINKS)) names.add("worldserver.conf");
        Path modules = generation.resolve("modules");
        List<String> others = new ArrayList<>();
        if (Files.isDirectory(modules, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(modules, "*.conf")) {
                for (Path path : stream) {
                    String name = "modules/" + path.getFileName();
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && rules.fileAllowed(name) && others.size() < 128) others.add(name);
                }
            }
        }
        Collections.sort(others);
        if (others.remove("modules/playerbots.conf")) names.add("modules/playerbots.conf");
        names.addAll(others);
        return names;
    }

    public static ServerConfigFile read(Path generation, String name, ServerConfigRules rules) throws IOException {
        if (!rules.fileAllowed(name)) throw new IOException("Unknown server configuration file");
        return ServerConfigFile.read(generation.resolve(name), name);
    }

    /** The profile's policy, packaged with its guest helpers: the same document the guest enforces. */
    public static ServerConfigRules rules(Context context, ServerProfile profile) throws IOException {
        ServerConfigRules rules = cachedRules.get(profile);
        if (rules != null) return rules;
        String asset = profile.isStock() ? "server-session/world-config-policy.json" : "esteria-server/world-config-policy.json";
        try (InputStream input = context.getAssets().open(asset)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] block = new byte[8192];
            for (int count; (count = input.read(block)) != -1;) { out.write(block, 0, count); if (out.size() > 65536) throw new IOException("Policy too large"); }
            JSONObject policy = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            if (policy.getInt("formatVersion") != 1 || !"esteria-world-config-overrides-policy".equals(policy.getString("scope")))
                throw new IOException("Unknown server settings policy");
            // The stock document predates profiles; the other names the kind of server it is for, not one of them.
            if (!profile.isStock() && !"azerothcore".equals(policy.optString("profile")))
                throw new IOException("Server settings policy belongs to another profile");
            Map<String, String> defaults = new HashMap<>();
            JSONObject launch = policy.getJSONObject("launchDefaults");
            for (java.util.Iterator<String> keys = launch.keys(); keys.hasNext();) { String key = keys.next(); defaults.put(key, launch.getString(key)); }
            rules = new ServerConfigRules(policy.getInt("maxOverrides"), policy.getInt("maxValueLength"),
                Pattern.compile(policy.getString("filePattern")), strings(policy.getJSONArray("protectedKeys")),
                patterns(policy.getJSONArray("protectedPatterns")), strings(policy.getJSONArray("heavyKeys")),
                patterns(policy.getJSONArray("heavyPatterns")), defaults);
        } catch (JSONException | RuntimeException error) {
            throw new IOException("Invalid server settings policy", error);
        }
        cachedRules.put(profile, rules);
        return rules;
    }

    private static Set<String> strings(JSONArray array) throws JSONException {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < array.length(); i++) out.add(array.getString(i));
        return out;
    }

    private static List<Pattern> patterns(JSONArray array) throws JSONException {
        List<Pattern> out = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) out.add(Pattern.compile(array.getString(i)));
        return out;
    }

    /** The document for the next session, or null when nothing was changed. */
    static byte[] sessionDocument(Context context) throws IOException {
        ServerConfigOverrides overrides = overrides(context);
        if (overrides.count() == 0) return null;
        try {
            JSONArray settings = new JSONArray();
            for (Map.Entry<String, Map<String, String>> file : overrides.all().entrySet())
                for (Map.Entry<String, String> setting : file.getValue().entrySet())
                    settings.put(new JSONObject().put("file", file.getKey()).put("key", setting.getKey()).put("value", setting.getValue()));
            JSONObject document = new JSONObject().put("formatVersion", 1).put("scope", "esteria-world-config-overrides").put("settings", settings);
            return (document.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        } catch (JSONException error) {
            throw new IOException("Cannot write server settings", error);
        }
    }

    /** Support facts: the owner's chosen settings for the next start, names and values, bounded. */
    public static void supportFacts(Context context, Map<String, String> facts) {
        try {
            ServerConfigOverrides overrides = overrides(context);
            facts.put("server.settings.nextStart.count", Integer.toString(overrides.count()));
            if (overrides.count() == 0) return;
            StringBuilder shown = new StringBuilder();
            for (Map<String, String> settings : overrides.all().values())
                for (Map.Entry<String, String> setting : settings.entrySet()) {
                    String item = setting.getKey() + "=" + setting.getValue();
                    if (shown.length() + item.length() + 2 > 1800) { shown.append("; …"); break; }
                    if (shown.length() > 0) shown.append("; ");
                    shown.append(item);
                }
            facts.put("server.settings.nextStart", shown.toString());
        } catch (IOException | RuntimeException unavailable) {
            facts.put("server.settings.nextStart.count", "unreadable");
        }
    }
}
