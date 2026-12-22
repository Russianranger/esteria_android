package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.core.clientpackage.ClientPackage;
import io.github.russianranger.esteria.core.clientpackage.ClientPackageStore;
import io.github.russianranger.esteria.core.profile.ProfileRegistry;
import io.github.russianranger.esteria.core.profile.ProfileStore;
import io.github.russianranger.esteria.core.profile.ServerRecipe;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Builds of the app's own client that come as a ZIP, on Android: imported, refused for a server whose layout they do
 * not speak and until their owner allows them, chosen for one profile only, installed with their own shader
 * translator in place of the packaged client, and left again. No client runs here.
 *
 * <p>{@code INPUT}: a folder with esteria.zip and standard.zip, the bundles as the client's build makes them.
 */
public final class ClientPackageOnAndroid {
    private static final RuntimeWork.Cancellation GO = RuntimeWork.NEVER_CANCELLED;

    public static void main(String[] args) throws Exception {
        InstalledApp.main("client-package", (context, root) -> run(context, root, Paths.get(args[0])));
    }

    private static void run(Context context, Path root, Path input) throws Exception {
        ServerRecipes.register(context);
        ProfileStore profiles = new ProfileStore(root);
        profiles.activeProfile();
        String one = profiles.create("One", "esteria-custom", ProfileRegistry.ESTERIA_CLIENT).slot, two = profiles.create("Two", "azerothcore", "own").slot;
        ServerRecipe esteria = profiles.activate(one, () -> { }).template().recipe();
        ClientPackageStore store = new ClientPackageStore(root);
        ClientPackage first = store.add(input.resolve("esteria.zip"), () -> false), standard = store.add(input.resolve("standard.zip"), () -> false);
        InstalledApp.say("imported " + first.label() + " " + first.id.substring(0, 12) + " and " + standard.label() + " " + standard.id.substring(0, 12));
        InstalledApp.require(store.list().size() == 2 && first.fits(esteria.questLogSlots, esteria.containerSlots) && !standard.fits(esteria.questLogSlots, esteria.containerSlots),
            "the packages' layouts are misread");

        ClientRuntimeSetup packaged = ClientRuntimeSetup.forRecipe(context, root, esteria);
        packaged.prepare(RuntimeWork.NONE, GO);
        InstalledApp.require(packaged.current() != null && packaged.esteria(), "the packaged client does not install");
        InstalledApp.say("packaged client " + packaged.sourceRevision().substring(0, 8) + " installed");
        try { ClientPackageStore.choose(root, first); throw new IllegalStateException("a package ran without its owner's word"); }
        catch (IOException expected) { InstalledApp.say("refused: " + expected.getMessage()); }

        store.allow(first);
        use(context, root, esteria, first);
        ServerRecipe plain = profiles.activate(two, () -> { }).template().recipe();
        InstalledApp.require(ClientPackageStore.chosen(root) == null, "one profile's client build became the other's");
        store.allow(standard);
        use(context, root, plain, standard);

        profiles.activate(one, () -> { });
        InstalledApp.require(first.id.equals(ClientPackageStore.chosen(root).id) && ClientRuntimeSetup.forRecipe(context, root, esteria).current() != null,
            "the profile's client build did not come back with it");
        ClientPackageStore.choose(root, null);
        ClientRuntimeSetup again = ClientRuntimeSetup.forRecipe(context, root, esteria);
        again.prepare(RuntimeWork.NONE, GO);
        InstalledApp.require(again.current() != null && again.archiveSha256().equals(packaged.archiveSha256()), "the packaged client did not come back");
        InstalledApp.say("back to the packaged client");
    }

    private static void use(Context context, Path root, ServerRecipe recipe, ClientPackage chosen) throws IOException {
        ClientPackageStore.choose(root, chosen);
        ClientRuntimeSetup client = ClientRuntimeSetup.forRecipe(context, root, recipe);
        ShaderToolsSetup translator = ShaderToolsSetup.esteria(context, root);
        client.prepare(RuntimeWork.NONE, GO); translator.prepare(RuntimeWork.NONE, GO);
        InstalledApp.require(client.current() != null && translator.current() != null && client.sourceRevision().equals(chosen.clientRevision),
            chosen.label() + " does not install");
        InstalledApp.say(chosen.label() + " installed for " + recipe.label + (chosen.ownTranslator ? " with its own translator" : " with the app's translator"));
    }
}
