package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.core.profile.ServerProfile;
import io.github.russianranger.esteria.core.profile.ServerRecipe;
import io.github.russianranger.esteria.core.diagnostics.FailureCauses;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.server.ServerLoad;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.core.serverbuild.BuildJournal;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.core.source.SourceFamily;
import io.github.russianranger.esteria.core.source.SourceSet;
import io.github.russianranger.esteria.core.source.SourceVault;
import io.github.russianranger.esteria.serverbuild.BuildKits;
import io.github.russianranger.esteria.serverbuild.ServerBuild;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.json.JSONObject;

/**
 * The installed app's own server path on Android, under PRoot: installs a recipe's server, sets its database up,
 * installs world data, starts both servers and lets the robot player (tools/robot_player.py, inside the app's
 * server runtime) play on them; then a server update behind its undo copy, a backup, a restore and a last visit.
 *
 * <p>{@code esteria INPUT}: the server the APK carries, with the public Data.zip. {@code fta INPUT}: From the
 * Ashes from its stored source and a finished build, with an unpacked data folder outside the app's storage.
 * {@code fta INPUT ready} stops after the first visit and leaves the app a server to play on (play.py).
 */
public final class RecipeServerOnAndroid {
    private static final RuntimeWork.Cancellation GO = RuntimeWork.NEVER_CANCELLED;
    private static final String OLDER = "ccb64f091a3e73425e37d88b0a6e20af7b60f1da";
    private static String phase = "";
    private static int sessions;

    public static void main(String[] args) throws Exception {
        InstalledApp.main("recipe-server", (context, root) -> run(context, root, args[0], Paths.get(args[1]), args.length > 2 && args[2].equals("ready")));
    }

    private static void run(Context context, Path root, String which, Path input, boolean only) throws Exception {
        ServerRecipes.register(context);
        ServerRuntimeSetup runtime = new ServerRuntimeSetup(context, root);
        runtime.prepare(RuntimeWork.NONE, GO); InstalledApp.say("server runtime installed");
        boolean esteria = which.equals("esteria");
        ServerPackage server = esteria ? new EsteriaProfileSetup(context, root) : built(context, root, runtime, input);
        server.prepare(RuntimeWork.NONE, GO); InstalledApp.require(server.prepared(), "the server is not prepared"); InstalledApp.say("server installed " + server.serverRevision());
        InstalledApp.say("database " + brief(EsteriaServer.prepareDatabase(context, root, runtime, server, RecipeServerOnAndroid::progress, GO)));
        world(context, root, runtime, server, input, esteria ? "snapshot" : "folder");
        EsteriaServer.configure(context, root, runtime, server, Collections.emptyMap(), RecipeServerOnAndroid::progress, GO);
        robot(root);
        JSONObject first = play(context, root, runtime, server, !esteria, "--create");
        if (only) { InstalledApp.wineArchive(new RuntimeSetup(context, root), root, input); return; }
        JSONObject second = play(context, root, runtime, server, false);
        InstalledApp.require(same(first, second), "the character stands somewhere else after a restart");

        // The next start after an app update: the database belongs to an older version of the server.
        for (String name : new String[]{"state/esteria-database.json", "state/accounts/local-player.json", "state/accounts/local-realm.json"})
            older(EsteriaServer.work(root).resolve(name), server.serverRevision());
        InstalledApp.require(EsteriaServer.updateNeeded(root, server), "the older database is not recognised");
        InstalledApp.say("update " + brief(EsteriaServer.prepareDatabase(context, root, runtime, server, RecipeServerOnAndroid::progress, GO)));
        InstalledApp.require(!EsteriaServer.updateNeeded(root, server) && !EsteriaServer.undoPending(root), "the update did not finish");
        EsteriaServer.refreshWorld(context, root, runtime, server, RecipeServerOnAndroid::progress, GO); InstalledApp.say("world data refreshed");
        JSONObject third = play(context, root, runtime, server, false);
        InstalledApp.require(same(second, third), "the character stands somewhere else after the update");

        EsteriaServer.backup(context, root, runtime, server, RecipeServerOnAndroid::progress, GO);
        List<CharacterBackups.Backup> backups = new CharacterBackups(root).list();
        InstalledApp.require(backups.size() >= 2 && backups.get(0).characterCount >= 1, "the backups do not show the character");
        InstalledApp.say("backups " + backups.size());
        EsteriaServer.restore(context, root, runtime, server, backups.get(0).id, RecipeServerOnAndroid::progress, GO); InstalledApp.say("restored " + backups.get(0).id);
        JSONObject fourth = play(context, root, runtime, server, false);
        InstalledApp.require(same(third, fourth), "the character stands somewhere else after the restore");
        troubles(context, root, runtime, server);
        InstalledApp.require(same(fourth, play(context, root, runtime, server, false)), "the character stands somewhere else after the servers were ended");
    }

    /** What the app says when a server cannot start and when Android ends one, and the lighter load it takes after that. */
    private static void troubles(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server) throws Exception {
        try (java.net.ServerSocket taken = new java.net.ServerSocket(8085, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            EsteriaServer.Failure failed = failing(context, root, runtime, server, "");
            InstalledApp.say("taken port: " + failed.getMessage());
            InstalledApp.require(failed.cause != null && failed.cause.id.equals(FailureCauses.PORT), "a taken port is not named");
        }
        ServerLoad before = EsteriaServer.load(context, root);
        InstalledApp.say("server load " + before.level() + " on " + (EsteriaServer.deviceMemory(context) >> 20) + " MB");
        // While it starts, when it leaves its realm marked as not ready; the next start must not mind.
        EsteriaServer.Failure early = failing(context, root, runtime, server, "starting");
        InstalledApp.say("ended while starting: " + early.getMessage());
        InstalledApp.require(early.cause != null && early.cause.id.equals(FailureCauses.MEMORY), "a server Android ended while it started is not named");
        EsteriaServer.Failure ended = failing(context, root, runtime, server, "ready");
        InstalledApp.say("ended server: " + ended.getMessage());
        InstalledApp.require(ended.cause != null && ended.cause.id.equals(FailureCauses.MEMORY), "a server Android ended is not named");
        // Esteria has nothing to turn down (its computer players are off); From the Ashes has bots and auctions.
        boolean matters = EsteriaServer.loadMatters(root);
        InstalledApp.require(matters == server.recipe().id.equals("fta"), "whether a load matters is misread: " + matters);
        InstalledApp.require(ServerLoad.lighter(root, EsteriaServer.deviceMemory(context), ended.cause.text, System.currentTimeMillis(), matters) == matters
            && EsteriaServer.load(context, root).level() == before.level() + (matters ? 1 : 0), "the next start's load is wrong");
    }

    /** A session whose servers do not start, or whose world server is ended while it is "starting" or once it is "ready"; its failure as the app words it. */
    private static EsteriaServer.Failure failing(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, String end) throws Exception {
        ServerDatabaseService.Handle database = ServerDatabaseService.start(context, root, runtime);
        try {
            ServerDatabaseService.awaitReady(database, System.nanoTime() + TimeUnit.MINUTES.toNanos(3), new AtomicBoolean());
            EsteriaServer.Session servers = EsteriaServer.startServers(context, root, runtime, server, EsteriaServer.currentWorld(root));
            try {
                if (end.equals("starting")) {
                    long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
                    while (running("/worldserver").isEmpty() && System.nanoTime() < until) { servers.poll(null); Thread.sleep(100); }
                    Thread.sleep(3000);
                    kill("/worldserver");
                }
                servers.awaitReady(RecipeServerOnAndroid::progress, GO, TimeUnit.MINUTES.toNanos(20));
                InstalledApp.require(end.equals("ready"), "the servers started all the same");
                kill("/worldserver");
                long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
                while (servers.isAlive() && System.nanoTime() < deadline) Thread.sleep(200);
                servers.poll(null);
                InstalledApp.require(!servers.isAlive() && servers.failure() != null, "a server ended unnoticed");
                return servers.ended("The server stopped while you played");
            } catch (EsteriaServer.Failure failed) { return failed; }
            finally { if (servers.isAlive()) servers.stop(Duration.ofSeconds(30)); }
        } finally { database.stop(Duration.ofSeconds(30)); }
    }

    /** Ends this app's processes of one program as Android does for memory: at once, without a word. */
    private static void kill(String program) throws IOException {
        List<Integer> found = running(program);
        InstalledApp.require(!found.isEmpty(), "no " + program + " runs");
        for (int process : found) android.os.Process.sendSignal(process, 9);
        InstalledApp.say("ended " + found.size() + " " + program);
    }

    private static List<Integer> running(String program) throws IOException {
        List<Integer> found = new ArrayList<>();
        try (Stream<Path> processes = Files.list(Paths.get("/proc"))) {
            for (Path process : (Iterable<Path>) processes::iterator) {
                if (!process.getFileName().toString().matches("[0-9]+")) continue;
                String command;
                try { command = InstalledApp.text(process.resolve("cmdline"), StandardCharsets.UTF_8); } catch (IOException notOurs) { continue; }
                if (command.split("\0", 2)[0].endsWith(program)) found.add(Integer.parseInt(process.getFileName().toString()));
            }
        }
        return found;
    }

    /** From the Ashes: its archive in the vault as a download leaves it, and a build of its pinned kit that finished. */
    private static ServerPackage built(Context context, Path root, ServerRuntimeSetup runtime, Path input) throws Exception {
        ServerProfile template = ServerProfile.byId("fta"); ServerRecipe recipe = template.recipe();
        String address = "https://github.com/" + recipe.repository;
        SourceVault vault = new SourceVault(root.resolve("vault"));
        SourceVault.Entry entry;
        try (InputStream archive = Files.newInputStream(input.resolve("source.zip"))) {
            entry = vault.add(archive, SourceVault.MAX_OBJECT_BYTES, null, SourceVault.Origin.github(address, recipe.commit, ""), SourceFamily::detect, () -> false);
        }
        vault.putSet(new SourceSet(address, recipe.commit, entry.sha256, System.currentTimeMillis(), Collections.emptyList()));
        InstalledApp.say("source stored " + entry.family + " " + entry.commit);
        KitManifest kit = BuildKits.forRecipe(context, recipe);
        Path folder = root.resolve("builds").resolve(kit.kitId), stage = folder.resolve("work/stage");
        copy(input.resolve("programs"), stage);
        BuildJournal journal = new BuildJournal(); journal.kitId = kit.kitId; journal.label = kit.label;
        for (BuildJournal.StepRecord step : journal.steps.values()) step.status = "done";
        journal.write(folder.resolve("journal.json"));
        ServerBuild.deploy(context, root, kit, null, recipe, address, recipe.commit, null);
        InstalledApp.say(ServerBuild.programsState(root, false));
        return new BuiltServerSetup(context, root, template, address, recipe.commit, runtime, new EsteriaProfileSetup(context, root));
    }

    /** World data from the public archive, or for {@code dbc} "folder" from an unpacked data folder outside the app's storage. */
    static void world(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, Path input, String dbc) throws Exception {
        Path zip = null;
        boolean archive = !dbc.equals("folder");
        if (archive) {
            zip = EsteriaServer.terrainImport(root).resolve("Data.zip");
            Files.copy(input.resolve("Data.zip"), zip, StandardCopyOption.REPLACE_EXISTING);
        }
        EsteriaServer.Outcome world = EsteriaServer.composeWorld(context, root, runtime, server, archive ? null : input.resolve("data").toRealPath(), zip, false,
            dbc, RecipeServerOnAndroid::progress, GO);
        if (zip != null) Files.deleteIfExists(zip);
        InstalledApp.say("world data " + world.result.optInt("terrainFiles") + " terrain files");
        InstalledApp.require(EsteriaServer.currentWorld(root) != null, "no world data was published");
    }

    /** One game session's server side as GameSession runs it: database, both servers, the player, an orderly stop. */
    static JSONObject play(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, boolean standIns, String... options) throws Exception {
        long began = System.nanoTime();
        ServerDatabaseService.Handle database = ServerDatabaseService.start(context, root, runtime);
        try {
            ServerDatabaseService.awaitReady(database, System.nanoTime() + TimeUnit.MINUTES.toNanos(3), new AtomicBoolean());
            if (standIns) InstalledApp.say("stand-ins " + guest(context, root, runtime, "stand-ins"));
            EsteriaServer.Session servers = EsteriaServer.startServers(context, root, runtime, server, EsteriaServer.currentWorld(root));
            try {
                try { servers.awaitReady(RecipeServerOnAndroid::progress, GO, TimeUnit.MINUTES.toNanos(20)); }
                catch (IOException failed) {
                    for (Path log : servers.diagnosticLogs().values()) InstalledApp.say(log.getFileName() + " " + tail(log));
                    throw failed;
                }
                InstalledApp.say("servers ready after " + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began) + " s");
                List<String> arguments = new ArrayList<>(List.of("play")); Collections.addAll(arguments, options);
                JSONObject visit = guest(context, root, runtime, arguments.toArray(new String[0]));
                InstalledApp.say("played " + visit); return visit;
            } finally {
                servers.stop(Duration.ofSeconds(30));
                InstalledApp.say("servers stopped saved=" + servers.saved() + " forced=" + servers.wasForced());
                InstalledApp.require(servers.saved() && !servers.wasForced(), "the servers did not save");
            }
        } finally { database.stop(Duration.ofSeconds(30)); }
    }

    /** The test's own Python files beside the server's work folder, where the guest sees them as /work/azm-robot. */
    static void robot(Path root) throws IOException {
        copy(Paths.get("/esteria-qa/input/robot"), EsteriaServer.work(root).resolve("azm-robot"));
    }

    private static JSONObject guest(Context context, Path root, ServerRuntimeSetup runtime, String... arguments) throws Exception {
        Path session = folder(root.resolve("state/robot-session-" + sessions++));
        List<String> command = new ArrayList<>(List.of("/usr/bin/python3", "-B", "-s", "-E", "/work/azm-robot/tools/android_app/robot.py"));
        Collections.addAll(command, arguments);
        OwnedProcess process = ProotProcess.start(context, runtime.installer(), runtime.packagePlan(), EsteriaServer.work(root), session, command,
            Collections.emptyMap(), List.of(new ProotLaunch.Mount(EsteriaServer.worldStore(root), "/esteria-world")), null);
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(6);
        while (process.isAlive() && System.nanoTime() < deadline) Thread.sleep(100);
        if (process.isAlive()) try { process.stop(Duration.ZERO); } catch (IOException forced) { /* Reported below. */ }
        String output = InstalledApp.text(session.resolve("logs/stdout.log"), StandardCharsets.UTF_8).trim();
        InstalledApp.require(process.exitCode() == 0 && !process.wasForced(), "robot " + arguments[0] + " failed: " + output + tail(session.resolve("logs/stderr.log")));
        return new JSONObject(output.substring(output.lastIndexOf('\n') + 1));
    }

    static boolean same(JSONObject before, JSONObject after) throws Exception {
        JSONObject left = before.getJSONObject("left"), entered = after.getJSONObject("entered");
        return left.getInt("map") == entered.getInt("map") && Math.hypot(left.getDouble("x") - entered.getDouble("x"), left.getDouble("y") - entered.getDouble("y")) < 3;
    }

    private static void older(Path file, String revision) throws IOException {
        if (!Files.isRegularFile(file)) return;
        String text = InstalledApp.text(file, StandardCharsets.UTF_8);
        Files.write(file, text.replace(revision, OLDER).getBytes(StandardCharsets.UTF_8));
    }

    private static void copy(Path source, Path target) throws IOException {
        try (Stream<Path> files = Files.walk(source)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Path place = target.resolve(source.relativize(file).toString());
                if (Files.isDirectory(file)) folder(place);
                else { Files.copy(file, place, StandardCopyOption.REPLACE_EXISTING); Files.setPosixFilePermissions(place, PosixFilePermissions.fromString("rwx------")); }
            }
        }
    }

    private static Path folder(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        return folder;
    }

    static String brief(EsteriaServer.Outcome outcome) {
        JSONObject result = outcome.result;
        return "revision=" + result.optString("serverRevision") + " updates=" + result.optJSONObject("appliedUpdates") + " outOfOrder=" + result.optJSONArray("updatesOutOfOrder")
            + " leftOut=" + result.optJSONArray("updatesLeftOut") + " backup=" + result.optString("backup");
    }

    private static String tail(Path log) throws IOException {
        if (!Files.exists(log)) return "";
        String text = InstalledApp.text(log, StandardCharsets.ISO_8859_1);
        return text.substring(Math.max(0, text.length() - 2500)).replace('\n', '|');
    }

    static void progress(String name, String path, long done, long total) {
        if (!name.equals(phase)) { phase = name; InstalledApp.say("phase " + name + (path == null || path.isEmpty() ? "" : " " + path)); }
    }
}
