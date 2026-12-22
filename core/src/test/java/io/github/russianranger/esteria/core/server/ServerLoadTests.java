package io.github.russianranger.esteria.core.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** The level a profile starts with, how it goes down after a memory kill, and that an owner's choice stands. */
public final class ServerLoadTests {
    private static final long GIB = 1L << 30;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("server-load").toRealPath();
        // What devices sold with 16, 12, 8, 6 and 4 GB report.
        check(ServerLoad.start(15 * GIB) == 0 && ServerLoad.start(11134844L << 10) == 0 && ServerLoad.start(7600L << 20) == 1
            && ServerLoad.start(5500L << 20) == 2 && ServerLoad.start(3700L << 20) == 3 && ServerLoad.start(0) == 3, "levels by memory");
        ServerLoad fresh = ServerLoad.read(root, 15 * GIB);
        check(fresh.automatic() && fresh.level() == 0 && fresh.reason.isEmpty() && !Files.exists(root.resolve(ServerLoad.FILE)), "nothing recorded is automatic");
        check(ServerLoad.read(root, 7600L << 20).level() == 1, "a smaller device starts lower");

        check(ServerLoad.lighter(root, 15 * GIB, "Android closed the app\nfor memory", 1000, true), "one down");
        ServerLoad once = ServerLoad.read(root, 15 * GIB);
        check(once.automatic() && once.level() == 1 && once.steps() == 1 && once.reason.equals("Android closed the app for memory") && once.at == 1000 && once.judged == 1000, "recorded");
        check(ServerLoad.lighter(root, 15 * GIB, "again", 2000, true) && ServerLoad.lighter(root, 15 * GIB, "again", 3000, true), "down to the least");
        check(!ServerLoad.lighter(root, 15 * GIB, "still", 4000, true), "nothing less is left");
        ServerLoad least = ServerLoad.read(root, 15 * GIB);
        check(least.level() == 3 && least.reason.equals("again") && least.at == 3000 && least.judged == 4000, "the ending is judged all the same");

        ServerLoad.choose(root, 0, 15 * GIB);
        ServerLoad chosen = ServerLoad.read(root, 15 * GIB);
        check(!chosen.automatic() && chosen.level() == 0 && chosen.steps() == 0 && chosen.judged == 4000, "the owner's choice");
        check(!ServerLoad.lighter(root, 15 * GIB, "memory", 5000, true) && ServerLoad.read(root, 15 * GIB).level() == 0 && ServerLoad.read(root, 15 * GIB).judged == 5000, "stands");
        ServerLoad.choose(root, ServerLoad.AUTOMATIC, 15 * GIB);
        check(ServerLoad.read(root, 15 * GIB).automatic() && ServerLoad.read(root, 15 * GIB).level() == 0 && ServerLoad.read(root, 15 * GIB).judged == 5000, "automatic starts over");
        try { ServerLoad.choose(root, 4, 15 * GIB); throw new AssertionError("a level that does not exist"); } catch (IOException expected) { }

        // A server without anything a load limits stays as it is, and the ending counts as judged.
        ServerLoad.choose(root, ServerLoad.AUTOMATIC, 15 * GIB);
        check(!ServerLoad.lighter(root, 15 * GIB, "memory", 6000, false) && ServerLoad.read(root, 15 * GIB).level() == 0 && ServerLoad.read(root, 15 * GIB).judged == 6000, "nothing to turn down");
        Path configuration = Files.createDirectories(root.resolve("config/modules")).getParent();
        check(!ServerLoad.reducible(configuration), "nothing configured");
        write(configuration.resolve("worldserver.conf"), "MapUpdate.Threads = 1\n#MapUpdate.Threads = 4\n");
        write(configuration.resolve("modules/playerbots.conf"), "AiPlayerbot.MaxRandomBots = 0\nAiPlayerbot.MinRandomBots = 0\n");
        write(configuration.resolve("modules/mod_ahbot.conf"), "Auctionator.HordeSeller.MaxAuctions = 200\n");
        check(!ServerLoad.reducible(configuration), "already the least");
        for (String line : new String[]{"Playerbots.MaxRandomBots = 40", "  NpcBot.WanderingBots.Continents.Count = \"75\"", "Auctionator.HordeSeller.MaxAuctions=201", "MapUpdate.Threads = 2"}) {
            write(configuration.resolve("modules/one.conf"), line + "\n");
            check(ServerLoad.reducible(configuration), line);
        }
        Files.write(root.resolve(ServerLoad.FILE), "level=9\nsteps=many\n".getBytes(StandardCharsets.UTF_8));
        check(ServerLoad.read(root, 15 * GIB).automatic() && ServerLoad.read(root, 15 * GIB).level() == 0, "an unreadable record is none");
        for (int level = 0; level <= ServerLoad.LEAST; level++) check(!ServerLoad.label(level).isEmpty() && !ServerLoad.meaning(level).isEmpty(), "every level says what it is");
        System.out.println("ServerLoadTests passed");
    }
    private static void write(Path file, String text) throws IOException { Files.write(file, text.getBytes(StandardCharsets.UTF_8)); }
    private static void check(boolean condition, String what) { if (!condition) throw new AssertionError(what); }
}
