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
    static final Set<String> HELPERS = Collections.unmodifiableSet(new java.util.HashSet<>(Arrays.asList(
            "esteria_server.py", "mysql_bootstrap.py", "provision_local_realm.py", "provision_local_account.py",
            "owned_process_group.py")));
    static final String DATABASE_RECEIPT = "state/esteria-database.json";
    private EsteriaServer() { }

    /** A finished guest command: its last "done" result and its private logs. */
    public static final class Outcome {
        public final JSONObject result; public final Path logs;
        Outcome(JSONObject result, Path logs) { this.result = result; this.logs = logs; }
    }

    public static Path work(Path root) throws IOException { return GuestHelperAssets.directory(root, "state/server-work"); }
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

    /** Terrain of the stock profile's prepared world, read where the stock profile is parked. */
    public static Path parkedStockTerrain(Path root) throws IOException {
        Path store = root.resolve("profiles/stock-3.3.5a/server-data-work/server-data");
        Path current = store.resolve("current");
        if (!EsteriaProfileSetup.regular(current) || Files.size(current) != 65) return null;
        String key = new String(Files.readAllBytes(current), StandardCharsets.US_ASCII).trim();
        if (!key.matches("[0-9a-f]{64}")) return null;
        Path data = store.resolve("generations").resolve(key).resolve("data");
        for (String name : new String[]{"maps", "vmaps", "mmaps", "Cameras"})
            if (!Files.isDirectory(data.resolve(name), LinkOption.NOFOLLOW_LINKS)) return null;
        return data;
    }

    public static boolean databasePrepared(Path root) throws IOException {
        return EsteriaProfileSetup.regular(work(root).resolve(DATABASE_RECEIPT));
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
            database.stop(Duration.ofSeconds(60));
        }
    }

    /** Publishes world data: terrain from a prepared data directory or the official v20 Data.zip, plus the DBC snapshot. */
    public static Outcome composeWorld(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
            Path terrainDirectory, Path terrainArchive, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        background();
        if ((terrainDirectory == null) == (terrainArchive == null)) throw new IOException("Choose one terrain source");
        List<ProotLaunch.Mount> mounts = new ArrayList<>(profile.serverMounts());
        mounts.add(new ProotLaunch.Mount(worldStore(root), "/esteria-world"));
        List<String> command = new ArrayList<>(Arrays.asList("world", "--store", "/esteria-world"));
        if (terrainDirectory != null) {
            mounts.add(new ProotLaunch.Mount(terrainDirectory.toRealPath(), "/esteria-terrain"));
            command.addAll(Arrays.asList("--terrain-dir", "/esteria-terrain"));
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
        /** Reads new stdout events: phase, ready, failed. */
        public synchronized void poll(RuntimeWork.Progress progress) throws IOException {
            for (JSONObject event : events(logs.resolve("logs/stdout.log"))) {
                String kind = event.optString("event");
                if (kind.equals("ready")) ready = true;
                else if (kind.equals("failed")) failure = event.optString("reason") + " " + event.optString("detail");
                else if (kind.equals("phase") && progress != null) progress.update(event.optString("phase"), "", 0, -1);
            }
        }
        private List<JSONObject> events(Path stdout) throws IOException {
            List<JSONObject> found = new ArrayList<>();
            if (!EsteriaProfileSetup.regular(stdout)) return found;
            try (RandomAccessFile file = new RandomAccessFile(stdout.toFile(), "r")) {
                if (file.length() <= consumed) return found;
                file.seek(consumed);
                byte[] block = new byte[(int) Math.min(1 << 20, file.length() - consumed)];
                file.readFully(block);
                String text = new String(block, StandardCharsets.UTF_8);
                int end = text.lastIndexOf('\n');
                if (end < 0) return found;
                consumed += text.substring(0, end + 1).getBytes(StandardCharsets.UTF_8).length;
                for (String line : text.substring(0, end).split("\n")) {
                    try { if (line.startsWith("{")) found.add(new JSONObject(line)); } catch (JSONException ignored) { }
                }
            }
            return found;
        }
        public void stop(Duration timeout) throws IOException { process.stop(timeout); }
    }

    public static Session startServers(Context context, Path root, ServerRuntimeSetup runtime, EsteriaProfileSetup profile,
            Path world) throws IOException {
        background();
        if (world == null) throw new IOException("Install maps into the Esteria server first");
        List<ProotLaunch.Mount> mounts = new ArrayList<>(profile.serverMounts());
        mounts.add(new ProotLaunch.Mount(world.toRealPath(), "/esteria-data"));
        Path work = work(root);
        String generation = GuestHelperAssets.install(context, "esteria-server", GuestHelperAssets.directory(work, "esteria-helpers"), HELPERS);
        Path session = session(root);
        OwnedProcess process = ProotProcess.startInteractive(context, runtime.installer(), runtime.packagePlan(), work, session,
                command(generation, Arrays.asList("run", "--state", "/work/state", "--data", "/esteria-data/data")),
                Collections.emptyMap(), mounts, child -> {
                    if (!child.writeInput("shutdown\n".getBytes(StandardCharsets.US_ASCII), Duration.ofSeconds(1)))
                        throw new IOException("Server shutdown request was not delivered");
                });
        return new Session(process, session);
    }

    private static Outcome guest(Context context, Path root, ServerRuntimeSetup runtime, List<ProotLaunch.Mount> mounts,
            List<String> arguments, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled, long timeoutNanos) throws IOException {
        Path work = work(root);
        String generation = GuestHelperAssets.install(context, "esteria-server", GuestHelperAssets.directory(work, "esteria-helpers"), HELPERS);
        Path session = session(root);
        OwnedProcess process = ProotProcess.start(context, runtime.installer(), runtime.packagePlan(), work, session,
                command(generation, arguments), Collections.emptyMap(), mounts, null);
        Session reader = new Session(process, session);
        long deadline = System.nanoTime() + timeoutNanos;
        try {
            while (process.isAlive()) {
                if (cancelled != null && cancelled.isCancelled()) throw new RuntimeWork.CancelledException();
                if (System.nanoTime() > deadline) throw new IOException("Esteria " + arguments.get(0) + " exceeded its time limit; outputs retained");
                reader.poll(progress);
                try { Thread.sleep(250); } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException("Interrupted; outputs retained", error); }
            }
        } catch (IOException | RuntimeException error) {
            if (process.isAlive()) try { process.stop(Duration.ofSeconds(20)); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
        RuntimeWork.checkMemoryPressureExit(process.exitCode());
        JSONObject done = null; String failed = null;
        reader.consumed = 0;
        for (JSONObject event : reader.events(session.resolve("logs/stdout.log"))) {
            if ("done".equals(event.optString("event"))) done = event.optJSONObject("result");
            if ("failed".equals(event.optString("event"))) failed = event.optString("detail", event.optString("reason"));
        }
        if (process.exitCode() != 0 || done == null)
            throw new IOException("Esteria " + arguments.get(0) + " failed" + (failed == null ? " (exit " + process.exitCode() + ")" : ": " + failed));
        return new Outcome(done, session);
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
