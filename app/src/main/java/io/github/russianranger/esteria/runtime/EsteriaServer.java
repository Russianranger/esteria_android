package io.github.russianranger.esteria.runtime;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Looper;
import io.github.russianranger.esteria.core.diagnostics.FailureCauses;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.core.server.ServerLoad;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The server side of every profile made from an AzerothCore recipe, through runtime/esteria_server.py
 * in the shared Ubuntu runtime: database setup and updates (MySQL bootstrap, then dbimport with every
 * update the server ships, realm row and local account), backups and restores, world data composition,
 * configuration and the authserver/worldserver session. Esteria was the first such server and gave the
 * class its name; which server runs is the {@link ServerPackage}'s. State lives in the profile-owned
 * {@code state/server-work} and {@code server-data-work}, so it is parked with the profile. Nothing here
 * claims gameplay.
 */
public final class EsteriaServer {
    /** The whole bundled set; map packs and shaders reuse the stock preparation helpers byte for byte, as libraries. */
    static final Set<String> HELPERS = Collections.unmodifiableSet(new java.util.HashSet<>(Arrays.asList(
            "esteria_server.py", "mysql_bootstrap.py", "provision_local_realm.py", "provision_local_account.py",
            "owned_process_group.py", "esteria_maps.py", "server_data_generation.py", "server_data_preflight.py",
            "shader_generation.py", "extractor_order.py", "world_io.py", "esteria_shaders.py", "stock_content_inspection.py",
            "stock_shader_translate.py", "world_config_overrides.py", "world-config-policy.json", "server_backup.py",
            "server_recipe.py", "source_archive.py", "source_kit.py")));
    /** The owner's server settings for one start, beside the configuration the guest renders. */
    static final String WORLD_SETTINGS = "state/" + ServerSettingsStore.DOCUMENT;
    /** Guest mount of the Esteria profile's own map tools (its navigation generator). */
    static final String NAVIGATION_MOUNT = "/esteria-navigation";
    static final String DATABASE_RECEIPT = "state/esteria-database.json";
    /** The recipe and exact revision the guest is told with every command, and the undo copy's record. */
    static final String SELECTION = "state/server-recipe.json", UNDO = "state/update-undo/undo.json";
    private EsteriaServer() { }

    /** A finished guest command: its last "done" result and its private logs. */
    public static final class Outcome {
        public final JSONObject result; public final Path logs;
        Outcome(JSONObject result, Path logs) { this.result = result; this.logs = logs; }
    }

    public static Path work(Path root) throws IOException { return GuestHelperAssets.directory(root, "state/server-work"); }
    /** This profile's helper set, installed for its shader coordinator (runtime/esteria_shaders.py). */
    static Path shaderHelpers(Context context, Path root) throws IOException {
        if (!root.equals(context.getFilesDir().getCanonicalFile().toPath())) throw new IOException("Private canonical helper storage required");
        Path generations = GuestHelperAssets.directory(root, "state/esteria-shader-helpers");
        return generations.resolve(GuestHelperAssets.install(context, "esteria-server", generations, HELPERS));
    }
    public static Path worldStore(Path root) throws IOException { return GuestHelperAssets.directory(root, "server-data-work/esteria-world"); }
    /** Private staging for a Data.zip the owner picked; removed after its terrain is installed. */
    public static Path terrainImport(Path root) throws IOException { return GuestHelperAssets.directory(root, "server-data-work/esteria-terrain-import"); }

    /** The current composed world data generation, or null when none was published yet. */
    public static Path currentWorld(Path root) throws IOException {
        Path link = worldStore(root).resolve("current");
        if (!Files.isSymbolicLink(link)) return null;
        String target = Files.readSymbolicLink(link).toString();
        if (!target.matches("generations/[0-9a-f]{64}")) throw new IOException("Invalid world data pointer");
        Path generation = worldStore(root).resolve(target);
        if (!Files.isDirectory(generation, LinkOption.NOFOLLOW_LINKS) || !EsteriaProfileSetup.regular(generation.resolve("receipt.json")))
            throw new IOException("The world data pointer has no published generation");
        return generation;
    }

    /**
     * Terrain of a Stock 3.3.5a profile's prepared world, read where that profile is parked: the first
     * named profile made from the stock template (in slot order) whose prepared world is complete.
     */
    public static Path parkedStockTerrain(Path root) throws IOException {
        for (io.github.russianranger.esteria.core.profile.ProfileRegistry.Profile profile :
                new io.github.russianranger.esteria.core.profile.ProfileRegistry(root).list()) {
            if (!profile.template().isStock()) continue;
            Path data = stockTerrain(root.resolve("profiles").resolve(profile.slot).resolve("server-data-work/server-data"));
            if (data != null) return data;
        }
        return null;
    }

    private static Path stockTerrain(Path store) throws IOException {
        Path current = store.resolve("current");
        if (!EsteriaProfileSetup.regular(current) || Files.size(current) != 65) return null;
        String key = new String(Files.readAllBytes(current), StandardCharsets.US_ASCII).trim();
        if (!key.matches("[0-9a-f]{64}")) return null;
        Path data = store.resolve("generations").resolve(key).resolve("data");
        for (String name : new String[]{"maps", "vmaps", "mmaps", "Cameras"})
            if (!Files.isDirectory(data.resolve(name), LinkOption.NOFOLLOW_LINKS)) return null;
        return data;
    }

    /** A Stock 3.3.5a profile's prepared world generation (its data and receipt), read where that profile is parked. */
    public static Path parkedStockGeneration(Path root) throws IOException {
        Path data = parkedStockTerrain(root);
        return data == null || !EsteriaProfileSetup.regular(data.getParent().resolve("receipt.json")) ? null : data.getParent();
    }

    /** Map packs generated from this profile's client: {@code server-data-work/esteria-maps}. */
    public static Path mapStore(Path root) throws IOException { return GuestHelperAssets.directory(root, "server-data-work/esteria-maps"); }

    /** The published map pack's terrain directory, or null when none was generated yet. */
    public static Path currentMapPack(Path root) throws IOException {
        // Only reads: Setup asks this every few seconds, also while profiles switch, and a folder created
        // then would stop the switch (the incoming profile's own server-data-work could not return).
        Path store = root.resolve("server-data-work/esteria-maps");
        if (!Files.isDirectory(store, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!store.toRealPath().equals(store)) throw new IOException("Invalid Esteria map store");
        Path pointer = store.resolve("current");
        if (!EsteriaProfileSetup.regular(pointer) || Files.size(pointer) != 65) return null;
        String key = new String(Files.readAllBytes(pointer), StandardCharsets.US_ASCII).trim();
        if (!key.matches("[0-9a-f]{64}")) throw new IOException("Invalid Esteria map pack pointer");
        Path data = store.resolve("generations").resolve(key).resolve("data");
        return Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS) ? data : null;
    }

    public static boolean databasePrepared(Path root) throws IOException {
        return EsteriaProfileSetup.regular(work(root).resolve(DATABASE_RECEIPT));
    }

    /** The server revision the prepared database was set up for (or last updated to), or null when there is none. */
    public static String databaseServerRevision(Path root) throws IOException {
        if (!databasePrepared(root)) return null;
        String revision = read(work(root).resolve(DATABASE_RECEIPT)).optString("serverRevision", "");
        return revision.matches("[0-9a-f]{40}") ? revision : null;
    }

    /**
     * Generates this profile's map pack from its own client (linked or imported): terrain with the
     * stock profile's ordered extractors (source-identical in both server revisions), navigation with
     * EsteriaWoW's generator, copying the stock world's navigation for maps whose inputs match it.
     * Finished phases and maps survive interruption; running again resumes.
     */
    public static Outcome generateMaps(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server,
            ServerDataToolsSetup dataTools, String locale, int threads, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        if (!locale.matches("[a-z]{2}[A-Z]{2}") || threads < 1 || threads > 2) throw new IOException("Invalid map pack options");
        EsteriaProfileSetup profile = server.mapTools();
        Path tools = dataTools.current(), navigation = profile.current(EsteriaProfileSetup.Component.EXTRACTORS);
        if (tools == null || navigation == null) throw new IOException("Prepare the server first (Setup → Prepare)");
        Path game = root.resolve("game");
        String generation;
        try { generation = io.github.russianranger.esteria.core.runtime.process.ShaderRunPlan.current(game); }
        catch (IOException missing) { throw new IOException("Link or import the client first (Setup → Link client folder)", missing); }
        Path data = game.resolve("generations").resolve(generation).resolve("data");
        if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Link or import the client first");
        // The import stays unchanged while its files are read, as for the stock world.
        try (io.github.russianranger.esteria.core.runtime.ExclusiveFileLease lease =
                io.github.russianranger.esteria.core.runtime.ExclusiveFileLease.acquire(game.resolve("import.lock"),
                        "The client is in use by another operation")) {
            // A server without a DBC snapshot of its own reads the client's tables, so the pack keeps them.
            boolean dbc = !server.recipe().dbcSources.contains("snapshot");
            return generateMaps(context, root, runtime, profile, dataTools, dbc, locale, threads, progress, cancelled, game, generation, data, tools, navigation);
        }
    }

    private static Outcome generateMaps(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
            ServerDataToolsSetup dataTools, boolean dbc, String locale, int threads, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled,
            Path game, String generation, Path data, Path tools, Path navigation) throws IOException {
        Path work = GuestHelperAssets.directory(root, "server-data-work");
        mapStore(root);
        String helpers = GuestHelperAssets.install(context, "esteria-server", GuestHelperAssets.directory(work, "esteria-map-helpers"), HELPERS);
        Path selection = work.resolve("esteria-map-tools-selection.json");
        Path pending = work.resolve(".esteria-map-tools-selection." + UUID.randomUUID() + ".json");
        Files.write(pending, dataTools.selection().bytes());
        Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString("rw-------"));
        Files.move(pending, selection, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        List<ProotLaunch.Mount> mounts = new ArrayList<>();
        mounts.add(new ProotLaunch.Mount(game, "/esteria-data"));
        mounts.add(new ProotLaunch.Mount(tools, ServerDataToolsSetup.guestMount()));
        mounts.add(new ProotLaunch.Mount(navigation, NAVIGATION_MOUNT));
        List<String> command = new ArrayList<>(Arrays.asList("/usr/bin/python3", "-B", "-s", "-E",
                "/work/esteria-map-helpers/" + helpers + "/esteria_maps.py", "--store", "/work/esteria-maps",
                "--game", "/esteria-data", "--generation", generation, "--tools", ServerDataToolsSetup.guestMount(),
                "--selection", "/work/esteria-map-tools-selection.json", "--navigation", NAVIGATION_MOUNT,
                "--navigation-sha256", profile.requiredSha256(EsteriaProfileSetup.Component.EXTRACTORS, "bin/mmaps_generator"),
                "--locale", locale, "--threads", String.valueOf(threads), "--android-low-memory"));
        if (dbc) command.add("--with-dbc");
        Path stock = parkedStockGeneration(root);
        if (stock != null) {
            // Mounted under a fixed name, so the generation's own name (its receipt's) is passed too.
            Path parked = stock.toRealPath();
            mounts.add(new ProotLaunch.Mount(parked, "/esteria-terrain"));
            command.addAll(Arrays.asList("--stock-world", "/esteria-terrain", "--stock-world-generation", parked.getFileName().toString()));
        }
        // Map extraction reads only the client's archives (esteria_maps.py walks Data): those are checked and bound.
        mounts.addAll(ProotLaunch.linkedArchiveMounts(data, "/esteria-data/generations/" + generation + "/data"));
        Path session = session(root);
        OwnedProcess process = ProotProcess.start(context, runtime.installer(), runtime.packagePlan(), work, session,
                command, Collections.emptyMap(), mounts, null);
        return follow(process, session, "maps", progress, cancelled, TimeUnit.HOURS.toNanos(40));
    }

    /** The phase of the undo copy a server update or a restore runs behind: null when there is none. */
    static String undoPhase(Path root) throws IOException {
        Path record = work(root).resolve(UNDO);
        return EsteriaProfileSetup.regular(record) ? read(record).optString("phase", "unreadable") : null;
    }

    /** True when a server update or a restore was interrupted and the database must be put back first. */
    public static boolean undoPending(Path root) throws IOException {
        String phase = undoPhase(root);
        return phase != null && !phase.equals("complete");
    }

    /** True when the prepared database belongs to another revision than the profile's server is now. */
    public static boolean updateNeeded(Path root, ServerPackage server) throws IOException {
        return databasePrepared(root) && !server.serverRevision().equals(databaseServerRevision(root));
    }

    /** A step that runs with MySQL up, behind the undo copy or before there is anything to lose. */
    private interface DatabaseStep { Outcome run() throws IOException; }

    private static Outcome withDatabase(Context context, Path root, ServerRuntimeSetup runtime, DatabaseStep step) throws IOException {
        ServerDatabaseService.Handle database = ServerDatabaseService.start(context, root, runtime);
        try {
            AtomicBoolean stop = new AtomicBoolean();
            try { ServerDatabaseService.awaitReady(database, System.nanoTime() + TimeUnit.MINUTES.toNanos(3), stop); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException("Database start interrupted", error); }
            return step.run();
        } finally {
            database.stop(Duration.ofSeconds(30));
        }
    }

    private static Outcome guard(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, String action, String operation,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        List<String> command = new ArrayList<>(Arrays.asList("guard", "--state", "/work/state", "--action", action));
        if (operation != null) command.addAll(Arrays.asList("--operation", operation, "--target", server.serverRevision()));
        return guest(context, root, runtime, server, Collections.emptyList(), command, progress, cancelled, TimeUnit.HOURS.toNanos(1));
    }

    /**
     * The server version the database can still go back to: its own while no update ran, the one before an update whose
     * undo copy is kept (until the new servers ran once), or null when there is none.
     */
    public static String revertible(Path root) throws IOException {
        if (!"complete".equals(undoPhase(root))) return null;
        JSONObject record = read(work(root).resolve(UNDO));
        Path before = work(root).resolve(UNDO).resolveSibling("esteria-database.json");
        if (!"update".equals(record.optString("operation")) || !EsteriaProfileSetup.regular(before)) return null;
        String revision = read(before).optString("serverRevision", "");
        return revision.matches("[0-9a-f]{40}") ? revision : null;
    }

    /** Puts the database back as it was before a finished update the new servers never ran on. It cannot be cancelled. */
    public static void revert(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, RuntimeWork.Progress progress) throws IOException {
        background();
        guard(context, root, runtime, server, "revert", null, progress, null);
    }

    /** Puts the database back after an interrupted or failed step. It cannot be cancelled: half an undo is no state to leave. */
    public static void undo(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, RuntimeWork.Progress progress) throws IOException {
        background();
        guard(context, root, runtime, server, "rollback", null, progress, null);
    }

    /**
     * Runs a step that rewrites the database behind an undo copy of it: the copy is made while MySQL is
     * stopped, and anything that ends the step early (an SQL error, a cancel) puts the copy back before
     * this returns. If Android ends the app instead, {@link #undoPending} says so at the next start.
     */
    private static Outcome protectedStep(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, String operation,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled, DatabaseStep step) throws IOException {
        String what = operation.equals("update") ? "server update" : "restore";
        guard(context, root, runtime, server, "begin", operation, progress, cancelled);
        Outcome outcome;
        try { outcome = withDatabase(context, root, runtime, step); }
        catch (IOException | RuntimeException failed) {
            try { undo(context, root, runtime, server, progress); }
            catch (IOException | RuntimeException notUndone) {
                failed.addSuppressed(notUndone);
                throw new IOException("The " + what + " failed and the database could not be put back yet; the copy from before is kept, and the next "
                    + "start tries again. " + failed.getMessage(), failed);
            }
            if (failed instanceof RuntimeWork.CancelledException) throw failed;
            throw new Undone("The " + what + " failed and was undone: accounts, characters and world are as they were before. " + failed.getMessage(), failed);
        }
        guard(context, root, runtime, server, "finish", null, progress, null);
        return outcome;
    }

    /** A protected step that failed and left the database exactly as it was. */
    public static final class Undone extends IOException {
        public final Path session;
        Undone(String message, Throwable cause) { super(message, cause); session = cause instanceof Failure ? ((Failure) cause).session : null; }
    }

    /**
     * The profile's database for the server it runs now: created once (MySQL bootstrap, then every update
     * the server ships, realm row and account), afterwards brought to the server's revision whenever that
     * changed. An update backs the accounts and characters up first and runs behind the undo copy.
     */
    public static Outcome prepareDatabase(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        update(progress, "esteria-database-bootstrap");
        ServerDatabaseSetup.prepare(context, root, runtime, progress, cancelled);
        if (undoPending(root)) undo(context, root, runtime, server, progress);
        boolean updating = updateNeeded(root, server);
        if (databasePrepared(root) && !updating) return new Outcome(read(work(root).resolve(DATABASE_RECEIPT)), null);
        update(progress, updating ? "esteria-database-update" : "esteria-database-schema");
        DatabaseStep step = () -> guest(context, root, runtime, server, server.serverMounts(), Arrays.asList("database", "--state", "/work/state",
                "--mysql-version", runtime.expectedMysqlVersion()), progress, cancelled, TimeUnit.HOURS.toNanos(3));
        return updating ? protectedStep(context, root, runtime, server, "update", progress, cancelled, step)
            : withDatabase(context, root, runtime, step);
    }

    /** Backs up the accounts and characters now; the database must be stopped. */
    public static Outcome backup(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        if (undoPending(root)) undo(context, root, runtime, server, progress);
        if (!databasePrepared(root)) throw new IOException("There are no accounts and characters to back up yet");
        return withDatabase(context, root, runtime, () -> guest(context, root, runtime, server, Collections.emptyList(), Arrays.asList("backup",
                "--state", "/work/state", "--mysql-version", runtime.expectedMysqlVersion()), progress, cancelled, TimeUnit.HOURS.toNanos(1)));
    }

    /** Brings a backup's accounts and characters back, after backing up the current ones, behind the undo copy. */
    public static Outcome restore(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, String backup,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        if (undoPending(root)) undo(context, root, runtime, server, progress);
        if (!databasePrepared(root) || updateNeeded(root, server)) throw new IOException("Prepare the server first (Setup → Prepare), then restore the backup");
        return protectedStep(context, root, runtime, server, "restore", progress, cancelled,
            () -> guest(context, root, runtime, server, server.serverMounts(), Arrays.asList("restore", "--state", "/work/state",
                "--mysql-version", runtime.expectedMysqlVersion(), "--backup", backup), progress, cancelled, TimeUnit.HOURS.toNanos(3)));
    }

    /**
     * Publishes world data: terrain from a prepared data directory, a data folder the owner chose or the
     * official v20 Data.zip, plus the DBC tables the server reads ({@code dbc}: the server's own snapshot,
     * the client's from the map pack, the data folder's, or the official archive's). {@code link}
     * hard-links this profile's own map pack (same storage, immutable); the stock world is always copied,
     * because links would change the link counts its fast start records.
     */
    public static Outcome composeWorld(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server,
            Path terrainDirectory, Path terrainArchive, boolean link, String dbc, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        if ((terrainDirectory == null) == (terrainArchive == null)) throw new IOException("Choose one terrain source");
        if (link && (terrainDirectory == null || !terrainDirectory.toRealPath().startsWith(mapStore(root).toRealPath())))
            throw new IOException("Only this profile's own map pack is linked");
        if (!server.recipe().dbcSources.contains(dbc)) throw new IOException(server.recipe().label + " does not take its DBC tables from there");
        List<ProotLaunch.Mount> mounts = new ArrayList<>(server.serverMounts());
        mounts.add(new ProotLaunch.Mount(worldStore(root), "/esteria-world"));
        List<String> command = new ArrayList<>(Arrays.asList("world", "--store", "/esteria-world", "--dbc", dbc));
        if (terrainDirectory != null) {
            // The owner's data folder lies outside app storage; prepared terrain is the app's own.
            Path terrain = terrainDirectory.toRealPath();
            mounts.add(terrain.startsWith(root) ? new ProotLaunch.Mount(terrain, "/esteria-terrain") : ProotLaunch.Mount.dataFolder(terrain));
            command.addAll(Arrays.asList("--terrain-dir", "/esteria-terrain"));
            if (link) command.add("--link");
            if ("folder".equals(dbc) || "client".equals(dbc)) command.addAll(Arrays.asList("--dbc-dir", "/esteria-terrain/dbc"));
            if ("folder".equals(dbc)) command.add("--data-folder");
        } else {
            mounts.add(new ProotLaunch.Mount(terrainArchive.getParent().toRealPath(), "/esteria-terrain"));
            command.addAll(Arrays.asList("--terrain-zip", "/esteria-terrain/" + terrainArchive.getFileName()));
        }
        return guest(context, root, runtime, server, mounts, command, progress, cancelled, TimeUnit.HOURS.toNanos(4));
    }

    /** True when world data is installed, but composed for another revision of the server. */
    public static boolean worldRefreshNeeded(Path root, ServerPackage server) throws IOException {
        Path world = currentWorld(root);
        if (world == null) return false;
        JSONObject inputs = read(world.resolve("receipt.json"), 16 << 20).optJSONObject("inputs");
        return inputs == null || !server.serverRevision().equals(inputs.optString("serverRevision"));
    }

    /** The installed terrain with the DBC tables of the server's revision now; nothing is copied. */
    public static Outcome refreshWorld(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        List<ProotLaunch.Mount> mounts = new ArrayList<>(server.serverMounts());
        mounts.add(new ProotLaunch.Mount(worldStore(root), "/esteria-world"));
        return guest(context, root, runtime, server, mounts, Arrays.asList("world", "--store", "/esteria-world", "--refresh"), progress, cancelled,
            TimeUnit.HOURS.toNanos(2));
    }

    /** Server configuration with the owner's settings; the guest never reads the database here. */
    public static Outcome configure(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server,
            Map<String, String> overrides, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        Path settings = work(root).resolve("state/owner-world-settings.json");
        JSONObject chosen = new JSONObject();
        try { for (Map.Entry<String, String> entry : new TreeMap<>(overrides).entrySet()) chosen.put(entry.getKey(), entry.getValue()); }
        catch (JSONException impossible) { throw new IOException("Invalid owner settings", impossible); }
        Files.createDirectories(settings.getParent());
        Path temporary = settings.resolveSibling(".owner-world-settings." + UUID.randomUUID() + ".json");
        Files.write(temporary, chosen.toString().getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"));
        Files.move(temporary, settings, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return guest(context, root, runtime, server, server.serverMounts(), Arrays.asList("configure", "--state", "/work/state",
                "--data", "/esteria-data/data", "--load", String.valueOf(load(context, root).level()),
                "--overrides", "/work/state/owner-world-settings.json"), progress, cancelled, TimeUnit.MINUTES.toNanos(5));
    }

    /** How much of the device the active profile's servers may take ({@link ServerLoad}). */
    public static ServerLoad load(Context context, Path root) { return ServerLoad.read(root, deviceMemory(context)); }

    /** Whether the active profile's server has anything a lighter load turns down, by the configuration its last start wrote. */
    public static boolean loadMatters(Path root) throws IOException { return ServerLoad.reducible(work(root).resolve("state/config")); }

    /** The device's memory as Android reports it to apps; 0, the smallest device, while it cannot be read. */
    public static long deviceMemory(Context context) {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        try {
            ActivityManager manager = context.getSystemService(ActivityManager.class);
            if (manager != null) manager.getMemoryInfo(memory);
        } catch (RuntimeException unavailable) { return 0; }
        return memory.totalMem;
    }

    /** authserver and worldserver for one game session; stop() asks both to exit and waits. */
    public static final class Session {
        private final OwnedProcess process;
        private final Path logs;
        private volatile boolean ready;
        private volatile String failure;
        /** The last words of the server that ended, from its own log; "" when the helper gave none. */
        private volatile String lastWords = "";
        private volatile String detail = "";
        private volatile String realmName = "";
        private long consumed;
        Session(OwnedProcess process, Path logs) { this.process = process; this.logs = logs; }
        public boolean isAlive() { return process.isAlive(); }
        public Path logsDirectory() { return logs; }
        public boolean isReady() { return ready && process.isAlive(); }
        /** True once both servers had been ready, whatever came after. */
        boolean wasReady() { return ready; }
        /** What the server calls its realm, once it is ready. */
        String realmName() { return realmName; }
        public String failure() { return failure; }
        /** Why the servers ended or did not start, when their last words name it; null otherwise. */
        public FailureCauses.Cause cause() { return failure == null ? null : FailureCauses.server(failure + "\n" + lastWords); }
        /** The failure for people, the whole of it as its cause; {@code what} is said when nothing known is found. */
        Failure ended(String what) { return failed(what, said(), lastWords, cause(), logs); }
        /** The helper's sentence without its error class; the class alone when there is no sentence. */
        String said() { return detail.isEmpty() ? String.valueOf(failure).trim() : detail; }
        public Map<String, Path> diagnosticLogs() {
            Map<String, Path> result = new TreeMap<>(process.logPaths());
            return Collections.unmodifiableMap(result);
        }
        public io.github.russianranger.esteria.core.runtime.process.ProcessUsageSnapshot usage() { return process.usage(); }
        /** Waits for the guest's ready event; failure or exit throws. */
        public void awaitReady(RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled, long timeoutNanos) throws IOException {
            long deadline = System.nanoTime() + timeoutNanos;
            while (!ready) {
                if (cancelled != null && cancelled.isCancelled()) throw new RuntimeWork.CancelledException();
                poll(progress);
                if (failure != null) throw ended("The servers failed");
                if (!process.isAlive()) throw new IOException("The servers exited during startup (exit " + process.exitCode() + ")");
                if (System.nanoTime() > deadline) throw new IOException("The servers did not become ready in time");
                try { Thread.sleep(200); } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException("Server start interrupted", error); }
            }
        }
        /** Reads new stdout events: phase, ready, failed; done and the last failure are kept. */
        public synchronized void poll(RuntimeWork.Progress progress) throws IOException {
            for (JSONObject event : events(logs.resolve("logs/stdout.log"))) {
                String kind = event.optString("event");
                if (kind.equals("ready")) { realmName = event.optString("realmName"); ready = true; }
                else if (kind.equals("done")) done = event.optJSONObject("result");
                else if (kind.equals("failed")) {
                    lastWords = event.optString("log"); detail = event.optString("detail").trim();
                    failure = event.optString("reason") + " " + event.optString("detail");
                }
                else if (kind.equals("phase") && progress != null) progress.update(describe(event), "", 0, -1);
                else if (kind.equals("navigation") && progress != null) progress.update(navigation(event), "", 0, -1);
                else if (kind.equals("progress") && progress != null)
                    progress.update(phase(event.optString("phase")), "", event.optLong("bytes"), event.optLong("total", -1));
            }
        }
        /** Every complete line not read yet, a megabyte at a time; long map runs log for hours. */
        private List<JSONObject> events(Path stdout) throws IOException {
            List<JSONObject> found = new ArrayList<>();
            if (!EsteriaProfileSetup.regular(stdout)) return found;
            try (RandomAccessFile file = new RandomAccessFile(stdout.toFile(), "r")) {
                while (file.length() > consumed) {
                    file.seek(consumed);
                    byte[] block = new byte[(int) Math.min(1 << 20, file.length() - consumed)];
                    file.readFully(block);
                    int end = block.length - 1;
                    while (end >= 0 && block[end] != '\n') end--;
                    if (end < 0) {
                        if (block.length < (1 << 20)) break;
                        consumed += block.length; continue;  // one oversized line: skip it
                    }
                    consumed += end + 1;
                    for (String line : new String(block, 0, end, StandardCharsets.UTF_8).split("\n")) {
                        try {
                            if (line.startsWith("{")) found.add(new JSONObject(line));
                            else if (line.startsWith("NAVIGATION_PROGRESS {"))
                                found.add(new JSONObject(line.substring(20)).put("event", "navigation"));
                        } catch (JSONException ignored) { }
                    }
                    if (found.size() > 4096) found.subList(0, found.size() - 4096).clear();
                }
            }
            return found;
        }
        private volatile JSONObject done;
        private static String describe(JSONObject event) {
            String phase = event.optString("phase");
            if (phase.equals("navigation-map"))
                return "Navigation: map " + event.optInt("map") + " (" + event.optInt("index") + " of " + event.optInt("total") + " to build)";
            if (phase.equals("navigation-plan"))
                return "Navigation: " + event.optInt("copy") + " maps match the stock world and are copied, " + event.optInt("build") + " are built";
            if (phase.equals("archives-left-out"))
                return "Archives the map extractors cannot open, left out (" + event.optInt("count") + "): " + event.optString("detail");
            if (phase.equals("world-settings")) {
                org.json.JSONArray refused = event.optJSONArray("refused");
                int applied = event.optInt("applied");
                String text = applied == 0 ? "Server settings: none of yours to apply" : "Server settings: " + applied + " of yours applied";
                if (refused != null && refused.length() > 0) {
                    StringBuilder names = new StringBuilder();
                    for (int i = 0; i < refused.length() && names.length() < 300; i++)
                        names.append(i == 0 ? "" : ", ").append(refused.optString(i));
                    text += "; not applied (not in this server's files or managed by the app): " + names;
                }
                return text;
            }
            if (phase.equals("server-load")) {
                String settings = event.optString("detail");
                return "Server load " + ServerLoad.label(Math.max(0, Math.min(ServerLoad.LEAST, event.optInt("load")))) + (settings.isEmpty() ? "" : ": " + settings);
            }
            // A phase with a reason keeps it, so the log says why (for example why the stock world was not used).
            String detail = event.optString("detail"), text = phase(phase);
            return detail.isEmpty() ? text : text + ": " + detail.substring(0, Math.min(300, detail.length()));
        }
        /** The steps an owner watches, in words; the others keep the helper's own name. */
        private static String phase(String phase) {
            switch (phase) {
                case "undo-copy": return "Copying the database, so this step can be undone";
                case "undo": return "Putting the database back as it was";
                case "undo-copy-removed": return "The servers run on the updated database; the copy from before is removed";
                case "backup": return "Backing up accounts and characters";
                case "backup-ready": return "Backup made";
                case "backup-check": return "Checking the backup";
                case "restore": return "Restoring";
                case "update": return "Updating the database for the new server version";
                case "dbimport": return "Applying the server's database updates";
                case "dbimport-again": return "Applying the updates that had to wait for others";
                case "updates-out-of-order": return "Applied after the others, because they needed what later ones bring";
                case "update-left-out": return "Left out, because it does not fit this server's own data";
                case "sql-corrections": return "Corrections to the server's database files";
                case "restarting-interrupted-import": return "The first import was interrupted; starting it over";
                case "realm": return "Realm";
                case "realm-and-account": return "Checking the realm and your account";
                case "content": return "Unpacking the server's database files and scripts";
                case "source": return "Reading the stored source";
                case "dbc-tables": return "Installing the DBC tables";
                case "terrain": return "Installing the terrain";
                default: return phase;
            }
        }
        private static String navigation(JSONObject event) {
            return "Navigation: map " + event.optInt("map") + ", tile " + event.optInt("tileX") + "," + event.optInt("tileY")
                    + " (" + event.optInt("percent") + "% of this map)";
        }
        public void stop(Duration timeout) throws IOException { process.stop(timeout); }
        /** True when the servers had to be terminated instead of stopping on request. */
        public boolean wasForced() { return process.wasForced(); }
        /** After a stop: false when the servers had been ready and the helper did not see worldserver save everything (it then ends with another code than 0). */
        public boolean saved() { return !ready || !process.isAlive() && process.exitCode() == 0; }
    }

    public static Session startServers(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server,
            Path world) throws IOException {
        background();
        if (world == null) throw new IOException("Install maps into the server first");
        List<ProotLaunch.Mount> mounts = new ArrayList<>(server.serverMounts());
        // Mounted under a fixed name, so the world generation's own name (its receipt's) is passed too.
        Path published = world.toRealPath();
        mounts.add(new ProotLaunch.Mount(published, "/esteria-data"));
        Path work = work(root);
        String generation = GuestHelperAssets.install(context, "esteria-server", GuestHelperAssets.directory(work, "esteria-helpers"), HELPERS);
        Path session = session(root);
        writeSelection(work, server);
        List<String> arguments = new ArrayList<>(Arrays.asList("run", "--recipe", "/work/" + SELECTION, "--state", "/work/state", "--data", "/esteria-data/data",
                "--world-generation", published.getFileName().toString(), "--load", String.valueOf(load(context, root).level())));
        if (writeWorldSettings(context, work)) arguments.addAll(Arrays.asList("--world-settings", "/work/" + WORLD_SETTINGS));
        OwnedProcess process = ProotProcess.startInteractive(context, runtime.installer(), runtime.packagePlan(), work, session,
                command(generation, arguments),
                Collections.emptyMap(), mounts, child -> {
                    if (!child.writeInput("shutdown\n".getBytes(StandardCharsets.US_ASCII), Duration.ofSeconds(1)))
                        throw new IOException("Server shutdown request was not delivered");
                });
        return new Session(process, session);
    }

    /**
     * The owner's server settings (Options → Server settings) for this start, or none: a document
     * from a previous start never outlives the choices it came from. The guest admits only keys of
     * the configuration it renders that the Esteria policy leaves open.
     */
    static boolean writeWorldSettings(Context context, Path work) throws IOException {
        Path document = work.resolve(WORLD_SETTINGS);
        byte[] settings;
        try { settings = ServerSettingsStore.sessionDocument(context); }
        catch (IOException unreadable) { settings = null; }
        if (settings == null) { Files.deleteIfExists(document); return false; }
        Files.createDirectories(document.getParent());
        Path temporary = document.resolveSibling(".world-overrides." + UUID.randomUUID() + ".json");
        try {
            Files.write(temporary, settings, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"));
            Files.move(temporary, document, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return true;
    }

    /** The profile's recipe and revision, exactly as the guest helper checks them again. */
    private static void writeSelection(Path work, ServerPackage server) throws IOException {
        Path document = work.resolve(SELECTION);
        Files.createDirectories(document.getParent());
        Path temporary = document.resolveSibling(".server-recipe." + UUID.randomUUID() + ".json");
        try {
            Files.write(temporary, server.recipe().selection(server.serverRevision()).getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"));
            Files.move(temporary, document, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    static Outcome guest(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server, List<ProotLaunch.Mount> mounts,
            List<String> command, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled, long timeoutNanos) throws IOException {
        Path work = work(root);
        List<String> arguments = new ArrayList<>(command);
        // Backups and the undo copy work on the database alone, whatever server it belongs to.
        if (!arguments.get(0).equals("backup") && !arguments.get(0).equals("guard")) {
            writeSelection(work, server);
            arguments.addAll(1, Arrays.asList("--recipe", "/work/" + SELECTION));
        }
        String generation = GuestHelperAssets.install(context, "esteria-server", GuestHelperAssets.directory(work, "esteria-helpers"), HELPERS);
        Path session = session(root);
        OwnedProcess process = ProotProcess.start(context, runtime.installer(), runtime.packagePlan(), work, session,
                command(generation, arguments), Collections.emptyMap(), mounts, null);
        return follow(process, session, arguments.get(0), progress, cancelled, timeoutNanos);
    }

    /** Relays a guest command's progress until it exits; its "done" result, or its failure. */
    static Outcome follow(OwnedProcess process, Path session, String name, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled, long timeoutNanos) throws IOException {
        Session reader = new Session(process, session);
        long deadline = System.nanoTime() + timeoutNanos;
        try {
            while (process.isAlive()) {
                if (cancelled != null && cancelled.isCancelled()) throw new RuntimeWork.CancelledException();
                if (System.nanoTime() > deadline) throw new Failure("The server's " + name + " step exceeded its time limit; outputs retained", session);
                reader.poll(progress);
                try { Thread.sleep(250); } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException("Interrupted; outputs retained", error); }
            }
        } catch (IOException | RuntimeException error) {
            if (process.isAlive()) try { process.stop(Duration.ofSeconds(20)); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
        reader.poll(null);
        RuntimeWork.checkMemoryPressureExit(process.exitCode());
        if (process.exitCode() != 0 || reader.done == null) {
            String said = reader.failure == null ? "exit " + process.exitCode() : reader.said();
            throw failed("The server's " + name + " step failed", said, reader.lastWords, FailureCauses.database(said), session);
        }
        return new Outcome(reader.done, session);
    }

    /**
     * A helper run that ended without its result, in words for its owner: what is known to help first. {@link #cause}
     * names a known reason (null otherwise), the exception's own cause keeps everything the program said for the log,
     * and its session logs stay readable for the support bundle.
     */
    public static final class Failure extends IOException {
        public final Path session;
        public final FailureCauses.Cause cause;
        Failure(String message, Path session) { this(message, session, null, null); }
        Failure(String message, Path session, FailureCauses.Cause cause, Throwable everything) { super(message, everything); this.session = session; this.cause = cause; }
        /** The first failure of a known reason in an exception's chain, or null. */
        public static Failure known(Throwable error) {
            for (Throwable link = error; link != null; link = link.getCause()) {
                if (link instanceof Failure && ((Failure) link).cause != null) return (Failure) link;
                for (Throwable other : link.getSuppressed()) if (other instanceof Failure && ((Failure) other).cause != null) return (Failure) other;
            }
            return null;
        }
    }

    /** {@code what} happened, why in plain words when it is known, else the program's first words; all of it goes to the log. */
    private static Failure failed(String what, String said, String lastWords, FailureCauses.Cause cause, Path session) {
        IOException everything = new IOException(what + ": " + said + (lastWords.isEmpty() ? "" : "\n" + lastWords.substring(Math.max(0, lastWords.length() - 1600))));
        String text = cause != null ? what + ". " + cause + "." : what + ": " + (said.length() > 400 ? said.substring(0, 400) + "…" : said);
        return new Failure(text, session, cause, everything);
    }

    private static List<String> command(String generation, List<String> arguments) {
        List<String> command = new ArrayList<>(Arrays.asList("/usr/bin/python3", "-B", "-s", "-E",
                "/work/esteria-helpers/" + generation + "/esteria_server.py"));
        command.addAll(arguments);
        return command;
    }

    private static Path session(Path root) throws IOException {
        Path sessions = GuestHelperAssets.directory(root, "state/esteria-operations");
        return Files.createDirectory(sessions.resolve(UUID.randomUUID().toString().replace("-", "")),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    static JSONObject read(Path path) throws IOException { return read(path, 1 << 20); }

    static JSONObject read(Path path, int maximum) throws IOException {
        if (!EsteriaProfileSetup.regular(path) || Files.size(path) > maximum) throw new IOException("Invalid server record: " + path.getFileName());
        try { return new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)); }
        catch (JSONException error) { throw new IOException("Invalid server record: " + path.getFileName(), error); }
    }

    private static void update(RuntimeWork.Progress progress, String phase) {
        if (progress != null) progress.update(phase, "", 0, -1);
    }

    private static void background() {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("Server work must run off the UI thread");
    }
}
