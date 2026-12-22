package io.github.russianranger.esteria.core.profile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Host checks for named profiles: each profile's private state is parked and restored by rename
 * with its bytes unchanged, shared runtimes stay in place, an interrupted switch finishes from its
 * journal, conflicting copies stop the switch without moving anything, storage from the
 * two-profile launcher is adopted once (and again after an interruption), profiles are created,
 * renamed and removed only within their rules, and templates read back what they wrote.
 * Temporary directories only; this is not device evidence.
 */
public final class ProfileStoreTests {
    public static void main(String[] args) throws Exception {
        freshInstallStartsAsStockAndSwitchesBothWays();
        interruptedParkingFinishesOnRecovery();
        interruptedRestoringFinishesOnRecovery();
        conflictingParkedCopyStopsBeforeMoving();
        busyGuardAndBadRecordsMoveNothing();
        peekReadsTheSelectionWithoutRecovering();
        adoptsTwoProfileStorage();
        adoptsAnInterruptedTwoProfileSwitch();
        adoptionConflictKeepsBoth();
        namedProfilesFollowTheirRules();
        templatesReadBackWhatTheyWrite();
        aClientLinkedToTheWrongProfileMovesOver();
        anEmptyParkedClientStoreGivesWay();
        System.out.println("ProfileStoreTests passed");
    }

    private static final ProfileStore.Guard IDLE = () -> { };

    /** A settings screen reads the active profile without the session service; it never finishes a switch. */
    private static void peekReadsTheSelectionWithoutRecovering() throws Exception {
        Path root = temporary();
        check(new ProfileStore(root).peek() == ServerProfile.STOCK, "fresh storage peeks as stock");
        write(root, "state/y", "stock state");
        new ProfileStore(root).activate("p2", IDLE);
        check(new ProfileStore(root).peek() == ServerProfile.ESTERIA, "peek follows the selection");
        ProfileStore crashing = new ProfileStore(root, (phase, component) -> {
            if (phase.equals("parking")) throw new IOException("simulated power loss");
        });
        write(root, "state/z", "esteria state");
        expectFailure(() -> crashing.activate("p1", IDLE), "simulated power loss");
        Map<String, String> before = tree(root);
        expectFailure(() -> new ProfileStore(root).peek(), "still being finished");
        check(tree(root).equals(before), "peek moved nothing during an interrupted switch");
        check(new ProfileStore(root).active() == ServerProfile.STOCK, "the service's recovery still finishes it");
        check(new ProfileStore(root).peek() == ServerProfile.STOCK, "peek after recovery");
        // Storage the service has not adopted yet reads as its older selection, and peek adopts nothing.
        Path older = temporary();
        write(older, ProfileStore.SELECTION, "format=1\nactive=esteria-custom\n");
        check(new ProfileStore(older).peek() == ServerProfile.ESTERIA, "older selection peeks as its template");
        check(!Files.exists(older.resolve(ProfileRegistry.FILE)), "peek wrote no registry");
    }

    private static void freshInstallStartsAsStockAndSwitchesBothWays() throws Exception {
        Path root = temporary();
        ProfileStore first = new ProfileStore(root);
        check(first.active() == ServerProfile.STOCK && first.activeProfile().slot.equals("p1"), "fresh storage is p1, stock");
        List<ProfileRegistry.Profile> all = first.list();
        check(all.size() == 2 && all.get(0).name.equals("Stock 3.3.5a") && all.get(1).name.equals("Esteria custom")
            && all.get(1).template() == ServerProfile.ESTERIA, "the two templates' profiles: " + all.size());
        write(root, "game/generations/a/data/Data/common.MPQ", "stock client");
        write(root, "state/server-settings/world-settings.tsv", "stock settings");
        write(root, "db/0123456789abcdef/mysql/ibdata1", "stock database");
        write(root, "server-data-work/server-data/generations/k/data/maps/0003238.map", "stock map");
        write(root, "runtimes/server-programs-arm64/current", "stock programs");
        write(root, "runtimes/wine-arm64/current", "shared wine");
        write(root, "runtime-embedded-cache/abc.archive", "shared cache");
        Map<String, String> stock = tree(root);
        ProfileStore store = new ProfileStore(root);
        check(store.activate("p2", IDLE).slot.equals("p2"), "switch to Esteria");
        check(new ProfileStore(root).active() == ServerProfile.ESTERIA, "selection persists");
        for (String component : ProfileStore.COMPONENTS)
            check(!Files.exists(root.resolve(component), LinkOption.NOFOLLOW_LINKS), "stock " + component + " parked");
        check(read(root, "runtimes/wine-arm64/current").equals("shared wine"), "shared runtime stays live");
        check(read(root, "runtime-embedded-cache/abc.archive").equals("shared cache"), "shared cache stays live");
        check(read(root, "profiles/p1/db/0123456789abcdef/mysql/ibdata1").equals("stock database"), "stock database parked intact");
        check(store.parked("p1").size() == 5 && store.parked("p2").isEmpty(), "parked inventory");
        write(root, "game/generations/e/data/Data/patch-Esteria.MPQ", "esteria client");
        write(root, "state/server-settings/world-settings.tsv", "esteria settings");
        Map<String, String> esteria = tree(root);
        check(store.activate("p1", IDLE).slot.equals("p1"), "switch back to stock");
        check(tree(root).entrySet().containsAll(stock.entrySet()), "stock state restored byte for byte");
        check(!Files.exists(root.resolve("profiles/p1")), "empty stock parking removed");
        check(read(root, "profiles/p2/state/server-settings/world-settings.tsv").equals("esteria settings"), "Esteria parked");
        check(store.activate("p2", IDLE).slot.equals("p2"), "switch to Esteria again");
        Map<String, String> again = tree(root);
        for (Map.Entry<String, String> entry : esteria.entrySet())
            if (!entry.getKey().startsWith("profiles/")) check(entry.getValue().equals(again.get(entry.getKey())), "Esteria restored " + entry.getKey());
        check(store.activate("p2", IDLE).slot.equals("p2"), "same profile is a no-op");
    }

    private static void interruptedParkingFinishesOnRecovery() throws Exception {
        Path root = temporary();
        write(root, "game/x", "stock game"); write(root, "state/y", "stock state"); write(root, "db/z", "stock db");
        ProfileStore crashing = new ProfileStore(root, (phase, component) -> {
            if (phase.equals("parking") && component.equals("state")) throw new IOException("simulated power loss");
        });
        expectFailure(() -> crashing.activate("p2", IDLE), "simulated power loss");
        check(Files.exists(root.resolve(ProfileStore.JOURNAL)), "journal kept after interruption");
        check(Files.exists(root.resolve("db/z")) && !Files.exists(root.resolve("game")), "interrupted mid-parking");
        ProfileStore recovered = new ProfileStore(root);
        check(recovered.active() == ServerProfile.ESTERIA, "recovery finishes the switch");
        check(!Files.exists(root.resolve(ProfileStore.JOURNAL)), "journal removed");
        check(read(root, "profiles/p1/db/z").equals("stock db") && read(root, "profiles/p1/state/y").equals("stock state"),
                "every stock component parked");
    }

    private static void interruptedRestoringFinishesOnRecovery() throws Exception {
        Path root = temporary();
        write(root, "game/x", "stock game");
        ProfileStore store = new ProfileStore(root);
        store.activate("p2", IDLE);
        write(root, "game/e", "esteria game"); write(root, "db/e", "esteria db");
        ProfileStore crashing = new ProfileStore(root, (phase, component) -> {
            if (phase.equals("restoring")) throw new IOException("simulated restore crash");
        });
        expectFailure(() -> crashing.activate("p1", IDLE), "simulated restore crash");
        check(read(root, "game/x").equals("stock game") && !Files.exists(root.resolve("db")), "interrupted after first restore");
        check(new ProfileStore(root).active() == ServerProfile.STOCK, "recovery completes restore");
        check(read(root, "profiles/p2/db/e").equals("esteria db"), "Esteria state parked intact");
    }

    private static void conflictingParkedCopyStopsBeforeMoving() throws Exception {
        Path root = temporary();
        new ProfileStore(root).active();
        write(root, "game/x", "live stock");
        write(root, "profiles/p1/game/x", "older parked stock");
        Map<String, String> before = tree(root);
        expectFailure(() -> new ProfileStore(root).activate("p2", IDLE), "already exist");
        check(tree(root).equals(before) && !Files.exists(root.resolve(ProfileStore.JOURNAL)), "conflict moves nothing");
    }

    private static void busyGuardAndBadRecordsMoveNothing() throws Exception {
        Path root = temporary();
        write(root, "game/x", "stock");
        Map<String, String> before = tree(root);
        expectFailure(() -> new ProfileStore(root).activate("p2", () -> { throw new IOException("game is running"); }), "game is running");
        check(tree(root).equals(before), "busy guard moves nothing");
        Files.write(root.resolve(ProfileStore.JOURNAL), "format=3\nfrom=p1\nto=p2\nphase=parking\n".getBytes(StandardCharsets.US_ASCII));
        expectFailure(() -> new ProfileStore(root).active(), "Unsupported profile switch journal");
        check(read(root, "game/x").equals("stock"), "unsupported journal moves nothing");
        Files.write(root.resolve(ProfileStore.JOURNAL), "format=2\nfrom=p1\nto=p9\nphase=parking\n".getBytes(StandardCharsets.US_ASCII));
        expectFailure(() -> new ProfileStore(root).active(), "Unknown profile slot");
        Files.delete(root.resolve(ProfileStore.JOURNAL));
        Path older = temporary();
        Files.write(older.resolve(ProfileStore.SELECTION), "format=1\nactive=turtle\n".getBytes(StandardCharsets.US_ASCII));
        expectFailure(() -> new ProfileStore(older).active(), "Unknown server profile");
        check(!Files.exists(older.resolve(ProfileRegistry.FILE)), "an unknown older selection adopts nothing");
        Path linkRoot = temporary();
        Files.createDirectories(linkRoot.resolve("elsewhere"));
        Files.createSymbolicLink(linkRoot.resolve("game"), linkRoot.resolve("elsewhere"));
        expectFailure(() -> new ProfileStore(linkRoot).activate("p2", IDLE), "symbolic link");
        check(Files.isSymbolicLink(linkRoot.resolve("game")), "linked component left alone");
        expectFailure(() -> new ProfileStore(root).activate("p4", IDLE), "There is no profile in slot p4");
    }

    /** The two-profile launcher's storage: Esteria active, stock parked by template id. */
    private static void adoptsTwoProfileStorage() throws Exception {
        Path root = temporary();
        write(root, ProfileStore.SELECTION, "format=1\nactive=esteria-custom\n");
        write(root, "game/e", "esteria game");
        write(root, "profiles/stock-3.3.5a/db/z", "stock db");
        write(root, "profiles/stock-3.3.5a/state/y", "stock state");
        ProfileStore crashing = new ProfileStore(root, (phase, component) -> {
            if (phase.equals("adopting")) throw new IOException("simulated power loss while adopting");
        });
        expectFailure(crashing::activeProfile, "simulated power loss while adopting");
        check(read(root, ProfileStore.SELECTION).startsWith("format=1"), "the selection is rewritten last");
        check(read(root, "profiles/p1/db/z").equals("stock db"), "the rename itself happened");
        ProfileStore store = new ProfileStore(root);
        ProfileRegistry.Profile active = store.activeProfile();
        check(active.slot.equals("p2") && active.template() == ServerProfile.ESTERIA, "Esteria is p2 and stays active");
        check(read(root, ProfileStore.SELECTION).equals("format=2\nactive=p2\n"), "selection format 2");
        check(!Files.exists(root.resolve("profiles/stock-3.3.5a")), "older parking renamed");
        check(read(root, "game/e").equals("esteria game"), "live state untouched");
        store.activate("p1", IDLE);
        check(read(root, "db/z").equals("stock db") && read(root, "profiles/p2/game/e").equals("esteria game"), "adopted stock restores");
    }

    /** An interrupted switch of the two-profile launcher is finished in its own terms, then adopted. */
    private static void adoptsAnInterruptedTwoProfileSwitch() throws Exception {
        Path root = temporary();
        write(root, ProfileStore.SELECTION, "format=1\nactive=stock-3.3.5a\n");
        write(root, ProfileStore.JOURNAL, "format=1\nfrom=stock-3.3.5a\nto=esteria-custom\nphase=parking\n");
        write(root, "game/x", "stock game");
        write(root, "profiles/stock-3.3.5a/state/y", "stock state");
        write(root, "profiles/esteria-custom/db/e", "esteria db");
        ProfileStore store = new ProfileStore(root);
        check(store.activeProfile().slot.equals("p2"), "the older switch to Esteria finished as p2");
        check(read(root, "db/e").equals("esteria db"), "Esteria restored");
        check(read(root, "profiles/p1/game/x").equals("stock game") && read(root, "profiles/p1/state/y").equals("stock state"),
            "stock parked under p1");
        check(!Files.exists(root.resolve(ProfileStore.JOURNAL)) && !Files.exists(root.resolve("profiles/esteria-custom")),
            "journal and older parking gone");
    }

    private static void adoptionConflictKeepsBoth() throws Exception {
        Path root = temporary();
        write(root, ProfileStore.SELECTION, "format=1\nactive=stock-3.3.5a\n");
        write(root, "profiles/esteria-custom/db/e", "older esteria");
        write(root, "profiles/p2/db/e", "something else");
        expectFailure(() -> new ProfileStore(root).activeProfile(), "nothing was adopted");
        check(read(root, "profiles/esteria-custom/db/e").equals("older esteria") && read(root, "profiles/p2/db/e").equals("something else"),
            "both kept for review");
        check(read(root, ProfileStore.SELECTION).startsWith("format=1"), "selection unchanged");
    }

    private static void namedProfilesFollowTheirRules() throws Exception {
        Path root = temporary();
        ProfileStore store = new ProfileStore(root);
        write(root, "game/x", "stock one");
        ProfileRegistry.Profile second = store.create("Second stock", ServerProfile.STOCK.id, ProfileRegistry.STOCK_CLIENT);
        check(second.slot.equals("p3") && second.template() == ServerProfile.STOCK, "the first free slot");
        expectFailure(() -> store.create("second STOCK", ServerProfile.STOCK.id, ProfileRegistry.STOCK_CLIENT), "no other profile uses");
        expectFailure(() -> store.create("Mixed", ServerProfile.STOCK.id, ProfileRegistry.ESTERIA_CLIENT), "client the Stock 3.3.5a template supports");
        expectFailure(() -> store.create("Two\nlines", ServerProfile.STOCK.id, ProfileRegistry.STOCK_CLIENT), "single-line");
        expectFailure(() -> store.create("", ServerProfile.STOCK.id, ProfileRegistry.STOCK_CLIENT), "1 to 40 characters");
        expectFailure(() -> store.create("x".repeat(41), ServerProfile.STOCK.id, ProfileRegistry.STOCK_CLIENT), "1 to 40 characters");
        expectFailure(() -> store.create("Turtle", "turtle-wow", ProfileRegistry.STOCK_CLIENT), "template this app offers");
        store.activate("p3", IDLE);
        check(!Files.exists(root.resolve("game")) && read(root, "profiles/p1/game/x").equals("stock one"), "a new profile starts empty");
        write(root, "game/y", "stock two");
        store.activate("p1", IDLE);
        check(read(root, "game/x").equals("stock one") && read(root, "profiles/p3/game/y").equals("stock two"), "two stock profiles apart");
        check(store.rename("p3", "Stock again").name.equals("Stock again"), "rename");
        // Logs and support bundles say the slot; a word that only begins like the name, and a name that is a server's label, stay.
        List<ProfileRegistry.Profile> all = store.list();
        String said = ProfileRegistry.withoutNames("Stock again now runs the build; Stock againX, Stock 3.3.5a.", all);
        check(said.equals("[p3] now runs the build; Stock againX, Stock 3.3.5a.") && ProfileRegistry.withoutNames(null, all) == null, said);
        expectFailure(() -> store.rename("p3", "Esteria custom"), "no other profile uses");
        // Files without a registration are never adopted: p4 is skipped, p5 is used.
        write(root, "profiles/p4/game/stray", "unregistered");
        ProfileRegistry.Profile fifth = store.create("Fifth", ServerProfile.ESTERIA.id, ProfileRegistry.ESTERIA_CLIENT);
        check(fifth.slot.equals("p5"), "a slot with stray files is skipped: " + fifth.slot);
        expectFailure(() -> store.create("Sixth", ServerProfile.STOCK.id, ProfileRegistry.STOCK_CLIENT), "hold files that belong to no profile");
        Files.delete(root.resolve("profiles/p4/game/stray")); Files.delete(root.resolve("profiles/p4/game")); Files.delete(root.resolve("profiles/p4"));
        check(store.create("Fourth", ServerProfile.STOCK.id, ProfileRegistry.STOCK_CLIENT).slot.equals("p4"), "p4 once empty");
        expectFailure(() -> store.create("Sixth", ServerProfile.STOCK.id, ProfileRegistry.STOCK_CLIENT), "All 5 profiles are in use");
        // Removing: only an inactive profile without files.
        expectFailure(() -> store.remove("p1", IDLE), "active profile");
        expectFailure(() -> store.remove("p3", IDLE), "keeps files");
        store.remove("p5", IDLE);
        check(!store.registry().registered("p5") && store.registry().list().size() == 4, "an empty profile is removed");
        expectFailure(() -> store.remove("p4", () -> { throw new IOException("game is running"); }), "game is running");
        check(store.create("Again", ServerProfile.ESTERIA.id, ProfileRegistry.ESTERIA_CLIENT).slot.equals("p5"), "its slot is free again");
        // The registry survives a reload byte for byte in meaning, names with any script included.
        store.rename("p4", "Мир №4 · 世界");
        check(new ProfileStore(root).registry().get("p4").name.equals("Мир №4 · 世界"), "UTF-8 names survive a reload");
        write(root, ProfileRegistry.FILE, read(root, ProfileRegistry.FILE) + "p2.colour=red\n");
        expectFailure(() -> new ProfileStore(root).registry().list(), "Unknown profile property");
    }

    private static void templatesReadBackWhatTheyWrite() throws Exception {
        Path root = temporary();
        ProfileStore store = new ProfileStore(root);
        ProfileRegistry.Profile esteria = store.list().get(1);
        String json = ProfileRegistry.templateJson(esteria);
        check(json.equals("{\n  \"version\": 1,\n  \"name\": \"Esteria custom\",\n  \"family\": \"esteria-custom\",\n"
            + "  \"client\": \"esteria\"\n}\n"), "the Trasc world template shape: " + json);
        ProfileRegistry.Template template = ProfileRegistry.readTemplate(stream(json));
        check(template.name.equals("Esteria custom") && template.family.equals("esteria-custom") && template.client.equals("esteria"),
            "read back");
        expectFailure(() -> ProfileRegistry.readTemplate(stream("{\"version\": 2, \"name\": \"A\", \"family\": \"stock-3.3.5a\", "
            + "\"client\": \"stock-3.3.5a\"}")), "version 1");
        expectFailure(() -> ProfileRegistry.readTemplate(stream("{\"version\": 1, \"name\": \"A\", \"family\": \"stock-3.3.5a\", "
            + "\"client\": \"stock-3.3.5a\", \"password\": \"x\"}")), "Unknown field");
        expectFailure(() -> ProfileRegistry.readTemplate(stream("{\"version\": 1, \"name\": \"A\", \"family\": \"stock-3.3.5a\", "
            + "\"client\": \"stock-3.3.5a\", \"repo\": \"https://github.com/someone/fork\", \"ref\": \"main\"}")), "pinned source revision");
        expectFailure(() -> ProfileRegistry.readTemplate(stream("[1]")), "JSON profile template");
        expectFailure(() -> ProfileRegistry.readTemplate(new ByteArrayInputStream(new byte[]{'{', (byte) 0xff, '}'})), "UTF-8");
        expectFailure(() -> ProfileRegistry.readTemplate(stream("{\"version\": 1, \"name\": \"" + "a".repeat(17000) + "\"}")), "16 KiB");
    }

    /** A client linked to the Stock profile is given to the Esteria profile, then that profile is switched to. */
    private static void aClientLinkedToTheWrongProfileMovesOver() throws Exception {
        Path root = temporary();
        ProfileStore store = new ProfileStore(root);
        write(root, "game/generations/a/link.properties", "the Esteria client");
        write(root, "state/world-preparation-last.properties", "result=failed");
        store.moveToProfile("game", "p2", IDLE);
        check(!Files.exists(root.resolve("game")) && read(root, "profiles/p2/game/generations/a/link.properties").equals("the Esteria client"),
            "the client went to p2's parking by rename");
        check(read(root, "state/world-preparation-last.properties").equals("result=failed"), "nothing else moved");
        store.activate("p2", IDLE);
        check(read(root, "game/generations/a/link.properties").equals("the Esteria client") && store.active() == ServerProfile.ESTERIA,
            "switching to p2 brings the client to the usual paths");
        check(read(root, "profiles/p1/state/world-preparation-last.properties").equals("result=failed"), "p1 kept its own state");
        write(root, "profiles/p1/game/x", "p1 has a client again");
        expectFailure(() -> store.moveToProfile("game", "p1", IDLE), "already has its own game");
        check(read(root, "game/generations/a/link.properties").equals("the Esteria client"), "a refused move moves nothing");
        expectFailure(() -> store.moveToProfile("game", "p2", IDLE), "another profile than the active one");
        expectFailure(() -> store.moveToProfile("wine", "p1", IDLE), "Unknown profile component");
        expectFailure(() -> store.moveToProfile("game", "p3", IDLE), "There is no profile in slot p3");
        expectFailure(() -> store.moveToProfile("game", "p1", () -> { throw new IOException("game is running"); }), "game is running");
    }

    /**
     * A profile that was active once without a client parks the empty client store a reader created
     * (folders only). That is no client: a client can still be given to it. Anything with a file is.
     */
    private static void anEmptyParkedClientStoreGivesWay() throws Exception {
        Path root = temporary();
        ProfileStore store = new ProfileStore(root);
        store.activate("p2", IDLE);
        Files.createDirectories(root.resolve("game/generations"));
        write(root, "state/logs/launcher.log", "p2 was looked at");
        store.activate("p1", IDLE);
        check(Files.isDirectory(root.resolve("profiles/p2/game/generations")), "p2 parked its empty client store");
        check(!store.parkedHasFiles("p2", "game"), "folders alone are no client");
        check(store.parkedHasFiles("p2", "state") && !store.parkedHasFiles("p1", "game"), "a log is a file; the active profile parks nothing");
        String generation = "a".repeat(64);
        write(root, "game/current", generation);
        write(root, "game/generations/" + generation + "/link.properties", "the Esteria client");
        store.moveToProfile("game", "p2", IDLE);
        check(!Files.exists(root.resolve("game")) && read(root, "profiles/p2/game/current").equals(generation)
            && read(root, "profiles/p2/game/generations/" + generation + "/link.properties").equals("the Esteria client"),
            "the client took the empty store's place, by rename");
        check(store.parkedHasFiles("p2", "game"), "p2 has a client now");
        write(root, "game/generations/b/x", "another client");
        expectFailure(() -> store.moveToProfile("game", "p2", IDLE), "already has its own game");
        check(read(root, "game/generations/b/x").equals("another client") && read(root, "profiles/p2/game/current").equals(generation),
            "a refused move moves nothing");
        store.activate("p2", IDLE);
        check(read(root, "game/current").equals(generation) && read(root, "state/logs/launcher.log").equals("p2 was looked at")
            && read(root, "profiles/p1/game/generations/b/x").equals("another client"), "switching brings each profile's own back");
        // A link is not an empty folder.
        Files.createDirectories(root.resolve("profiles/p1/server-data-work"));
        Files.createSymbolicLink(root.resolve("profiles/p1/server-data-work/elsewhere"), root);
        check(store.parkedHasFiles("p1", "server-data-work"), "a link counts as a file");
        expectFailure(() -> store.parkedHasFiles("p1", "wine"), "Unknown profile component");
    }

    private static ByteArrayInputStream stream(String text) { return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)); }

    interface Action { void run() throws Exception; }

    private static void expectFailure(Action action, String text) throws Exception {
        try { action.run(); }
        catch (IOException expected) {
            check(expected.getMessage() != null && expected.getMessage().contains(text), "expected '" + text + "', got " + expected.getMessage());
            return;
        }
        throw new AssertionError("expected failure: " + text);
    }

    static Path temporary() throws IOException {
        return Files.createTempDirectory("profile-store").toRealPath();
    }

    private static void write(Path root, String name, String text) throws IOException {
        Path path = root.resolve(name);
        Files.createDirectories(path.getParent());
        Files.write(path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path root, String name) throws IOException {
        return new String(Files.readAllBytes(root.resolve(name)), StandardCharsets.UTF_8);
    }

    /** Every file's text, without the selection and the registry (bookkeeping, not profile state). */
    private static Map<String, String> tree(Path root) throws IOException {
        Map<String, String> files = new TreeMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                String name = root.relativize(file).toString();
                if (!name.equals(ProfileStore.SELECTION) && !name.equals(ProfileRegistry.FILE))
                    files.put(name, new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
