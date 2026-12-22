package io.github.russianranger.esteria.serverbuild;

import android.content.Context;
import android.content.res.AssetManager;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.core.serverbuild.KitStore;
import io.github.russianranger.esteria.core.runtime.install.RuntimeInstaller;
import io.github.russianranger.esteria.core.runtime.install.RuntimePackagePlan;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The build kits this app version can build (their kit.json ships in the APK under
 * build-kit/kits), where imported kits live, and the build environment each kit installs.
 */
public final class BuildKits {
    private BuildKits() { }

    static final String KITS = "build-kit/kits", GUEST = "build-kit/guest";
    /** The guest scripts, and the socket seal's source (azm-build compiles it with the kit's compiler). */
    static final List<String> GUEST_SCRIPTS = Collections.unmodifiableList(Arrays.asList("azm-build", "azm-slot", "azm-revision",
        "azm-seal.c"));
    /** Where the guest sees the kit; the scripts read AZM_KIT. */
    static final String KIT_MOUNT = "/azm-kit";

    /** Kits pinned in this APK, by name. */
    public static List<KitManifest> pinned(Context context) throws IOException {
        AssetManager assets = context.getAssets();
        String[] names = assets.list(KITS);
        List<KitManifest> kits = new ArrayList<>();
        if (names == null) return kits;
        Arrays.sort(names);
        for (String name : names) {
            if (!name.endsWith(".kit.json")) continue;
            kits.add(KitManifest.parse(read(assets, KITS + "/" + name, KitManifest.MAX_BYTES)));
        }
        return kits;
    }

    public static KitManifest pinned(Context context, String kitId) throws IOException {
        for (KitManifest kit : pinned(context)) if (kit.kitId.equals(kitId)) return kit;
        throw new IOException("This app version has no build kit " + kitId);
    }

    public static KitStore store(Path root) throws IOException { return new KitStore(root.resolve("build-kits")); }

    private static final String CHOICE = "build-kit-choice";

    /**
     * The kit a Server builds page shows: the one asked for, else the one chosen last (a build in progress
     * keeps its page when the notification opens it), else the first this version pins.
     */
    public static KitManifest chosen(Context context, List<KitManifest> kits, String asked) {
        if (kits.isEmpty()) return null;
        String wanted = asked != null ? asked
            : context.getSharedPreferences(CHOICE, Context.MODE_PRIVATE).getString("kitId", null);
        for (KitManifest kit : kits) if (kit.kitId.equals(wanted)) return kit;
        return kits.get(0);
    }

    /** Remembers the kit last chosen or built, for {@link #chosen}. */
    public static void remember(Context context, String kitId) {
        context.getSharedPreferences(CHOICE, Context.MODE_PRIVATE).edit().putString("kitId", kitId).apply();
    }

    /** The kit this version pins for a profile template (its kit.json "profile"), or null. */
    public static KitManifest forTemplate(Context context, String template) throws IOException {
        for (KitManifest kit : pinned(context)) if (kit.profile.equals(template)) return kit;
        return null;
    }

    /** The kit this version pins for a server recipe: the one it names, else the one made for it; null when there is none. */
    public static KitManifest forRecipe(Context context, io.github.russianranger.esteria.core.profile.ServerRecipe recipe) throws IOException {
        if (recipe.stockEngine()) return null;
        for (KitManifest kit : pinned(context)) if (kit.kit.equals(recipe.kit) || kit.profile.equals(recipe.id)) return kit;
        return null;
    }

    /** A ZIP being imported is copied here first, so it can be read by its central directory. */
    public static Path incoming(Path root) throws IOException {
        return Files.createDirectories(root.resolve("build-kits-incoming"));
    }

    public static RuntimeInstaller environmentInstaller(Path root) throws IOException {
        return new RuntimeInstaller(root.resolve("runtimes/build-env-arm64"));
    }

    /** The environment archive's install plan, from the kit's pinned kit.json. */
    public static RuntimePackagePlan environmentPlan(KitManifest kit) throws IOException {
        KitManifest.Environment environment = kit.environment;
        Map<String, RuntimePackagePlan.RequiredFile> required = new TreeMap<>();
        for (Map.Entry<String, Object[]> item : environment.requiredFiles.entrySet()) {
            Object[] pin = item.getValue();
            required.put(item.getKey(), new RuntimePackagePlan.RequiredFile((Long) pin[0], (String) pin[1], (Integer) pin[2], 0));
        }
        try {
            RuntimePackagePlan.Limits limits = new RuntimePackagePlan.Limits(environment.limitEntries, environment.limitMemberBytes,
                environment.limitFileBytes, environment.limitPathBytes, environment.limitMetadataBytes);
            return new RuntimePackagePlan(environment.packageKey, environment.archiveSha256, environment.archiveFile,
                environment.archiveBytes, environment.archiveSha256, environment.entries, environment.fileBytes, limits, required);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("The build kit's environment plan is invalid", invalid);
        }
    }

    /** The installed build environment root for this kit, installing it from the kit when needed. */
    public static Path prepareEnvironment(Path root, KitManifest kit, Path kitFolder, RuntimeWork.Progress progress,
            RuntimeWork.Cancellation cancelled) throws IOException {
        RuntimePackagePlan plan = environmentPlan(kit);
        RuntimeInstaller installer = environmentInstaller(root);
        Path current = installer.resolveCurrent(plan);
        if (current != null) return current;
        long free = root.toFile().getUsableSpace();
        if (free < kit.environment.freshSetupFreeBytes - kit.environment.archiveBytes)
            throw new IOException("Not enough free storage to install the build environment ("
                + (kit.environment.freshSetupFreeBytes >> 20) + " MB needed)");
        Path archive = kitFolder.resolve(KitManifest.ENVIRONMENT_PREFIX + kit.environment.archiveFile);
        return installer.install(archive, plan, progress, cancelled).rootfs;
    }

    public static Path currentEnvironment(Path root, KitManifest kit) {
        try { return environmentInstaller(root).resolveCurrent(environmentPlan(kit)); }
        catch (IOException unreadable) { return null; }
    }

    /** Copies the app's guest build scripts into the build's control folder (always this APK's copies). */
    static void installGuestScripts(Context context, Path bin) throws IOException {
        Files.createDirectories(bin);
        for (String name : GUEST_SCRIPTS) {
            byte[] script = read(context.getAssets(), GUEST + "/" + name, 256 * 1024);
            Path temporary = bin.resolve(name + ".tmp");
            Files.write(temporary, script);
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString(name.endsWith(".c") ? "rw-------" : "rwx------"));
            Files.move(temporary, bin.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    static byte[] read(AssetManager assets, String path, int maximum) throws IOException {
        try (InputStream input = assets.open(path); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16384];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (output.size() + count > maximum) throw new IOException("Bundled build kit file exceeds its limit: " + path);
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }
}
