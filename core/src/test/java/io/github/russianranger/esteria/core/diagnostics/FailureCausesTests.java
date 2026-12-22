package io.github.russianranger.esteria.core.diagnostics;

/** The last words of real AzerothCore servers, updaters and builds, and what the app says about them. */
public final class FailureCausesTests {
    public static void main(String[] args) {
        servers();
        databases();
        builds();
        System.out.println("FailureCausesTests passed");
    }

    private static void servers() {
        expect(FailureCauses.server("worldserver exited during startup (crashed: SIGKILL): >> Loaded 48211 spells"), FailureCauses.MEMORY, "memory runs short");
        expect(FailureCauses.server("server-exited worldserver crashed: SIGKILL\n"), FailureCauses.MEMORY, "memory runs short");
        expect(FailureCauses.server("Some required *.dbc files (3 from 111) not found or not compatible:\n/esteria-data/data/dbc/Map.dbc\n"), FailureCauses.TABLES, "does not find all");
        expect(FailureCauses.server("Incorrect DataDir value in worldserver.conf or ALL required *.dbc files (111) not found by path: /esteria-data/data/dbc"), FailureCauses.TABLES, "does not find all");
        expect(FailureCauses.server("Some required *.dbc files (1 from 111) not found or not compatible:\n/esteria-data/data/dbc/Spell.dbc exists, and has 236 field(s) (expected 234). "
            + "Extracted file might be from wrong client version or a database-update has been forgotten."), FailureCauses.TABLES, "Spell.dbc is not the one");
        expect(FailureCauses.server("Failed to find map files for starting areas"), FailureCauses.MAPS, "missing or incomplete");
        expect(FailureCauses.server("Map file '/data/maps/0004331.map' is from an incompatible map version (MAPS v8), MAPS v9 is expected. Please pull your source\nFailed to find map files for starting areas"),
            FailureCauses.MAPS, "another version");
        expect(FailureCauses.server("VMap file '/data/vmaps/000.vmtree' couldn't be loaded\nThis is because the version of the VMap file and the version of this module are different, please re-extract"),
            FailureCauses.MAPS, "another version");
        expect(FailureCauses.server("[1054] Unknown column 'detection_range' in 'field list'\nYour database structure is not up to date."), FailureCauses.DATABASE, "lacks detection_range");
        expect(FailureCauses.server("[1146] Table 'acore_world.spell_ranks_custom' doesn't exist"), FailureCauses.DATABASE, "the table acore_world.spell_ranks_custom");
        expect(FailureCauses.server("Could not prepare statements of the Character database, see log for details."), FailureCauses.DATABASE, "The Character database");
        expect(FailureCauses.server(">> Loaded 0 player create definitions. DB table `playercreateinfo` is empty."), FailureCauses.CONTENT, "playercreateinfo");
        expect(FailureCauses.server("Could not bind to 127.0.0.1:8085 Address already in use\nFailed to initialize network"), FailureCauses.PORT, "another copy");
        expect(FailureCauses.server("Could not connect to MySQL database at 127.0.0.1: Can't connect to local MySQL server through socket"), FailureCauses.CONNECTION, "database");
        expect(FailureCauses.server("#----#\n     \n>> ASSERTION FAILED\n\n# Location: /work/src/src/server/game/DataStores/DBCStores.cpp:411\n# Function: LoadDBCStores\n# Condition: sMapStore.LookupEntry(724)\n"),
            FailureCauses.CHECK, "(DBCStores.cpp, line 411)");
        expect(FailureCauses.server(">> ABORTED\n\n# Location 'Transaction.cpp:72'\n# Function 'x'"), FailureCauses.CHECK, "(Transaction.cpp, line 72)");
        expect(FailureCauses.server("/work/src/src/server/game/Maps/Map.cpp:88 in AddToMap ASSERTION FAILED:\n  obj\n"), FailureCauses.CHECK, "(Map.cpp, line 88)");
        expect(FailureCauses.server("server-exited worldserver crashed: SIGSEGV\nsomething"), FailureCauses.CHECK, "crashed (SIGSEGV)");
        check(FailureCauses.server(">> Loaded 0 game tables. DB table `game_tele` is empty.\nHalting process...") == null && FailureCauses.server("") == null && FailureCauses.server(null) == null, "nothing is guessed");
    }

    private static void databases() {
        expect(FailureCauses.database("BackupError not enough free storage to protect the database: 1400 MiB needed, 900 MiB free"), FailureCauses.STORAGE, "Storage");
        expect(FailureCauses.database("Failure the server's database updater failed (exit 1): data/sql/updates/db_world/2026_12_01_00.sql line 6: Table 'acore_world.missing_table' doesn't exist; modules/x/y.sql line 2: other"),
            FailureCauses.SQL, "(updates/db_world/2026_12_01_00.sql, line 6: Table 'acore_world.missing_table' doesn't exist)");
        expect(FailureCauses.database("Failure the server's database updater failed (exit 1): modules/mod-one/data/sql/db-characters/one.sql line 3: Unknown collation: 'utf8mb4_uca1400_ai_ci'"),
            FailureCauses.COLLATION, "utf8mb4_uca1400_ai_ci");
        expect(FailureCauses.database("Failure ... one.sql line 3: "), FailureCauses.SQL, "(one.sql, line 3)");
        check(FailureCauses.database("Failure this server's data has no dbc folder") == null, "other steps speak for themselves");
    }

    private static void builds() {
        expect(FailureCauses.build("c++: fatal error: Killed signal terminated program cc1plus\ncompilation terminated."), FailureCauses.MEMORY, "compiler");
        expect(FailureCauses.build("/work/src/modules/mod-http/src/http.cpp:3:10: fatal error: curl/curl.h: No such file or directory\n    3 | #include <curl/curl.h>"), FailureCauses.LIBRARY, "curl/curl.h");
        expect(FailureCauses.build("CMake Error at /usr/share/cmake-3.28/Modules/FindPackageHandleStandardArgs.cmake:230 (message):\n  Could NOT find ZeroMQ (missing: ZeroMQ_LIBRARY)"), FailureCauses.LIBRARY, "ZeroMQ");
        expect(FailureCauses.build("  asked CMake to find a package configuration file provided by \"nlohmann_json\", but\n  CMake did not find one."), FailureCauses.LIBRARY, "nlohmann_json");
        expect(FailureCauses.build("/usr/bin/ld: cannot find -lhiredis: No such file or directory"), FailureCauses.LIBRARY, "hiredis");
        expect(FailureCauses.build("CMake Error at /usr/share/cmake-3.30/Modules/FetchContent.cmake:1951 (message):\n  FETCHCONTENT_FULLY_DISCONNECTED is set to true, which requires the source\n"
            + "  directory for dependency luajit to already be populated."), FailureCauses.DOWNLOAD, "download luajit");
        // CMake wraps its messages where the line is full.
        for (String wrapped : new String[]{"\" which\n  is not an existing directory.", "\"\n  which is not an existing directory.", "\n\n  does not contain a CMakeLists.txt file."})
            expect(FailureCauses.build("CMake Error at modules/mod-ale/CMakeLists.txt:12 (add_subdirectory):\n  add_subdirectory given source \"/work/build/_deps/lua54-src" + wrapped),
                FailureCauses.DOWNLOAD, "download lua54");
        expect(FailureCauses.build("/work/src/src/server/game/Entities/Player/Player.cpp:1204:17: error: 'foo' was not declared in this scope\nninja: build stopped"), FailureCauses.SOURCE, "Player.cpp, line 1204");
        expect(FailureCauses.build("c++: fatal error: Killed signal terminated program cc1plus\n/work/src/a/Bot.cpp:9:1: error: expected ';'"), FailureCauses.SOURCE, "Bot.cpp, line 9");
        expect(FailureCauses.build("ld: game.a(Bot.cpp.o): in function `x':\nBot.cpp:(.text+0x10): undefined reference to `Player::GetBot() const'\ncollect2: error: ld returned 1 exit status"),
            FailureCauses.LINK, "Player::GetBot() const");
        expect(FailureCauses.build("CMake Error at modules/mod-x/mod-x.cmake:4 (message):\n  mod-x needs the module mod-y\n"), FailureCauses.CONFIGURE, "(mod-x needs the module mod-y)");
        expect(FailureCauses.build("fatal error: error writing to /tmp/cc.s: No space left on device"), FailureCauses.STORAGE, "Storage");
        check(FailureCauses.build("[12/300] Building CXX object\n-- Could NOT find Valgrind (missing: VALGRIND_INCLUDE_DIR)") == null, "progress and optional parts are no failure");
        String shown = FailureCauses.explain(FailureCauses.build("fatal error: Killed"), "Compile and link failed: x");
        check(shown.startsWith("Android ended the compiler") && shown.endsWith("(Compile and link failed: x)") && FailureCauses.explain(null, "as it was").equals("as it was"), shown);
    }

    private static void expect(FailureCauses.Cause cause, String id, String part) {
        check(cause != null && cause.id.equals(id) && cause.text.contains(part) && !cause.fix.isEmpty() && !cause.text.contains("$"), id + ": " + cause);
    }
    private static void check(boolean condition, String what) { if (!condition) throw new AssertionError(what); }
}
