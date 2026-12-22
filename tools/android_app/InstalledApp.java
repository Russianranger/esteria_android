package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.Looper;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Runs a test inside the installed app's own environment on the offline Android container: its UID, its private
 * storage, its native library and its compiled classes, without its launcher. Prints AZM_CLIENT, AZM_ERROR and
 * AZM_RESULT lines; tools/android_app/device.py starts it.
 */
final class InstalledApp {
    interface Work { void run(Context context, Path root) throws Exception; }
    private static final long BEGAN = System.nanoTime();
    private InstalledApp() { }

    static void require(boolean condition, String reason) throws IOException { if (!condition) throw new IOException(reason); }
    static void say(String line) { System.out.println("AZM_CLIENT " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - BEGAN) + " " + line); }
    /** Files.readString is newer than this Android. */
    static String text(Path file, Charset charset) throws IOException { return new String(Files.readAllBytes(file), charset); }

    /** The container is offline: the Wine runtime's pinned archive, which the app downloads once, is handed to its own cache. */
    static void wineArchive(RuntimeSetup wine, Path root, Path folder) throws IOException {
        io.github.russianranger.esteria.core.runtime.install.RuntimePackagePlan plan = wine.packagePlan();
        new io.github.russianranger.esteria.core.runtime.install.DownloadCache(root.resolve("runtime-downloads")).obtain(
            java.net.URI.create("https://github.com/" + plan.archiveName), plan.archiveName, plan.archiveBytes, plan.archiveSha256,
            io.github.russianranger.esteria.core.runtime.install.RuntimeWork.NONE, io.github.russianranger.esteria.core.runtime.install.RuntimeWork.NEVER_CANCELLED,
            (url, offset) -> new io.github.russianranger.esteria.core.runtime.install.DownloadCache.Response(200, plan.archiveBytes, null,
                Files.newInputStream(folder.resolve(plan.archiveName))));
    }

    static void main(String name, Work work) throws Exception {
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
            try { work.run(context, context.getFilesDir().getCanonicalFile().toPath()); }
            catch (Throwable failure) {
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    System.out.println("AZM_ERROR " + cause);
                    for (StackTraceElement frame : cause.getStackTrace())
                        if (frame.getClassName().startsWith("io.github.russianranger.esteria.")) System.out.println("AZM_FRAME " + frame);
                }
                System.out.flush(); System.exit(1);
            }
            System.out.println("AZM_RESULT " + name + " success"); System.out.flush();
            System.exit(0);
        }, name + "-observer").start();
        Looper.loop();
    }
}
