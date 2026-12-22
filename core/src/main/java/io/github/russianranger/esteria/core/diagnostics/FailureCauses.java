package io.github.russianranger.esteria.core.diagnostics;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Why a server, its database step or its build failed, in a sentence, and what to do about it: read from the
 * program's own last words. A log that says nothing known keeps speaking for itself; nothing here guesses.
 */
public final class FailureCauses {
    /** What went wrong and the way out. {@link #id} stays the same between versions, for a screen's buttons and the log. */
    public static final class Cause {
        public final String id, text, fix;
        Cause(String id, String text, String fix) { this.id = id; this.text = text; this.fix = fix; }
        /** "Text. Fix" */
        @Override public String toString() { return text + ". " + fix; }
    }

    /** One known failure: its last words, and its texts, in which {@code $1} and {@code $2} stand for what the words name. */
    private static final class Rule {
        final String id, text, fix;
        final Pattern words;
        Rule(String id, String words, String text, String fix) { this.id = id; this.words = Pattern.compile(words); this.text = text; this.fix = fix; }
    }

    public static final String MEMORY = "memory", STORAGE = "storage", DOWNLOAD = "download", TABLES = "tables", MAPS = "maps", DATABASE = "database", CONTENT = "content",
        PORT = "port", CONNECTION = "connection", SETTING = "setting", CHECK = "check", COLLATION = "collation", SQL = "sql",
        LIBRARY = "library", LINK = "link", SOURCE = "source", CONFIGURE = "configure";

    private static final String REPORT = "export the support bundle (Tools) and send it to the people who make this server";
    private static final String MAPS_AGAIN = "Install the maps again (Setup → step 3), from this server's own data folder or from the client its players use";
    private static final String PREPARE_AGAIN = "Prepare again (Setup → step 3). If it repeats, " + REPORT;
    private static final String NO_LIBRARY = "Something in this version asks for a library the app does not have, often one module. Try another version, or tell the app's developer which server it is";
    private static final Rule[] SERVER = {
        new Rule(MEMORY, "(?:authserver|worldserver)[^\\n]{0,40}crashed: SIGKILL|std::bad_alloc",
            "Android ended the server, as it does when memory runs short", "Close other apps, or give the server a lighter load (Options → Server load)"),
        new Rule(STORAGE, "No space left on device|The table '[^']*' is full", "Storage ran out", "Free some space, then start again"),
        // DBCStores.cpp, World.cpp
        new Rule(TABLES, "([A-Za-z0-9_]+\\.dbc)'? exists, (?:and|but) has \\d+ field", "The data table $1 is not the one this server expects", MAPS_AGAIN),
        new Rule(TABLES, "(?:ALL required|Some required) \\*\\.dbc files|Incorrect DataDir value|Unable to determine your DBC Locale",
            "The server does not find all of its data tables (dbc)", MAPS_AGAIN),
        // GridTerrainLoader.cpp, World.cpp
        new Rule(MAPS, "(?:Map|VMap|MMap) file '[^'\\n]*' is from an incompatible|version of the VMap file and the version of this module are different|incompatible map version",
            "The server's maps were made for another version of the server", MAPS_AGAIN),
        new Rule(MAPS, "Failed to find map files for starting areas|Correct \\*\\.map files not found|Unable to load critical files", "The server's maps are missing or incomplete", MAPS_AGAIN),
        // MySQLConnection.cpp, DatabaseLoader.cpp
        new Rule(DATABASE, "Unknown column '([^'\\n]+)'", "The database lacks $1, which this version of the server reads", PREPARE_AGAIN),
        new Rule(DATABASE, "Table '([^'\\n]+)' doesn't exist", "The database lacks the table $1, which this version of the server reads", PREPARE_AGAIN),
        new Rule(DATABASE, "Could not prepare statements of the (\\w+) database", "The $1 database does not have the shape this version of the server expects", PREPARE_AGAIN),
        new Rule(DATABASE, "database structure is not up to date", "The database does not have the shape this version of the server expects", PREPARE_AGAIN),
        new Rule(CONTENT, "DB table `(playercreateinfo|player_race_stats|player_class_stats|player_levelstats|player_xp_for_level|acore_string)` is empty",
            "The world database lacks its basic content ($1 is empty)", PREPARE_AGAIN),
        new Rule(CONTENT, "No valid realms specified", "The server finds no realm it may offer", "Start again. If it repeats, " + REPORT),
        new Rule(PORT, "Address already in use|Failed to initialize network|failed to bind socket acceptor|Failed to start listening on",
            "The server could not open its connection on this device; another copy may still be running", "Close the app completely or restart the device, then start again"),
        new Rule(CONNECTION, "Can't connect to (?:local )?MySQL server|Could not connect to MySQL|Lost connection to MySQL server|Failed to reconnect to the MySQL server|errors opening the MySQL connections",
            "The server could not reach its database", "Start again. If it repeats, restart the device"),
        new Rule(SETTING, "Missing property ([A-Za-z0-9_.]+) in config file", "The server misses its setting $1", PREPARE_AGAIN),
        // Errors.cpp: "# Location: /path/File.cpp:123", in older servers "/path/File.cpp:123 in Function ASSERTION FAILED".
        new Rule(CHECK, "# Location:? '?(?:[^\\n':]*/)?([A-Za-z0-9_.]+\\.(?:cpp|h|hpp)):(\\d+)", "The server stopped itself at a check of its own ($1, line $2)", "Start again. If it repeats, " + REPORT),
        new Rule(CHECK, "([A-Za-z0-9_]+\\.(?:cpp|h|hpp)):(\\d+) in [^\\n]{1,200}? (?:ASSERTION FAILED|FATAL ERROR|ABORTED)",
            "The server stopped itself at a check of its own ($1, line $2)", "Start again. If it repeats, " + REPORT),
        new Rule(CHECK, "(?:authserver|worldserver)[^\\n]{0,40}crashed: (SIG[A-Z]+)", "The server crashed ($1)", "Start again. If it repeats, " + REPORT)};

    private static final Rule[] DATABASE_STEP = {
        new Rule(STORAGE, "not enough free storage[^\\n]*|No space left on device|The table '[^']*' is full", "Storage ran short", "Free some space, then try again"),
        new Rule(COLLATION, "Unknown collation: '([^'\\n]+)'", "The server's database files are written for another database program (collation $1)",
            "They must use MySQL 8.0's names. The server's recipe can translate it; otherwise " + REPORT),
        new Rule(CONNECTION, "Can't connect to (?:local )?MySQL server|Lost connection to MySQL server|MySQL server has gone away", "The database stopped during the step",
            "Close other apps and try again. If it repeats, restart the device"),
        // esteria_server.py names the file, the line and MySQL's own words.
        new Rule(SQL, "((?:[A-Za-z0-9_.+-]+/){0,2}[A-Za-z0-9_.+-]+\\.sql) line (\\d+)(?:: ([^\\n;]{1,160}))?", "One of the server's own database files does not fit its database ($1, line $2: $3)",
            "The file belongs to the server's source; the server's recipe can leave it out. Otherwise " + REPORT)};

    private static final Rule[] BUILD = {
        new Rule(STORAGE, "No space left on device", "Storage ran out", "Free some space, then resume; what is compiled is kept"),
        // CMake's FetchContent, from 3.30 on and before.
        new Rule(DOWNLOAD, "FETCHCONTENT_FULLY_DISCONNECTED[\\s\\S]{0,300}?dependency\\s+([A-Za-z0-9_.-]+)|_deps/([A-Za-z0-9_.-]+)-src[\\s\\S]{0,60}?(?:is\\s+not\\s+an\\s+existing\\s+directory|does\\s+not\\s+contain)",
            "This version needs the download $1, which the build tools do not carry", "Get the missing downloads (Downloads the source declares), then build again"),
        new Rule(LIBRARY, "fatal error: ([A-Za-z0-9_./+-]+): No such file or directory", "This version needs $1, which is not among the build tools", NO_LIBRARY),
        new Rule(LIBRARY, "(?<!-- )Could NOT find ([A-Za-z0-9_+-]+)|package configuration file provided by\\s+\"([^\"\\n]+)\"|cannot find -l([A-Za-z0-9_+.-]+)|Package '([^'\\n]+)', required by '[^'\\n]+', not found",
            "This version needs the library $1, which is not among the build tools", NO_LIBRARY),
        new Rule(SOURCE, "([A-Za-z0-9_.-]+\\.(?:cpp|cc|cxx|c|h|hpp)):(\\d+):(?:\\d+:)? (?:fatal )?error: ", "This version of the source has an error the compiler does not accept ($1, line $2)",
            "Try the version before it or a newer one. The server's recipe can also carry a patch for it"),
        new Rule(LINK, "undefined reference to [`'‘]([^'’\\n]{1,120})", "Two parts of this version do not fit together ($1 is missing)",
            "Usually a module made for another version of the server. Try the version before it or a newer one"),
        new Rule(LINK, "multiple definition of [`'‘]([^'’\\n]{1,120})", "Two parts of this version define the same thing ($1)",
            "Usually a module the server already contains. Try the version before it or a newer one"),
        new Rule(CONFIGURE, "CMake Error at ([^\\n(]{1,160}?)(?::\\d+)? \\([a-z_]+\\):\\s+([^\\n]{1,160})", "The source's own build files stopped ($2)",
            "Usually something this version needs that the app does not have. Try another version; the support bundle has the whole message"),
        // Last: with one of the above present, fewer workers would not help.
        new Rule(MEMORY, "Killed signal terminated program|fatal error: Killed|virtual memory exhausted|out of memory allocating|ld: final link failed: memory exhausted",
            "Android ended the compiler, as it does when memory runs short", "Close other apps, choose fewer workers (Max allowed workers), then resume")};

    private FailureCauses() { }

    /** Why a server did not start or ended, from the end of its log or the message made from it; null when nothing known is said. */
    public static Cause server(String log) { return find(SERVER, log); }
    /** Why setting up, updating or restoring a database failed. */
    public static Cause database(String log) { return find(DATABASE_STEP, log); }
    /** Why a step of a server build failed. */
    public static Cause build(String log) { return find(BUILD, log); }

    /** The failure as a person should read it: its cause and the way out first, then what the program said. */
    public static String explain(Cause cause, String original) { return cause == null ? original : cause + " (" + original + ")"; }

    private static Cause find(Rule[] rules, String log) {
        if (log == null || log.isEmpty()) return null;
        String end = log.length() > 200_000 ? log.substring(log.length() - 200_000) : log;
        for (Rule rule : rules) {
            // The first mention: what follows it are its consequences.
            Matcher found = rule.words.matcher(end);
            if (!found.find()) continue;
            String[] names = {"", "", ""};
            for (int group = 1, next = 0; group <= found.groupCount() && next < names.length; group++) if (found.group(group) != null) names[next++] = found.group(group);
            return new Cause(rule.id, fill(rule.text, names), rule.fix);
        }
        return null;
    }

    private static String fill(String text, String[] names) {
        String filled = text;
        for (int i = 0; i < names.length; i++) filled = filled.replace("$" + (i + 1), clean(names[i]));
        return filled.replace(": )", ")").replace(" ()", "").replace("  ", " ");
    }

    private static String clean(String value) {
        String text = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return text.length() > 90 ? text.substring(0, 90) + "…" : text;
    }
}
