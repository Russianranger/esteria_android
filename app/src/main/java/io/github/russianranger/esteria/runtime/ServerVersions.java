package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.BuildConfig;
import io.github.russianranger.esteria.core.profile.ProfileRegistry;
import io.github.russianranger.esteria.core.profile.ServerProfile;
import io.github.russianranger.esteria.core.profile.ServerRecipe;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.serverbuild.BuiltPrograms;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.core.source.GitHubSource;
import io.github.russianranger.esteria.core.source.ServerSources;
import io.github.russianranger.esteria.serverbuild.BuildKits;
import io.github.russianranger.esteria.serverbuild.ServerBuild;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Which version of its server a profile runs, and how it moves to another. A profile names a source
 * commit (or none: the server the app carries, or the one its recipe pins) and keeps a record of the
 * programs it runs when they were built on this device. The record decides: it is written first, and
 * {@link #settle} makes the profile name the same version when a change was cut short.
 *
 * <p>Moving on is a choice of programs only; the next start (or Prepare) updates the database behind a
 * backup and an undo copy. A database only goes forward, so an older version is refused, except the one
 * the profile ran before while the new servers have not run yet ({@link #goBack}).
 */
public final class ServerVersions {
    private final Context context;
    private final Path root;
    private final ProfileRegistry registry;

    public ServerVersions(Context context, Path root, ProfileRegistry registry) {
        this.context = context; this.root = root; this.registry = registry;
    }

    /** A template this app build can run: its recipe is installed and the parts every recipe shares are packaged. */
    public static void requireTemplate(ServerProfile template) throws IOException {
        if (template.isStock()) return;
        template.recipe();
        if (!EsteriaProfileSetup.packaged())
            throw new IOException("This build does not include what " + template.label + " profiles need. Install a build that includes it.");
    }

    /** The server a profile runs: the bundle in the APK, or a build from this device. */
    public ServerPackage server(ProfileRegistry.Profile named) throws IOException {
        requireTemplate(named.template());
        ServerRecipe recipe = named.template().recipe();
        if (named.bundledServer()) {
            if (!"esteria".equals(recipe.kit)) throw new IOException(recipe.label + " names a bundled server this app does not have");
            return new EsteriaProfileSetup(context, root, recipe);
        }
        return new BuiltServerSetup(context, root, named.template(), named.sourceRepository(), named.sourceCommit(), new ServerRuntimeSetup(context, root),
            new EsteriaProfileSetup(context, root));
    }

    /** The version a profile names: the app's own server's, or its source's; "" while no source is chosen. */
    public static String revision(ProfileRegistry.Profile named) throws IOException {
        return named.bundledServer() ? BuildConfig.ESTERIA_SERVER_REVISION : named.serverRevision();
    }

    /** What the profile runs now, or null when it has no programs. */
    private BuiltPrograms.Version running(ProfileRegistry.Profile named) throws IOException {
        BuiltPrograms.Version built;
        try { built = BuiltPrograms.read(root).current; } catch (IOException unreadable) { built = null; }
        if (built != null) {
            if (built.chosen) return built;
            // A record from before v13: what the profile names now is what it ran.
            return new BuiltPrograms.Version(false, built.kitId, built.commit, built.revision, ServerBuild.dateOf(context, root, built.revision),
                named.bundledServer() ? "" : named.sourceRepository(), named.bundledServer() ? "" : built.commit, built.folder, built.at, built.files);
        }
        return named.bundledServer() ? BuiltPrograms.Version.bundled(BuildConfig.ESTERIA_SERVER_REVISION,
            ServerBuild.dateOf(context, root, BuildConfig.ESTERIA_SERVER_REVISION)) : null;
    }

    /**
     * The active profile, naming the version its programs are: finishes a change of version that was cut short, keeps a
     * profile on its build when an app update's recipe pins a newer source, and lets go of a build of the app's own
     * server when an app update carries a newer one.
     */
    public ProfileRegistry.Profile settle(ProfileRegistry.Profile named) throws IOException {
        if (named.template().missing() || named.template().isStock()) return named;
        BuiltPrograms.Version runs = BuiltPrograms.read(root).current;
        if (runs == null || runs.revision.equals(revision(named))) return named;
        if (named.bundledServer() && runs.ref.isEmpty()) {
            ServerBuild.useBundled(root);
            return named;
        }
        String repo = runs.chosen ? runs.repo : address(named.template().recipe()), ref = runs.chosen ? runs.ref : runs.commit;
        return repo.isEmpty() || ref.isEmpty() ? named : registry.chooseSource(named.slot, repo, ref);
    }

    private static String address(ServerRecipe recipe) { return recipe.repository.isEmpty() ? "" : GitHubSource.WEB + "/" + recipe.repository; }

    /**
     * Another source for a profile that has nothing to lose yet: no programs and no database. Later versions come by
     * building them and using the build.
     */
    public ProfileRegistry.Profile chooseSource(ProfileRegistry.Profile named, String repo, String commit) throws IOException {
        if (BuiltPrograms.read(root).current != null || EsteriaServer.databasePrepared(root))
            throw new IOException(named.name + " already has a server. Build the version you want, then use that build; for a different server add another profile");
        return registry.chooseSource(named.slot, repo, commit);
    }

    /** The build kit for one version of the profile's server, made from its stored source (a minute; the same again for the same source). */
    public KitManifest makeKit(ProfileRegistry.Profile named, String repo, String commit, RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled)
            throws IOException {
        requireTemplate(named.template());
        ServerRecipe recipe = named.template().recipe();
        if (recipe.stockEngine()) throw new IOException("The " + recipe.label + " server is part of the app and is not built from a stored source");
        ServerSources sources = BuiltServerSetup.storedSource(root, recipe, repo, commit);
        if (sources == null) throw new IOException("The source of this version is not stored completely yet. Get it first (Setup → step 1)");
        return SourceKits.make(context, root, new ServerRuntimeSetup(context, root), recipe, sources, progress, cancelled);
    }

    /** Refuses a version that is older than the one the database is at. */
    private void requireForward(String revision, String date) throws IOException {
        String database = EsteriaServer.databaseServerRevision(root);
        if (database == null || database.equals(revision)) return;
        if (BuiltPrograms.older(date, ServerBuild.dateOf(context, root, database)))
            throw new IOException("This version (" + revision.substring(0, 8) + ") is older than the one your characters are on (" + database.substring(0, 8)
                + "). A database only goes forward; an older server can damage it. Use a newer version, or play the old one in a profile of its own");
    }

    /**
     * The profile runs the kit's finished build from now on. The version it ran until now stays beside it; the next
     * start updates the database when the versions differ.
     */
    public ProfileRegistry.Profile use(ProfileRegistry.Profile named, KitManifest kit) throws IOException {
        if (named.template().isStock() || !BuildKits.builds(kit, named.template().recipe()))
            throw new IOException("This build is " + kit.label + ": switch to a profile made from its template first (Profiles → Add a profile).");
        ServerRecipe recipe = named.template().recipe();
        boolean carried = recipe.bundled() && kit.serverRevision.equals(BuildConfig.ESTERIA_SERVER_REVISION);
        Path bundled = null;
        if (carried) {
            bundled = new EsteriaProfileSetup(context, root, recipe).current(EsteriaProfileSetup.Component.PROGRAMS);
            if (bundled == null) throw new IOException("Prepare the " + recipe.label + " server first (Setup → Prepare)");
        }
        requireForward(kit.serverRevision, kit.sourceDate);
        String repo = "", ref = "";
        if (!carried) {
            repo = kit.serverUrl.endsWith(".git") ? kit.serverUrl.substring(0, kit.serverUrl.length() - 4) : kit.serverUrl;
            if (recipe.bundled() || repo.startsWith(GitHubSource.WEB + "/imported/") && !recipe.repository.isEmpty()) repo = address(recipe);
            ref = kit.serverCommit;
        }
        ServerBuild.deploy(context, root, kit, bundled, recipe, repo, ref, running(named));
        return registry.chooseSource(named.slot, repo, ref);
    }

    /** Back to the server the app carries; the copies of builds this profile used are removed. */
    public ProfileRegistry.Profile useBundled(ProfileRegistry.Profile named) throws IOException {
        if (!named.template().recipe().bundled()) throw new IOException("The app does not carry the " + named.template().label + " server");
        requireForward(BuildConfig.ESTERIA_SERVER_REVISION, ServerBuild.dateOf(context, root, BuildConfig.ESTERIA_SERVER_REVISION));
        // The record goes last: cut short between the two, the profile still runs what it ran.
        ProfileRegistry.Profile changed = registry.chooseSource(named.slot, "", "");
        ServerBuild.useBundled(root);
        return changed;
    }

    /**
     * The version a profile can go back to now, or null: there must be one, and the database must still be at it, or be
     * able to return to it because the new servers never ran.
     */
    public static BuiltPrograms.Version backTo(Path root) {
        try {
            BuiltPrograms.Version before = BuiltPrograms.read(root).previous;
            if (before == null) return null;
            String database = EsteriaServer.databaseServerRevision(root);
            return database == null || database.equals(before.revision) || before.revision.equals(EsteriaServer.revertible(root)) ? before : null;
        } catch (IOException unreadable) { return null; }
    }

    /** Leaves the current version for the one before it, with the database as it was then. */
    public ProfileRegistry.Profile goBack(ProfileRegistry.Profile named, RuntimeWork.Progress progress) throws IOException {
        BuiltPrograms.Version before = BuiltPrograms.read(root).previous;
        if (before == null) throw new IOException("There is no earlier version to go back to");
        ServerRuntimeSetup runtime = new ServerRuntimeSetup(context, root);
        ServerPackage server = server(named);
        if (EsteriaServer.undoPending(root)) EsteriaServer.undo(context, root, runtime, server, progress);
        String database = EsteriaServer.databaseServerRevision(root);
        if (database != null && !database.equals(before.revision)) {
            if (!before.revision.equals(EsteriaServer.revertible(root)))
                throw new IOException("Your characters were already played on this version, so its database does not go back. Their backup from before the update is in "
                    + "Options → Backups");
            EsteriaServer.revert(context, root, runtime, server, progress);
        }
        String repo = before.chosen ? before.repo : address(named.template().recipe()), ref = before.chosen ? before.ref : before.commit;
        if (before.bundled) {
            ProfileRegistry.Profile changed = registry.chooseSource(named.slot, "", "");
            BuiltPrograms.read(root).back(root);
            return changed;
        }
        BuiltPrograms.read(root).back(root);
        return registry.chooseSource(named.slot, repo, ref);
    }
}
