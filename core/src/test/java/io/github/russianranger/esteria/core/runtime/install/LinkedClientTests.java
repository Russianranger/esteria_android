package io.github.russianranger.esteria.core.runtime.install;

import io.github.russianranger.esteria.core.importer.GameDataImporter;
import io.github.russianranger.esteria.core.importer.GameDataVerifier;
import io.github.russianranger.esteria.core.importer.ImportedClientView;
import io.github.russianranger.esteria.core.importer.LinkedClient;
import io.github.russianranger.esteria.core.importer.StockClientCompatibility;
import io.github.russianranger.esteria.core.importer.StockClientSelection;
import io.github.russianranger.esteria.core.runtime.process.OwnedProcess;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import io.github.russianranger.esteria.core.runtime.process.ShaderRunPlan;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Host checks for client folders linked in place (for example on an SD card): the
 * link never writes to the folder or copies its bytes, a stock selection becomes a
 * filtered view rather than a second copy, availability checks catch removed or changed
 * folders, PRoot binds and the launch view expose only selected files, and ordinary
 * imports are unchanged. Synthetic headers only; this is not device or gameplay evidence.
 */
public final class LinkedClientTests {
    public static void main(String[] args) throws Exception {
        linksInPlaceWithoutCopying();
        sharedFolderAndRelinks();
        selectionIsAViewNotACopy();
        availabilityChecks();
        prootBindsOnlySelectedFiles();
        launchBindsStayFewForAnyLayout();
        launchViewListsOnlySelectedFiles();
        shaderPlanBindsLinkedFiles();
        archiveHelpersIgnoreChangesOutsideData();
        importsAndOverlaysUnchanged();
        unusedCopiesAreReclaimable();
        overlayAncestorsAndSharedFilesAreKept();
        largeCustomClientsLinkWithoutSizeRules();
        layoutsBeyondTheBindLimitUseWholeFolders();
        unusableServerDataIsLeftOut();
        customExecutablesAndArchivesLink();
        largeLooseDataLinksWholeFolders();
        looseAddOnsLinkWholeForEsteria();
        bundledAddOnsJoinTheEsteriaView();
        System.out.println("Linked client host tests passed: in-place link without copy, shared-folder settings, re-link reuse, filtered stock view, "
            + "availability, PRoot binds, short game launch binds, launch view, helper mounts, unchanged imports, unused-copy removal, "
            + "large clients without size rules, whole-folder fallback, unusable server data left out, custom executables and archives, "
            + "a launch view of a large loose Data tree with whole-folder links, loose AddOns for the Esteria view and its bundled AddOns, "
            + "archive helpers that bind only Data, Fonts and catalogs; "
            + "synthetic headers only, no device storage or gameplay");
    }

    /**
     * The Esteria profile carries ConsolePort and its controller setup as AddOns of the app's own, bound
     * read-only at /esteria-addons and linked whole into the view's Interface/AddOns beside the folder's
     * own. A folder that has its own ConsolePort keeps it: none of the bundled ConsolePort modules is
     * mixed in, while the setup AddOn, a family of its own, is still linked. The stock view never
     * links them.
     */
    private static void bundledAddOnsJoinTheEsteriaView() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/Esteria");
        client(clientRoot);
        write(clientRoot.resolve("Interface/AddOns/EsteriaShell/EsteriaShell.toc"), "## Interface: 30300\n".getBytes(StandardCharsets.UTF_8));
        Path bundle = dir(temp.resolve("runtimes/esteria-controller-addons/rootfs"));
        for (String name : Arrays.asList("ConsolePort", "ConsolePortBar", "_EsteriaControllerSetup"))
            write(bundle.resolve(name).resolve(name + ".toc"), "## Interface: 30300\n".getBytes(StandardCharsets.UTF_8));
        ClientLaunchView.BundledAddOns bundled = new ClientLaunchView.BundledAddOns(bundle,
            Arrays.asList("ConsolePort", "ConsolePortBar", "_EsteriaControllerSetup"), "ConsolePortLK 1.5.0-rc2");
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        Path data = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        Path provider = temp.resolve("provider"), work = dir(temp.resolve("client-work"));
        RuntimePackagePlan client = clientProvider(provider, "client-a");
        String generation = data.getParent().getFileName().toString();
        ClientLaunchView.Plan plain = ClientLaunchView.Plan.withLooseAddOns(provider, client, data, generation);
        ClientLaunchView.Plan esteria = ClientLaunchView.Plan.withLooseAddOns(provider, client, data, generation, bundled);
        check(plain.bundledAddOns == null && !plain.consolePort && esteria.bundledAddOns.equals(bundle) && esteria.consolePort
            && esteria.bundledFolders.equals(Arrays.asList("ConsolePort", "ConsolePortBar", "_EsteriaControllerSetup"))
            && !esteria.generation.equals(plain.generation), "the Esteria view links every bundled AddOn");
        check(esteria.layoutSummary.endsWith("; 2 AddOn folders linked whole; bundled ConsolePortLK 1.5.0-rc2 linked (3 folders)"),
            "the layout summary names the bundled AddOns: " + esteria.layoutSummary);
        new ClientLaunchView(work).prepare(esteria, RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED);
        Path view = work.resolve("launch").resolve(esteria.generation);
        check(Files.readSymbolicLink(view.resolve("Interface/AddOns/ConsolePort")).toString().equals("/esteria-addons/ConsolePort")
            && Files.readSymbolicLink(view.resolve("Interface/AddOns/_EsteriaControllerSetup")).toString().equals("/esteria-addons/_EsteriaControllerSetup")
            && Files.readSymbolicLink(view.resolve("Interface/AddOns/EsteriaShell")).toString().equals("/esteria-data/Interface/AddOns/EsteriaShell"),
            "bundled AddOns link to their mount, the folder's own to the folder");
        try (java.util.stream.Stream<Path> entries = Files.list(view.resolve("Interface/AddOns"))) {
            check(entries.count() == 5, "the folder's two AddOns and the three bundled ones");
        }
        check(new ClientLaunchView(work).prepare(ClientLaunchView.Plan.withLooseAddOns(provider, client, data, generation, bundled),
            RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED).alreadyPrepared, "the next start reuses the view with its bundled AddOns");
        check(new ProotLaunch.Mount(bundle, ClientLaunchView.BundledAddOns.GUEST).destination.equals("/esteria-addons"), "the game may bind the bundled AddOns");

        // The folder's own ConsolePort wins over every bundled ConsolePort module; the setup AddOn still joins.
        write(clientRoot.resolve("Interface/AddOns/consoleport/consoleport.toc"), "## Interface: 30300\n".getBytes(StandardCharsets.UTF_8));
        Path relinked = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        String regeneration = relinked.getParent().getFileName().toString();
        ClientLaunchView.Plan own = ClientLaunchView.Plan.withLooseAddOns(provider, client, relinked, regeneration, bundled);
        check(own.consolePort && own.bundledFolders.equals(Arrays.asList("_EsteriaControllerSetup")) && own.bundledAddOns.equals(bundle),
            "the folder's own ConsolePort keeps the bundled modules out: " + own.bundledFolders);
        check(own.layoutSummary.endsWith("; bundled ConsolePortLK 1.5.0-rc2 linked (1 folder), the rest left out for the folder's own"),
            "the layout summary says the folder's own won: " + own.layoutSummary);
        new ClientLaunchView(work).prepare(own, RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED);
        Path ownView = work.resolve("launch").resolve(own.generation);
        check(Files.readSymbolicLink(ownView.resolve("Interface/AddOns/consoleport")).toString().equals("/esteria-data/Interface/AddOns/consoleport")
            && !Files.exists(ownView.resolve("Interface/AddOns/ConsolePortBar"), LinkOption.NOFOLLOW_LINKS), "no bundled ConsolePort module beside the folder's own");

        // Bundled names are checked: each must be a plain folder holding its own TOC.
        for (List<String> invalid : Arrays.asList(Arrays.asList("Blizzard_Override"), Arrays.asList("ConsolePort", "consoleport"),
                Arrays.asList("../escape"), Arrays.asList("NoToc"))) {
            try {
                Files.createDirectories(bundle.resolve("NoToc"));
                new ClientLaunchView.BundledAddOns(bundle, invalid, "invalid");
                throw new AssertionError("invalid bundled AddOn set accepted: " + invalid);
            } catch (IOException expected) { }
        }
        try {
            ClientLaunchView.Plan.stock(provider, client, data, generation);
            new ClientLaunchView.BundledAddOns(bundle, Arrays.asList("ConsolePort"), "x");
        } catch (IOException unexpected) { throw new AssertionError("a valid bundled set was refused", unexpected); }
    }

    /**
     * Esteria's own UI includes AddOns kept loose in the client folder (Interface/AddOns), which the
     * client lists from disk as it does on Windows. The Esteria view links each AddOn folder whole
     * into an Interface/AddOns folder of its own. Blizzard AddOn folders stay out (the client moves
     * loose ones aside at every start, which through a link would change the linked folder), and so
     * does the rest of Interface. The stock view keeps loose AddOns out entirely.
     */
    private static void looseAddOnsLinkWholeForEsteria() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/Esteria");
        client(clientRoot);
        write(clientRoot.resolve("Interface/AddOns/EsteriaShell/EsteriaShell.toc"), "## Interface: 30300\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Interface/AddOns/EsteriaShell/Frames/Shell.lua"), "-- shell\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Interface/AddOns/Blizzard_AuctionUI/Blizzard_AuctionUI.toc"), "## Interface: 30300\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Interface/AddOns/.hidden/notes.txt"), new byte[]{1});
        write(clientRoot.resolve("Interface/AddOns/readme.txt"), new byte[]{2});
        write(clientRoot.resolve("Interface/GlueXML/GlueXML.toc"), new byte[]{3});
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        Path data = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        LinkedClient linked = LinkedClient.forData(data);
        check(linked.addOnFolders().equals(new TreeSet<>(Arrays.asList("Interface/AddOns/EsteriaShell", "Interface/AddOns/MyAddon")))
            && LinkedClient.addOnEntry("Interface/AddOns/Blizzard_AuctionUI/Blizzard_AuctionUI.toc") == null
            && LinkedClient.addOnEntry("Interface/AddOns/readme.txt") == null && LinkedClient.addOnEntry("Interface/GlueXML/GlueXML.toc") == null,
            "AddOn folders are every folder in Interface/AddOns but Blizzard's and hidden ones: " + linked.addOnFolders());
        check(linked.topLevelSummary().startsWith("Data (11 files), Interface (7 files)") && linked.topLevelSummary().endsWith("Wow.exe"),
            "the top-level summary counts files per folder: " + linked.topLevelSummary());

        Path provider = temp.resolve("provider"), work = dir(temp.resolve("client-work"));
        RuntimePackagePlan client = clientProvider(provider, "client-a");
        String generation = data.getParent().getFileName().toString();
        ClientLaunchView.Plan esteria = ClientLaunchView.Plan.withLooseAddOns(provider, client, data, generation);
        ClientLaunchView.Plan stock = ClientLaunchView.Plan.stock(provider, client, data, generation);
        check(esteria.looseAddOns && !stock.looseAddOns && !esteria.generation.equals(stock.generation), "only the Esteria view links AddOns");
        check(esteria.layoutSummary.endsWith("; 2 AddOn folders linked whole") && !stock.layoutSummary.contains("AddOn"), "the layout summary counts AddOns: " + esteria.layoutSummary);
        new ClientLaunchView(work).prepare(esteria, RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED);
        Path view = work.resolve("launch").resolve(esteria.generation);
        check(Files.isDirectory(view.resolve("Interface/AddOns"), LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(view.resolve("Interface"))
            && !Files.isSymbolicLink(view.resolve("Interface/AddOns")), "Interface and AddOns are the view's own folders");
        check(Files.readSymbolicLink(view.resolve("Interface/AddOns/EsteriaShell")).toString().equals("/esteria-data/Interface/AddOns/EsteriaShell")
            && Files.readSymbolicLink(view.resolve("Interface/AddOns/MyAddon")).toString().equals("/esteria-data/Interface/AddOns/MyAddon"),
            "each AddOn folder is linked whole");
        try (java.util.stream.Stream<Path> entries = Files.list(view.resolve("Interface/AddOns"))) {
            check(entries.count() == 2, "no Blizzard, hidden or loose file entries among the AddOns");
        }
        try (java.util.stream.Stream<Path> entries = Files.list(view.resolve("Interface"))) {
            check(entries.count() == 1, "nothing else from Interface (GlueXML) enters the view");
        }
        new ClientLaunchView(work).prepare(stock, RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED);
        check(!Files.exists(work.resolve("launch").resolve(stock.generation).resolve("Interface"), LinkOption.NOFOLLOW_LINKS), "the stock view keeps loose AddOns out");
        check(new ClientLaunchView(work).prepare(ClientLaunchView.Plan.withLooseAddOns(provider, client, data, generation), RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED).alreadyPrepared,
            "the next Esteria start reuses its view");

        List<ProotLaunch.Mount> plain = ProotLaunch.linkedLaunchMounts(data, "/esteria-data"),
            withAddOns = ProotLaunch.linkedLaunchMounts(data, "/esteria-data", true);
        check(plain.size() == 1 && withAddOns.size() == 2 && withAddOns.get(1).destination.equals("/esteria-data/Interface")
            && withAddOns.get(1).source.equals(clientRoot.toRealPath().resolve("Interface")), "the Esteria game also binds the folder's Interface");
        // An AddOn removed after linking only shows as missing in the client's AddOn list.
        Path removed = clientRoot.resolve("Interface/AddOns/MyAddon"), parked = clientRoot.resolve("MyAddon-parked");
        Files.move(removed, parked);
        linked.verifyLaunchAvailable(null);
        check(ProotLaunch.linkedLaunchMounts(data, "/esteria-data", true).size() == 2, "a removed AddOn does not block the launch");
        Files.move(parked, removed);
    }

    /**
     * Owner Thor report on v37 (bundle 617635ee): the Esteria client's launch view stopped at "Imported
     * data inventory exceeds launch-view bound". Its Data folder holds tens of thousands of loose files
     * (Retail assets and caches), and the view walked the SD card to link every file on its own. A
     * linked folder's view now comes from the checked selection: Data's own files, its locale folders'
     * files and Fonts are linked one by one, deeper folders whole, and the launch check no longer
     * walks the loose folders.
     */
    private static void largeLooseDataLinksWholeFolders() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/Esteria");
        client(clientRoot);
        // More loose files than the old 8,192-entry bound, and a path longer and deeper than the
        // Windows path bound the per-file view enforced.
        for (int i = 0; i < 8300; i++) write(clientRoot.resolve(String.format(java.util.Locale.ROOT, "Data/Retail/Cache/%02x/%04d.bin", i % 64, i)), new byte[]{(byte) i});
        String deep = "Data/Retail/Cache/decoded/2/tables/" + "a".repeat(120) + "/" + "b".repeat(120) + "/name.bin";
        write(clientRoot.resolve(deep), new byte[]{1});
        write(clientRoot.resolve("Data/enUS/Interface/Glue/Background.blp"), new byte[]{2});
        write(clientRoot.resolve("Data/patch-Z.MPQ/DBFilesClient/Spell.dbc"), new byte[]{3});
        write(clientRoot.resolve("Fonts/FRIZQT__.TTF"), new byte[]{4});
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        Path data = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        LinkedClient linked = LinkedClient.forData(data);
        check("Data/common.MPQ".equals(LinkedClient.launchEntry("Data/common.MPQ"))
            && "Data/enUS/locale-enUS.MPQ".equals(LinkedClient.launchEntry("Data/enUS/locale-enUS.MPQ"))
            && "Data/Retail".equals(LinkedClient.launchEntry(deep))
            && "Data/enUS/Interface".equals(LinkedClient.launchEntry("Data/enUS/Interface/Glue/Background.blp"))
            && "Data/patch-Z.MPQ".equals(LinkedClient.launchEntry("Data/patch-Z.MPQ/DBFilesClient/Spell.dbc"))
            && "Fonts/FRIZQT__.TTF".equals(LinkedClient.launchEntry("Fonts/FRIZQT__.TTF"))
            && LinkedClient.launchEntry("Interface/AddOns/MyAddon/config.txt") == null && LinkedClient.launchEntry("Wow.exe") == null,
            "the launch layout separates Data's own files, locale folders and fonts from deeper folders");

        Path provider = temp.resolve("provider"), work = dir(temp.resolve("client-work"));
        RuntimePackagePlan client = clientProvider(provider, "client-a");
        String generation = data.getParent().getFileName().toString();
        ClientLaunchView.Plan plan = ClientLaunchView.Plan.stock(provider, client, data, generation);
        new ClientLaunchView(work).prepare(plan, RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED);
        Path view = work.resolve("launch").resolve(plan.generation);
        check(Files.readSymbolicLink(view.resolve("Data/Retail")).toString().equals("/esteria-data/Data/Retail"), "a loose folder is linked whole");
        check(Files.readSymbolicLink(view.resolve("Data/patch-Z.MPQ")).toString().equals("/esteria-data/Data/patch-Z.MPQ"), "a folder archive is linked whole");
        check(Files.readSymbolicLink(view.resolve("Data/enUS/Interface")).toString().equals("/esteria-data/Data/enUS/Interface"), "a locale folder's own folders are linked whole");
        check(Files.readSymbolicLink(view.resolve("Data/common.MPQ")).toString().equals("/esteria-data/Data/common.MPQ")
            && Files.readSymbolicLink(view.resolve("Data/enUS/locale-enUS.MPQ")).toString().equals("/esteria-data/Data/enUS/locale-enUS.MPQ")
            && Files.readSymbolicLink(view.resolve("Fonts/FRIZQT__.TTF")).toString().equals("/esteria-data/Fonts/FRIZQT__.TTF"), "Data's own files, locale archives and fonts are linked one by one");
        check(Files.isDirectory(view.resolve("Data/enUS"), LinkOption.NOFOLLOW_LINKS)
            && new String(Files.readAllBytes(view.resolve("Data/enUS/realmlist.wtf")), StandardCharsets.UTF_8).contains("127.0.0.1:3724"),
            "the locale folder stays the view's own, with its local realm list");
        final int[] entries = {0};
        Files.walkFileTree(view, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) { entries[0]++; return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) { entries[0]++; return FileVisitResult.CONTINUE; }
        });
        check(entries[0] < 64, "the view holds a few dozen entries for 8,300 loose files: " + entries[0]);
        check(plan.layoutSummary != null && plan.layoutSummary.contains("Data/Retail (8301 files)") && plan.layoutSummary.contains("3 folders linked whole")
            && plan.layoutSummary.startsWith("12 files linked one by one"), "the layout summary names the folders linked whole: " + plan.layoutSummary);
        check(new ClientLaunchView(work).prepare(ClientLaunchView.Plan.stock(provider, client, data, generation), RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED).alreadyPrepared,
            "the next start reuses the view");
        check(ProotLaunch.linkedLaunchMounts(data, "/esteria-data").size() == 2, "the game binds Data and Fonts whole");

        // The launch check reads what the view links one by one and the folder archives; a loose
        // folder linked whole only has to be there, and the full check still sees every file.
        Path cached = clientRoot.resolve("Data/Retail/Cache/05/0005.bin");
        FileTime cachedTime = Files.getLastModifiedTime(cached);
        Files.setLastModifiedTime(cached, FileTime.fromMillis(cachedTime.toMillis() + 5000));
        write(clientRoot.resolve("Data/Retail/Cache/new.bin"), new byte[]{5});
        linked.verifyLaunchAvailable(null);
        unavailable(() -> linked.verifyAvailable(null), "was modified");
        Files.setLastModifiedTime(cached, cachedTime);
        Files.delete(clientRoot.resolve("Data/Retail/Cache/new.bin"));
        Path spell = clientRoot.resolve("Data/patch-Z.MPQ/DBFilesClient/Spell.dbc");
        FileTime spellTime = Files.getLastModifiedTime(spell);
        Files.setLastModifiedTime(spell, FileTime.fromMillis(spellTime.toMillis() + 5000));
        unavailable(() -> linked.verifyLaunchAvailable(null), "Data/patch-Z.MPQ/DBFilesClient/Spell.dbc was modified");
        Files.setLastModifiedTime(spell, spellTime);
        write(clientRoot.resolve("Data/patch-Z.MPQ/DBFilesClient/Item.dbc"), new byte[]{6});
        unavailable(() -> linked.verifyLaunchAvailable(null), "new or unexpected files appeared in Data/patch-Z.MPQ");
        Files.delete(clientRoot.resolve("Data/patch-Z.MPQ/DBFilesClient/Item.dbc"));
        write(clientRoot.resolve("Data/patch-4.MPQ"), mpq());
        unavailable(() -> linked.verifyLaunchAvailable(null), "new or unexpected files appeared in Data");
        Files.delete(clientRoot.resolve("Data/patch-4.MPQ"));
        write(clientRoot.resolve("Data/deDE/locale-deDE.MPQ"), mpq());
        unavailable(() -> linked.verifyLaunchAvailable(null), "new or unexpected files appeared in Data");
        Files.delete(clientRoot.resolve("Data/deDE/locale-deDE.MPQ"));
        Files.delete(clientRoot.resolve("Data/deDE"));
        // Another emulator's realm list and a new loose folder are not read by a launch or a helper.
        write(clientRoot.resolve("Data/enUS/realmlist.wtf"), "set realmlist logon.example.org\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Data/Notes/readme.txt"), new byte[]{7});
        linked.verifyLaunchAvailable(null);
        Files.delete(clientRoot.resolve("Data/enUS/realmlist.wtf"));
        Files.delete(clientRoot.resolve("Data/Notes/readme.txt"));
        Files.delete(clientRoot.resolve("Data/Notes"));
        Path retail = clientRoot.resolve("Data/Retail"), parked = clientRoot.resolve("Retail-parked");
        Files.move(retail, parked);
        unavailable(() -> linked.verifyLaunchAvailable(null), "Data/Retail is missing");
        write(retail, new byte[]{8});
        unavailable(() -> linked.verifyLaunchAvailable(null), "Data/Retail is no longer a folder");
        Files.delete(retail);
        Files.move(parked, retail);
        linked.verifyLaunchAvailable(null);
        linked.verifyAvailable(null);
    }

    /**
     * Owner Thor report at cdd957a: a 104 GiB custom client (52,446 files, 16,864 folders) was refused at
     * inventory by the fixed 16 MiB metadata estimate. Defaults now carry no size, count or estimate cap,
     * and empty folders no longer split a folder into one bind per file.
     */
    private static void largeCustomClientsLinkWithoutSizeRules() throws Exception {
        GameDataImporter.Limits defaults = GameDataImporter.Limits.defaults();
        check(defaults.maxFiles == Integer.MAX_VALUE && defaults.maxFileBytes == Long.MAX_VALUE && defaults.maxTotalBytes == Long.MAX_VALUE
            && defaults.maxMetadataBytes == GameDataImporter.MetadataBudget.UNBOUNDED, "default link and import limits carry no size or count cap");
        Path temp = temp(), clientRoot = temp.resolve("card/Esteria");
        client(clientRoot);
        write(clientRoot.resolve("Data/enUS/realmlist.wtf"), "set realmlist 127.0.0.1\n".getBytes(StandardCharsets.UTF_8));
        int files = 0;
        for (int set = 0; set < 60; set++) for (int item = 0; item < 100; item++, files++)
            write(clientRoot.resolve("Data/patch-Z.MPQ/Textures/HighDefinition/Set" + set + "/Folder" + (item % 7) + "/texture_" + item + ".blp"), new byte[]{(byte) item});
        for (int empty = 0; empty < 25; empty++) Files.createDirectories(clientRoot.resolve("Data/patch-Z.MPQ/Textures/Unused" + empty + "/Empty"));
        Files.createDirectories(clientRoot.resolve("SC2/Empty"));
        write(clientRoot.resolve("SC2/readme.txt"), new byte[]{9});
        write(clientRoot.resolve("Esteria/Catalog.bin"), new byte[]{8});
        GameDataImporter.MetadataBudget old = new GameDataImporter.MetadataBudget(GameDataImporter.MetadataBudget.DEFAULT_MAX_BYTES);
        try {
            for (int set = 0; set < 60; set++) for (int item = 0; item < 100; item++)
                old.add("Data/patch-Z.MPQ/Textures/HighDefinition/Set" + set + "/Folder" + (item % 7) + "/texture_" + item + ".blp", "", false);
            throw new AssertionError("fixture must exceed the former fixed metadata estimate");
        } catch (IOException expected) { check(expected.getMessage().contains("memory budget"), "former estimate refusal reproduced"); }
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        GameDataImporter.Result linked = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        LinkedClient record = LinkedClient.forData(linked.gameDirectory);
        check(linked.reusedFiles == files + 13 + 2 && record.fileNames().contains("Esteria/Catalog.bin"), "every client file is linked, any folder kept: " + linked.reusedFiles);
        check(!record.wholeFolders, "this layout fits the exact view");
        Set<String> binds = describe(record.binds());
        check(binds.contains("d:Data/patch-Z.MPQ") && binds.contains("d:SC2") && binds.size() < 32,
            "folders with empty subfolders bind whole: " + binds.size());
        record.verifyAvailable(GameDataImporter.NEVER_CANCELLED);
        Files.createDirectories(clientRoot.resolve("Data/patch-Z.MPQ/Textures/Later/Empty"));
        record.verifyAvailable(GameDataImporter.NEVER_CANCELLED);
    }

    /** More separate items than the bind limit: the link binds folders whole and records that view. */
    private static void layoutsBeyondTheBindLimitUseWholeFolders() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        write(clientRoot.resolve("Data/enUS/realmlist.wtf"), "set realmlist 127.0.0.1\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Data/realmlist.wtf"), "set realmlist 127.0.0.1\n".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < LinkedClient.MAX_BINDS + 40; i++) write(clientRoot.resolve("Data/extra-" + i + ".dat"), new byte[]{(byte) i});
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        Path data = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        LinkedClient record = LinkedClient.forData(data);
        check(record.wholeFolders && describe(record.binds()).equals(new TreeSet<>(List.of("d:Data", "d:Interface", "f:Wow.exe"))),
            "the whole-folder view binds Data whole: " + describe(record.binds()));
        check(!record.fileNames().contains("Data/realmlist.wtf") && !record.visible("Data/enUS/realmlist.wtf"), "client-written files stay out of the journal");
        record.verifyAvailable(GameDataImporter.NEVER_CANCELLED);
        Files.writeString(clientRoot.resolve("Data/enUS/realmlist.wtf"), "set realmlist other.example\n");
        record.verifyAvailable(GameDataImporter.NEVER_CANCELLED);
        write(clientRoot.resolve("Data/unexpected.MPQ"), mpq());
        unavailable(() -> record.verifyAvailable(GameDataImporter.NEVER_CANCELLED), "new or unexpected files appeared in Data");
        Files.delete(clientRoot.resolve("Data/unexpected.MPQ"));
        check(LinkedClient.read(data.getParent()).wholeFolders, "the view survives a reread of its record");
        List<ProotLaunch.Mount> mounts = ProotLaunch.linkedMounts(data, "/esteria-data");
        check(mounts.size() == 3, "whole folders keep the helper binds few");
    }

    /** A server data package made for another setup is server data, not client data: it is left out, not refused. */
    private static void unusableServerDataIsLeftOut() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        write(clientRoot.resolve("EsteriaServerData/manifest.properties"), "format=1\nserverRevision=other\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("EsteriaServerData/data/maps/0000000.map"), new byte[]{1, 2, 3});
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        List<String> notes = new ArrayList<>();
        GameDataImporter.ProgressListener listener = new GameDataImporter.ProgressListener() {
            @Override public void onProgress(String path, long completedBytes, long totalBytes, int completedFiles, int totalFiles) { }
            @Override public void onNote(String phase, String note) { notes.add(phase + ": " + note); }
        };
        Path data = importer.linkFolder(clientRoot, "SD card", listener, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        LinkedClient record = LinkedClient.forData(data);
        check(record.fileNames().stream().noneMatch(name -> name.startsWith("EsteriaServerData/")), "unusable server data is not linked");
        check(ImportedClientView.of(data).serverManifest() == null, "and is not offered to server preparation");
        check(notes.stream().anyMatch(note -> note.contains("EsteriaServerData left out")), "the link log says why: " + notes);
    }

    /**
     * Owner Thor report at v33: the Esteria client's own Wow.exe has no VERSIONINFO resource, and the link
     * stopped at header-check. A custom client brings its own executable (or one under another name) and
     * its own archives; the link needs only the basic tree: Data with the base archives and a locale.
     */
    private static void customExecutablesAndArchivesLink() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/Esteria");
        client(clientRoot);
        write(clientRoot.resolve("Wow.exe"), customExe());
        fails(() -> GameDataVerifier.verifyWowVersion(clientRoot.resolve("Wow.exe")), "the fixture has no version resource, as the Esteria executable");
        for (int i = 0; i < 20; i++) write(clientRoot.resolve("Data/patch-" + (char) ('D' + i) + ".MPQ"), unknownArchive(i));
        write(clientRoot.resolve("Data/enUS/patch-enUS-4.MPQ"), newerMpq());
        List<String> notes = new ArrayList<>();
        GameDataImporter.ProgressListener listener = new GameDataImporter.ProgressListener() {
            @Override public void onProgress(String path, long completedBytes, long totalBytes, int completedFiles, int totalFiles) { }
            @Override public void onNote(String phase, String note) { notes.add(phase + ": " + note); }
        };
        Path data = new GameDataImporter(temp.resolve("store/game")).linkFolder(clientRoot, "SD card", listener, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        LinkedClient record = LinkedClient.forData(data);
        check(record.visible("Wow.exe") && record.visible("Data/patch-D.MPQ") && record.visible("Data/enUS/patch-enUS-4.MPQ"),
            "the custom executable and every archive of the client stay in the view");
        check(notes.stream().filter(note -> note.startsWith("header-check: ") && note.contains("kept as this client's own archive")).count() == 16
            && notes.stream().anyMatch(note -> note.contains("21 archives kept as this client's own in all; 5 more")), "unrecognised archives are noted, few by name: " + notes);
        check(notes.stream().anyMatch(note -> note.contains("Data/enUS/patch-enUS-4.MPQ") && note.contains("Unsupported or invalid MPQ header")), "the note says why: " + notes);
        check(notes.stream().anyMatch(note -> note.startsWith("link-summary: client layout: ") && note.contains("patch-D.MPQ 96 B (kept; header not read")
            && note.contains("21 archives kept")), "the layout summary is logged before the long read: " + notes);

        // No Wow.exe at all, and the client one folder below the selection: Data marks the client root.
        Path games = temp.resolve("card/Games"), custom = games.resolve("Custom");
        client(custom);
        Files.delete(custom.resolve("Wow.exe"));
        write(custom.resolve("Custom.exe"), customExe());
        LinkedClient other = LinkedClient.forData(new GameDataImporter(temp.resolve("store-2/game")).linkFolder(games, "SD card",
            GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory);
        check(other.root.equals(custom.toRealPath()) && other.visible("Custom.exe") && other.visible("Data/common.MPQ"), "a client without Wow.exe links from its Data");

        // A copy of Data inside the client is content of that client, not a second client.
        Path nested = temp.resolve("card/Nested");
        client(nested);
        for (String name : new String[]{"common", "common-2", "expansion", "lichking", "patch", "patch-2", "patch-3"}) write(nested.resolve("Backup/Data/" + name + ".MPQ"), mpq());
        write(nested.resolve("Backup/Data/enUS/locale-enUS.MPQ"), mpq());
        LinkedClient outer = LinkedClient.forData(new GameDataImporter(temp.resolve("store-3/game")).linkFolder(nested, "SD card",
            GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory);
        check(outer.root.equals(nested.toRealPath()) && outer.visible("Backup/Data/common.MPQ"), "the enclosing folder is the client");

        // The basic tree still has to open: a broken base archive stops the link in seconds, by name.
        write(clientRoot.resolve("Data/patch-3.MPQ"), unknownArchive(99));
        try {
            new GameDataImporter(temp.resolve("store-4/game")).linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
            throw new AssertionError("a broken base archive was linked");
        } catch (IOException expected) {
            check(expected.getMessage().contains("phase=header-check") && expected.getMessage().contains("patch-3.MPQ"), "base archives stay checked: " + expected.getMessage());
        }
    }

    private static void linksInPlaceWithoutCopying() throws Exception {
        Path temp = temp(), selectedFolder = temp.resolve("card/Games"), clientRoot = selectedFolder.resolve("World of Warcraft");
        client(clientRoot);
        write(clientRoot.resolve("WTF/Config.wtf"), "SET locale \"enUS\"\n".getBytes(StandardCharsets.UTF_8));
        Map<String, String> before = snapshot(temp.resolve("card"));
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        GameDataImporter.Result linked = importer.linkFolder(selectedFolder, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(snapshot(temp.resolve("card")).equals(before), "linking must not write to the linked folder");
        check(linked.copiedFiles == 0 && linked.copiedBytes == 0 && linked.reusedFiles == before.size() - 1, "linking copies nothing and skips client settings");
        Path generation = linked.gameDirectory.getParent();
        for (String name : new String[]{"complete", "journal.tsv", LinkedClient.RECORD, StockClientCompatibility.REPORT_NAME})
            check(Files.isRegularFile(generation.resolve(name)), "linked generation keeps " + name);
        check(bytesBelow(linked.gameDirectory) == 0, "data/ holds only empty mount points");
        LinkedClient record = LinkedClient.read(generation);
        check(record.root.equals(clientRoot.toRealPath()) && record.volume.equals("SD card"), "wrapper folder resolves to the client root");
        check(record.fileNames().equals(before.keySet().stream().map(name -> name.substring("Games/World of Warcraft/".length()))
            .filter(name -> !name.startsWith("WTF/")).collect(java.util.stream.Collectors.toCollection(TreeSet::new))), "journal lists every client file but settings");
        check(describe(record.binds()).equals(new TreeSet<>(List.of("d:Data", "d:Interface", "f:Wow.exe"))), "fully selected folders bind whole");
        check(journalSha(generation, "Data/common.MPQ").equals(sha(clientRoot.resolve("Data/common.MPQ"))), "journal hashes the folder's own bytes");
        check(importer.resolveCurrent().equals(linked.gameDirectory), "linked generation becomes current");
        ImportedClientView view = ImportedClientView.of(linked.gameDirectory);
        check(view.isLinked() && view.root.equals(record.root) && view.visible("Interface/AddOns/MyAddon/config.txt"), "Java readers see the folder");
        GameDataImporter.Result again = importer.linkFolder(selectedFolder, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(again.generation.equals(linked.generation), "linking the unchanged folder again reuses its generation");
        Files.writeString(selectedFolder.resolve("readme.txt"), "outside the client root");
        check(importer.linkFolder(selectedFolder, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).generation.equals(linked.generation),
            "a note beside the client root is outside the linked client");
    }

    /** The same folder can stay in use by another emulator, and linking again after a patch reads only what changed. */
    private static void sharedFolderAndRelinks() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        write(clientRoot.resolve("WTF/Config.wtf"), "SET locale \"enUS\"\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Cache/WDB/enUS/creaturecache.wdb"), new byte[]{1});
        write(clientRoot.resolve("Logs/Sound.log"), "log".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Data/enUS/realmlist.wtf"), "set realmlist logon.example.org\n".getBytes(StandardCharsets.UTF_8));
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        GameDataImporter.Result linked = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        LinkedClient record = LinkedClient.forData(linked.gameDirectory);
        check(record.fileNames().stream().noneMatch(name -> name.startsWith("WTF/") || name.startsWith("Cache/") || name.startsWith("Logs/") || name.endsWith("realmlist.wtf")),
            "client-written files are not part of the link");
        Set<String> binds = describe(record.binds());
        check(binds.contains("f:Data/enUS/locale-enUS.MPQ") && binds.contains("f:Data/common.MPQ") &&
            binds.stream().noneMatch(bind -> bind.contains("realmlist") || bind.contains("WTF") || bind.contains("Cache") || bind.contains("Logs")),
            "client-written files are never bound");
        // Another emulator playing from the same folder writes only client-written files.
        Files.write(clientRoot.resolve("WTF/Config.wtf"), "SET gxResolution \"1920x1080\"\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Cache/WDB/enUS/itemcache.wdb"), new byte[]{2});
        Files.write(clientRoot.resolve("Data/enUS/realmlist.wtf"), "set realmlist other.example.org\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Errors/crash.txt"), "crash".getBytes(StandardCharsets.UTF_8));
        record.verifyAvailable(null);
        check(importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).generation.equals(linked.generation),
            "client-written changes keep the same link");
        // A patch adds an archive. Bytes changed without a size or time change prove the unchanged file is not read again.
        Path unchanged = clientRoot.resolve("Interface/AddOns/MyAddon/config.txt");
        String original = sha(unchanged); FileTime time = Files.getLastModifiedTime(unchanged);
        Files.write(unchanged, "OLD CONFIG".getBytes(StandardCharsets.UTF_8)); Files.setLastModifiedTime(unchanged, time);
        write(clientRoot.resolve("Data/patch-4.MPQ"), mpq());
        GameDataImporter.Result patched = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(!patched.generation.equals(linked.generation) && importer.resolveCurrent().equals(patched.gameDirectory), "a new archive makes a new current link");
        check(journalSha(patched.gameDirectory.getParent(), "Interface/AddOns/MyAddon/config.txt").equals(original), "unchanged files keep their checked fingerprint");
        check(journalSha(patched.gameDirectory.getParent(), "Data/patch-4.MPQ").equals(sha(clientRoot.resolve("Data/patch-4.MPQ"))), "the new archive is read and checked");
        // A different folder with the same names is read in full.
        Path copy = temp.resolve("card/WoW-copy");
        client(copy); write(copy.resolve("Data/patch-4.MPQ"), mpq());
        Files.write(copy.resolve("Interface/AddOns/MyAddon/config.txt"), "OLD CONFIG".getBytes(StandardCharsets.UTF_8));
        GameDataImporter.Result other = importer.linkFolder(copy, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(journalSha(other.gameDirectory.getParent(), "Interface/AddOns/MyAddon/config.txt").equals(sha(copy.resolve("Interface/AddOns/MyAddon/config.txt"))),
            "fingerprints are only inherited from the same folder");
    }

    private static void selectionIsAViewNotACopy() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        write(clientRoot.resolve("Data/patch-extra.MPQ"), mpq());
        write(clientRoot.resolve("Fonts/ARIALN.TTF"), new byte[]{1, 2, 3});
        Map<String, String> before = snapshot(temp.resolve("card"));
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        GameDataImporter.Result linked = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        fails(() -> StockClientSelection.apply(importer, linked.gameDirectory, linked.generation, Map.of("Data/patch-extra.MPQ", "f".repeat(64)),
            "a".repeat(64), GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED), "a changed overlay identity is refused");
        check(importer.resolveCurrent().equals(linked.gameDirectory), "refused selection keeps the linked generation");
        Path selected = StockClientSelection.apply(importer, linked.gameDirectory, linked.generation,
            Map.of("Data/patch-extra.MPQ", sha(clientRoot.resolve("Data/patch-extra.MPQ"))), "a".repeat(64),
            GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(!selected.equals(linked.gameDirectory) && importer.resolveCurrent().equals(selected), "selection activates a new generation");
        check(bytesBelow(selected) == 0 && snapshot(temp.resolve("card")).equals(before), "selection copies and changes nothing");
        LinkedClient view = LinkedClient.forData(selected);
        check(view != null && view.root.equals(clientRoot.toRealPath()), "selection stays linked to the same folder");
        check(!view.visible("Data/patch-extra.MPQ") && !view.visible("Interface") && !view.visible("Fonts/ARIALN.TTF"), "excluded content is hidden");
        check(view.visible("Data/common.MPQ") && view.visible("Data/enUS/locale-enUS.MPQ") && view.visible("Wow.exe"), "stock content stays visible");
        Set<String> binds = describe(view.binds());
        check(binds.contains("d:Data/enUS") && binds.contains("f:Data/common.MPQ") && binds.contains("f:Wow.exe") && !binds.contains("d:Data"), "Data binds per file around the excluded archive");
        check(binds.stream().noneMatch(bind -> bind.contains("patch-extra") || bind.contains("Interface") || bind.contains("Fonts")), "excluded paths are never bound");
        String report = Files.readString(selected.getParent().resolve(StockClientCompatibility.REPORT_NAME));
        check(!report.contains("patch-extra") && !report.contains("Loose Interface"), "selection report describes only the selection");
        String selectedGeneration = selected.getParent().getFileName().toString();
        check(StockClientSelection.apply(importer, selected, selectedGeneration, Map.of(), "b".repeat(64), GameDataImporter.NO_PROGRESS,
            GameDataImporter.NEVER_CANCELLED).equals(selected), "an exact stock selection is kept as it is");
    }

    private static void availabilityChecks() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        Path data = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        LinkedClient linked = LinkedClient.forData(data);
        linked.verifyAvailable(null);
        Path common = clientRoot.resolve("Data/common.MPQ");
        FileTime time = Files.getLastModifiedTime(common);
        Files.setLastModifiedTime(common, FileTime.fromMillis(time.toMillis() + 5000));
        unavailable(() -> linked.verifyAvailable(null), "was modified");
        Files.setLastModifiedTime(common, time);
        linked.verifyAvailable(null);
        write(clientRoot.resolve("Data/patch-4.MPQ"), mpq());
        unavailable(() -> linked.verifyAvailable(null), "new or unexpected files appeared in Data");
        unavailable(() -> ProotLaunch.linkedMounts(data, "/esteria-data"), "new or unexpected files appeared in Data");
        Files.delete(clientRoot.resolve("Data/patch-4.MPQ"));
        linked.verifyAvailable(null);
        Path moved = clientRoot.resolveSibling("WoW-elsewhere");
        Files.move(clientRoot, moved);
        unavailable(() -> linked.verifyAvailable(null), "Insert the SD card");
        unavailable(() -> ProotLaunch.linkedMounts(data, "/esteria-data"), "not available");
        Files.move(moved, clientRoot);
        check(!ProotLaunch.linkedMounts(data, "/esteria-data").isEmpty(), "a returned card is usable again");
    }

    private static void prootBindsOnlySelectedFiles() throws Exception {
        Path temp = temp();
        Selected setup = selectedClient(temp);
        Path tracer = executable(temp.resolve("runtime/libproot.so")), loader = executable(temp.resolve("runtime/libproot-loader.so"));
        Path rootfs = dir(temp.resolve("rootfs")), work = dir(temp.resolve("work")), tmp = dir(temp.resolve("tmp")), logs = dir(temp.resolve("logs"));
        List<ProotLaunch.Mount> mounts = new ArrayList<>();
        mounts.add(new ProotLaunch.Mount(setup.data, "/esteria-data"));
        mounts.addAll(ProotLaunch.linkedMounts(setup.data, "/esteria-data"));
        OwnedProcess.Specification specification = ProotLaunch.create(tracer, loader, rootfs, work, tmp, logs, List.of("/usr/bin/true"), Map.of(), mounts, null, true);
        List<String> arguments = specification.arguments;
        Path root = setup.clientRoot.toRealPath();
        String provider = setup.data + ":/esteria-data!", common = root.resolve("Data/common.MPQ") + ":/esteria-data/Data/common.MPQ!";
        check(arguments.contains(provider) && arguments.contains(common) && arguments.contains(root.resolve("Data/enUS") + ":/esteria-data/Data/enUS!"), "PRoot binds selected files over mount points");
        check(arguments.indexOf(provider) < arguments.indexOf(common), "linked binds follow their data mount");
        check(arguments.stream().noneMatch(argument -> argument.contains("patch-extra") || argument.contains("Interface") || argument.contains("Fonts")), "excluded paths are never bound");
        fails(() -> ProotLaunch.create(tracer, loader, rootfs, work, tmp, logs, List.of("/usr/bin/true"), Map.of(),
            ProotLaunch.linkedMounts(setup.data, "/esteria-data"), null, true), "a linked bind needs its data mount");
        try { ProotLaunch.Mount.linked(root.resolve("Wow.exe"), "/etc/passwd"); throw new AssertionError("linked mounts stay below /esteria-data"); }
        catch (IllegalArgumentException expected) { }
        try { ProotLaunch.Mount.linked(root.resolve("Wow.exe"), "/esteria-data/../etc"); throw new AssertionError("linked mounts cannot climb out"); }
        catch (IllegalArgumentException expected) { }
    }

    /** Owner Thor report at f21e9bd: the game's PRoot argv passed 128 arguments with one bind per file. */
    private static void launchBindsStayFewForAnyLayout() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        for (int i = 0; i < 60; i++) write(clientRoot.resolve("Tool" + i + ".dll"), new byte[]{(byte) i});
        write(clientRoot.resolve("Data/enUS/realmlist.wtf"), "set realmlist logon.example.org\n".getBytes(StandardCharsets.UTF_8));
        write(clientRoot.resolve("Fonts/FRIZQT__.TTF"), new byte[]{4, 5, 6});
        write(clientRoot.resolve("EsteriaCatalog.bin"), new byte[]{7});
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        Path data = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        LinkedClient linked = LinkedClient.forData(data);
        check(linked.binds().size() > 64, "fixture needs more exact binds than the old argument cap allowed");
        check(linked.launchEntries().equals(new TreeSet<>(List.of("Data", "EsteriaCatalog.bin", "Fonts"))), "launch entries are Data, Fonts and catalogs");
        List<ProotLaunch.Mount> launch = ProotLaunch.linkedLaunchMounts(data, "/esteria-data");
        Set<String> destinations = new TreeSet<>();
        for (ProotLaunch.Mount mount : launch) { check(mount.linked, "launch binds are linked binds"); destinations.add(mount.destination); }
        check(destinations.equals(new TreeSet<>(List.of("/esteria-data/Data", "/esteria-data/EsteriaCatalog.bin", "/esteria-data/Fonts"))),
            "the game binds Data and Fonts whole");
        Path tracer = executable(temp.resolve("runtime/libproot.so")), loader = executable(temp.resolve("runtime/libproot-loader.so"));
        Path rootfs = dir(temp.resolve("rootfs")), work = dir(temp.resolve("work")), tmp = dir(temp.resolve("tmp")), logs = dir(temp.resolve("logs"));
        List<ProotLaunch.Mount> exact = new ArrayList<>();
        exact.add(new ProotLaunch.Mount(data, "/esteria-data"));
        exact.addAll(ProotLaunch.linkedMounts(data, "/esteria-data"));
        OwnedProcess.Specification helper = ProotLaunch.create(tracer, loader, rootfs, work, tmp, logs, List.of("/usr/bin/true"), Map.of(), exact, null, true);
        check(helper.arguments.size() > 128 && helper.arguments.size() <= OwnedProcess.Specification.MAX_ARGUMENTS, "exact helper binds fit the raised argument bound");
        List<ProotLaunch.Mount> game = new ArrayList<>();
        game.add(new ProotLaunch.Mount(data, "/esteria-data"));
        game.addAll(launch);
        check(ProotLaunch.create(tracer, loader, rootfs, work, tmp, logs, List.of("/usr/bin/true"), Map.of(), game, null, true).arguments.size() < 40,
            "the game's argv stays short");
        Path exe = tracer, out = logs.resolve("o.log"), err = logs.resolve("e.log");
        try { new OwnedProcess.Specification(exe, java.util.Collections.nCopies(OwnedProcess.Specification.MAX_ARGUMENTS + 1, "x"), Map.of(), work, out, err);
            throw new AssertionError("argument count stays bounded"); } catch (IllegalArgumentException expected) { }
        try { new OwnedProcess.Specification(exe, java.util.Collections.nCopies(100, "x".repeat(6000)), Map.of(), work, out, err);
            throw new AssertionError("argument bytes stay bounded"); } catch (IllegalArgumentException expected) { }
        // A launch reads Data, Fonts and catalogs: a change elsewhere fails the full check only.
        Path addon = clientRoot.resolve("Interface/AddOns/MyAddon/config.txt");
        FileTime addonTime = Files.getLastModifiedTime(addon);
        Files.setLastModifiedTime(addon, FileTime.fromMillis(addonTime.toMillis() + 5000));
        write(clientRoot.resolve("Tool99.dll"), new byte[]{9});
        linked.verifyLaunchAvailable(null);
        ProotLaunch.linkedLaunchMounts(data, "/esteria-data");
        unavailable(() -> linked.verifyAvailable(null), "was modified");
        Files.setLastModifiedTime(addon, addonTime);
        Files.delete(clientRoot.resolve("Tool99.dll"));
        Path common = clientRoot.resolve("Data/common.MPQ");
        FileTime commonTime = Files.getLastModifiedTime(common);
        Files.setLastModifiedTime(common, FileTime.fromMillis(commonTime.toMillis() + 5000));
        unavailable(() -> linked.verifyLaunchAvailable(null), "Data/common.MPQ was modified");
        unavailable(() -> ProotLaunch.linkedLaunchMounts(data, "/esteria-data"), "Data/common.MPQ was modified");
        Files.setLastModifiedTime(common, commonTime);
        write(clientRoot.resolve("Fonts/EXTRA.TTF"), new byte[]{1});
        unavailable(() -> linked.verifyLaunchAvailable(null), "new or unexpected files appeared in Fonts");
        Files.delete(clientRoot.resolve("Fonts/EXTRA.TTF"));
        linked.verifyLaunchAvailable(null);
        linked.verifyAvailable(null);
        Files.move(clientRoot, clientRoot.resolveSibling("WoW-moved"));
        unavailable(() -> ProotLaunch.linkedLaunchMounts(data, "/esteria-data"), "not available");
        unavailable(() -> linked.verifyLaunchAvailable(null), "Insert the SD card");
    }

    private static void launchViewListsOnlySelectedFiles() throws Exception {
        Path temp = temp();
        Selected setup = selectedClient(temp);
        Path provider = temp.resolve("provider"), work = dir(temp.resolve("client-work"));
        RuntimePackagePlan client = clientProvider(provider, "client-a");
        ClientLaunchView.Plan plan = ClientLaunchView.Plan.stock(provider, client, setup.data, setup.generation);
        new ClientLaunchView(work).prepare(plan, RuntimeWork.NONE, RuntimeWork.NEVER_CANCELLED);
        Path view = work.resolve("launch").resolve(plan.generation);
        check(Files.readSymbolicLink(view.resolve("Data/common.MPQ")).toString().equals("/esteria-data/Data/common.MPQ"), "launch view links into the bound data");
        check(Files.readSymbolicLink(view.resolve("Data/enUS/locale-enUS.MPQ")).toString().equals("/esteria-data/Data/enUS/locale-enUS.MPQ"), "locale archives are linked");
        check(!Files.exists(view.resolve("Data/patch-extra.MPQ"), LinkOption.NOFOLLOW_LINKS) && !Files.exists(view.resolve("Fonts"), LinkOption.NOFOLLOW_LINKS),
            "excluded archives and fonts stay out of the launch view");
        check(Files.isSymbolicLink(view.resolve("WTF")) && Files.readSymbolicLink(view.resolve("WTF")).toString().equals("/work/client-state/WTF"), "client state stays in app storage");
    }

    private static void shaderPlanBindsLinkedFiles() throws Exception {
        Path temp = temp();
        Selected setup = selectedClient(temp);
        Path game = setup.data.getParent().getParent().getParent();
        ShaderRunPlan plan = new ShaderRunPlan(game, dir(temp.resolve("shader-tools")), dir(temp.resolve("shader-work")), dir(temp.resolve("shader-helpers")), "a".repeat(40), "enUS");
        check(plan.locale.equals("enUS"), "effective locale is read from the linked folder");
        String base = "/esteria-data/generations/" + setup.generation + "/data/";
        check(plan.mounts.stream().anyMatch(mount -> !mount.linked && mount.destination.equals("/esteria-data")), "the store stays mounted");
        check(plan.mounts.stream().anyMatch(mount -> mount.linked && mount.destination.equals(base + "Data/common.MPQ")), "helpers see linked files at the usual path");
        check(plan.mounts.stream().noneMatch(mount -> mount.destination.contains("patch-extra")), "helpers never see excluded archives");
        plan.requireLinkedAvailable(GameDataImporter.NEVER_CANCELLED);
        // A receipt check reads no client file, so the plan is built without the full folder check;
        // the helper's own start still refuses a changed folder.
        Path common = setup.clientRoot.resolve("Data/common.MPQ");
        FileTime time = Files.getLastModifiedTime(common);
        Files.setLastModifiedTime(common, FileTime.fromMillis(time.toMillis() + 5000));
        ShaderRunPlan receipt = new ShaderRunPlan(game, dir(temp.resolve("shader-tools")), dir(temp.resolve("shader-work")), dir(temp.resolve("shader-helpers")), "a".repeat(40), "enUS");
        check(receipt.mounts.size() == plan.mounts.size(), "the plan binds the same files");
        unavailable(() -> receipt.requireLinkedAvailable(GameDataImporter.NEVER_CANCELLED), "was modified");
        Files.setLastModifiedTime(common, time);
        receipt.requireLinkedAvailable(GameDataImporter.NEVER_CANCELLED);
    }

    /**
     * Owner Thor report at v50 (8ea32ab): shader translation for a new client stopped with "Linked client
     * paths must be existing canonical files or folders". A file outside Data had been removed from the
     * linked folder since the link (the launch check, which covers what the translator reads, passed),
     * and the translator bound every linked path, including the missing one. Helpers that read only the
     * client's archives now bind only Data, Fonts and root catalogs, and a bind that can no longer be
     * made names the path inside the folder (never the folder's own location).
     */
    private static void archiveHelpersIgnoreChangesOutsideData() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        write(clientRoot.resolve("Esteria-support-1795917159220.zip"), new byte[]{1, 2, 3});
        write(clientRoot.resolve("VulkanShaders/cache-1.bin"), new byte[]{4});
        write(clientRoot.resolve("Fonts/FRIZQT__.TTF"), new byte[]{5});
        write(clientRoot.resolve("EsteriaCatalog.bin"), new byte[]{6});
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        Path data = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        LinkedClient linked = LinkedClient.forData(data);
        Path game = data.getParent().getParent().getParent();
        String base = "/esteria-data/generations/" + data.getParent().getFileName() + "/data/";
        Set<String> archive = new TreeSet<>();
        for (LinkedClient.Bind bind : linked.archiveBinds()) archive.add(bind.path);
        check(!archive.isEmpty() && archive.stream().allMatch(path -> path.startsWith("Data") || path.startsWith("Fonts") || path.equals("EsteriaCatalog.bin")),
            "archive binds stay in Data, Fonts and catalogs: " + archive);
        check(archive.contains("EsteriaCatalog.bin") && archive.stream().anyMatch(path -> path.startsWith("Fonts")), "catalogs and fonts are kept");
        check(linked.binds().stream().anyMatch(bind -> bind.path.equals("Wow.exe")) && !archive.contains("Wow.exe"), "the full binds hold Wow.exe; archive binds do not");

        // The user removes files outside Data: the support bundle saved there, the game's program and a cache folder.
        Files.delete(clientRoot.resolve("Esteria-support-1795917159220.zip"));
        Files.delete(clientRoot.resolve("Wow.exe"));
        Files.delete(clientRoot.resolve("VulkanShaders/cache-1.bin"));
        Files.delete(clientRoot.resolve("VulkanShaders"));
        ShaderRunPlan plan = new ShaderRunPlan(game, dir(temp.resolve("shader-tools")), dir(temp.resolve("shader-work")), dir(temp.resolve("shader-helpers")), "a".repeat(40), "enUS");
        plan.requireLinkedAvailable(GameDataImporter.NEVER_CANCELLED);
        check(plan.mounts.stream().noneMatch(mount -> mount.destination.endsWith("/Wow.exe") || mount.destination.contains(".zip")
            || mount.destination.contains("VulkanShaders") || mount.destination.contains("Interface")), "the translator binds only the archives");
        check(plan.mounts.stream().anyMatch(mount -> mount.linked && (mount.destination.equals(base + "Data") || mount.destination.equals(base + "Data/common.MPQ"))),
            "the translator still sees Data: " + archive);
        Path tracer = executable(temp.resolve("runtime/libproot.so")), loader = executable(temp.resolve("runtime/libproot-loader.so"));
        Path rootfs = dir(temp.resolve("rootfs")), work = dir(temp.resolve("work")), tmp = dir(temp.resolve("tmp")), logs = dir(temp.resolve("logs"));
        ProotLaunch.create(tracer, loader, rootfs, work, tmp, logs, List.of("/usr/bin/true"), Map.of(), plan.mounts, null, true);
        List<ProotLaunch.Mount> maps = new ArrayList<>();
        maps.add(new ProotLaunch.Mount(game, "/esteria-data"));
        maps.addAll(ProotLaunch.linkedArchiveMounts(data, "/esteria-data/generations/" + data.getParent().getFileName() + "/data"));
        ProotLaunch.create(tracer, loader, rootfs, work, tmp, logs, List.of("/usr/bin/true"), Map.of(), maps, null, true);

        // The full binds still include the removed paths: PRoot cannot bind them, and the message says which one.
        List<ProotLaunch.Mount> exact = new ArrayList<>();
        exact.add(new ProotLaunch.Mount(game, "/esteria-data"));
        exact.addAll(ProotLaunch.linkedMountsUnchecked(data, "/esteria-data/generations/" + data.getParent().getFileName() + "/data"));
        try {
            ProotLaunch.create(tracer, loader, rootfs, work, tmp, logs, List.of("/usr/bin/true"), Map.of(), exact, null, true);
            throw new AssertionError("a bind of a removed path is refused");
        } catch (IOException expected) {
            String message = expected.getMessage();
            check(message.contains("Esteria-support-1795917159220.zip is missing or was replaced") || message.contains("Wow.exe is missing or was replaced")
                || message.contains("VulkanShaders"), "the message names the path inside the folder: " + message);
            check(!message.contains(clientRoot.toString()) && !message.contains("card/WoW"), "the folder's own location stays out: " + message);
        }

        // A change in Data still stops the archive helpers, with the folder check's own message.
        Path common = clientRoot.resolve("Data/common.MPQ");
        FileTime time = Files.getLastModifiedTime(common);
        Files.setLastModifiedTime(common, FileTime.fromMillis(time.toMillis() + 5000));
        unavailable(() -> plan.requireLinkedAvailable(GameDataImporter.NEVER_CANCELLED), "Data/common.MPQ was modified");
        unavailable(() -> ProotLaunch.linkedArchiveMounts(data, "/esteria-data"), "Data/common.MPQ was modified");
        Files.setLastModifiedTime(common, time);
    }

    private static void importsAndOverlaysUnchanged() throws Exception {
        Path temp = temp(), clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        GameDataImporter.Result linked = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        try { ImportedUiSource.fromImportStore(temp.resolve("store/game"), linked.generation, RuntimeWork.NEVER_CANCELLED); throw new AssertionError("custom UI must not read mount points"); }
        catch (IOException expected) { check(expected.getMessage().contains("linked client folder"), "custom UI refusal explains the linked folder"); }
        Path overlay = temp.resolve("overlay");
        write(overlay.resolve("interface/addons/myaddon/config.txt"), "new config".getBytes(StandardCharsets.UTF_8));
        try { importer.importFolder(overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED); throw new AssertionError("overlay on a linked base must be refused"); }
        catch (IOException expected) { check(expected.getMessage().contains("linked client folder"), "overlay refusal explains the linked base"); }
        Path copySource = temp.resolve("copy/WoW");
        client(copySource);
        GameDataImporter.Result imported = importer.importFolder(copySource, GameDataImporter.ImportKind.BASE_CLIENT, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(bytesBelow(imported.gameDirectory) > 0 && LinkedClient.forData(imported.gameDirectory) == null, "ordinary imports still copy");
        check(ImportedClientView.of(imported.gameDirectory).root.equals(imported.gameDirectory) && importer.resolveCurrent().equals(imported.gameDirectory),
            "an import replaces the link as the current client");
        check(ProotLaunch.linkedMounts(imported.gameDirectory, "/esteria-data").isEmpty(), "imports need no linked binds");
    }

    private static void unusedCopiesAreReclaimable() throws Exception {
        Path temp = temp(), copySource = temp.resolve("copy/WoW"), clientRoot = temp.resolve("card/WoW");
        client(copySource); client(clientRoot);
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        check(importer.unusedGenerations(GameDataImporter.NEVER_CANCELLED).generations.isEmpty(), "with no current client nothing is unused");
        GameDataImporter.Result imported = importer.importFolder(copySource, GameDataImporter.ImportKind.BASE_CLIENT, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(importer.unusedGenerations(GameDataImporter.NEVER_CANCELLED).generations.isEmpty(), "the current import is kept");
        Path unfinished = temp.resolve("store/game/generations/" + "e".repeat(64));
        write(unfinished.resolve("data/Data/common.MPQ"), new byte[100]);
        Map<String, String> card = snapshot(temp.resolve("card"));
        GameDataImporter.Result linked = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        GameDataImporter.Unused unused = importer.unusedGenerations(GameDataImporter.NEVER_CANCELLED);
        check(unused.generations.equals(List.of(imported.generation)), "only the earlier complete import is unused");
        check(unused.reclaimableBytes == bytesBelow(imported.gameDirectory.getParent()) && unused.reclaimableBytes > bytesBelow(imported.gameDirectory) - 1,
            "reclaimable bytes are the earlier copy's own files");
        check(Files.isDirectory(imported.gameDirectory), "scanning removes nothing");
        GameDataImporter.Unused removed = importer.removeUnusedGenerations(GameDataImporter.NEVER_CANCELLED);
        check(removed.generations.equals(unused.generations) && !Files.exists(imported.gameDirectory.getParent(), LinkOption.NOFOLLOW_LINKS), "the earlier copy is removed");
        check(Files.isRegularFile(unfinished.resolve("data/Data/common.MPQ")), "unfinished imports stay for resume");
        check(importer.resolveCurrent().equals(linked.gameDirectory) && snapshot(temp.resolve("card")).equals(card), "the linked client and its folder are untouched");
        check(!Files.exists(temp.resolve("store/game/generations-removing"), LinkOption.NOFOLLOW_LINKS), "no removal leftovers remain");
        check(importer.unusedGenerations(GameDataImporter.NEVER_CANCELLED).generations.isEmpty(), "nothing further is unused");
        // A selection of a linked folder keeps its base generation: it holds no client bytes and saves a re-check.
        write(clientRoot.resolve("Data/patch-extra.MPQ"), mpq());
        GameDataImporter.Result relinked = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        StockClientSelection.apply(importer, relinked.gameDirectory, relinked.generation,
            Map.of("Data/patch-extra.MPQ", sha(clientRoot.resolve("Data/patch-extra.MPQ"))), "c".repeat(64), GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(importer.unusedGenerations(GameDataImporter.NEVER_CANCELLED).generations.isEmpty(), "linked generations are never listed as unused copies");
    }

    private static void overlayAncestorsAndSharedFilesAreKept() throws Exception {
        Path temp = temp(), first = temp.resolve("first/WoW"), second = temp.resolve("second/WoW"), overlay = temp.resolve("overlay");
        client(first); client(second); write(second.resolve("Data/patch-extra.MPQ"), mpq());
        write(overlay.resolve("interface/addons/myaddon/config.txt"), "new config".getBytes(StandardCharsets.UTF_8));
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        GameDataImporter.Result a = importer.importFolder(first, GameDataImporter.ImportKind.BASE_CLIENT, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        GameDataImporter.Result b = importer.importFolder(second, GameDataImporter.ImportKind.BASE_CLIENT, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        GameDataImporter.Result o = importer.importFolder(overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(Files.isRegularFile(o.gameDirectory.getParent().resolve("base-ready")), "fixture overlay records its base");
        GameDataImporter.Unused unused = importer.unusedGenerations(GameDataImporter.NEVER_CANCELLED);
        check(unused.generations.equals(List.of(a.generation)), "an overlay's base stays; only the unrelated earlier import is unused");
        importer.removeUnusedGenerations(GameDataImporter.NEVER_CANCELLED);
        check(!Files.exists(a.gameDirectory.getParent(), LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(b.gameDirectory) && importer.resolveCurrent().equals(o.gameDirectory),
            "removal keeps the overlay and its base");
        // A stock selection of an imported copy is a second full copy; afterwards the unselected source is unused.
        Path temp2 = temp(), source = temp2.resolve("copy/WoW");
        client(source); write(source.resolve("Data/patch-extra.MPQ"), mpq());
        GameDataImporter second2 = new GameDataImporter(temp2.resolve("store/game"));
        GameDataImporter.Result full = second2.importFolder(source, GameDataImporter.ImportKind.BASE_CLIENT, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        Path selected = StockClientSelection.apply(second2, full.gameDirectory, full.generation,
            Map.of("Data/patch-extra.MPQ", sha(source.resolve("Data/patch-extra.MPQ"))), "d".repeat(64), GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        check(!selected.equals(full.gameDirectory), "fixture selection is a new generation");
        GameDataImporter.Unused shared = second2.unusedGenerations(GameDataImporter.NEVER_CANCELLED);
        check(shared.generations.equals(List.of(full.generation)), "the unselected source is unused");
        check(shared.reclaimableBytes == bytesBelow(full.gameDirectory.getParent()), "the whole unselected copy is reclaimable");
        // Files a kept generation shares by hard link are not counted as reclaimable.
        Path keptCopy = selected.resolve("Data/common.MPQ"), duplicate = full.gameDirectory.resolve("Data/common.MPQ");
        long before = shared.reclaimableBytes, size = Files.size(duplicate);
        Files.delete(duplicate); Files.createLink(duplicate, keptCopy);
        check(second2.unusedGenerations(GameDataImporter.NEVER_CANCELLED).reclaimableBytes == before - size, "hard-linked files stay out of the reclaimable bytes");
        second2.removeUnusedGenerations(GameDataImporter.NEVER_CANCELLED);
        check(Files.isRegularFile(keptCopy) && Files.size(keptCopy) == size && second2.resolveCurrent().equals(selected), "the kept selection keeps its shared file");
    }

    // ---- fixtures ----

    private static final class Selected {
        final Path clientRoot, data; final String generation;
        Selected(Path clientRoot, Path data) { this.clientRoot = clientRoot; this.data = data; generation = data.getParent().getFileName().toString(); }
    }
    /** A linked folder with an excluded overlay, fonts and loose UI, after stock selection. */
    private static Selected selectedClient(Path temp) throws Exception {
        Path clientRoot = temp.resolve("card/WoW");
        client(clientRoot);
        write(clientRoot.resolve("Data/patch-extra.MPQ"), mpq());
        write(clientRoot.resolve("Fonts/ARIALN.TTF"), new byte[]{1, 2, 3});
        GameDataImporter importer = new GameDataImporter(temp.resolve("store/game"));
        GameDataImporter.Result linked = importer.linkFolder(clientRoot, "SD card", GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        Path selected = StockClientSelection.apply(importer, linked.gameDirectory, linked.generation,
            Map.of("Data/patch-extra.MPQ", sha(clientRoot.resolve("Data/patch-extra.MPQ"))), "a".repeat(64), GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
        return new Selected(clientRoot, selected);
    }
    private static void client(Path client) throws IOException {
        write(client.resolve("Wow.exe"), pe(12340));
        for (String name : new String[]{"common", "common-2", "expansion", "lichking", "patch", "patch-2", "patch-3"}) write(client.resolve("Data/" + name + ".MPQ"), mpq());
        for (String name : new String[]{"locale-enUS", "speech-enUS", "patch-enUS-2", "patch-enUS-3"}) write(client.resolve("Data/enUS/" + name + ".MPQ"), mpq());
        write(client.resolve("Interface/AddOns/MyAddon/config.txt"), "old config".getBytes(StandardCharsets.UTF_8));
    }
    private static RuntimePackagePlan clientProvider(Path source, String identity) throws Exception {
        Files.createDirectories(source.resolve("bin")); Map<String, RuntimePackagePlan.RequiredFile> pins = new TreeMap<>();
        for (String name : new String[]{"WowClient64.exe", "XvidDecoder.dll"}) {
            byte[] data = arm64Pe(name.endsWith("dll")); Files.write(source.resolve("bin/" + name), data);
            pins.put("bin/" + name, new RuntimePackagePlan.RequiredFile(data.length, RuntimeFiles.hex(RuntimeFiles.digest().digest(data)), 0, 0xaa64));
        }
        return new RuntimePackagePlan("client-arm64", RuntimeFiles.hashText(identity), "client.tar.gz", 128, "f".repeat(64), 2, 2L << 20,
            new RuntimePackagePlan.Limits(10, 2L << 20, 4L << 20, 4096, 1 << 20), pins);
    }
    private static byte[] arm64Pe(boolean dll) {
        byte[] bytes = new byte[1024 * 1024]; ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(0, (short) 0x5a4d); b.putInt(60, 64); b.putInt(64, 0x4550); b.putShort(68, (short) 0xaa64); b.putShort(86, (short) (dll ? 0x2002 : 2)); b.putShort(88, (short) 0x20b);
        for (int i = 128; i < bytes.length; i++) bytes[i] = (byte) (i * 17);
        return bytes;
    }
    private static byte[] pe(int build) {
        ByteBuffer b = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(0, (short) 0x5a4d); b.putInt(0x3c, 0x80); b.putInt(0x80, 0x4550);
        b.putShort(0x84, (short) 0x14c); b.putShort(0x86, (short) 1); b.putShort(0x94, (short) 224);
        int optional = 0x98; b.putShort(optional, (short) 0x10b); b.putInt(optional + 92, 16);
        b.putInt(optional + 112, 0x1000); b.putInt(optional + 116, 512);
        int section = optional + 224; b.putInt(section + 8, 512); b.putInt(section + 12, 0x1000); b.putInt(section + 16, 512); b.putInt(section + 20, 512);
        int res = 512;
        b.putShort(res + 14, (short) 1); b.putInt(res + 16, 16); b.putInt(res + 20, 0x80000020);
        b.putShort(res + 32 + 14, (short) 1); b.putInt(res + 32 + 16, 1); b.putInt(res + 32 + 20, 0x80000040);
        b.putShort(res + 64 + 14, (short) 1); b.putInt(res + 64 + 16, 1033); b.putInt(res + 64 + 20, 96);
        b.putInt(res + 96, 0x1080); b.putInt(res + 100, 92);
        int data = res + 128; b.putShort(data, (short) 92); b.putShort(data + 2, (short) 52);
        String key = "VS_VERSION_INFO"; for (int i = 0; i < key.length(); i++) b.putChar(data + 6 + i * 2, key.charAt(i));
        b.putInt(data + 40, 0xfeef04bd); b.putInt(data + 44, 0x10000); b.putInt(data + 48, 0x30003); b.putInt(data + 52, (5 << 16) | build);
        return b.array();
    }
    private static byte[] mpq() {
        ByteBuffer b = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, 0x1a51504d); b.putInt(4, 32); b.putInt(8, 64); b.putShort(14, (short) 3);
        b.putInt(16, 32); b.putInt(20, 48); b.putInt(24, 1); b.putInt(28, 1); return b.array();
    }
    /** A PE executable without a resource directory, as custom client executables often are. */
    private static byte[] customExe() {
        byte[] bytes = pe(12340);
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(0x98 + 112, 0).putInt(0x98 + 116, 0);
        return bytes;
    }
    /** Bytes without an MPQ header where this check looks for one (a protected or other-format archive). */
    private static byte[] unknownArchive(int seed) {
        byte[] bytes = new byte[96];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (seed * 31 + i * 7 + 1);
        return bytes;
    }
    /** An MPQ header of a later format version (v3) than the 3.3.5a client reads. */
    private static byte[] newerMpq() {
        ByteBuffer b = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, 0x1a51504d); b.putInt(4, 208); b.putInt(8, 512); b.putShort(12, (short) 3); b.putShort(14, (short) 3);
        return b.array();
    }

    // ---- helpers ----

    private interface Checked { void run() throws Exception; }
    private static void check(boolean value, String reason) { if (!value) throw new AssertionError(reason); }
    private static void fails(Checked operation, String reason) throws Exception {
        try { operation.run(); } catch (IOException expected) { return; }
        throw new AssertionError("Expected failure: " + reason);
    }
    private static void unavailable(Checked operation, String message) throws Exception {
        try { operation.run(); } catch (LinkedClient.Unavailable expected) {
            check(expected.getMessage().contains(message), "unexpected availability message: " + expected.getMessage()); return;
        }
        throw new AssertionError("Expected the linked folder to be reported unavailable: " + message);
    }
    private static Path temp() throws IOException { return Files.createTempDirectory("esteria-linked-").toRealPath(); }
    private static Path dir(Path path) throws IOException { Files.createDirectories(path); return path.toRealPath(); }
    private static Path executable(Path path) throws IOException {
        Files.createDirectories(path.getParent()); Files.write(path, new byte[]{0x7f, 'E', 'L', 'F'});
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------")); return path.toRealPath();
    }
    private static void write(Path file, byte[] content) throws IOException { Files.createDirectories(file.getParent()); Files.write(file, content); }
    private static Set<String> describe(List<LinkedClient.Bind> binds) {
        Set<String> result = new TreeSet<>();
        for (LinkedClient.Bind bind : binds) result.add((bind.directory ? "d:" : "f:") + bind.path);
        return result;
    }
    private static long bytesBelow(Path root) throws IOException {
        final long[] total = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) { total[0] += attributes.size(); return FileVisitResult.CONTINUE; }
        });
        return total[0];
    }
    private static Map<String, String> snapshot(Path root) throws Exception {
        Map<String, String> result = new TreeMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                try { result.put(root.relativize(file).toString().replace('\\', '/'), sha(file) + "@" + attributes.lastModifiedTime().toMillis()); }
                catch (Exception failure) { throw new IOException(failure); }
                return FileVisitResult.CONTINUE;
            }
        });
        Map<String, String> names = new TreeMap<>();
        for (Map.Entry<String, String> entry : result.entrySet()) names.put(entry.getKey(), entry.getValue());
        return names;
    }
    private static String journalSha(Path generation, String name) throws IOException {
        String expected = Base64.getEncoder().encodeToString(name.getBytes(StandardCharsets.UTF_8));
        String found = null;
        for (String line : Files.readAllLines(generation.resolve("journal.tsv"))) {
            String[] parts = line.split("\t");
            if (parts.length == 4 && parts[0].equals(expected)) found = parts[3];
        }
        if (found == null) throw new AssertionError("journal lacks " + name);
        return found;
    }
    private static String sha(Path file) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))) out.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return out.toString();
    }
}
