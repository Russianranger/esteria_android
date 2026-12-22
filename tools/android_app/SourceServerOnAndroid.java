package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.core.profile.ProfileRegistry;
import io.github.russianranger.esteria.core.profile.ProfileStore;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.serverbuild.BuiltPrograms;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.core.source.SourceFamily;
import io.github.russianranger.esteria.core.source.SourceSet;
import io.github.russianranger.esteria.core.source.SourceVault;
import io.github.russianranger.esteria.serverbuild.BuildChoices;
import io.github.russianranger.esteria.serverbuild.BuildKits;
import io.github.russianranger.esteria.serverbuild.BuildStatus;
import io.github.russianranger.esteria.serverbuild.ServerBuild;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import org.json.JSONObject;

/**
 * A server the app has never seen, from a link and a recipe alone, on Android: a profile of the plain AzerothCore
 * recipe, its source at one commit as GitHub hands it out, the imported build tools, a kit made here, the whole
 * build under PRoot with the worker governor, then the database, world data and both servers with the robot player.
 * Then a newer commit: built with what is compiled already, used, updated behind the undo copy, left again before
 * anyone played on it, and taken for good.
 *
 * <p>{@code REPOSITORY FIRST SECOND INPUT}: the source's address and two of its commits (archives FIRST.zip and
 * SECOND.zip in INPUT, with toolchain.zip and Data.zip).
 */
public final class SourceServerOnAndroid {
    private static final RuntimeWork.Cancellation GO = RuntimeWork.NEVER_CANCELLED;

    public static void main(String[] args) throws Exception {
        InstalledApp.main("source-server", (context, root) -> run(context, root, args[0], args[1], args[2], Paths.get(args[3])));
    }

    private static void run(Context context, Path root, String repository, String first, String second, Path input) throws Exception {
        ServerRecipes.register(context);
        ProfileStore profiles = new ProfileStore(root);
        profiles.activeProfile();
        String slot = profiles.create("Never seen", "azerothcore", "own").slot;
        ProfileRegistry.Profile named = profiles.activate(slot, () -> { });
        ServerVersions versions = new ServerVersions(context, root, profiles.registry());
        ServerRuntimeSetup runtime = new ServerRuntimeSetup(context, root);
        runtime.prepare(RuntimeWork.NONE, GO); InstalledApp.say("server runtime installed");

        KitManifest tools = BuildKits.pinnedToolchain(context);
        BuildKits.store(root).importZip(input.resolve("toolchain.zip"), tools, (phase, name, done, total) -> { }, () -> false);
        InstalledApp.say("build tools imported " + tools.kitId.substring(0, 12));
        store(root, repository, first, input); store(root, repository, second, input);
        named = versions.chooseSource(named, repository, first);
        List<BuildChoices.Choice> choices = BuildChoices.of(context, root, named);
        InstalledApp.say("choices " + choices.get(0).title() + " | " + choices.get(1).title());
        InstalledApp.require(choices.get(0).commit.equals(first) && choices.get(0).forProfile && !choices.get(0).needsSource && choices.get(1).commit.equals(second),
            "the build page does not offer both versions");

        KitManifest kit = build(context, root, versions, named, repository, first);
        named = versions.use(named, kit);
        InstalledApp.require(named.ref.equals(first) && ServerVersions.backTo(root) == null, "the profile does not run its first version");
        ServerPackage server = versions.server(named);
        server.prepare(RuntimeWork.NONE, GO); InstalledApp.require(server.prepared(), "the server is not prepared");
        InstalledApp.say("database " + RecipeServerOnAndroid.brief(EsteriaServer.prepareDatabase(context, root, runtime, server, RecipeServerOnAndroid::progress, GO)));
        RecipeServerOnAndroid.world(context, root, runtime, server, input, "official-v20");
        EsteriaServer.configure(context, root, runtime, server, Collections.emptyMap(), RecipeServerOnAndroid::progress, GO);
        RecipeServerOnAndroid.robot(root);
        JSONObject one = RecipeServerOnAndroid.play(context, root, runtime, server, false, "--create"), two = RecipeServerOnAndroid.play(context, root, runtime, server, false);
        InstalledApp.require(RecipeServerOnAndroid.same(one, two), "the character stands somewhere else after a restart");

        KitManifest newer = build(context, root, versions, named, repository, second);
        named = versions.use(named, newer);
        BuiltPrograms.Version before = ServerVersions.backTo(root);
        InstalledApp.require(named.ref.equals(second) && before != null && before.commit.equals(first), "the profile cannot go back to its first version");
        update(context, root, runtime, versions.server(named));
        InstalledApp.require(newer.serverRevision.equals(EsteriaServer.databaseServerRevision(root)) && ServerVersions.backTo(root) != null, "the update cannot be left");
        named = versions.goBack(named, RecipeServerOnAndroid::progress);
        InstalledApp.require(named.ref.equals(first) && kit.serverRevision.equals(EsteriaServer.databaseServerRevision(root)), "the profile did not go back");
        server = versions.server(named);
        EsteriaServer.refreshWorld(context, root, runtime, server, RecipeServerOnAndroid::progress, GO);
        JSONObject three = RecipeServerOnAndroid.play(context, root, runtime, server, false);
        InstalledApp.require(RecipeServerOnAndroid.same(two, three), "the character stands somewhere else after going back");

        named = versions.use(named, newer);
        update(context, root, runtime, versions.server(named));
        JSONObject four = RecipeServerOnAndroid.play(context, root, runtime, versions.server(named), false);
        InstalledApp.require(RecipeServerOnAndroid.same(three, four), "the character stands somewhere else on the newer version");
        InstalledApp.require(ServerVersions.backTo(root) == null, "a version somebody played on can still be left");
        boolean refused = false;
        try { versions.use(named, versions.makeKit(named, repository, first, RecipeServerOnAndroid::progress, GO)); }
        catch (java.io.IOException older) { refused = older.getMessage().contains("older than"); InstalledApp.say("refused " + older.getMessage()); }
        InstalledApp.require(refused, "an older version was accepted for a newer database");
    }

    private static void store(Path root, String repository, String commit, Path input) throws Exception {
        SourceVault vault = new SourceVault(root.resolve("vault"));
        SourceVault.Entry entry;
        try (InputStream archive = Files.newInputStream(input.resolve(commit + ".zip"))) {
            entry = vault.add(archive, SourceVault.MAX_OBJECT_BYTES, null, SourceVault.Origin.github(repository, commit, ""), SourceFamily::detect, () -> false);
        }
        vault.putSet(new SourceSet(repository, commit, entry.sha256, System.currentTimeMillis(), Collections.emptyList()));
        InstalledApp.say("source stored " + entry.family + " " + entry.commit);
    }

    private static KitManifest build(Context context, Path root, ServerVersions versions, ProfileRegistry.Profile named, String repository, String commit) throws Exception {
        long began = System.nanoTime();
        KitManifest kit = versions.makeKit(named, repository, commit, RecipeServerOnAndroid::progress, GO);
        InstalledApp.say("kit made " + kit.label + " in " + (System.nanoTime() - began) / 1_000_000_000L + " s, layout " + kit.sourceFacts + ", missing " + kit.missingDownloads);
        int[] shown = {-1};
        // Written at once: the thread a deferred write uses asks for a priority a process outside Android's own may not have.
        context.getSharedPreferences(ServerBuild.PREFERENCES, Context.MODE_PRIVATE).edit().putInt(ServerBuild.MAX_WORKERS, ServerBuild.cores()).commit();
        ServerBuild.Result result = ServerBuild.run(context, root, kit, (phase, line, done, total) -> {
            int percent = BuildStatus.CURRENT.percent();
            if (percent / 10 != shown[0]) { shown[0] = percent / 10; InstalledApp.say("build " + BuildStatus.CURRENT.step + " " + percent + "% " + BuildStatus.CURRENT.workers); }
        }, GO);
        InstalledApp.say("built " + result.summary);
        String receipt = InstalledApp.text(result.receipt, java.nio.charset.StandardCharsets.UTF_8);
        for (String name : new String[]{"objectsReused", "objectsCompiled", "patchesLeftOut", "stepMillis", "peakProcesses", "networkSeal", "compilePasses", "workBytes"}) {
            int at = receipt.indexOf("\"" + name + "\"");
            if (at >= 0) InstalledApp.say("receipt " + receipt.substring(at, receipt.indexOf('\n', at)));
        }
        return kit;
    }

    private static void update(Context context, Path root, ServerRuntimeSetup runtime, ServerPackage server) throws Exception {
        server.prepare(RuntimeWork.NONE, GO);
        InstalledApp.require(EsteriaServer.updateNeeded(root, server), "the older database is not recognised");
        InstalledApp.say("update " + RecipeServerOnAndroid.brief(EsteriaServer.prepareDatabase(context, root, runtime, server, RecipeServerOnAndroid::progress, GO)));
        InstalledApp.require(!EsteriaServer.updateNeeded(root, server) && !EsteriaServer.undoPending(root), "the update did not finish");
        EsteriaServer.refreshWorld(context, root, runtime, server, RecipeServerOnAndroid::progress, GO); InstalledApp.say("world data refreshed");
        EsteriaServer.configure(context, root, runtime, server, Collections.emptyMap(), RecipeServerOnAndroid::progress, GO);
    }
}
