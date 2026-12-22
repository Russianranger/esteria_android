package io.github.russianranger.esteria.core.source;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Host checks for the source vault and family detection: objects are stored once by SHA-256 and
 * never change, an expected hash is enforced, the same bytes only add an origin, a GitHub archive
 * whose embedded commit differs is refused before anything is placed, the index survives a
 * reload, and archives shaped like GitHub's (a top folder, the commit in the ZIP comment or the
 * pax global header, GNU and pax long names) are classified by family. Temporary folders only.
 */
public final class SourceVaultTests {
    private static final String COMMIT = "ccb64f091a3e0123456789abcdef0123456789ab";
    private static final String OTHER = "0123456789abcdef0123456789abcdef01234567";

    public static void main(String[] args) throws Exception {
        familiesAreRecognised();
        vaultStoresOnceAndChecks();
        gitHubIntakeLinks();
        setsRecordWholeSources();
        offlinePlansWaitForTheirCommits();
        lookupsFollowSubmodules();
        aServerVersionNamesItsArchives();
        anArchiveSaysWhenAndWhat();
        System.out.println("SourceVaultTests passed");
    }

    private static void familiesAreRecognised() throws Exception {
        Path folder = Files.createTempDirectory("source-family").toRealPath();
        Path acore = folder.resolve("acore.zip");
        Files.write(acore, zip("azerothcore-wotlk-" + COMMIT + "/", COMMIT, "acore.json", "src/server/apps/worldserver/Main.cpp"));
        SourceFamily.Result found = SourceFamily.detect(acore);
        check("azerothcore".equals(found.family) && COMMIT.equals(found.commit) && ("azerothcore-wotlk-" + COMMIT).equals(found.topFolder),
            "a GitHub ZIP of AzerothCore with its commit");
        Path trinity = folder.resolve("tc.tar.gz");
        Files.write(trinity, tarGz(COMMIT, "TrinityCore-" + COMMIT.substring(0, 7) + "/", "src/server/worldserver/Main.cpp",
            "sql/base/auth_database.sql", "README.md"));
        found = SourceFamily.detect(trinity);
        check("trinitycore".equals(found.family) && COMMIT.equals(found.commit), "a GitHub tar.gz of TrinityCore with its pax commit");
        Path mangos = folder.resolve("mangos.zip");
        Files.write(mangos, zip("", null, "src/mangosd/Main.cpp", "src/game/World.cpp"));
        found = SourceFamily.detect(mangos);
        check("cmangos".equals(found.family) && found.commit == null && found.topFolder == null, "CMaNGOS without a top folder or commit");
        Path other = folder.resolve("other.zip");
        Files.write(other, zip("thing/", "not a commit", "src/server/worldserver/Main.cpp"));
        found = SourceFamily.detect(other);
        check(found.family == null && found.commit == null, "half the markers are not a family");
        // A name longer than the 100-byte ustar field arrives as a GNU long name.
        String deep = "x".repeat(60) + "/" + "y".repeat(60) + "/acore.json";
        Path longName = folder.resolve("long.tar.gz");
        Files.write(longName, tarGz(null, "", deep));
        check(SourceFamily.detect(longName).members == 1, "a GNU long name is one member");
        Path plain = folder.resolve("plain.txt");
        Files.write(plain, "hello".getBytes(StandardCharsets.UTF_8));
        expectFailure(() -> SourceFamily.detect(plain), "ZIP or a .tar.gz");
    }

    private static void vaultStoresOnceAndChecks() throws Exception {
        Path folder = Files.createTempDirectory("source-vault").toRealPath().resolve("vault");
        SourceVault vault = new SourceVault(folder);
        byte[] archive = zip("azerothcore-wotlk-" + COMMIT + "/", COMMIT, "acore.json");
        SourceVault.Entry entry = vault.add(new ByteArrayInputStream(archive), 1 << 20, null,
            SourceVault.Origin.github("https://github.com/azerothcore/azerothcore-wotlk", COMMIT, ""), SourceFamily::detect, () -> false);
        check(entry.bytes == archive.length && entry.family.equals("azerothcore") && entry.commit.equals(COMMIT), "stored and classified");
        check(vault.verify(entry.sha256), "the object has its name's bytes");
        check(!Files.isWritable(vault.object(entry.sha256)) || isRoot(), "objects are read-only");
        SourceVault.Entry again = vault.add(new ByteArrayInputStream(archive), 1 << 20, entry.sha256,
            SourceVault.Origin.imported("/storage/emulated/0/Download/azerothcore.zip"), SourceFamily::detect, () -> false);
        check(again.sha256.equals(entry.sha256) && again.origins.size() == 2 && again.origins.get(1).fileName.equals("azerothcore.zip"),
            "the same bytes add an origin, and only the file's name is kept");
        check(vault.entries().size() == 1, "stored once");
        expectFailure(() -> vault.add(new ByteArrayInputStream(archive), 1 << 20, null,
            SourceVault.Origin.github("https://github.com/azerothcore/azerothcore-wotlk", OTHER, ""), SourceFamily::detect, () -> false),
            "not the requested");
        byte[] other = zip("x-" + OTHER + "/", OTHER, "acore.json");
        expectFailure(() -> vault.add(new ByteArrayInputStream(other), 1 << 20, null,
            SourceVault.Origin.github("https://github.com/azerothcore/azerothcore-wotlk", COMMIT, ""), SourceFamily::detect, () -> false),
            "The archive says commit");
        expectFailure(() -> vault.add(new ByteArrayInputStream(other), 1 << 20, entry.sha256,
            SourceVault.Origin.imported("x.zip"), null, () -> false), "not the expected");
        expectFailure(() -> vault.add(new ByteArrayInputStream(other), 10, null, SourceVault.Origin.imported("x.zip"), null, () -> false),
            "larger than");
        expectFailure(() -> vault.add(new ByteArrayInputStream(other), 1 << 20, null, SourceVault.Origin.imported("x.zip"), null, () -> true),
            "cancelled");
        check(vault.entries().size() == 1 && vault.cleanIncoming() == 0, "refused adds leave nothing behind");
        expectFailure(() -> SourceVault.Origin.github("https://github.com/a/b", "main", ""), "exact 40-character commit");
        expectFailure(() -> SourceVault.Origin.github("http://example.com/a/b", COMMIT, ""), "HTTPS GitHub");
        expectFailure(() -> SourceVault.Origin.download("http://www.lua.org/ftp/lua-5.2.4.tar.gz"), "HTTPS URL");
        SourceVault.Entry download = vault.add(new ByteArrayInputStream("lua".getBytes(StandardCharsets.UTF_8)), 1 << 20, null,
            SourceVault.Origin.download("https://www.lua.org/ftp/lua-5.2.4.tar.gz"), null, () -> false);
        SourceVault reloaded = new SourceVault(folder);
        check(reloaded.entries().size() == 2 && reloaded.get(download.sha256).origins.get(0).url.endsWith("lua-5.2.4.tar.gz")
            && reloaded.get(entry.sha256).origins.size() == 2, "the index survives a reload");
        // An object left by an interrupted add (placed, not indexed) is kept only if it has its name's bytes.
        Path stray = folder.resolve("objects").resolve(SourceVault.hashFile(writeTemp(other)));
        Files.write(stray, other);
        check(vault.add(new ByteArrayInputStream(other), 1 << 20, null, SourceVault.Origin.imported("y.zip"), null, () -> false).bytes
            == other.length, "an unindexed object with the right bytes is adopted");
    }

    /** Which repository and commit, every link the app will contact, and the submodules .gitmodules names. */
    private static void gitHubIntakeLinks() throws Exception {
        for (String input : new String[]{"azerothcore/azerothcore-wotlk", "https://github.com/azerothcore/azerothcore-wotlk",
                "https://github.com/azerothcore/azerothcore-wotlk.git", "github.com/azerothcore/azerothcore-wotlk/tree/master",
                "git@github.com:azerothcore/azerothcore-wotlk.git", "  https://www.github.com/azerothcore/azerothcore-wotlk/  "}) {
            GitHubSource.Repo repo = GitHubSource.repo(input);
            check(repo.url().equals("https://github.com/azerothcore/azerothcore-wotlk"), "repository from " + input + ": " + repo.url());
        }
        expectFailure(() -> GitHubSource.repo("https://gitlab.com/a/b"), "github.com");
        expectFailure(() -> GitHubSource.repo("justaname"), "owner/name");
        expectFailure(() -> GitHubSource.repo("-bad/name"), "not a GitHub owner/name");
        expectFailure(() -> GitHubSource.repo("owner/.."), "not a GitHub owner/name");
        expectFailure(() -> GitHubSource.repo("owner/na me"), "owner/name");
        check(GitHubSource.isCommit(COMMIT) && GitHubSource.commit(COMMIT.toUpperCase()).equals(COMMIT) && !GitHubSource.isCommit("master"),
            "a commit is 40 hex characters");
        check(GitHubSource.refName("release/3.3.5").equals("release/3.3.5"), "a branch name");
        expectFailure(() -> GitHubSource.refName("a..b"), "a branch or a tag");
        expectFailure(() -> GitHubSource.refName("-x"), "a branch or a tag");
        expectFailure(() -> GitHubSource.refName("x y"), "a branch or a tag");
        GitHubSource.Repo repo = GitHubSource.repo("Owner/Server");
        check(GitHubSource.resolveUrl(repo, "release/3.3.5").equals("https://api.github.com/repos/Owner/Server/commits/release/3.3.5")
            && GitHubSource.resolveUrl(repo, "v1+x").equals("https://api.github.com/repos/Owner/Server/commits/v1%2Bx"), "the branch lookup");
        check(GitHubSource.gitmodulesUrl(repo, COMMIT).equals("https://raw.githubusercontent.com/Owner/Server/" + COMMIT + "/.gitmodules"),
            "the .gitmodules link");
        check(GitHubSource.contentsUrl(repo, "deps/lua engine", COMMIT)
            .equals("https://api.github.com/repos/Owner/Server/contents/deps/lua%20engine?ref=" + COMMIT), "the contents link");
        check(GitHubSource.archiveUrl(repo, COMMIT).equals("https://github.com/Owner/Server/archive/" + COMMIT + ".zip"), "the archive link");
        expectFailure(() -> GitHubSource.archiveUrl(repo, "master"), "exact 40-character commit");
        for (String allowed : new String[]{"https://api.github.com/x", "https://codeload.github.com/o/r/zip/" + COMMIT,
                "https://raw.githubusercontent.com/o/r/c/.gitmodules", "https://GitHub.com/o/r"})
            check(GitHubSource.allowedHost(allowed), "allowed: " + allowed);
        for (String refused : new String[]{"http://github.com/o/r", "https://github.com.evil.example/o", "https://user@github.com/o",
                "https://github.com:8443/o", "https://objects.githubusercontent.com/x", "ftp://github.com/o", "not a url"})
            check(!GitHubSource.allowedHost(refused), "refused: " + refused);
        check(GitHubSource.resolvedCommit(COMMIT + "\n").equals(COMMIT) && GitHubSource.resolvedCommit(" " + COMMIT.toUpperCase()).equals(COMMIT),
            "GitHub's SHA-only answer is the commit");
        check(GitHubSource.resolvedCommit("{\"sha\": \"" + COMMIT.toUpperCase() + "\", \"commit\": {}}").equals(COMMIT), "a resolved commit");
        expectFailure(() -> GitHubSource.resolvedCommit("{\"message\": \"Not Found\"}"), "exact 40-character commit");
        check(GitHubSource.submoduleCommit("{\"type\": \"submodule\", \"sha\": \"" + OTHER + "\"}", "deps/x").equals(OTHER),
            "a submodule's recorded commit");
        expectFailure(() -> GitHubSource.submoduleCommit("{\"type\": \"dir\", \"sha\": \"" + OTHER + "\"}", "deps/x"), "not a submodule");
        expectFailure(() -> GitHubSource.submoduleCommit("[{\"type\": \"file\"}]", "deps/x"), "a folder of the parent");
        String modules = "# comment\n[submodule \"lua\"]\n\tpath = deps/lua\n\turl = https://github.com/Lua/lua.git\n"
            + "[submodule \"sibling\"]\n\tpath = modules/sibling/\n\turl = ../sibling.git\n"
            + "[submodule \"other\"]\n\tpath = modules/other\n\turl = ../../Elsewhere/other\n"
            + "[submodule \"ssh\"]\n\tpath = deps/ssh\n\turl = git@github.com:Some/thing.git\n"
            + "[submodule \"gitlab\"]\n\tpath = deps/gl\n\turl = https://gitlab.com/a/b.git\n"
            + "[core]\n\tpath = ignored\n";
        java.util.List<GitHubSource.Submodule> found = GitHubSource.parseGitmodules(modules, repo);
        check(found.size() == 5, "five submodules: " + found.size());
        check(found.get(0).path.equals("deps/lua") && found.get(0).repo.url().equals("https://github.com/Lua/lua"), "an HTTPS submodule");
        check(found.get(1).path.equals("modules/sibling") && found.get(1).repo.url().equals("https://github.com/Owner/sibling"),
            "a sibling on the parent's owner");
        check(found.get(2).repo.url().equals("https://github.com/Elsewhere/other"), "another owner, relative");
        check(found.get(3).repo.url().equals("https://github.com/Some/thing"), "an SSH address on GitHub");
        check(found.get(4).repo == null && found.get(4).url.startsWith("https://gitlab.com"), "a submodule elsewhere is named but not fetched");
        expectFailure(() -> GitHubSource.parseGitmodules("[submodule \"x\"]\npath = ../escape\nurl = ../x.git\n", repo), "Invalid submodule path");
        expectFailure(() -> GitHubSource.parseGitmodules("[submodule \"x\"]\npath = /abs\nurl = ../x.git\n", repo), "Invalid submodule path");
        expectFailure(() -> GitHubSource.parseGitmodules("[submodule \"x\"]\npath = a\nurl = ../x.git\n[submodule \"y\"]\npath = a/\nurl = ../y.git\n",
            repo), "twice");
        StringBuilder many = new StringBuilder();
        for (int i = 0; i <= GitHubSource.MAX_SUBMODULES; i++) many.append("[submodule \"m").append(i).append("\"]\npath = m").append(i).append("\nurl = ../m.git\n");
        expectFailure(() -> GitHubSource.parseGitmodules(many.toString(), repo), "more than");
        check(GitHubSource.parseGitmodules(null, repo).isEmpty() && GitHubSource.parseGitmodules("", repo).isEmpty(), "no .gitmodules");
    }

    /** A source set names only objects the vault holds, with matching commits, and survives a reload. */
    private static void setsRecordWholeSources() throws Exception {
        Path folder = Files.createTempDirectory("source-sets").toRealPath().resolve("vault");
        SourceVault vault = new SourceVault(folder);
        String parentRepo = "https://github.com/Owner/Server", childRepo = "https://github.com/Lua/lua";
        SourceVault.Entry parent = vault.add(new ByteArrayInputStream(zip("Server-" + COMMIT + "/", COMMIT, "acore.json")), 1 << 20, null,
            SourceVault.Origin.github(parentRepo, COMMIT, ""), SourceFamily::detect, () -> false);
        SourceVault.Entry child = vault.add(new ByteArrayInputStream(zip("lua-" + OTHER + "/", OTHER, "lua.c")), 1 << 20, null,
            SourceVault.Origin.github(childRepo, OTHER, "deps/lua"), SourceFamily::detect, () -> false);
        check(vault.findGitHub(childRepo, OTHER).sha256.equals(child.sha256) && vault.findGitHub(childRepo, COMMIT) == null
            && vault.findGitHub("https://github.com/lua/LUA", OTHER) != null, "found by repository (any case) and commit");
        check(vault.addOrigin(child.sha256, SourceVault.Origin.github(childRepo, OTHER, "other/lua")).origins.size() == 2, "a second use adds an origin");
        expectFailure(() -> vault.addOrigin(child.sha256, SourceVault.Origin.github(childRepo, COMMIT, "x")), "These bytes are commit");
        SourceSet set = new SourceSet(parentRepo, COMMIT, parent.sha256, 1234L,
            java.util.Collections.singletonList(new SourceSet.Part("deps/lua", childRepo, OTHER, child.sha256)));
        vault.putSet(set);
        java.util.List<SourceSet> sets = new SourceVault(folder).sets();
        check(sets.size() == 1 && sets.get(0).json().equals(set.json()) && sets.get(0).label().equals("Owner/Server at " + COMMIT.substring(0, 12))
            && set.fileName().equals("owner_server_" + COMMIT + ".json"), "the set survives a reload");
        expectFailure(() -> vault.putSet(new SourceSet(parentRepo, OTHER, parent.sha256, 1L, java.util.Collections.emptyList())),
            "A source set names commit");
        expectFailure(() -> vault.putSet(new SourceSet(parentRepo, COMMIT, OTHER + OTHER.substring(0, 24), 1L, java.util.Collections.emptyList())),
            "does not hold");
        expectFailure(() -> new SourceSet(parentRepo, COMMIT, parent.sha256, 1L, java.util.Arrays.asList(
            new SourceSet.Part("deps/lua", childRepo, OTHER, child.sha256), new SourceSet.Part("deps/lua/", childRepo, OTHER, child.sha256))), "twice");
        expectFailure(() -> new SourceSet.Part("../x", childRepo, OTHER, child.sha256), "Invalid submodule path");
        Files.write(folder.resolve("sets").resolve("someone_else_" + COMMIT + ".json"), set.json().getBytes(StandardCharsets.UTF_8));
        expectFailure(() -> vault.sets(), "misnamed");
    }

    /** Offline only: a plan waits until imported archives record the commits it expects, then becomes a set. */
    private static void offlinePlansWaitForTheirCommits() throws Exception {
        Path folder = Files.createTempDirectory("source-plans").toRealPath().resolve("vault");
        SourceVault vault = new SourceVault(folder);
        String parentRepo = "https://github.com/Owner/Server", childRepo = "https://github.com/Lua/lua";
        SourcePlan plan = new SourcePlan(parentRepo, COMMIT, "master", 99L,
            java.util.Collections.singletonList(new SourcePlan.Part("deps/lua", childRepo, OTHER)));
        check(plan.archiveUrls().equals(java.util.Arrays.asList("https://github.com/Owner/Server/archive/" + COMMIT + ".zip",
            "https://github.com/Lua/lua/archive/" + OTHER + ".zip")), "the links to download elsewhere");
        vault.putPlan(plan);
        check(new SourceVault(folder).plans().get(0).json().equals(plan.json()) && plan.json().contains("\"resolvedFrom\": \"master\""),
            "the plan survives a reload, with the branch it was looked up from");
        check(vault.complete(plan, 5L) == null && vault.missing(plan).size() == 2, "nothing imported yet");
        // An archive without its commit cannot be checked, so it does not count.
        vault.add(new ByteArrayInputStream(zip("Server/", null, "acore.json")), 1 << 20, null, SourceVault.Origin.imported("server.zip"),
            SourceFamily::detect, () -> false);
        check(vault.missing(plan).size() == 2, "an archive that does not record its commit is not the plan's");
        SourceVault.Entry server = vault.add(new ByteArrayInputStream(zip("Server-" + COMMIT + "/", COMMIT, "acore.json")), 1 << 20, null,
            SourceVault.Origin.imported("Server-" + COMMIT + ".zip"), SourceFamily::detect, () -> false);
        check(vault.complete(plan, 6L) == null && vault.missing(plan).size() == 1 && vault.missing(plan).get(0).path.equals("deps/lua"),
            "the submodule is still missing");
        SourceVault.Entry lua = vault.add(new ByteArrayInputStream(zip("lua-" + OTHER + "/", OTHER, "lua.c")), 1 << 20, null,
            SourceVault.Origin.imported("lua.zip"), SourceFamily::detect, () -> false);
        SourceSet set = vault.complete(plan, 7L);
        check(set != null && set.object.equals(server.sha256) && set.parts.get(0).object.equals(lua.sha256) && set.parts.get(0).path.equals("deps/lua"),
            "the plan became a set");
        check(vault.plans().isEmpty() && vault.sets().size() == 1, "the plan is gone, the set recorded");
        SourceVault.Entry stored = vault.get(lua.sha256);
        check(stored.origins.size() == 2 && stored.origins.get(1).kind.equals("github") && stored.origins.get(1).path.equals("deps/lua"),
            "the imported archive gained the GitHub origin the plan names");
        expectFailure(() -> new SourcePlan(parentRepo, COMMIT, "a..b", 1L, java.util.Collections.emptyList()), "a branch or a tag");
        expectFailure(() -> new SourcePlan(parentRepo, COMMIT, "", 1L, java.util.Collections.singletonList(new SourcePlan.Part("", childRepo, OTHER))),
            "needs its path");
    }

    /** A lookup with a fake GitHub: the branch's commit, .gitmodules, each submodule's recorded commit, nested once. */
    private static void lookupsFollowSubmodules() throws Exception {
        String third = "fedcba9876543210fedcba9876543210fedcba98";
        GitHubSource.Repo repo = GitHubSource.repo("Owner/Server");
        java.util.Map<String, String> github = new java.util.HashMap<>();
        // The commit lookup asks for the SHA only (GitHub's full answer carries the whole diff); everything else as before.
        github.put("https://api.github.com/repos/Owner/Server/commits/master", COMMIT);
        github.put("https://raw.githubusercontent.com/Owner/Server/" + COMMIT + "/.gitmodules",
            "[submodule \"lua\"]\n\tpath = deps/lua\n\turl = https://github.com/Lua/lua.git\n");
        github.put("https://api.github.com/repos/Owner/Server/contents/deps/lua?ref=" + COMMIT, "{\"type\": \"submodule\", \"sha\": \"" + OTHER + "\"}");
        github.put("https://raw.githubusercontent.com/Lua/lua/" + OTHER + "/.gitmodules",
            "[submodule \"tests\"]\n\tpath = testes\n\turl = ../lua-tests.git\n");
        github.put("https://api.github.com/repos/Lua/lua/contents/testes?ref=" + OTHER, "{\"type\": \"submodule\", \"sha\": \"" + third + "\"}");
        java.util.List<String> read = new java.util.ArrayList<>(), asked = new java.util.ArrayList<>();
        GitHubSource.Fetch fake = (url, accept, max) -> {
            asked.add(url + " " + accept + " " + max);
            String expected = url.contains("/commits/") ? GitHubSource.SHA_ANSWER : url.contains("/contents/") ? GitHubSource.JSON_ANSWER : null;
            if (!java.util.Objects.equals(expected, accept)) throw new IOException("asked " + url + " as " + accept);
            return github.get(url);
        };
        SourcePlan plan = GitHubSource.plan(repo, "master", fake, read::add);
        check(plan.commit.equals(COMMIT) && plan.resolvedFrom.equals("master") && plan.submodules.size() == 2, "the branch's commit and two submodules");
        check(plan.submodules.get(0).path.equals("deps/lua") && plan.submodules.get(0).commit.equals(OTHER)
            && plan.submodules.get(1).path.equals("deps/lua/testes") && plan.submodules.get(1).repo.equals("https://github.com/Lua/lua-tests")
            && plan.submodules.get(1).commit.equals(third), "a nested submodule sits under its parent, on its parent's owner");
        check(read.size() == 6 && read.get(0).endsWith("/commits/master") && read.contains("https://raw.githubusercontent.com/Lua/lua-tests/"
            + third + "/.gitmodules"), "every link was announced before it was read: " + read);
        check(asked.get(0).equals("https://api.github.com/repos/Owner/Server/commits/master " + GitHubSource.SHA_ANSWER + " " + GitHubSource.MAX_JSON),
            "the commit lookup asks GitHub for the SHA alone: " + asked.get(0));
        SourcePlan exact = GitHubSource.plan(repo, COMMIT, (url, accept, max) -> github.get(url), url -> { });
        check(exact.resolvedFrom.isEmpty() && exact.submodules.size() == 2, "an exact commit is not looked up");
        expectFailure(() -> GitHubSource.plan(repo, "nope", (url, accept, max) -> github.get(url), url -> { }), "no branch or tag");
        github.put("https://raw.githubusercontent.com/Lua/lua/" + OTHER + "/.gitmodules",
            "[submodule \"elsewhere\"]\n\tpath = x\n\turl = https://gitlab.com/a/b.git\n");
        expectFailure(() -> GitHubSource.plan(repo, COMMIT, (url, accept, max) -> github.get(url), url -> { }), "is not on GitHub");
        github.put("https://raw.githubusercontent.com/Lua/lua/" + OTHER + "/.gitmodules", "[submodule \"gone\"]\n\tpath = gone\n\turl = ../gone.git\n");
        expectFailure(() -> GitHubSource.plan(repo, COMMIT, (url, accept, max) -> github.get(url), url -> { }), "is not in commit");
    }

    /** A recipe's server at a commit: its source with submodules, and its modules' repositories with theirs. */
    private static void aServerVersionNamesItsArchives() throws Exception {
        Path folder = Files.createTempDirectory("server-sources").toRealPath().resolve("vault");
        SourceVault vault = new SourceVault(folder);
        String module = "c".repeat(40), web = "https://github.com/";
        Path repository = Path.of("").toAbsolutePath();
        while (repository != null && !Files.isDirectory(repository.resolve("config/server-recipes"))) repository = repository.getParent();
        String generic = new String(Files.readAllBytes(repository.resolve("config/server-recipes/azerothcore.json")), StandardCharsets.UTF_8);
        io.github.russianranger.esteria.core.profile.ServerRecipe recipe = io.github.russianranger.esteria.core.profile.ServerRecipe.parse(generic.replace(
            "\"commit\": \"\"}", "\"commit\": \"\", \"modules\": [{\"name\": \"mod-hello\", \"repository\": \"Someone/mod-hello\", \"commit\": \"" + module + "\"}]}"));
        ServerSources none = ServerSources.find(vault, recipe, web + "Owner/Server", COMMIT);
        check(!none.complete() && none.pieces.isEmpty() && none.missing.size() == 2 && none.missing.get(0).repo.equals(web + "Owner/Server")
            && none.missing.get(1).repo.equals(web + "Someone/mod-hello") && none.missing.get(1).commit.equals(module), "both are still to be got");
        SourceVault.Entry server = vault.add(new ByteArrayInputStream(zip("Server-" + COMMIT + "/", COMMIT, "acore.json", "src/server/apps/worldserver/Main.cpp")),
            1 << 20, null, SourceVault.Origin.imported("server.zip"), SourceFamily::detect, () -> false);
        ServerSources half = ServerSources.find(vault, recipe, "", COMMIT);
        check(half.pieces.size() == 1 && half.pieces.get(0).path.isEmpty() && half.pieces.get(0).object.equals(server.sha256)
            && GitHubSource.isImported(half.pieces.get(0).repo) && !GitHubSource.isImported(web + "imported/other") && !GitHubSource.isImported("") && half.missing.size() == 1, "an imported archive counts by its commit");
        SourceVault.Entry hello = vault.add(new ByteArrayInputStream(zip("mod-hello/", module, "src/hello.cpp")), 1 << 20, null,
            SourceVault.Origin.github(web + "Someone/mod-hello", module, ""), SourceFamily::detect, () -> false);
        SourceVault.Entry lua = vault.add(new ByteArrayInputStream(zip("lua/", OTHER, "lua.c")), 1 << 20, null,
            SourceVault.Origin.github(web + "Lua/lua", OTHER, "lib/lua"), SourceFamily::detect, () -> false);
        vault.putSet(new SourceSet(web + "Someone/mod-hello", module, hello.sha256, 5L,
            java.util.Collections.singletonList(new SourceSet.Part("lib/lua", web + "Lua/lua", OTHER, lua.sha256))));
        ServerSources whole = ServerSources.find(vault, recipe, web + "Owner/Server", COMMIT);
        check(whole.complete() && whole.pieces.size() == 3 && whole.pieces.get(0).repo.equals(web + "Owner/Server") && whole.pieces.get(1).path.equals("modules/mod-hello")
            && whole.pieces.get(2).path.equals("modules/mod-hello/lib/lua") && whole.revision.equals(recipe.revision(COMMIT)) && !whole.revision.equals(COMMIT),
            "the module's own submodule stands below it");
        check(ServerSources.find(vault, recipe, "", module).missing.size() == 1, "a module's archive is not a server");
    }

    /** The commit's time and the repository's name, from the first bytes of either kind of archive. */
    private static void anArchiveSaysWhenAndWhat() throws Exception {
        Path folder = Files.createTempDirectory("source-heads").toRealPath(), zipped = folder.resolve("a.zip"), tarred = folder.resolve("a.tar.gz");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            ZipEntry top = new ZipEntry("Fta_Server_Android-" + COMMIT + "/");
            top.setLastModifiedTime(java.nio.file.attribute.FileTime.fromMillis(1_797_340_283_000L));
            zip.putNextEntry(top); zip.closeEntry();
        }
        Files.write(zipped, bytes.toByteArray());
        SourceHead head = SourceHead.read(zipped);
        check(head.date.equals("2026-12-15 13:11:23 +0000") && head.isOf("https://github.com/Russianranger/fta_server_android")
            && !head.isOf("azerothcore/azerothcore-wotlk") && !head.isOf("x/fta_server"), "a ZIP: " + head.date + " " + head.folder);
        Files.write(tarred, tarGz(COMMIT, "azerothcore-wotlk-" + COMMIT + "/", "README.md"));
        SourceHead tar = SourceHead.read(tarred);
        check(tar.isOf("azerothcore/azerothcore-wotlk") && tar.folder.endsWith(COMMIT), "a tar.gz: " + tar.date + " " + tar.folder);
        Files.write(tarred, "nothing".getBytes(StandardCharsets.UTF_8));
        check(SourceHead.read(tarred).date.isEmpty() && SourceHead.read(tarred).folder.isEmpty(), "something else says nothing");
    }

    // Archives shaped like GitHub's.

    private static byte[] zip(String top, String comment, String... names) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            if (comment != null) zip.setComment(comment);
            if (!top.isEmpty()) { zip.putNextEntry(new ZipEntry(top)); zip.closeEntry(); }
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(top + name));
                zip.write(("content of " + name).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** git archive's layout: a pax global header with the commit, then ustar members (GNU long names when needed). */
    private static byte[] tarGz(String commit, String top, String... names) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        if (commit != null) {
            byte[] pax = fix("comment=" + commit + "\n");
            raw.write(header("pax_global_header", pax.length, 'g'));
            raw.write(padded(pax));
        }
        if (!top.isEmpty()) raw.write(header(top, 0, '5'));
        for (String name : names) {
            String full = top + name;
            byte[] content = ("content of " + name).getBytes(StandardCharsets.UTF_8);
            if (full.length() > 99) {
                byte[] longName = (full + "\0").getBytes(StandardCharsets.UTF_8);
                raw.write(header("././@LongLink", longName.length, 'L'));
                raw.write(padded(longName));
                full = full.substring(0, 99);
            }
            raw.write(header(full, content.length, '0'));
            raw.write(padded(content));
        }
        raw.write(new byte[1024]);
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) { out.write(raw.toByteArray()); }
        return gz.toByteArray();
    }

    /** A pax record "LEN key=value\n" whose LEN counts itself. */
    private static byte[] fix(String record) {
        for (int digits = 1; digits < 5; digits++) {
            int length = digits + 1 + record.length();
            if (String.valueOf(length).length() == digits) return (length + " " + record).getBytes(StandardCharsets.UTF_8);
        }
        throw new IllegalStateException();
    }

    private static byte[] header(String name, long size, char type) {
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
        put(header, 100, String.format("%07o", 0644));
        put(header, 108, String.format("%07o", 0));
        put(header, 116, String.format("%07o", 0));
        put(header, 124, String.format("%011o", size));
        put(header, 136, String.format("%011o", 0));
        header[156] = (byte) type;
        put(header, 257, "ustar");
        put(header, 263, "00");
        for (int i = 148; i < 156; i++) header[i] = ' ';
        long sum = 0;
        for (byte b : header) sum += b & 0xff;
        put(header, 148, String.format("%06o", sum));
        header[154] = 0; header[155] = ' ';
        return header;
    }

    private static void put(byte[] target, int offset, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, target, offset, bytes.length);
    }

    private static byte[] padded(byte[] content) {
        byte[] out = new byte[(content.length + 511) / 512 * 512];
        System.arraycopy(content, 0, out, 0, content.length);
        return out;
    }

    private static Path writeTemp(byte[] bytes) throws IOException {
        Path file = Files.createTempFile("vault-bytes", ".bin");
        Files.write(file, bytes);
        return file;
    }

    private static boolean isRoot() { return "root".equals(System.getProperty("user.name")); }

    interface Action { void run() throws Exception; }

    private static void expectFailure(Action action, String text) throws Exception {
        try { action.run(); }
        catch (IOException expected) {
            check(expected.getMessage() != null && expected.getMessage().contains(text), "expected '" + text + "', got " + expected.getMessage());
            return;
        }
        throw new AssertionError("expected failure: " + text);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
