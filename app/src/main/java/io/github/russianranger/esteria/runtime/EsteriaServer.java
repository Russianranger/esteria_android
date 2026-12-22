package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.os.Looper;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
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
 * The Esteria profile's server side, through runtime/esteria_server.py in the shared Ubuntu
 * runtime: database setup (MySQL bootstrap, then dbimport with every Esteria update, realm row and
 * local account), world data composition, configuration and the authserver/worldserver session.
 * State lives in the profile-owned {@code state/server-work} and {@code server-data-work}, so it is
 * parked with the profile. Nothing here claims gameplay.
 */
public final class EsteriaServer {
    /** The whole bundled set; map packs and shaders reuse the stock preparation helpers byte for byte, as libraries. */
    static final Set<String> HELPERS = Collections.unmodifiableSet(new java.util.HashSet<>(Arrays.asList(
            "esteria_server.py", "mysql_bootstrap.py", "provision_local_realm.py", "provision_local_account.py",
            "owned_process_group.py", "esteria_maps.py", "server_data_generation.py", "server_data_preflight.py",
            "shader_generation.py", "extractor_order.py", "world_io.py", "esteria_shaders.py", "stock_content_inspection.py",
            "stock_shader_translate.py", "world_config_overrides.py", "world-config-policy.json", "server_backup.py",
            "server_recipe.py")));
    /** The owner's server settings for one start, beside the configuration the guest renders. */
    static final String WORLD_SETTINGS = "state/" + ServerSettingsStore.DOCUMENT;
    /** Guest mount of the Esteria profile's own map tools (its navigation generator). */
    static final String NAVIGATION_MOUNT = "/esteria-navigation";
    static final String DATABASE_RECEIPT = "state/esteria-database.json";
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
        if (!target.matches("generations/[0-9a-f]{64}")) throw new IOException("Invalid Esteria world data pointer");
        Path generation = worldStore(root).resolve(target);
        if (!Files.isDirectory(generation, LinkOption.NOFOLLOW_LINKS) || !EsteriaProfileSetup.regular(generation.resolve("receipt.json")))
            throw new IOException("Esteria world data pointer has no published generation");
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

    /** The Esteria server revision the prepared database was set up for, or null when there is none. */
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
    public static Outcome generateMaps(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
            ServerDataToolsSetup dataTools, String locale, int threads, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        if (!locale.matches("[a-z]{2}[A-Z]{2}") || threads < 1 || threads > 2) throw new IOException("Invalid map pack options");
        Path tools = dataTools.current(), navigation = profile.current(EsteriaProfileSetup.Component.EXTRACTORS);
        if (tools == null || navigation == null) throw new IOException("Prepare the Esteria server first (Setup → Prepare)");
        Path game = root.resolve("game");
        String generation;
        try { generation = io.github.russianranger.esteria.core.runtime.process.ShaderRunPlan.current(game); }
        catch (IOException missing) { throw new IOException("Link or import the Esteria client first (Setup → Link client folder)", missing); }
        Path data = game.resolve("generations").resolve(generation).resolve("data");
        if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Link or import the Esteria client first");
        // The import stays unchanged while its files are read, as for the stock world.
        try (io.github.russianranger.esteria.core.runtime.ExclusiveFileLease lease =
                io.github.russianranger.esteria.core.runtime.ExclusiveFileLease.acquire(game.resolve("import.lock"),
                        "The client is in use by another operation")) {
            return generateMaps(context, root, runtime, profile, dataTools, locale, threads, progress, cancelled, game, generation, data, tools, navigation);
        }
    }

    private static Outcome generateMaps(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
            ServerDataToolsSetup dataTools, String locale, int threads, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled,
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

    /** MySQL bootstrap (shared helper), then the Esteria schema with dbimport, realm row and account. */
    public static Outcome prepareDatabase(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        update(progress, "esteria-database-bootstrap");
        ServerDatabaseSetup.prepare(context, root, runtime, progress, cancelled);
        if (databasePrepared(root)) return new Outcome(read(work(root).resolve(DATABASE_RECEIPT)), null);
        ServerDatabaseService.Handle database = ServerDatabaseService.start(context, root, runtime);
        try {
            AtomicBoolean stop = new AtomicBoolean();
            try { ServerDatabaseService.awaitReady(database, System.nanoTime() + TimeUnit.MINUTES.toNanos(3), stop); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException("Database start interrupted", error); }
            update(progress, "esteria-database-schema");
            return guest(context, root, runtime, profile.serverMounts(), Arrays.asList("database", "--state", "/work/state",
                    "--mysql-version", runtime.expectedMysqlVersion()), progress, cancelled, TimeUnit.HOURS.toNanos(3));
        } finally {
            database.stop(Duration.ofSeconds(30));
        }
    }

    /**
     * Publishes world data: terrain from a prepared data directory or the official v20 Data.zip, plus
     * the DBC snapshot. {@code link} hard-links this profile's own map pack (same storage, immutable);
     * the stock world is always copied, because links would change the link counts its fast start records.
     */
    public static Outcome composeWorld(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
            Path terrainDirectory, Path terrainArchive, boolean link, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        if ((terrainDirectory == null) == (terrainArchive == null)) throw new IOException("Choose one terrain source");
        if (link && (terrainDirectory == null || !terrainDirectory.toRealPath().startsWith(mapStore(root).toRealPath())))
            throw new IOException("Only this profile's own map pack is linked");
        List<ProotLaunch.Mount> mounts = new ArrayList<>(profile.serverMounts());
        mounts.add(new ProotLaunch.Mount(worldStore(root), "/esteria-world"));
        List<String> command = new ArrayList<>(Arrays.asList("world", "--store", "/esteria-world"));
        if (terrainDirectory != null) {
            mounts.add(new ProotLaunch.Mount(terrainDirectory.toRealPath(), "/esteria-terrain"));
            command.addAll(Arrays.asList("--terrain-dir", "/esteria-terrain"));
            if (link) command.add("--link");
        } else {
            mounts.add(new ProotLaunch.Mount(terrainArchive.getParent().toRealPath(), "/esteria-terrain"));
            command.addAll(Arrays.asList("--terrain-zip", "/esteria-terrain/" + terrainArchive.getFileName()));
        }
        return guest(context, root, runtime, mounts, command, progress, cancelled, TimeUnit.HOURS.toNanos(4));
    }

    /** Server configuration with the owner's settings; the guest never reads the database here. */
    public static Outcome configure(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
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
        return guest(context, root, runtime, profile.serverMounts(), Arrays.asList("configure", "--state", "/work/state",
                "--data", "/esteria-data/data", "--overrides", "/work/state/owner-world-settings.json"), progress, cancelled,
                TimeUnit.MINUTES.toNanos(5));
    }

    /** authserver and worldserver for one game session; stop() asks both to exit and waits. */
    public static final class Session {
        private final OwnedProcess process;
        private final Path logs;
        private volatile boolean ready;
        private volatile String failure;
        private long consumed;
        Session(OwnedProcess process, Path logs) { this.process = process; this.logs = logs; }
        public boolean isAlive() { return process.isAlive(); }
        public Path logsDirectory() { return logs; }
        public boolean isReady() { return ready && process.isAlive(); }
        public String failure() { return failure; }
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
                if (failure != null) throw new IOException("Esteria servers failed: " + failure);
                if (!process.isAlive()) throw new IOException("Esteria servers exited during startup (exit " + process.exitCode() + ")");
                if (System.nanoTime() > deadline) throw new IOException("Esteria servers did not become ready in time");
                try { Thread.sleep(200); } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException("Server start interrupted", error); }
            }
        }
        /** Reads new stdout events: phase, ready, failed; done and the last failure are kept. */
        public synchronized void poll(RuntimeWork.Progress progress) throws IOException {
            for (JSONObject event : events(logs.resolve("logs/stdout.log"))) {
                String kind = event.optString("event");
                if (kind.equals("ready")) ready = true;
                else if (kind.equals("done")) done = event.optJSONObject("result");
                else if (kind.equals("failed")) failure = event.optString("reason") + " " + event.optString("detail");
                else if (kind.equals("phase") && progress != null) progress.update(describe(event), "", 0, -1);
                else if (kind.equals("navigation") && progress != null) progress.update(navigation(event), "", 0, -1);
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
                    text += "; not applied (not in this server's files or managed by Esteria): " + names;
                }
                return text;
            }
            // A phase with a reason keeps it, so the log says why (for example why the stock world was not used).
            String detail = event.optString("detail");
            return detail.isEmpty() ? phase : phase + ": " + detail.substring(0, Math.min(300, detail.length()));
        }
        private static String navigation(JSONObject event) {
            return "Navigation: map " + event.optInt("map") + ", tile " + event.optInt("tileX") + "," + event.optInt("tileY")
                    + " (" + event.optInt("percent") + "% of this map)";
        }
        public void stop(Duration timeout) throws IOException { process.stop(timeout); }
        /** True when the servers had to be terminated instead of stopping on request. */
        public boolean wasForced() { return process.wasForced(); }
    }

    public static Session startServers(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
            Path world) throws IOException {
        background();
        if (world == null) throw new IOException("Install maps into the Esteria server first");
        List<ProotLaunch.Mount> mounts = new ArrayList<>(profile.serverMounts());
        // Mounted under a fixed name, so the world generation's own name (its receipt's) is passed too.
        Path published = world.toRealPath();
        mounts.add(new ProotLaunch.Mount(published, "/esteria-data"));
        Path work = work(root);
        String generation = GuestHelperAssets.install(context, "esteria-server", GuestHelperAssets.directory(work, "esteria-helpers"), HELPERS);
        Path session = session(root);
        List<String> arguments = new ArrayList<>(Arrays.asList("run", "--state", "/work/state", "--data", "/esteria-data/data",
                "--world-generation", published.getFileName().toString()));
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

    private static Outcome guest(Context context, Path root, ServerRuntimeSetup runtime, List<ProotLaunch.Mount> mounts,
            List<String> arguments, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled, long timeoutNanos) throws IOException {
        Path work = work(root);
        String generation = GuestHelperAssets.install(context, "esteria-server", GuestHelperAssets.directory(work, "esteria-helpers"), HELPERS);
        Path session = session(root);
        OwnedProcess process = ProotProcess.start(context, runtime.installer(), runtime.packagePlan(), work, session,
                command(generation, arguments), Collections.emptyMap(), mounts, null);
        return follow(process, session, arguments.get(0), progress, cancelled, timeoutNanos);
    }

    /** Relays a guest command's progress until it exits; its "done" result, or its failure. */
    private static Outcome follow(OwnedProcess process, Path session, String name, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled, long timeoutNanos) throws IOException {
        Session reader = new Session(process, session);
        long deadline = System.nanoTime() + timeoutNanos;
        try {
            while (process.isAlive()) {
                if (cancelled != null && cancelled.isCancelled()) throw new RuntimeWork.CancelledException();
                if (System.nanoTime() > deadline) throw new Failure("Esteria " + name + " exceeded its time limit; outputs retained", session);
                reader.poll(progress);
                try { Thread.sleep(250); } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException("Interrupted; outputs retained", error); }
            }
        } catch (IOException | RuntimeException error) {
            if (process.isAlive()) try { process.stop(Duration.ofSeconds(20)); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
        reader.poll(null);
        RuntimeWork.checkMemoryPressureExit(process.exitCode());
        if (process.exitCode() != 0 || reader.done == null)
            throw new Failure("Esteria " + name + " failed" + (reader.failure == null ? " (exit " + process.exitCode() + ")" : ": " + reader.failure.trim()), session);
        return new Outcome(reader.done, session);
    }

    /** A helper run that ended without its result; its session logs stay readable for the support bundle. */
    public static final class Failure extends IOException {
        public final Path session;
        Failure(String message, Path session) { super(message); this.session = session; }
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

    private static JSONObject read(Path path) throws IOException {
        if (!EsteriaProfileSetup.regular(path) || Files.size(path) > (1 << 20)) throw new IOException("Invalid Esteria receipt");
        try { return new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)); }
        catch (JSONException error) { throw new IOException("Invalid Esteria receipt", error); }
    }

    private static void update(RuntimeWork.Progress progress, String phase) {
        if (progress != null) progress.update(phase, "", 0, -1);
    }

    private static void background() {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("Esteria server work must run off the UI thread");
    }
}
