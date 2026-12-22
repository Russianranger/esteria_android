package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.Looper;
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
 * display, start the client, type the login, walk, close it, read what it saw. A separate observer DEX: only
 * the installed package supplies product classes and assets. No server, no graphics chip.
 */
public final class WindowsClientOnAndroid {
    private static final String ACCOUNT = "EST0123456789ABCD", PASSWORD = "ABCDEFGH23456789";
    private static final long BEGAN = System.nanoTime();
    private static void require(boolean ok, String reason) throws IOException { if (!ok) throw new IOException(reason); }
    private static void say(String line) { System.out.println("AZM_CLIENT " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - BEGAN) + " " + line); }

    public static void main(String[] args) throws Exception {
        if (Looper.myLooper() == null) Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread"), loaded = Class.forName("android.app.LoadedApk"), implementation = Class.forName("android.app.ContextImpl");
        Object main = thread.getMethod("systemMain").invoke(null);
        Context system = (Context) thread.getMethod("getSystemContext").invoke(main);
        Context installed = system.createPackageContext(io.github.russianranger.esteria.BuildConfig.APPLICATION_ID, 0);
        require(installed.getApplicationInfo().uid == android.os.Process.myUid(), "installed UID required");
        // System services check the caller's package: a context of the app's own, as its process has, not one made from the system's.
        java.lang.reflect.Field information = implementation.getDeclaredField("mPackageInfo"); information.setAccessible(true);
        java.lang.reflect.Method create = implementation.getDeclaredMethod("createAppContext", thread, loaded); create.setAccessible(true);
        Context own = (Context) create.invoke(null, main, information.get(installed));
        require(io.github.russianranger.esteria.BuildConfig.APPLICATION_ID.equals(own.getOpPackageName()), "own package context required");
        Context context = new ContextWrapper(own) { @Override public Context getApplicationContext() { return this; } };
        System.load(installed.getApplicationInfo().nativeLibraryDir + "/libesteria_process.so");
        // The main thread keeps its message loop, as in the app; the work runs beside it.
        new Thread(() -> {
            try { run(context, Paths.get(args[0])); }
            catch (Throwable failure) {
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    System.out.println("AZM_ERROR " + cause);
                    for (StackTraceElement frame : cause.getStackTrace())
                        if (frame.getClassName().startsWith("io.github.russianranger.esteria.")) System.out.println("AZM_FRAME " + frame);
                }
                System.out.flush(); System.exit(1);
            }
            System.out.println("AZM_RESULT windows-client success"); System.out.flush();
            System.exit(0);
        }, "windows-client-observer").start();
        Looper.loop();
    }

    private static void run(Context context, Path folder) throws Exception {
        Path root = context.getFilesDir().getCanonicalFile().toPath();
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
        for (int number = 1; number <= 2; number++) session(context, root, launch, addOns != null, number);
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
                process = display.startWindowsClient(launch, null, ACCOUNT);
                Path output = display.diagnosticLogs().get("client.stdout.log");
                await(process, display, () -> Files.exists(output) && text(output, StandardCharsets.UTF_8).contains("windows-client-started"), 180, "the client was not started");
                say("client started");
                // The app cannot see the login screen; the player's tap is stood in for by trying until the realm is asked.
                long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
                while (asked.get() == null) {
                    require(System.nanoTime() < deadline, "the realm was never asked");
                    Thread.sleep(8000);
                    if (asked.get() == null) { type(display); Thread.sleep(3000); }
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
            require(Files.isRegularFile(saved.resolve("Cache/WDB/creaturecache.wdb")) && Files.isRegularFile(work.resolve("view/StandinExtras.log")), "the client's files are not in the app");
            require(!addOns || Files.isSymbolicLink(work.resolve("view/Interface/AddOns/ConsolePort")), "the app's AddOns are missing");
            Path layer = work.resolve("logs/Wow_d3d9.log");
            require(text(layer, StandardCharsets.UTF_8).contains("DXVK: v1.10.3"), "Direct3D did not go through the app's layer");
        }
        say("session " + number + " passed");
    }
    /** What GameSession.typeLogin sends, with this test's password. */
    private static void type(ClientPresentationSession display) throws IOException {
        int erase = 24, count = erase + PASSWORD.length() + 1; int[] keys = new int[count * 2]; boolean[] down = new boolean[count * 2];
        for (int index = 0; index < count; index++) {
            keys[index * 2] = keys[index * 2 + 1] = index < erase ? 0xff08 : index == count - 1 ? 0xff0d : Character.toLowerCase(PASSWORD.charAt(index - erase));
            down[index * 2] = true;
        }
        display.input().keySequence(keys, down);
    }
    /** Files.readString is newer than this Android. */
    private static String text(Path file, java.nio.charset.Charset charset) throws IOException { return new String(Files.readAllBytes(file), charset); }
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
