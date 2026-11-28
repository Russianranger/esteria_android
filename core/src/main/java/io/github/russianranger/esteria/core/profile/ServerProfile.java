package io.github.russianranger.esteria.core.profile;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * A server profile the launcher can run: one server fork, its paired client build and their
 * content rules. Only one profile is active at a time. Each owns its client link or import,
 * database, prepared world, settings, Wine prefix, logs and the runtimes built from its
 * server or client source; the launcher, PRoot, Wine, the MySQL engine, bridges, Turnip and
 * shader tools are shared.
 */
public final class ServerProfile {
    /** Stock 3.3.5a world on the pinned EsteriaWoW server; the original non-custom setup. */
    public static final ServerProfile STOCK = new ServerProfile("stock-3.3.5a", "Stock 3.3.5a",
            "Stock 3.3.5a world, pinned server, 25 quest slots", "");
    /** EsteriaWoW custom fork with its paired Esteria client (1000 quest slots). */
    public static final ServerProfile ESTERIA = new ServerProfile("esteria-custom", "Esteria custom",
            "EsteriaWoW custom fork with the Esteria client, 1000 quest slots", "profiles/esteria-custom/");
    public static final List<ServerProfile> ALL = Collections.unmodifiableList(Arrays.asList(STOCK, ESTERIA));

    public final String id, label, summary;
    private final String assetPrefix;

    private ServerProfile(String id, String label, String summary, String assetPrefix) {
        this.id = id; this.label = label; this.summary = summary; this.assetPrefix = assetPrefix;
    }

    /** APK asset path of a profile-specific provider or helper set; stock keeps its original paths. */
    public String asset(String name) {
        if (name == null || name.isEmpty() || name.startsWith("/") || name.contains("..") || name.contains("\\"))
            throw new IllegalArgumentException("Relative asset name required");
        return assetPrefix + name;
    }

    public boolean isStock() { return this == STOCK; }

    public static ServerProfile byId(String id) throws IOException {
        for (ServerProfile profile : ALL) if (profile.id.equals(id)) return profile;
        throw new IOException("Unknown server profile");
    }

    @Override public String toString() { return id; }
}
