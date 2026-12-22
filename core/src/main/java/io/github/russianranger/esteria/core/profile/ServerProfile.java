package io.github.russianranger.esteria.core.profile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A server template a profile can be made from: one server recipe ({@link ServerRecipe}) with its
 * client and content rules. Only one profile is active at a time. Each owns its client link or import,
 * database, prepared world, settings, Wine prefix, logs and the runtimes built from its server or
 * client source; the launcher, PRoot, Wine, the MySQL engine, bridges, Turnip and shader tools are
 * shared. The first two templates are part of the app; the others come from recipes, registered at app
 * start from the APK and from the recipes the owner imported.
 */
public final class ServerProfile {
    /** Stock 3.3.5a world on the pinned EsteriaWoW server; the original non-custom setup. */
    public static final ServerProfile STOCK = new ServerProfile("stock-3.3.5a", "Stock 3.3.5a",
            "Stock 3.3.5a world, pinned server, 25 quest slots");
    /** EsteriaWoW custom fork with its paired Esteria client (1000 quest slots). */
    public static final ServerProfile ESTERIA = new ServerProfile("esteria-custom", "Esteria custom",
            "EsteriaWoW custom fork with the Esteria client, 1000 quest slots");
    private static final List<ServerProfile> BUILT_IN = Collections.unmodifiableList(Arrays.asList(STOCK, ESTERIA));
    private static volatile Map<String, ServerProfile> registered = Collections.emptyMap();

    public final String id, label, summary;
    private volatile ServerRecipe recipe;

    private ServerProfile(String id, String label, String summary) { this.id = id; this.label = label; this.summary = summary; }

    public boolean isStock() { return this == STOCK; }

    /** True for a profile whose recipe is not installed (any more): it is listed, and nothing of it runs. */
    public boolean missing() { return recipe == null && !BUILT_IN.contains(this); }

    /** The template's recipe; the two built-in templates have theirs once the app registered its recipes. */
    public ServerRecipe recipe() throws IOException {
        ServerRecipe current = recipe;
        if (current == null) throw new IOException("The server recipe \"" + label + "\" is not installed. Import its recipe file again (Options → Server recipes).");
        return current;
    }

    /**
     * The recipes this app version ships and the ones the owner imported, in that order. A later recipe
     * never replaces an earlier one of the same id; the built-in templates keep their identity.
     */
    public static synchronized void register(List<ServerRecipe> recipes) {
        Map<String, ServerProfile> next = new LinkedHashMap<>();
        for (ServerRecipe recipe : recipes) {
            ServerProfile builtIn = builtIn(recipe.id);
            if (builtIn != null) { builtIn.recipe = recipe; continue; }
            if (next.containsKey(recipe.id)) continue;
            ServerProfile known = registered.get(recipe.id);
            // The same object while its document is the same, so an active profile's template stays itself.
            if (known == null || known.recipe == null || !known.recipe.json.equals(recipe.json)) {
                known = new ServerProfile(recipe.id, recipe.label, recipe.summary);
                known.recipe = recipe;
            }
            next.put(recipe.id, known);
        }
        registered = Collections.unmodifiableMap(next);
    }

    private static ServerProfile builtIn(String id) {
        for (ServerProfile profile : BUILT_IN) if (profile.id.equals(id)) return profile;
        return null;
    }

    /** Every template a profile can be made from, the built-in ones first. */
    public static List<ServerProfile> all() {
        List<ServerProfile> all = new ArrayList<>(BUILT_IN);
        all.addAll(registered.values());
        return Collections.unmodifiableList(all);
    }

    public static ServerProfile byId(String id) throws IOException {
        ServerProfile builtIn = builtIn(id), known = registered.get(id);
        if (builtIn != null) return builtIn;
        if (known != null) return known;
        throw new IOException("Unknown server profile");
    }

    /** For a stored profile: its template, or a placeholder that names the recipe it needs. */
    static ServerProfile stored(String id) {
        try { return byId(id); }
        catch (IOException unknown) { return new ServerProfile(id, id, "Its server recipe is not installed"); }
    }

    @Override public String toString() { return id; }
}
