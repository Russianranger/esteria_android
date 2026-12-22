package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.core.runtime.install.ClientLaunchView;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder;
import io.github.russianranger.esteria.presentation.ClientPresentationSession;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs the installed app's own Windows client path on Android, under PRoot, with the stand-in client
 * (runtime/windows-client-probe/standin.c): allow the program, prepare its Wine prefix, start the private
 * display, start the client, type the login, walk, close it, read what it saw; then a client that crashes. A separate
 * observer DEX: only the installed package supplies product classes and assets. No server, no graphics chip.
 */
public final class WindowsClientOnAndroid {
    private static final String ACCOUNT = "EST0123456789ABCD", PASSWORD = "ABCDEFGH23456789", REALM = "From the Ashes";
    private static void require(boolean ok, String reason) throws IOException { InstalledApp.require(ok, reason); }
    private static void say(String line) { InstalledApp.say(line); }
    private static String text(Path file, java.nio.charset.Charset charset) throws IOException { return InstalledApp.text(file, charset); }

    public static void main(String[] args) throws Exception {
        InstalledApp.main("windows-client", (context, root) -> run(context, root, Paths.get(args[0]), args.length > 1 ? Paths.get(args[1]) : null));
    }

    private static void run(Context context, Path root, Path folder, Path probe) throws Exception {
        RuntimeSetup wine = new RuntimeSetup(context, root);
        GuestBridgeSetup bridges = new GuestBridgeSetup(context, root);
        // The container is offline: the runtime's pinned archive, which the app downloads once, is handed to its own cache.
        io.github.russianranger.esteria.core.runtime.install.RuntimePackagePlan plan = wine.packagePlan();
        new io.github.russianranger.esteria.core.runtime.install.DownloadCache(root.resolve("runtime-downloads")).obtain(
            java.net.URI.create("https://github.com/" + plan.archiveName), plan.archiveName, plan.archiveBytes, plan.archiveSha256,
            RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED, (url, offset) ->
                new io.github.russianranger.esteria.core.runtime.install.DownloadCache.Response(200, plan.archiveBytes, null,
                    Files.newInputStream(folder.resolveSibling(plan.archiveName))));
        wine.prepare(RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED); say("wine installed");
        bridges.prepare(RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED);
        ClientLaunchView.BundledAddOns addOns = null;
        if (ControllerAddOnsSetup.packaged()) {
            ControllerAddOnsSetup controller = new ControllerAddOnsSetup(context, root);
            controller.prepare(RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED); addOns = controller.bundled();
        }
        Path state = root.resolve("state");
        if (!Files.isDirectory(state)) Files.createDirectory(state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        WindowsClientFolder client = WindowsClientFolder.inspect(folder.toRealPath(), null);
        WindowsClientSetup setup = new WindowsClientSetup(context, root);
        try { setup.prepare(client, "enUS", addOns, wine.archiveSha256(), RuntimeWork.NEVER_CANCELLED); throw new AssertionError("an unasked program was prepared"); }
        catch (IOException expected) { require(expected.getMessage().contains("Allow it in Setup"), "another refusal: " + expected.getMessage()); }
        WindowsClientFolder.allow(state, client, client.sha256());
        WindowsClientSetup.Launch launch = setup.prepare(client, "enUS", addOns, wine.archiveSha256(), RuntimeWork.NEVER_CANCELLED);
        GameSession.prepareWindowsClient(context, root, launch, null, (phase, path, completed, total) -> say("phase " + phase), RuntimeWork.NEVER_CANCELLED);
        say("prefix prepared");
        GameSession.prepareWindowsClient(context, root, launch, null, (phase, path, completed, total) -> { throw new IllegalStateException("prepared again"); }, RuntimeWork.NEVER_CANCELLED);
        if (probe != null) probes(context, root, wine, launch, probe);
        for (int number = 1; number <= 2; number++) session(context, root, launch, addOns != null, number);
        crash(context, root, launch);
    }

    /** A client that writes a crash report and waits behind a window: the runner ends it, the app knows why, and the report names nobody. */
    private static void crash(Context context, Path root, WindowsClientSetup.Launch launch) throws Exception {
        try (ClientLaunchSetup.Lease lease = ClientLaunchSetup.claim(root)) {
            ClientPresentationSession display = ClientPresentationSession.begin(context, ClientPresentationSession.Prepared.inspect(context, lease.work),
                new ClientPresentationSession.Events() {
                    public void frameSize(int width, int height) { }
                    public void failed(String reason) { say("presentation failed " + reason); }
                });
            OwnedProcess process = null;
            try {
                display.start();
                process = display.startWindowsClient(launch, null, ACCOUNT, REALM);
                long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
                while (process.isAlive()) {
                    require(System.nanoTime() < deadline, "a client that crashed was not ended");
                    Thread.sleep(8000);
                    if (process.isAlive()) try { type(display, "crash"); } catch (IOException ended) { /* It crashed meanwhile. */ }
                }
                String why = display.windowsClientFailure(); say("crash: exit " + process.exitCode() + ", " + why);
                require(process.exitCode() == 1 && why.equals("it crashed (ERROR #132 (0x85100084) Fatal Exception, 0xC000001D (ILLEGAL_INSTRUCTION) at 0023:02EE4360)"),
                    "the crash was not understood");
            } finally {
                if (process != null && process.isAlive()) try { process.stop(Duration.ZERO); } catch (IOException forced) { /* The failure above says more. */ }
                display.close(Duration.ofSeconds(20));
            }
            String report = text(lease.work.resolve("windows-client/logs/client-report.log"), StandardCharsets.UTF_8);
            require(report.contains("ILLEGAL_INSTRUCTION") && report.contains("== direct3d"), "the crash has no report");
            for (String name : List.of("hiddenname", "somebody", "somewhere", ACCOUNT.toLowerCase(java.util.Locale.ROOT)))
                require(!report.toLowerCase(java.util.Locale.ROOT).contains(name), "the crash report names " + name);
        }
        say("crash passed");
    }

    /** Setting up a prefix and running a small 32-bit console program, to tell the translator's own trouble from a client's. */
    private static void probes(Context context, Path root, RuntimeSetup wine, WindowsClientSetup.Launch launch, Path program) throws Exception {
        try (ClientLaunchSetup.Lease lease = ClientLaunchSetup.claim(root)) {
            Path place = lease.work.resolve("azm-probe");
            if (!Files.isDirectory(place)) Files.createDirectory(place, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Files.copy(program, place.resolve("probe.exe"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            for (List<String> folder : List.of(List.<String>of(), List.of("-b", "/sys/devices/system/cpu"))) {
                String label = folder.isEmpty() ? "no processor folder" : "with it", work = "/work/azm-probe/" + (folder.isEmpty() ? "plain" : "cpu");
                List<String> runner = new java.util.ArrayList<>(List.of("/usr/bin/python3", "-B", "-s", "-E", WindowsClientFolder.GUEST_HELPERS + "/windows_client.py"));
                runner.addAll(launch.client.arguments(launch.digest, "", "", launch.locale, "1280x720", 0, null, List.of()));
                runner.addAll(List.of("--work", work, "--prepare-only"));
                probe(context, root, wine, lease.work, label + ", prefix", runner, java.util.Map.of(), List.of(
                    new io.github.russianranger.esteria.core.runtime.process.ProotLaunch.Mount(launch.helpers, WindowsClientFolder.GUEST_HELPERS),
                    new io.github.russianranger.esteria.core.runtime.process.ProotLaunch.Mount(launch.layers, WindowsClientFolder.GUEST_LAYERS),
                    io.github.russianranger.esteria.core.runtime.process.ProotLaunch.Mount.clientFolder(launch.client.folder)), folder);
                probe(context, root, wine, lease.work, label + ", files", List.of("/bin/sh", "-c", "cd " + work + "/prefix/drive_c/windows; ls syswow64 | wc -l; ls -la syswow64/kernel32.dll "
                    + "syswow64/ntdll.dll system32/libwow64fex.dll; ls system32 | wc -l"), java.util.Map.of(), List.of(), folder);
                probe(context, root, wine, lease.work, label + ", program", List.of("/opt/wine/bin/wine", "Z:\\work\\azm-probe\\probe.exe"), java.util.Map.of(
                    "WINEPREFIX", work + "/prefix", "WINEARCH", "win64", "FEX_X87REDUCEDPRECISION", "1", "FEX_DISABLETELEMETRY", "1", "WINEDEBUG", "+loaddll"), List.of(), folder);
            }
        }
    }
    private static int probes;
    private static void probe(Context context, Path root, RuntimeSetup wine, Path work, String label, List<String> command, java.util.Map<String, String> extra,
            List<io.github.russianranger.esteria.core.runtime.process.ProotLaunch.Mount> mounts, List<String> folder) throws Exception {
        java.util.Map<String, String> environment = new java.util.TreeMap<>(java.util.Map.of("WINEDLLOVERRIDES", "winemenubuilder,mshtml,mscoree=;winepulse.drv=",
            "WINEESYNC", "0", "WINEFSYNC", "0"));
        environment.putAll(extra);
        Path session = Files.createDirectory(root.resolve("probe-session-" + probes++), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        long began = System.nanoTime();
        OwnedProcess.Specification plan = ProotProcess.prepare(context, wine.installer(), wine.packagePlan(), work, session, command, wine.wineEnvironment(environment), mounts);
        List<String> arguments = new java.util.ArrayList<>(plan.arguments); arguments.addAll(arguments.indexOf("-w"), folder);
        OwnedProcess process = OwnedProcess.start(new NativeProcessBridge(), new OwnedProcess.Specification(plan.executable, arguments,
            plan.environment, plan.cwd, plan.stdout, plan.stderr), null);
        while (process.isAlive() && System.nanoTime() - began < TimeUnit.SECONDS.toNanos(120)) Thread.sleep(200);
        boolean finished = !process.isAlive();
        if (!finished) try { process.stop(Duration.ZERO); } catch (IOException forced) { /* It is over either way. */ }
        say("probe " + label + ": " + (finished ? "exit " + process.exitCode() : "still running after 120 s") + " in "
            + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) + " ms " + text(session.resolve("logs/stdout.log"), StandardCharsets.ISO_8859_1).replace('\n', '|'));
        String[] lines = text(session.resolve("logs/stderr.log"), StandardCharsets.ISO_8859_1).split("\n");
        for (int line = 0; line < lines.length; line++)
            if ((line < 30 || line >= lines.length - 30) && !lines[line].startsWith("ESTERIA_PRIVATE_PE_COPY")) say("  " + label + " " + line + "/" + lines.length + " " + lines[line]);
    }

    /** One game session without servers: the same presentation owner and client process a game start uses. */
    private static void session(Context context, Path root, WindowsClientSetup.Launch launch, boolean addOns, int number) throws Exception {
        AtomicReference<String> asked = new AtomicReference<>();
        try (ClientLaunchSetup.Lease lease = ClientLaunchSetup.claim(root); ServerSocket realm = new ServerSocket(3724, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread answers = new Thread(() -> {
                try (Socket link = realm.accept()) {
                    byte[] line = new byte[128]; int count = link.getInputStream().read(line);
                    asked.set(new String(line, 0, Math.max(0, count), StandardCharsets.US_ASCII).trim());
                    link.getOutputStream().write("WELCOME\n".getBytes(StandardCharsets.US_ASCII)); link.getOutputStream().flush();
                } catch (IOException closed) { /* The session ends first. */ }
            }, "realm");
            answers.setDaemon(true); answers.start();
            ClientPresentationSession display = ClientPresentationSession.begin(context, ClientPresentationSession.Prepared.inspect(context, lease.work),
                new ClientPresentationSession.Events() {
                    public void frameSize(int width, int height) { say("frame " + width + "x" + height); }
                    public void failed(String reason) { say("presentation failed " + reason); }
                });
            OwnedProcess process = null;
            try {
                display.start(); say("display ready");
                process = display.startWindowsClient(launch, null, ACCOUNT, REALM);
                Path output = display.diagnosticLogs().get("client.stdout.log");
                await(process, display, () -> Files.exists(output) && text(output, StandardCharsets.UTF_8).contains("windows-client-started"), 180, "the client was not started");
                say("client started");
                // The app cannot see the login screen; the player's tap is stood in for by trying until the realm is asked.
                long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
                while (asked.get() == null) {
                    require(System.nanoTime() < deadline, "the realm was never asked");
                    Thread.sleep(8000);
                    if (asked.get() == null) { type(display, PASSWORD); Thread.sleep(3000); }
                    require(process.isAlive(), "the client ended: " + display.windowsClientFailure());
                }
                require(asked.get().equals("LOGIN " + ACCOUNT), "the realm heard " + asked.get()); say("logged in");
                Thread.sleep(1500);
                for (int step = 0; step < 5; step++) { display.input().keySequence(new int[]{'w', 'w'}, new boolean[]{true, false}); Thread.sleep(300); }
                Thread.sleep(1500); display.requestClientClose();
                OwnedProcess child = process; long closing = System.nanoTime();
                await(null, null, () -> !child.isAlive(), 60, "the client did not close");
                say("closed exit=" + process.exitCode() + " afterMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closing) + " " + display.inputApplied());
                require(process.exitCode() == 0 && !process.wasForced(), "the client did not close normally: " + display.windowsClientFailure());
            } catch (Throwable failure) {
                for (String name : List.of("client.stdout.log", "client.stderr.log")) {
                    Path log = display.diagnosticLogs().get(name);
                    if (log != null && Files.exists(log)) { String text = text(log, StandardCharsets.ISO_8859_1); say(name + ": " + text.substring(Math.max(0, text.length() - 3000)).replace('\n', '|')); }
                }
                try { if (process != null && process.isAlive()) process.stop(Duration.ZERO); } catch (IOException forced) { failure.addSuppressed(forced); }
                try { display.close(Duration.ofSeconds(20)); } catch (IOException left) { failure.addSuppressed(left); }
                throw failure instanceof Exception ? (Exception) failure : new IllegalStateException(failure);
            }
            display.close(Duration.ofSeconds(20));
            Path work = lease.work.resolve("windows-client"), saved = work.resolve("state");
            String report = text(saved.resolve("Logs/standin.json"), StandardCharsets.UTF_8).trim(); say("standin " + report);
            for (String part : List.of("\"pointerBits\": 32", "\"archive\": true", "\"language\": true", "\"library\": true", "\"realm\": \"127.0.0.1\"",
                    "\"account\": \"" + ACCOUNT + "\"", "\"typed\": \"" + PASSWORD.toLowerCase(java.util.Locale.ROOT) + "\"", "\"entered\": true", "\"steps\": 5",
                    "\"written\": 6", "\"resolution\": \"1280x720\"")) require(report.contains(part), "the client saw something else than " + part);
            String settings = text(saved.resolve("WTF/Config.wtf"), StandardCharsets.UTF_8);
            require(settings.split("Sound_MasterVolume", -1).length - 1 == number && settings.contains("SET realmList \"127.0.0.1\""), "the player's settings did not stay");
            require(settings.contains("SET realmName \"" + REALM + "\""), "the client was not told its realm");
            require(Files.isRegularFile(saved.resolve("Cache/WDB/creaturecache.wdb")) && Files.isRegularFile(work.resolve("view/StandinExtras.log")), "the client's files are not in the app");
            require(!addOns || Files.isSymbolicLink(work.resolve("view/Interface/AddOns/ConsolePort")), "the app's AddOns are missing");
            Path layer = work.resolve("logs/Wow_d3d9.log");
            require(text(layer, StandardCharsets.UTF_8).contains("DXVK: v1.10.3"), "Direct3D did not go through the app's layer");
        }
        say("session " + number + " passed");
    }
    /** What GameSession.typeLogin sends, with this test's password. */
    private static void type(ClientPresentationSession display, String password) throws IOException {
        int erase = 24, count = erase + password.length() + 1; int[] keys = new int[count * 2]; boolean[] down = new boolean[count * 2];
        for (int index = 0; index < count; index++) {
            keys[index * 2] = keys[index * 2 + 1] = index < erase ? 0xff08 : index == count - 1 ? 0xff0d : Character.toLowerCase(password.charAt(index - erase));
            down[index * 2] = true;
        }
        display.input().keySequence(keys, down);
    }
    private interface Condition { boolean met() throws Exception; }
    private static void await(OwnedProcess process, ClientPresentationSession display, Condition condition, int seconds, String reason) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.met()) {
            require(process == null || process.isAlive(), "the client ended: " + (display == null ? "" : display.windowsClientFailure()));
            require(System.nanoTime() < deadline, reason);
            Thread.sleep(200);
        }
    }
}
