package io.github.russianranger.esteria.core.content;

/**
 * Content identity of the active server profile. This is separate from executable/source pins.
 * {@link #ID} stays the stock profile's identity for stock-only paths; {@link #active()} is the
 * profile the launcher selected at start or after a switch.
 */
public final class ContentProfile {
    public static final String ID = "stock-3.3.5a";
    public static final String LABEL = "Stock 3.3.5a / non-custom";
    public static final String CUSTOM_ID = "esteria-custom";
    private static volatile String active = ID;
    private ContentProfile() { }

    public static String active() { return active; }

    public static void select(String id) {
        if (!ID.equals(id) && !CUSTOM_ID.equals(id)) throw new IllegalArgumentException("Unknown content profile");
        active = id;
    }
}
