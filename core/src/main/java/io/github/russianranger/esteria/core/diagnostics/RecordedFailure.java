package io.github.russianranger.esteria.core.diagnostics;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one line a person needs from a recorded failure. The app records failures as a chain,
 * {@code "\nfailure=java.io.IOException: message\n at …\ncause=…"}, and older records as a plain
 * {@code "java.io.IOException: message\n at …"}: either reads as {@code "message"} here. Setup shows
 * this line; the whole record stays in the support bundle.
 */
public final class RecordedFailure {
    private RecordedFailure() { }

    /** "failure=", "cause=", "suppressed=": how the record names each link of the chain. */
    private static final Pattern RELATION = Pattern.compile("^[a-z][a-z-]{0,23}=");
    /** A Java class name ending in Exception, Error, Throwable or Unavailable, then ": " or the end of the line. */
    private static final Pattern THROWABLE = Pattern.compile("^[A-Za-z_$][A-Za-z0-9_.$]*(Exception|Error|Throwable|Unavailable)(: |$)");

    /** The first message in the record without its relation or exception class, at most {@code limit} characters. */
    public static String message(String recorded, int limit) {
        if (recorded == null || recorded.isEmpty() || limit <= 0) return "";
        for (String line : recorded.split("\r?\n")) {
            String text = line.trim();
            if (text.isEmpty() || text.startsWith("at ") || text.startsWith("[") || text.startsWith("...")) continue;
            text = RELATION.matcher(text).replaceFirst("");
            // A wrapped failure repeats its classes: "ExecutionException: java.io.IOException: message".
            for (int i = 0; i < 4; i++) {
                Matcher name = THROWABLE.matcher(text);
                if (!name.find()) break;
                text = text.substring(name.end()).trim();
            }
            if (text.isEmpty() || text.equals("null")) continue;
            return text.length() > limit ? text.substring(0, limit) + "…" : text;
        }
        return "";
    }
}
