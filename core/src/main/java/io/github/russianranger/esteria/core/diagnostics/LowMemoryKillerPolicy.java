package io.github.russianranger.esteria.core.diagnostics;

import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The device's low-memory killer tuning, as far as getprop shows it to an app: the lmkd thresholds decide
 * when a foreground app may be killed with memory still available (complete memory stall, thrashing, swap
 * utilisation), so a support bundle that holds them can tell which of those can apply. Only fixed lmkd
 * property names and plain values are kept.
 */
public final class LowMemoryKillerPolicy {
    public static final int MAX_ENTRIES = 48;
    private static final Pattern LINE = Pattern.compile("\\[([a-z0-9_.]{1,96})\\]: \\[([^\\]]{0,128})\\]");
    private static final Pattern NAME = Pattern.compile(
        "ro\\.lmk\\.[a-z0-9_]{1,48}|ro\\.config\\.low_ram|sys\\.lmk\\.[a-z0-9_]{1,48}|persist\\.device_config\\.lmkd_native\\.[a-z0-9_]{1,48}");
    private static final Pattern VALUE = Pattern.compile("[A-Za-z0-9_.,:-]{0,96}");

    private LowMemoryKillerPolicy() { }

    /** The lmkd entries of getprop's "[name]: [value]" listing, sorted by name; others are ignored. */
    public static Map<String, String> parse(String listing) {
        Map<String, String> result = new TreeMap<>();
        if (listing == null) return result;
        for (String line : listing.split("\n")) {
            Matcher matcher = LINE.matcher(line.trim());
            if (!matcher.matches() || !NAME.matcher(matcher.group(1)).matches() || !VALUE.matcher(matcher.group(2)).matches()) continue;
            if (result.size() >= MAX_ENTRIES) break;
            result.put(matcher.group(1), matcher.group(2));
        }
        return result;
    }
}
