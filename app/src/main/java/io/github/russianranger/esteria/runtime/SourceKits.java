package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.core.profile.ServerRecipe;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.core.serverbuild.KitStore;
import io.github.russianranger.esteria.core.source.ServerSources;
import io.github.russianranger.esteria.core.source.SourceVault;
import io.github.russianranger.esteria.serverbuild.BuildKits;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Makes a server's build kit on this device from its stored source: the same kind of kit the repository's
 * CI makes, for any version of any recipe's server, so a new version needs no new app. The guest helper
 * (runtime/source_kit.py) reads the archives and runs nothing from them; the build environment and the
 * downloads a source declares come from an imported kit. What it wrote is hashed again before it is used.
 */
public final class SourceKits {
    static final String TOOLCHAIN_MOUNT = "/azm-toolchain";
    private SourceKits() { }

    /**
     * The kit for these sources. Making it takes about a minute and gives the same kit for the same sources, recipe
     * and tools, so it is simply made again before each build; a build of it that was interrupted goes on.
     */
    public static KitManifest make(Context context, Path root, ServerRuntimeSetup runtime, ServerRecipe recipe, ServerSources sources,
            RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        if (!sources.complete()) throw new IOException("Get the source of this version first: " + sources.missing.get(0).what + " at "
            + sources.missing.get(0).commit.substring(0, 12) + " is not stored yet (Setup \u2192 step 1)");
        KitManifest toolchain = BuildKits.toolchain(root);
        if (toolchain == null) throw new IOException("Import the build tools first (Setup \u2192 step 1 \u2192 Build the server on this device)");
        KitStore store = BuildKits.store(root);
        Path work = store.making();
        try {
            Path selection = work.resolve("server-recipe.json");
            Files.write(selection, recipe.selection(sources.revision).getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(selection, PosixFilePermissions.fromString("rw-------"));
            String helpers = GuestHelperAssets.install(context, "esteria-server", GuestHelperAssets.directory(work, "helpers"), EsteriaServer.HELPERS);
            Path objects = new SourceVault(root.resolve("vault")).object(sources.pieces.get(0).object).getParent();
            List<String> command = new ArrayList<>(Arrays.asList("/usr/bin/python3", "-B", "-s", "-E", "/work/helpers/" + helpers + "/source_kit.py",
                "--recipe", "/work/server-recipe.json", "--commit", sources.commit, "--toolchain", TOOLCHAIN_MOUNT, "--output", "/work/kit"));
            for (ServerSources.Piece piece : sources.pieces) {
                String archive = BuiltServerSetup.SOURCE_MOUNT + "/" + piece.object;
                command.addAll(piece.path.isEmpty() ? Arrays.asList("--source", piece.repo + "=" + archive)
                    : Arrays.asList("--part", piece.path + "=" + piece.commit + "=" + piece.repo + "=" + archive));
            }
            for (String download : downloads(root, store, toolchain, work)) command.addAll(Arrays.asList("--download", download));
            Path sessions = GuestHelperAssets.directory(root, "state/esteria-operations");
            Path session = Files.createDirectory(sessions.resolve(UUID.randomUUID().toString().replace("-", "")),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            OwnedProcess process = ProotProcess.start(context, runtime.installer(), runtime.packagePlan(), work, session, command, Collections.emptyMap(),
                Arrays.asList(new ProotLaunch.Mount(objects.toRealPath(), BuiltServerSetup.SOURCE_MOUNT),
                    new ProotLaunch.Mount(store.installed(toolchain).toRealPath(), TOOLCHAIN_MOUNT)), null);
            EsteriaServer.follow(process, session, "build kit", progress, cancelled, TimeUnit.HOURS.toNanos(1));
            return store.adopt(work.resolve("kit"), toolchain, cancelled == null ? () -> false : cancelled::isCancelled);
        } finally {
            io.github.russianranger.esteria.serverbuild.ServerBuild.deleteTree(work);
        }
    }

    /**
     * Downloads a source may declare beside what the toolchain carries: those of the other imported kits, and the ones the
     * owner allowed, which are in the vault. The helper takes only a file with exactly the hash the source declares.
     */
    private static List<String> downloads(Path root, KitStore store, KitManifest toolchain, Path work) throws IOException {
        java.util.Set<String> known = new java.util.HashSet<>();
        for (String[] provided : toolchain.providedDownloads) known.add(toolchain.files.get(provided[2]).sha256);
        List<String> paths = new ArrayList<>();
        Path folder = Files.createDirectory(work.resolve("downloads"));
        for (KitManifest kit : store.complete()) for (String[] provided : kit.providedDownloads) {
            String hash = kit.files.get(provided[2]).sha256;
            if (!known.add(hash)) continue;
            Files.copy(root.resolve("build-kits").resolve(kit.kitId).resolve(provided[2]), folder.resolve(hash));
            paths.add("/work/downloads/" + hash);
        }
        for (SourceVault.Entry entry : new SourceVault(root.resolve("vault")).entries())
            for (SourceVault.Origin origin : entry.origins)
                if (origin.kind.equals("download") && known.add(entry.sha256)) paths.add(BuiltServerSetup.SOURCE_MOUNT + "/" + entry.sha256);
        return paths;
    }
}
