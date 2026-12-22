package io.github.russianranger.esteria.core.serverbuild;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small readers for what a build prints and what the device reports. */
public final class BuildText {
    private BuildText() { }

    private static final Pattern NINJA = Pattern.compile("^\\[(\\d+)/(\\d+)\\]\\s*(.*)$");
    private static final Pattern MEMINFO = Pattern.compile("^(MemTotal|MemAvailable):\\s+(\\d+)\\s+kB\\s*$", Pattern.MULTILINE);

    /** Ninja's status line with NINJA_STATUS='[%f/%t] ': finished, total and the edge's description; null otherwise. */
    public static long[] ninjaProgress(String line) {
        Matcher match = NINJA.matcher(line);
        if (!match.matches()) return null;
        try {
            long finished = Long.parseLong(match.group(1)), total = Long.parseLong(match.group(2));
            return total > 0 && finished <= total ? new long[]{finished, total} : null;
        } catch (NumberFormatException tooLarge) { return null; }
    }

    /** The target a ninja status line names, shortened for a status line. */
    public static String ninjaWhat(String line) {
        Matcher match = NINJA.matcher(line);
        if (!match.matches()) return "";
        String what = match.group(3);
        int object = what.lastIndexOf('/');
        if (what.startsWith("Building ") && object > 0) what = what.substring(0, what.indexOf(' ', 9) + 1) + what.substring(object + 1);
        return what.length() > 90 ? what.substring(0, 89) + "…" : what;
    }

    /** {MemTotal, MemAvailable} in bytes from /proc/meminfo, or null when either is missing. */
    public static long[] memInfo(String text) {
        long total = -1, available = -1;
        Matcher match = MEMINFO.matcher(text);
        while (match.find()) {
            long bytes = Long.parseLong(match.group(2)) * 1024;
            if (match.group(1).equals("MemTotal")) total = bytes; else available = bytes;
        }
        return total > 0 && available >= 0 ? new long[]{total, available} : null;
    }

    public static String gib(long bytes) { return String.format(Locale.ROOT, "%.1f GB", bytes / (double) (1L << 30)); }

    /** "40 MB", and from one gigabyte on "1.4 GB". */
    public static String size(long bytes) { return bytes >= 1L << 30 ? gib(bytes) : Math.max(1, bytes >> 20) + " MB"; }

    public static String duration(long millis) {
        long seconds = Math.max(0, millis / 1000);
        if (seconds < 60) return seconds + " s";
        long minutes = seconds / 60;
        if (minutes < 60) return String.format(Locale.ROOT, "%d min %02d s", minutes, seconds % 60);
        return String.format(Locale.ROOT, "%d h %02d min", minutes / 60, minutes % 60);
    }

    /** A JSON string literal. */
    public static String json(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        return out.append('"').toString();
    }
}
