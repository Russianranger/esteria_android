package io.github.russianranger.esteria.core.profile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** The recipes this repository ships parse, bad ones are refused, and profiles follow their recipes. */
public final class ServerRecipeTests {
    private static final String REPO = "https://github.com/Russianranger/fta_server_android", COMMIT = "c514f1f007b79adf47fdfa9ffd83063ff679244e";

    public static void main(String[] args) throws Exception {
        List<ServerRecipe> shipped = shipped();
        theShippedRecipesParse(shipped);
        recipesSayWhatIsBuilt(shipped);
        badDocumentsAreRefused(shipped);
        profilesFollowTheirRecipes(shipped);
        aProfileOutlivesItsRecipe(shipped);
        System.out.println("ServerRecipeTests passed");
    }

    static List<ServerRecipe> shipped() throws IOException {
        Path folder = Path.of("").toAbsolutePath();
        while (folder != null && !Files.isDirectory(folder.resolve("config/server-recipes"))) folder = folder.getParent();
        check(folder != null, "the repository's recipes");
        List<ServerRecipe> recipes = new ArrayList<>();
        for (String name : new String[]{"stock-3.3.5a", "esteria-custom", "fta", "azerothcore"})
            recipes.add(ServerRecipe.parse(new String(Files.readAllBytes(folder.resolve("config/server-recipes/" + name + ".json")), StandardCharsets.UTF_8)));
        return recipes;
    }

    private static void theShippedRecipesParse(List<ServerRecipe> shipped) throws IOException {
        ServerRecipe stock = shipped.get(0), esteria = shipped.get(1), fta = shipped.get(2), generic = shipped.get(3);
        check(stock.stockEngine() && stock.bundled() && stock.questLogSlots == 25 && stock.containerSlots == 254, "stock");
        check(!esteria.stockEngine() && esteria.bundled() && esteria.questLogSlots == 1000 && esteria.kit.equals("esteria")
            && esteria.clientKinds.equals(Collections.singletonList("own")) && !esteria.standardLayout(), "Esteria");
        check(!fta.bundled() && fta.kit.equals("fta") && fta.contentFrom.equals("source") && fta.commit.equals(COMMIT) && fta.standardLayout()
            && fta.windowsClient() && fta.ownClient() && fta.defaultClient.equals("windows") && fta.dbcSources.equals(Arrays.asList("folder", "client")), "From the Ashes");
        check(generic.commit.isEmpty() && generic.repository.isEmpty() && generic.kit.isEmpty() && generic.standardLayout(), "any AzerothCore source");
        String selection = fta.selection(COMMIT);
        check(selection.startsWith("{\"formatVersion\": 1, \"scope\": \"azerrothmulti-server-selection\", \"serverRevision\": \"" + COMMIT + "\", \"recipe\": {")
            && selection.endsWith("}}\n"), "the guest's selection document: " + selection.substring(0, 180));
        expectFailure(() -> fta.selection("main"), "revision is unknown");
    }

    private static void recipesSayWhatIsBuilt(List<ServerRecipe> shipped) throws IOException {
        check(shipped.get(1).patches.size() == 6 && shipped.get(2).patches.contains("0101-object-log-declaration.patch") && shipped.get(3).patches.isEmpty(), "the patches they carry");
        check(shipped.get(2).modules.isEmpty() && shipped.get(2).revision(COMMIT).equals(COMMIT), "without modules a version is its commit");
        String generic = shipped.get(3).json, a = "a".repeat(40), c = "c".repeat(40);
        String modules = generic.replace("\"commit\": \"\"}", "\"commit\": \"\", \"modules\": [{\"name\": \"mod-hello\", \"repository\": \"Someone/mod-hello\", \"commit\": \"" + c + "\"}]}");
        ServerRecipe with = ServerRecipe.parse(modules);
        // The same value as runtime/server_recipe.py (tests/test_source_kit.py).
        check(with.modules.get(0).path().equals("modules/mod-hello") && with.revision(a).equals("517be93ed84f509ae30ce673ab4072132ab1d431"), "a version with modules: " + with.revision(a));
        expectFailure(() -> with.revision(""), "Choose the source");
        expectFailure(() -> ServerRecipe.parse(modules.replace(c, "main")), "invalid commit");
        expectFailure(() -> ServerRecipe.parse(modules.replace("\"mod-hello\", \"repository", "\"..\", \"repository")), "invalid name");
        String build = generic.replace("\"configuration\": {}", "\"configuration\": {}, \"build\": {\"options\": [\"-DLUA_VERSION=lua54\"], \"patches\": [{\"name\": \"x.patch\", \"directory\": \".\", \"text\": \"--- a\\n\"}]}");
        check(ServerRecipe.parse(build).patches.equals(Collections.singletonList("x.patch")), "options and patches");
        expectFailure(() -> ServerRecipe.parse(build.replace("-DLUA_VERSION=lua54", "-DCMAKE_INSTALL_PREFIX=/x")), "not allowed");
        expectFailure(() -> ServerRecipe.parse(build.replace("-DLUA_VERSION=lua54", "-DFETCHCONTENT_BASE_DIR=/x")), "not allowed");
        expectFailure(() -> ServerRecipe.parse(build.replace("\"directory\": \".\"", "\"directory\": \"../x\"")), "a patch has");
        expectFailure(() -> ServerRecipe.parse(generic.replace("\"include\": [", "\"place\": {\"../x\": \"a\"}, \"include\": [")), "invalid placed content");
    }

    private static void badDocumentsAreRefused(List<ServerRecipe> shipped) {
        String fta = shipped.get(2).json;
        for (String[] change : new String[][]{
                {"\"id\": \"fta\"", "\"id\": \"FTA!\"", "invalid id"},
                {"\"engine\": \"azerothcore\"", "\"engine\": \"mangos\"", "engine must be one of"},
                {"\"formatVersion\": 1", "\"formatVersion\": 2", "invalid formatVersion"},
                {"\"formatVersion\": 1", "\"formatVersion\": 1, \"run\": \"rm -rf\"", "unknown field run"},
                {"c514f1f007b79adf47fdfa9ffd83063ff679244e", "main", "40 hexadecimal digits"},
                {"\"data/sql\"", "\"../data/sql\"", "invalid content paths"},
                {"\"clientBuild\": 12340", "\"clientBuild\": 8606", "invalid clientBuild"},
                {"\"default\": \"windows\"", "\"default\": \"wine\"", "default must be one of"},
                {"utf8mb4_unicode_ci", "latin1", "collation must be one of"},
                {"\"collation\": \"utf8mb4_unicode_ci\"", "\"collation\": \"utf8mb4_unicode_ci\", \"aliases\": {\"dev\": \"mysql\"}", "invalid database alias dev"},
                {"\"collation\": \"utf8mb4_unicode_ci\"", "\"collation\": \"utf8mb4_unicode_ci\", \"skip\": [\"/etc/x.sql\"]", "invalid skipped SQL file"},
                {"{content}/lua_scripts", "{home}/lua_scripts", "unknown placeholder {home}"},
                {"modules/mod_ale.conf", "../mod_ale.conf", "names no such file"},
                {"\"ALE.Enabled\"", "\"ALE Enabled\"", "invalid setting"}}) {
            check(fta.contains(change[0]), change[0]);
            expectFailure(() -> ServerRecipe.parse(fta.replaceFirst(java.util.regex.Pattern.quote(change[0]), java.util.regex.Matcher.quoteReplacement(change[1]))), change[2]);
        }
        expectFailure(() -> ServerRecipe.parse("[1]"), "not a JSON object");
        expectFailure(() -> ServerRecipe.parse("{}"), "invalid formatVersion");
    }

    private static void profilesFollowTheirRecipes(List<ServerRecipe> shipped) throws Exception {
        ServerProfile.register(shipped);
        check(ServerProfile.all().size() == 4 && ServerProfile.byId("esteria-custom") == ServerProfile.ESTERIA && ServerProfile.ESTERIA.recipe().questLogSlots == 1000,
            "the built-in templates keep their identity");
        ServerProfile fta = ServerProfile.byId("fta");
        ServerProfile.register(shipped);
        check(ServerProfile.byId("fta") == fta, "registering the same recipes again changes nothing");
        ProfileStore store = new ProfileStore(ProfileStoreTests.temporary());
        ProfileRegistry registry = store.registry();
        store.activeProfile();
        ProfileRegistry.Profile ashes = store.create("Ashes", "fta", ProfileRegistry.defaultClient(fta));
        check(ashes.slot.equals("p3") && ashes.template() == fta && ashes.windowsClient(), "a profile from a recipe");
        check(!registry.chooseClient("p3", "own").windowsClient() && !registry.get("p3").windowsClient(), "either kind of client");
        expectFailure(() -> registry.chooseClient("p3", "esteria"), "client the From the Ashes template supports");
        expectFailure(() -> registry.chooseClient("p2", "windows"), "client the Esteria custom template supports");
        check(registry.chooseSource("p3", REPO, COMMIT).ref.equals(COMMIT) && registry.get("p3").repo.equals(REPO), "an exact source");
        expectFailure(() -> registry.chooseSource("p3", REPO, "main"), "exact commit");
        expectFailure(() -> registry.chooseSource("p3", "https://example.com/x/y", COMMIT), "exact commit");
        check(registry.chooseSource("p3", "", "").ref.isEmpty() && registry.get("p3").repo.isEmpty(), "back to the template's source");
        // Esteria follows the app's own server, or another commit of the same repository; stock follows nothing.
        String esteria = "https://github.com/Russianranger/EsteriaWoW";
        check(registry.chooseSource("p2", esteria, COMMIT).sourceCommit().equals(COMMIT) && registry.get("p2").serverRevision().equals(COMMIT)
            && registry.get("p2").sourceRepository().equals(esteria), "a newer Esteria");
        expectFailure(() -> registry.chooseSource("p2", REPO, COMMIT), "builds Russianranger/EsteriaWoW only");
        check(registry.chooseSource("p2", "", "").serverRevision().isEmpty() && registry.get("p2").sourceRepository().equals(esteria), "and back to the app's");
        expectFailure(() -> registry.chooseSource("p1", esteria, COMMIT), "pinned source revision");
        String json = ProfileRegistry.templateJson(registry.get("p3"));
        ProfileRegistry.Template template = ProfileRegistry.readTemplate(new java.io.ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        check(template.family.equals("fta") && template.client.equals("own"), "a recipe profile's template file");
    }

    private static void aProfileOutlivesItsRecipe(List<ServerRecipe> shipped) throws Exception {
        ServerProfile.register(shipped);
        Path root = ProfileStoreTests.temporary();
        ProfileStore store = new ProfileStore(root);
        store.activeProfile();
        store.create("Ashes", "fta", "windows");
        store.activate("p3", () -> { });
        ServerProfile.register(shipped.subList(0, 2));
        ProfileRegistry.Profile kept = new ProfileStore(root).activeProfile();
        check(kept.name.equals("Ashes") && kept.template().missing() && kept.template().id.equals("fta") && !kept.template().isStock(), "listed without its recipe");
        expectFailure(() -> kept.template().recipe(), "is not installed");
        expectFailure(() -> new ProfileStore(root).create("Another", "fta", "windows"), "template this app offers");
        new ProfileStore(root).rename("p3", "Ashes again");
        ServerProfile.register(shipped);
        check(!new ProfileStore(root).activeProfile().template().missing(), "and back with it");
    }

    private interface Action { Object run() throws Exception; }

    private static void expectFailure(Action action, String message) {
        try { action.run(); }
        catch (Exception expected) {
            check(expected.getMessage() != null && expected.getMessage().contains(message), "expected \"" + message + "\", not \"" + expected.getMessage() + "\"");
            return;
        }
        throw new AssertionError("expected a failure: " + message);
    }

    private static void check(boolean condition, String what) { if (!condition) throw new AssertionError(what); }
}
