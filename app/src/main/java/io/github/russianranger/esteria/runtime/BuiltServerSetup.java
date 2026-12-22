package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.core.profile.ServerProfile;
import io.github.russianranger.esteria.core.profile.ServerRecipe;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.core.source.SourceSet;
import io.github.russianranger.esteria.core.source.SourceVault;
import io.github.russianranger.esteria.serverbuild.ServerBuild;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * A recipe's server built on this device: its programs from the finished build this profile uses
 * ({@link ServerBuild}), its content (SQL, Lua scripts) unpacked from the stored source of the same
 * commit. Unpacked content is shared by the profiles that run that commit.
 */
public final class BuiltServerSetup implements ServerPackage {
    /** Shared, not parked with a profile: server-content/&lt;recipe&gt;-&lt;commit&gt;. */
    static final String CONTENT = "server-content";
    static final String SOURCE_MOUNT = "/azm-vault", CONTENT_MOUNT = "/azm-content";

    private final Context context;
    private final Path root;
    private final ServerRecipe recipe;
    private final String revision;
    private final ServerRuntimeSetup runtime;
    private final EsteriaProfileSetup tools;

    public BuiltServerSetup(Context context, Path root, ServerProfile template, String revision, ServerRuntimeSetup runtime,
            EsteriaProfileSetup tools) throws IOException {
        this.context = context.getApplicationContext(); this.root = root; this.runtime = runtime; this.tools = tools;
        recipe = template.recipe();
        if (revision == null || !revision.matches("[0-9a-f]{40}"))
            throw new IOException("Choose the source " + recipe.label + " is built from first (Setup → step 1)");
        this.revision = revision;
    }

    @Override public ServerRecipe recipe() { return recipe; }
    @Override public String serverRevision() { return revision; }
    @Override public EsteriaProfileSetup mapTools() { return tools; }

    static Path contentFolder(Path root, ServerRecipe recipe, String revision) {
        return root.resolve(CONTENT).resolve(recipe.id + "-" + revision.substring(0, 12));
    }

    /** True when this commit's content is unpacked (the guest publishes the folder complete or not at all). */
    public static boolean contentReady(Path root, ServerRecipe recipe, String revision) {
        return EsteriaProfileSetup.regular(contentFolder(root, recipe, revision).resolve("metadata/content.json"));
    }

    /** What the vault holds of this commit: the source and its submodules, or null when the source is not stored. */
    public static SourceSet storedSource(Path root, String revision) throws IOException {
        Path vaultFolder = root.resolve("vault");
        if (!Files.isDirectory(vaultFolder, LinkOption.NOFOLLOW_LINKS)) return null;
        SourceVault vault = new SourceVault(vaultFolder);
        for (SourceSet set : vault.sets()) if (set.commit.equals(revision)) return set;
        // An archive the owner imported as a file: GitHub wrote its commit into it, its repository is unknown.
        for (SourceVault.Entry entry : vault.entries())
            if (entry.commit.equals(revision) && "azerothcore".equals(entry.family))
                return new SourceSet("https://github.com/imported/" + revision.substring(0, 12), revision, entry.sha256, entry.addedAt, Collections.emptyList());
        return null;
    }

    @Override public boolean prepared() throws IOException {
        return ServerBuild.programsOverride(root, revision) != null && contentReady(root, recipe, revision)
            && tools.current(EsteriaProfileSetup.Component.EXTRACTORS) != null;
    }

    @Override public void prepare(RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        if (ServerBuild.programsOverride(root, revision) == null)
            throw new IOException("Build the " + recipe.label + " server first, then use that build here (Setup → step 1)");
        tools.prepare(progress, cancelled, EsteriaProfileSetup.Component.EXTRACTORS);
        if (contentReady(root, recipe, revision)) return;
        SourceSet source = storedSource(root, revision);
        if (source == null)
            throw new IOException("The " + recipe.label + " server's database files come from its source at commit " + revision.substring(0, 12)
                + ", which is not stored yet. Get it first (Setup → step 1 → Get the source).");
        Path objects = new SourceVault(root.resolve("vault")).object(source.object).getParent();
        Path contents = GuestHelperAssets.directory(root, CONTENT), folder = contentFolder(root, recipe, revision);
        List<String> command = new ArrayList<>(Arrays.asList("content", "--output", CONTENT_MOUNT + "/" + folder.getFileName(),
            "--source", SOURCE_MOUNT + "/" + source.object));
        for (SourceSet.Part part : source.parts) command.addAll(Arrays.asList("--part", part.path + "=" + SOURCE_MOUNT + "/" + part.object));
        EsteriaServer.guest(context, root, runtime, this, Arrays.asList(new ProotLaunch.Mount(objects.toRealPath(), SOURCE_MOUNT),
            new ProotLaunch.Mount(contents.toRealPath(), CONTENT_MOUNT)), command, progress, cancelled, java.util.concurrent.TimeUnit.HOURS.toNanos(1));
        if (!contentReady(root, recipe, revision)) throw new IOException("The server's content was not unpacked");
        retire(contents, folder);
    }

    /** Content of this recipe's other commits, once no profile can run them any more (its database moved on). */
    private void retire(Path contents, Path keep) throws IOException {
        List<Path> old = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(contents, recipe.id + "-????????????")) {
            for (Path entry : entries) if (!entry.equals(keep) && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) old.add(entry);
        }
        old.sort((a, b) -> {
            try { return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a)); } catch (IOException unreadable) { return 0; }
        });
        // The one before this stays: another profile of the same recipe may still run it.
        for (int i = 1; i < old.size(); i++) ServerBuild.deleteTree(old.get(i));
    }

    @Override public List<ProotLaunch.Mount> serverMounts() throws IOException {
        Path programs = ServerBuild.programsOverride(root, revision);
        if (programs == null) throw new IOException("Build the " + recipe.label + " server first, then use that build here (Setup → step 1)");
        if (!contentReady(root, recipe, revision)) throw new IOException("Prepare the " + recipe.label + " server first (Setup → Prepare)");
        return Collections.unmodifiableList(Arrays.asList(
            new ProotLaunch.Mount(programs, EsteriaProfileSetup.Component.PROGRAMS.guestMount),
            new ProotLaunch.Mount(contentFolder(root, recipe, revision).toRealPath(), EsteriaProfileSetup.Component.CONTENT.guestMount)));
    }
}
