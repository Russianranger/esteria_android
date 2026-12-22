package io.github.russianranger.esteria.core.server;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How much of the device a profile's servers may take, from what their makers set (0) to the least (3). The app
 * starts with what the device's memory allows and goes one level down each time Android ends a session for memory;
 * a level its owner chose is left alone. What a level limits is decided where the configuration is written
 * (runtime/esteria_server.py, LOAD_LIMITS). One small record per profile; without one the level is automatic.
 */
public final class ServerLoad {
    public static final int FULL = 0, LEAST = 3, AUTOMATIC = -1;
    public static final String FILE = "state/server-load.properties";
    private static final int MAX_FILE = 4096, MAX_REASON = 300, MAX_CONFIGURATION = 4 << 20;
    private static final String[] LABELS = {"Full", "Reduced", "Light", "Least"};
    private static final String[] MEANINGS = {
        "what the server's makers set, with at most 80 computer players where they set no number",
        "at most 40 computer players, 150 wandering bots and 1,000 auctions per house",
        "at most 20 computer players, 75 wandering bots and 500 auctions per house; one map thread",
        "no computer players or wandering bots, at most 200 auctions per house; one map thread"};

    private final int chosen, steps, start;
    /** Why the level went down last, in words, and when (epoch milliseconds, 0 for never). */
    public final String reason;
    public final long at;
    /** The last ending of the app that was judged, so no ending counts twice (epoch milliseconds). */
    public final long judged;

    private ServerLoad(int chosen, int steps, int start, String reason, long at, long judged) {
        this.chosen = chosen; this.steps = steps; this.start = start; this.reason = reason; this.at = at; this.judged = judged;
    }

    /** The level an untouched profile starts with on a device with this much memory. */
    public static int start(long totalBytes) {
        long tenths = totalBytes / (((long) 1 << 30) / 10);
        return tenths >= 100 ? FULL : tenths >= 65 ? 1 : tenths >= 45 ? 2 : LEAST;
    }

    /** This profile's level now. A record that cannot be read counts as none: the level is automatic again. */
    public static ServerLoad read(Path root, long totalBytes) {
        int start = start(totalBytes);
        Path path = root.resolve(FILE);
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_FILE) return new ServerLoad(AUTOMATIC, 0, start, "", 0, 0);
            Properties values = new Properties();
            values.load(new StringReader(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)));
            int chosen = number(values, "level", AUTOMATIC, LEAST), steps = number(values, "steps", 0, LEAST);
            return new ServerLoad(chosen, steps, start, clean(values.getProperty("reason", "")), time(values, "at"), time(values, "judged"));
        } catch (IOException | IllegalArgumentException unreadable) { return new ServerLoad(AUTOMATIC, 0, start, "", 0, 0); }
    }

    /** What the next start uses. */
    public int level() { return chosen >= 0 ? chosen : Math.min(LEAST, start + steps); }
    public boolean automatic() { return chosen < 0; }
    /** How many times the level went down for memory since it was last chosen. */
    public int steps() { return steps; }

    public static String label(int level) { return LABELS[level]; }
    public static String meaning(int level) { return MEANINGS[level]; }

    /** The owner's choice: a level, or {@link #AUTOMATIC}, which starts over from the device's memory. */
    public static void choose(Path root, int level, long totalBytes) throws IOException {
        if (level < AUTOMATIC || level > LEAST) throw new IOException("Unknown server load");
        ServerLoad before = read(root, totalBytes);
        write(root, level, 0, "", 0, before.judged);
    }

    /** What a level limits, and the least it leaves ({@code LOAD_LIMITS} in runtime/esteria_server.py). */
    private static final Pattern LIMITED = Pattern.compile("(?m)^[ \\t]*(?:((?:AiPlayerbot|Playerbots)\\.MaxRandomBots|NpcBot\\.WanderingBots\\.Continents\\.Count)"
        + "|(Auctionator\\.(?:Alliance|Horde|Neutral)Seller\\.MaxAuctions)|(MapUpdate\\.Threads))[ \\t]*=[ \\t]*\"?([0-9]{1,9})");

    /** Whether a lighter load would change anything for the server configured in this folder (worldserver.conf, modules/*.conf). */
    public static boolean reducible(Path configuration) {
        List<Path> files = new ArrayList<>();
        files.add(configuration.resolve("worldserver.conf"));
        try (DirectoryStream<Path> modules = Files.newDirectoryStream(configuration.resolve("modules"), "*.conf")) { for (Path file : modules) files.add(file); }
        catch (IOException none) { /* A server without modules. */ }
        for (Path file : files) try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_CONFIGURATION) continue;
            for (Matcher found = LIMITED.matcher(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)); found.find();)
                if (Long.parseLong(found.group(4)) > (found.group(2) != null ? 200 : found.group(3) != null ? 1 : 0)) return true;
        } catch (IOException unreadable) { /* It says nothing. */ }
        return false;
    }

    /**
     * Android ended a session for memory at {@code at}: the next start takes one level less. False when it stays: the
     * owner chose the level, nothing less is left, or it would change nothing ({@code possible}). The ending is noted
     * as judged either way.
     */
    public static boolean lighter(Path root, long totalBytes, String reason, long at, boolean possible) throws IOException {
        ServerLoad before = read(root, totalBytes);
        boolean lower = possible && before.automatic() && before.level() < LEAST;
        if (lower) write(root, AUTOMATIC, before.steps + 1, clean(reason), at, Math.max(before.judged, at));
        else write(root, before.chosen, before.steps, before.reason, before.at, Math.max(before.judged, at));
        return lower;
    }

    private static void write(Path root, int chosen, int steps, String reason, long at, long judged) throws IOException {
        Properties values = new Properties();
        values.setProperty("level", Integer.toString(chosen));
        values.setProperty("steps", Integer.toString(steps));
        values.setProperty("reason", reason);
        values.setProperty("at", Long.toString(at));
        values.setProperty("judged", Long.toString(judged));
        StringWriter text = new StringWriter();
        values.store(text, null);
        Path path = root.resolve(FILE);
        Files.createDirectories(path.getParent());
        Path temporary = path.resolveSibling(".server-load." + UUID.randomUUID() + ".properties");
        try {
            Files.write(temporary, text.toString().getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"));
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static int number(Properties values, String name, int least, int most) {
        int value = Integer.parseInt(values.getProperty(name, Integer.toString(least)).trim());
        if (value < least || value > most) throw new IllegalArgumentException(name);
        return value;
    }
    private static long time(Properties values, String name) { return Math.max(0, Long.parseLong(values.getProperty(name, "0").trim())); }
    private static String clean(String value) {
        String text = value == null ? "" : value.replaceAll("\\p{Cntrl}+", " ").trim();
        return text.length() > MAX_REASON ? text.substring(0, MAX_REASON) : text;
    }
}
