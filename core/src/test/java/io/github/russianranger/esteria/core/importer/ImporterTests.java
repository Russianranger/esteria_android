package io.github.russianranger.esteria.core.importer;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Dependency-free host behavior tests. Synthetic headers are not gameplay assets. */
public final class ImporterTests {
    private static int passed;
    public static void main(String[] args) throws Exception {
        run("PE version resource validates exact build", ImporterTests::versionResources);
        run("stock report verifies actual version headers locale speech and preserves standard patches", ImporterTests::stockCompatibility);
        run("MPQ signature and table bounds", ImporterTests::mpqBounds);
        run("folder and ZIP preserve harmless ancillary archives", ImporterTests::stockAncillaryImports);
        run("folder and ZIP wrappers tolerate README and metadata", ImporterTests::wrapperMetadataImports);
        run("renamed client wrapper changes mapped source identity", ImporterTests::renamedWrapperIdentity);
        run("folder and ZIP preserve mixed-case client paths", ImporterTests::mixedCaseImports);
        run("wrapped document imports keep opaque source identifiers", ImporterTests::opaqueDocumentImport);
        run("Data-only roots identify the parent client root", ImporterTests::dataOnlyImports);
        run("whole custom clients import with their own executable and archives; overlays keep the header check", ImporterTests::customClientImports);
        run("client layout summary names the map step's inputs and stays bounded", ImporterTests::layoutSummary);
        run("multiple complete client roots reject before staging", ImporterTests::ambiguousClientRoots);
        run("malformed essential archives preserve active data in both routes", ImporterTests::essentialArchiveRollback);
        run("stock selection preserves source and essential patches, excludes only confirmed overlays and loose UI", ImporterTests::stockSelection);
        run("Esteria selection catalogs validate complete bounded records", ImporterTests::selectionCatalogs);
        run("invalid catalog update preserves active assets and permits corrected retry", ImporterTests::catalogUpdate);
        run("folder import and repeat skips copied bytes", ImporterTests::folderCommit);
        run("cancel resumes completed files without publication", ImporterTests::resume);
        run("partial journal record and changed staged file recover", ImporterTests::journalRecovery);
        run("failed overlay preserves current generation", ImporterTests::overlayRollback);
        run("successful overlay preserves base and old bytes", ImporterTests::overlaySuccess);
        run("misplaced custom packages fail before copying or activation", ImporterTests::overlayLayout);
        run("custom archive folder locale catalog and UI routes are preserved", ImporterTests::overlayRoutes);
        run("server package replacement resumes without inheriting obsolete files", ImporterTests::serverReplacement);
        run("server package manifest and structural failures preserve active data", ImporterTests::serverRollback);
        run("complete server package requires all recognized groups and matched DBC layouts", ImporterTests::serverComplete);
        run("server manifest binding is bounded immutable and rejects linked namespaces", ImporterTests::serverManifestBinding);
        run("continuation manifest ordering rejects unsafe absent and ambiguous inputs before activation", ImporterTests::serverContinuationManifest);
        run("ZIP wrapper extraction and resume", ImporterTests::zipWrapper);
        run("ZIP64 directory accepted without loading asset into memory", ImporterTests::zip64);
        run("archive resume respects provider origin length long offsets and cancellation", SourceStreamPositionerTests::run);
        run("ZIP traversal and case collisions rejected", ImporterTests::zipPaths);
        run("ZIP CRC corruption and truncation rejected", ImporterTests::zipCorruption);
        run("ZIP Unix symlink rejected", ImporterTests::zipSymlink);
        run("folder symlink and source mutation rejected", ImporterTests::folderSafety);
        run("archive declared-size limits enforced", ImporterTests::sizeLimits);
        run("concurrent importer cannot publish over active work", ImporterTests::concurrency);
        run("64 MiB asset streams with a 32 MiB test heap", ImporterTests::boundedStreaming);
        run("document source streams once and maps wrapped paths", ImporterTests::documentSource);
        run("document cancellation resumes known identities", ImporterTests::documentResume);
        run("document metadata changes reject publication", ImporterTests::documentMutation);
        run("document paths IDs sizes and unknown times are bounded", ImporterTests::documentValidation);
        run("incomplete client inventory fails before any asset is copied", ImporterTests::incompleteInventory);
        run("no fixed metadata estimate by default; explicit budgets still stop long-name inventories", ImporterTests::metadataBudget);
        System.out.println("Importer tests passed: " + passed);
    }
    private interface Test { void run() throws Exception; }
    private static void run(String name, Test test) throws Exception { test.run(); passed++; System.out.println("PASS " + name); }
    private static void check(boolean value, String reason) { if (!value) throw new AssertionError(reason); }
    private static void fails(Test test, String reason) throws Exception { try { test.run(); } catch (IOException expected) { return; } throw new AssertionError("Expected IOException: " + reason); }
    private static Path temp() throws IOException { return Files.createTempDirectory("esteria-import-test-").toRealPath(); }
    private static void write(Path file, byte[] content) throws IOException { Files.createDirectories(file.getParent()); Files.write(file, content); }
    private static GameDataImporter importer(Path root) throws IOException { return new GameDataImporter(root.resolve("store")); }
    private static GameDataImporter.Result folder(GameDataImporter importer, Path path, GameDataImporter.ImportKind kind) throws IOException {
        return importer.importFolder(path, kind, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
    }
    private static GameDataImporter.Result zip(GameDataImporter importer, Path path) throws IOException {
        return importer.importZip(path, GameDataImporter.ImportKind.BASE_CLIENT, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
    }
    private static Path client(Path root) throws IOException {
        Path client = root.resolve("source"); write(client.resolve("Wow.exe"), pe(12340));
        for (String name : new String[]{"common", "common-2", "expansion", "lichking", "patch", "patch-2", "patch-3"}) write(client.resolve("Data/" + name + ".MPQ"), mpq());
        write(client.resolve("Data/enUS/locale-enUS.MPQ"), mpq());
        write(client.resolve("Interface/AddOns/MyAddon/config.txt"), "old config".getBytes(StandardCharsets.UTF_8));
        return client;
    }
    private static String digest(Path file)throws Exception {
        StringBuilder result=new StringBuilder();for(byte value:java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))result.append(String.format(java.util.Locale.ROOT,"%02x",value&255));return result.toString();
    }
    private static void stockSelection()throws Exception {
        Path root=temp(),source=client(root);write(source.resolve("Data/enUS/speech-enUS.MPQ"),mpq());
        write(source.resolve("Data/patch-extra.MPQ"),mpq());write(source.resolve("Fonts/ARIALN.TTF"),new byte[]{1,2,3});
        GameDataImporter importer=importer(root);GameDataImporter.Result imported=folder(importer,source,GameDataImporter.ImportKind.BASE_CLIENT);
        String overlayDigest=digest(imported.gameDirectory.resolve("Data/patch-extra.MPQ"));
        fails(()->StockClientSelection.apply(importer,imported.gameDirectory,imported.generation,Map.of("Data/patch-extra.MPQ","f".repeat(64)),"a".repeat(64),GameDataImporter.NO_PROGRESS,GameDataImporter.NEVER_CANCELLED),"wrong content identity");
        check(importer.resolveCurrent().equals(imported.gameDirectory),"rejected exclusion preserves active import");
        fails(()->StockClientSelection.apply(importer,imported.gameDirectory,imported.generation,Map.of("Data/patch-3.MPQ",overlayDigest),"a".repeat(64),GameDataImporter.NO_PROGRESS,GameDataImporter.NEVER_CANCELLED),"required stock patch cannot be excluded");
        AtomicBoolean cancelSelection=new AtomicBoolean();
        fails(()->StockClientSelection.apply(importer,imported.gameDirectory,imported.generation,Map.of("Data/patch-extra.MPQ",overlayDigest),"a".repeat(64),
            (path,bytes,total,count,files)->cancelSelection.set(true),cancelSelection::get),"interrupted stock selection");
        check(importer.resolveCurrent().equals(imported.gameDirectory),"interrupted selection cannot activate incomplete data");
        Path selected=StockClientSelection.apply(importer,imported.gameDirectory,imported.generation,Map.of("Data/patch-extra.MPQ",overlayDigest),"a".repeat(64),GameDataImporter.NO_PROGRESS,GameDataImporter.NEVER_CANCELLED);
        check(!selected.equals(imported.gameDirectory)&&importer.resolveCurrent().equals(selected),"completed stock selection atomically activates separate generation");
        check(!Files.exists(selected.resolve("Interface"))&&!Files.exists(selected.resolve("Fonts"))&&!Files.exists(selected.resolve("Data/patch-extra.MPQ")),"loose UI/font and audited optional archive are absent from stock view");
        for(String patch:List.of("patch.MPQ","patch-2.MPQ","patch-3.MPQ"))check(Files.exists(selected.resolve("Data/"+patch)),"stock Blizzard patch retained");
        check(Files.exists(imported.gameDirectory.resolve("Interface/AddOns/MyAddon/config.txt"))&&Files.exists(source.resolve("Data/patch-extra.MPQ"))&&digest(imported.gameDirectory.resolve("Data/patch-extra.MPQ")).equals(overlayDigest),"original source and imported generation unchanged");
        check(StockClientSelection.apply(importer,selected,selected.getParent().getFileName().toString(),Map.of(),"b".repeat(64),GameDataImporter.NO_PROGRESS,GameDataImporter.NEVER_CANCELLED).equals(selected),"unchanged stock selection avoids another copy");
    }
    // Representative ancillary names: the old user log omitted its rejected filename.
    private static void stockAncillaryImports() throws Exception {
        Path root=temp(), source=client(root);
        write(source.resolve("Data/enUS/speech-enUS.MPQ"),mpq());
        for(String name:List.of("Data/common-3.MPQ","Data/enUS/patch-enUS.MPQ","Data/enUS/patch-enUS-2.MPQ","Data/enUS/patch-enUS-3.MPQ"))write(source.resolve(name),mpq());
        List<String> ancillary=List.of("Data/Interface.MPQ","Data/wow-update-old.MpQ","Data/enUS/backup-locale-enUS.MPQ","Installer.MPQ","Data/installer.MPQ/help.txt");
        // These are deliberately invalid as MPQs; the engine never opens their names.
        for(String name:ancillary)write(source.resolve(name),("ignored fixture "+name).getBytes(StandardCharsets.UTF_8));
        write(source.resolve("Data/patch-unclassified.MPQ"),mpq());
        Path archive=zipTree(root,source);
        GameDataImporter fi=new GameDataImporter(root.resolve("folder-store")), zi=new GameDataImporter(root.resolve("zip-store"));
        GameDataImporter.Result a=folder(fi,source,GameDataImporter.ImportKind.BASE_CLIENT), b=zip(zi,archive);
        sameTree(source,a.gameDirectory);sameTree(a.gameDirectory,b.gameDirectory);
        StockClientCompatibility.Report report=StockClientCompatibility.inspect(a.gameDirectory,"enUS");report.requirePreparationInputs();
        check(report.candidateOverlays.equals(List.of("Data/patch-unclassified.MPQ")),"only the active unknown patch requires content inspection; inactive names/common-3/standard locale patches do not: "+report.candidateOverlays);
        Map<String,String> exclusions=new LinkedHashMap<>();for(String name:ancillary)exclusions.put(name,digest(a.gameDirectory.resolve(name)));
        Path selected=StockClientSelection.apply(fi,a.gameDirectory,a.generation,exclusions,"c".repeat(64),GameDataImporter.NO_PROGRESS,GameDataImporter.NEVER_CANCELLED);
        for(String name:ancillary)check(!Files.exists(selected.resolve(name))&&Files.exists(a.gameDirectory.resolve(name))&&Files.exists(source.resolve(name)),"ancillary excluded only from app-owned stock view: "+name);
        for(String name:List.of("Data/common-3.MPQ","Data/patch.MPQ","Data/patch-2.MPQ","Data/patch-3.MPQ","Data/enUS/patch-enUS-3.MPQ","Data/patch-unclassified.MPQ"))check(Files.exists(selected.resolve(name)),"active provider is retained unless content audit explicitly excludes it: "+name);
    }
    private static Path zipTree(Path root,Path source)throws Exception {
        List<String> names=new ArrayList<>();List<byte[]> data=new ArrayList<>();
        try(java.util.stream.Stream<Path> files=Files.walk(source)) {
            for(Path file:(Iterable<Path>)files.filter(Files::isRegularFile).sorted()::iterator){names.add(source.relativize(file).toString().replace('\\','/'));data.add(Files.readAllBytes(file));}
        }
        return zipEntries(root,names.toArray(new String[0]),data.toArray(new byte[0][]));
    }
    private static void sameTree(Path expected,Path actual)throws Exception {
        List<String> names=new ArrayList<>(),observed=new ArrayList<>();
        try(java.util.stream.Stream<Path> files=Files.walk(expected)){for(Path file:(Iterable<Path>)files.filter(Files::isRegularFile)::iterator)names.add(expected.relativize(file).toString());}
        try(java.util.stream.Stream<Path> files=Files.walk(actual)){for(Path file:(Iterable<Path>)files.filter(Files::isRegularFile)::iterator)observed.add(actual.relativize(file).toString());}
        java.util.Collections.sort(names);java.util.Collections.sort(observed);check(names.equals(observed),"equivalent logical inventory: "+names+" vs "+observed);
        for(String name:names)check(Arrays.equals(Files.readAllBytes(expected.resolve(name)),Files.readAllBytes(actual.resolve(name))),"equivalent bytes: "+name);
    }
    private static void wrapperMetadataImports()throws Exception {
        Path root=temp(),source=client(root),selected=root.resolve("selected"),wrapped=selected.resolve("ChromieCraft");Files.createDirectories(selected);Files.move(source,wrapped);
        write(selected.resolve("README.txt"),"client in ChromieCraft".getBytes(StandardCharsets.UTF_8));
        write(selected.resolve("__MACOSX/._ChromieCraft"),new byte[]{1,2});write(selected.resolve("__MACOSX/ChromieCraft/Data/._common.MPQ"),new byte[]{3,4});
        Path archive=zipTree(root,selected);
        Path a=folder(new GameDataImporter(root.resolve("folder-store")),selected,GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory,b=zip(new GameDataImporter(root.resolve("zip-store")),archive).gameDirectory;
        check(Files.exists(a.resolve("Wow.exe"))&&Files.exists(a.resolve("Data/common.MPQ")),"bounded folder root found despite sibling metadata");
        check(!Files.exists(a.resolve("ChromieCraft"))&&!Files.exists(b.resolve("__MACOSX")),"wrapper removed once and external metadata omitted");sameTree(wrapped,a);sameTree(a,b);
    }
    private static void renamedWrapperIdentity()throws Exception {
        Path root=temp(),selected=root.resolve("selected"),wrapped=selected.resolve("Wrapped");Files.createDirectories(selected);Files.move(client(root),wrapped);
        GameDataImporter im=importer(root);GameDataImporter.Result before=folder(im,selected,GameDataImporter.ImportKind.BASE_CLIENT);
        long originalMtime=Files.getLastModifiedTime(wrapped.resolve("Wow.exe")).toMillis();
        Path renamed=selected.resolve("Renamed");Files.move(wrapped,renamed);
        check(Files.getLastModifiedTime(renamed.resolve("Wow.exe")).toMillis()==originalMtime,"wrapper rename leaves file metadata unchanged");
        GameDataImporter.Result after=folder(im,selected,GameDataImporter.ImportKind.BASE_CLIENT);
        check(!after.generation.equals(before.generation)&&after.copiedFiles>0,"same selected container with changed original mapping cannot reuse completed identity");
        check(im.resolveCurrent().equals(after.gameDirectory)&&Files.exists(before.gameDirectory.resolve("Wow.exe"))&&Files.exists(renamed.resolve("Wow.exe")),"new mapping retains source and old generation");
        sameTree(renamed,after.gameDirectory);sameTree(before.gameDirectory,after.gameDirectory);
    }
    private static void mixedCaseImports()throws Exception {
        Path root=temp(),source=client(root);Files.move(source.resolve("Wow.exe"),source.resolve("wOw.ExE"));Files.move(source.resolve("Data"),source.resolve("dAtA"));
        Files.move(source.resolve("dAtA/enUS"),source.resolve("dAtA/eNuS"));Files.move(source.resolve("dAtA/common.MPQ"),source.resolve("dAtA/CoMmOn.mPq"));Files.move(source.resolve("dAtA/eNuS/locale-enUS.MPQ"),source.resolve("dAtA/eNuS/LoCaLe-EnUs.mPq"));
        write(source.resolve("dAtA/eNuS/SpEeCh-EnUs.MpQ"),mpq());Path archive=zipTree(root,source);
        Path a=folder(new GameDataImporter(root.resolve("folder-store")),source,GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory,b=zip(new GameDataImporter(root.resolve("zip-store")),archive).gameDirectory;
        sameTree(source,a);sameTree(a,b);StockClientCompatibility.inspect(a,"enUS").requirePreparationInputs();check(!Files.exists(a.resolve("data/dAtA")),"storage data prefix is separate from client Data");
    }
    private static void opaqueDocumentImport()throws Exception {
        Path root=temp(),source=client(root);Documents docs=new Documents();int next=0;
        try(java.util.stream.Stream<Path> files=Files.walk(source)){
            for(Path file:(Iterable<Path>)files.filter(Files::isRegularFile).sorted()::iterator){String relative=source.relativize(file).toString().replace('\\','/');docs.put("provider:opaque/../../token?doc="+(next++),"Client/"+relative,Files.readAllBytes(file),1234);}
        }
        docs.put("provider:README-token","README.txt",new byte[]{1},1234);docs.put("provider:metadata-token","__MACOSX/._Client",new byte[]{2},1234);
        Path imported=documentImport(importer(root),docs).gameDirectory;sameTree(source,imported);check(docs.opened==10&&docs.closed==10&&docs.finalChecks==1,"normalization preserves original opaque ID mappings and bounded source verification");
    }
    private static void dataOnlyImports()throws Exception {
        Path root=temp(),source=client(root).resolve("Data"),archive=zipTree(root,source);
        for(boolean useZip:List.of(false,true)) {
            GameDataImporter im=new GameDataImporter(root.resolve(useZip?"zip-store":"folder-store"));
            try{if(useZip)zip(im,archive);else folder(im,source,GameDataImporter.ImportKind.BASE_CLIENT);throw new AssertionError("Data-only selection accepted");}
            catch(IOException failure){String text=failure.getMessage().toLowerCase(java.util.Locale.ROOT);check(text.contains("parent")&&text.contains("data"),"parent-selection guidance: "+failure.getMessage());check(!text.contains("custom archives"),"Data-only standard archives are not misplaced custom content");}
            check(im.resolveCurrent()==null,"Data-only selection cannot publish");
        }
    }
    /** Custom clients bring their own executable (here without VERSIONINFO) and archives other tools wrote. */
    private static void customClientImports() throws Exception {
        Path root = temp(), source = client(root);
        byte[] exe = pe(12340); ByteBuffer.wrap(exe).order(ByteOrder.LITTLE_ENDIAN).putInt(0x98 + 112, 0).putInt(0x98 + 116, 0);
        write(source.resolve("Wow.exe"), exe);
        fails(() -> GameDataVerifier.verifyWowVersion(source.resolve("Wow.exe")), "fixture executable has no version resource");
        byte[] unknown = new byte[96]; Arrays.fill(unknown, (byte) 0x5a);
        write(source.resolve("Data/patch-Z.MPQ"), unknown);
        List<String> notes = new ArrayList<>();
        GameDataImporter.ProgressListener listener = new GameDataImporter.ProgressListener() {
            @Override public void onProgress(String path, long completedBytes, long totalBytes, int completedFiles, int totalFiles) { }
            @Override public void onNote(String phase, String note) { notes.add(phase + ": " + note); }
        };
        GameDataImporter im = importer(root);
        Path imported = im.importFolder(source, GameDataImporter.ImportKind.BASE_CLIENT, listener, GameDataImporter.NEVER_CANCELLED).gameDirectory;
        check(Arrays.equals(Files.readAllBytes(imported.resolve("Data/patch-Z.MPQ")), unknown) && Arrays.equals(Files.readAllBytes(imported.resolve("Wow.exe")), exe),
            "the custom executable and archive are imported unchanged");
        check(notes.stream().anyMatch(note -> note.contains("Data/patch-Z.MPQ kept as this client's own archive")), "and the unrecognised archive is noted: " + notes);
        Path overlay = root.resolve("overlay"); write(overlay.resolve("Data/patch-Y.MPQ"), unknown);
        fails(() -> folder(im, overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY), "custom content packages keep the archive header check");
        check(im.resolveCurrent().equals(imported), "the failed package leaves the client active");
    }
    private static void layoutSummary() throws Exception {
        List<String> paths = List.of("Wow.exe", "Data/common.MPQ", "Data/patch-Z.MPQ", "Data/patch-Y.MPQ/World/Maps/Custom/Custom.wdt",
            "Data/patch-Y.MPQ/Interface/\u0427\u0438\u0442\u0430\u0442\u044c.txt", "Data/World/Textures/a.blp", "Data/enUS/locale-enUS.MPQ", "SC2/readme.txt");
        List<Long> sizes = List.of(7L << 20, 3L << 30, 5L << 30, 1024L, 10L, 4096L, 1L << 30, 9L);
        String text = ClientLayoutSummary.describe(paths, sizes, Map.of("Data/patch-Z.MPQ", "Missing MPQ header: patch-Z.MPQ"));
        check(text.contains("client layout: 8 files") && text.contains("Wow.exe (7.0 MiB)") && text.contains("SC2/ 1 files"), "root and top level: " + text);
        check(text.contains("patch-Z.MPQ 5.0 GiB (kept; header not read: Missing MPQ header") && text.contains("common.MPQ 3.0 GiB\n"), "archive files: " + text);
        check(text.contains("patch-Y.MPQ/ [folder archive]") && text.contains("World/ [loose, outside archives]") && text.contains("enUS/ [locale]"), "Data folders: " + text);
        check(text.contains("at least 15 entries under Data") && text.contains("2 files in folder archives")
            && text.contains("1 Data names outside the extractors' ASCII name rule, for example Data/patch-Y.MPQ/Interface/"), "extractor facts: " + text);
        List<String> many = new ArrayList<>(); List<Long> manySizes = new ArrayList<>();
        for (int i = 0; i < 5000; i++) { many.add("Data/patch-" + i + ".MPQ"); manySizes.add(1L); many.add("Data/Folder" + i + "/x.blp"); manySizes.add(1L); }
        String bounded = ClientLayoutSummary.describe(many, manySizes, Map.of());
        check(bounded.length() <= ClientLayoutSummary.MAX_BYTES && bounded.contains("client layout: 10000 files"), "the summary stays bounded: " + bounded.length());
    }
    private static void ambiguousClientRoots()throws Exception {
        Path root=temp(),selected=root.resolve("selected");Files.createDirectories(selected);Files.move(client(root),selected.resolve("ClientA"));Path other=temp();Files.move(client(other),selected.resolve("ClientB"));Path archive=zipTree(root,selected);
        for(boolean useZip:List.of(false,true)){
            Path store=root.resolve(useZip?"zip-store":"folder-store");GameDataImporter im=new GameDataImporter(store);
            try{if(useZip)zip(im,archive);else folder(im,selected,GameDataImporter.ImportKind.BASE_CLIENT);throw new AssertionError("two complete roots accepted");}
            catch(IOException failure){String text=failure.getMessage().toLowerCase(java.util.Locale.ROOT);check(text.contains("ambiguous")||text.contains("multiple"),"precise ambiguity error: "+failure.getMessage());}
            check(im.resolveCurrent()==null,"ambiguous source cannot publish");try(java.util.stream.Stream<Path> generations=Files.list(store.resolve("generations"))){check(generations.findAny().isEmpty(),"ambiguity rejected before staging");}
        }
    }
    private static void essentialArchiveRollback()throws Exception {
        for(boolean useZip:List.of(false,true)){
            Path root=temp(),source=client(root);GameDataImporter im=importer(root);Path before=folder(im,source,GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory;write(source.resolve("Data/common.MPQ"),new byte[]{1,2,3});Path archive=zipTree(root,source);
            try{if(useZip)zip(im,archive);else folder(im,source,GameDataImporter.ImportKind.BASE_CLIENT);throw new AssertionError("malformed essential common.MPQ accepted");}
            catch(IOException failure){String text=failure.getMessage();check(text.contains("phase=file-verification")&&text.contains("detectedRoot=.")&&text.contains("observedPath=Data/common.MPQ")&&text.contains("normalizedPath=Data/common.MPQ")&&failure.getCause()!=null,"import failure retains phase/root/path/cause: "+text);}
            check(im.resolveCurrent().equals(before)&&Arrays.equals(Files.readAllBytes(before.resolve("Data/common.MPQ")),mpq()),"malformed essential import preserves active bytes");
        }
    }
    private static byte[] selectionCatalog() {
        ByteBuffer bytes = ByteBuffer.allocate(12 + 6 * 156).order(ByteOrder.LITTLE_ENDIAN);
        bytes.putInt(0x314d4845).putInt(1).putInt(6);
        int[] targets = {3, 15, 5199, 8, 0x80000000, 15};
        int[] values = {301, 0, 29999, 16, 51, 1};
        for (int kind = 0; kind < 6; kind++) {
            int at = 12 + kind * 156;
            bytes.position(at); bytes.putInt(0).putInt(kind).putInt(targets[kind]).putInt(values[kind]);
            bytes.putInt(-1).putInt((255 << 16) | 31).putInt(0);
            if (kind == 1 || kind == 5) bytes.put("Character\\Test.blp".getBytes(StandardCharsets.US_ASCII));
            if (kind == 3) bytes.put("1:0".getBytes(StandardCharsets.US_ASCII));
        }
        return bytes.array();
    }
    private static void selectionCatalogs() throws Exception {
        Path file = temp().resolve("catalog.bin"); byte[] valid = selectionCatalog();
        write(file, valid); GameDataVerifier.verifyKnownFile(file, "EsteriaNaga.bin");
        // The production reader's unsigned high-bit helmet mask and all six
        // record kinds are present. These are format fixtures, not game assets.
        for (int[] change : new int[][]{{0, 0}, {4, 2}, {8, 16385}, {12, 2}, {16, 6},
                {12 + 156 + 8, 16}, {12 + 2 * 156 + 12, 30000}, {12 + 16, 32}, {12 + 16, 256 << 16}}) {
            byte[] bad = valid.clone(); ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(change[0], change[1]);
            write(file, bad); fails(() -> GameDataVerifier.verifyKnownFile(file, "Data/patch-Z.MPQ/Esteria/EsteriaNaga.bin"), "invalid catalog field");
        }
        byte[] bad = valid.clone(); Arrays.fill(bad, 12 + 28, 12 + 156, (byte) 'x');
        write(file, bad); fails(() -> GameDataVerifier.verifyKnownFile(file, "EsteriaNaga.bin"), "unterminated catalog path");
        write(file, Arrays.copyOf(valid, valid.length - 1));
        fails(() -> GameDataVerifier.verifyKnownFile(file, "EsteriaNaga.bin"), "truncated record");
        write(file, Arrays.copyOf(valid, valid.length + 1));
        fails(() -> GameDataVerifier.verifyKnownFile(file, "EsteriaNaga.bin"), "undeclared trailing bytes");
    }
    private static void catalogUpdate() throws Exception {
        Path root = temp(), source = client(root), overlay = root.resolve("custom-package");
        byte[] original = selectionCatalog(); write(source.resolve("EsteriaNaga.bin"), original);
        GameDataImporter importer = importer(root);
        GameDataImporter.Result before = folder(importer, source, GameDataImporter.ImportKind.BASE_CLIENT);
        byte[] invalid = original.clone(); ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 2);
        Path replacement = overlay.resolve("EsteriaNaga.bin"); write(replacement, invalid);
        fails(() -> folder(importer, overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY), "unsupported catalog version");
        check(importer.resolveCurrent().equals(before.gameDirectory) &&
                Arrays.equals(Files.readAllBytes(before.gameDirectory.resolve("EsteriaNaga.bin")), original), "failed catalog update changed active data");
        long prior = Files.getLastModifiedTime(replacement).toMillis();
        byte[] corrected = original.clone(); ByteBuffer.wrap(corrected).order(ByteOrder.LITTLE_ENDIAN).putInt(12 + 12, 302);
        write(replacement, corrected); Files.setLastModifiedTime(replacement, FileTime.fromMillis(prior + 2000));
        GameDataImporter.Result after = folder(importer, overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY);
        check(!after.generation.equals(before.generation) &&
                Arrays.equals(Files.readAllBytes(after.gameDirectory.resolve("EsteriaNaga.bin")), corrected) &&
                Arrays.equals(Files.readAllBytes(before.gameDirectory.resolve("EsteriaNaga.bin")), original), "corrected catalog update did not preserve prior version");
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
    private static void versionResources() throws Exception {
        Path file = temp().resolve("Wow.exe"); Files.write(file, pe(12340)); GameDataVerifier.verifyWowVersion(file);
        Files.write(file, pe(12341)); fails(() -> GameDataVerifier.verifyWowVersion(file), "wrong build");
        byte[] loose = pe(12340); ByteBuffer.wrap(loose).order(ByteOrder.LITTLE_ENDIAN).putInt(512 + 16, 24);
        Files.write(file, loose); fails(() -> GameDataVerifier.verifyWowVersion(file), "version signature outside type16 resource");
        byte[] bad = pe(12340); ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(512 + 96, 0x9999);
        Files.write(file, bad); fails(() -> GameDataVerifier.verifyWowVersion(file), "out of bounds resource RVA");
    }
    private static void stockCompatibility() throws Exception {
        Path source = client(temp());
        StockClientCompatibility.Report missing = StockClientCompatibility.inspect(source, "enUS");
        check(missing.effectiveLocale.equals("enUS") && missing.errors.stream().anyMatch(error -> error.contains("Data/enUS/speech-enUS.MPQ")), "missing essential speech must be exact");
        fails(missing::requirePreparationInputs, "preparation rejects absent mandatory speech");
        write(source.resolve("Data/enUS/speech-enUS.MPQ"), mpq());
        write(source.resolve("Data/enUS/patch-enUS.MPQ"), mpq());
        write(source.resolve("Data/enUS/patch-enUS-2.MPQ"), mpq());
        write(source.resolve("Data/patch-Z.MPQ"), mpq());
        StockClientCompatibility.Report report = StockClientCompatibility.inspect(source, "frFR");
        report.requirePreparationInputs();
        check(report.effectiveLocale.equals("enUS") && report.installedLocales.equals(Arrays.asList("enUS")), "source locale rotation must match installed data");
        check(report.archiveEvidence.stream().anyMatch(row -> row.startsWith("Data/enUS/patch-enUS-2.MPQ;")) &&
                report.archiveEvidence.stream().noneMatch(row -> row.startsWith("Data/enUS/patch-enUS-3.MPQ;")),
                "report must distinguish a present numbered locale provider from an absent one");
        write(source.resolve("Data/enUS/patch-enUS-3.MPQ"), mpq());
        check(StockClientCompatibility.inspect(source, "enUS").archiveEvidence.stream()
                .anyMatch(row -> row.startsWith("Data/enUS/patch-enUS-3.MPQ;")), "report must record the third stock locale patch");
        check(report.candidateOverlays.equals(Arrays.asList("Data/patch-Z.MPQ")), "stock root and locale patches must not be classified as additional overlays");
        check(Files.exists(source.resolve("Data/patch.MPQ")) && Files.exists(source.resolve("Data/patch-2.MPQ")) && Files.exists(source.resolve("Data/patch-3.MPQ")) && Files.exists(source.resolve("Data/patch-Z.MPQ")), "inspection must preserve all source bytes");
        check(report.toText().contains("runtimeExecution=not demonstrated") && report.toText().contains("signedUi=not authenticated") && report.toText().contains("filename alone does not establish identity"), "report must distinguish observed bytes from content/runtime proof");
        write(source.resolve("Wow.exe"), pe(12341));
        check(StockClientCompatibility.inspect(source, "enUS").errors.stream().anyMatch(error -> error.contains("3.3.5.12341")), "version resource mismatch must remain an error");
        write(source.resolve("Wow.exe"), pe(12340));
        write(source.resolve("Data/enUS/speech-enUS.MPQ"), Arrays.copyOf(mpq(), 40));
        check(StockClientCompatibility.inspect(source, "enUS").errors.stream().anyMatch(error -> error.contains("speech-enUS.MPQ") && error.contains("Truncated")), "corrupt mandatory archive must identify its path");
        Files.delete(source.resolve("Data/patch-3.MPQ"));
        check(StockClientCompatibility.inspect(source, "enUS").errors.stream().anyMatch(error -> error.contains("Data/patch-3.MPQ")), "missing Blizzard patch-3 must remain an essential error");
        Path clean = client(temp());
        GameDataImporter.Result imported = folder(importer(clean.getParent()), clean, GameDataImporter.ImportKind.BASE_CLIENT);
        check(Files.readString(imported.gameDirectory.getParent().resolve(StockClientCompatibility.REPORT_NAME)).contains("speech-enUS.MPQ"), "completed import must retain useful structural failure evidence");
        for (int i = 0; i < 160; i++) write(clean.resolve("Data/patch-unclassified-" + i + ".MPQ"), mpq());
        StockClientCompatibility.Report bounded = StockClientCompatibility.inspect(clean, "enUS");
        check(bounded.toText().getBytes(StandardCharsets.UTF_8).length <= 8192 && bounded.toText().contains("detailsOmitted="), "large overlay inventory must produce bounded support text");
        check(bounded.toText().contains("Data/enUS/speech-enUS.MPQ") && bounded.toText().contains("unclassifiedOverlayCount=160"), "bounded report must prioritize exact essential failures and retain total inventory counts");
    }
    private static void mpqBounds() throws Exception {
        Path file = temp().resolve("base.MPQ"); Files.write(file, mpq()); GameDataVerifier.verifyMpq(file);
        Files.write(file, Arrays.copyOf(mpq(), 40)); fails(() -> GameDataVerifier.verifyMpq(file), "truncated table");
        byte[] bad = mpq(); ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(24, 3);
        Files.write(file, bad); fails(() -> GameDataVerifier.verifyMpq(file), "non power of two hash count");
        ByteBuffer wrapper = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN);
        wrapper.putInt(0, 0x1b51504d).putInt(8, 16).putInt(12, 16); wrapper.position(16); wrapper.put(mpq());
        Files.write(file, wrapper.array()); GameDataVerifier.verifyMpq(file);
        wrapper.putInt(8, 1000); Files.write(file, wrapper.array()); fails(() -> GameDataVerifier.verifyMpq(file), "userdata offset bounds");
        // Format1 counts are decoded lengths; table extents can be compressed. These
        // synthetic bytes qualify only header/extent handling, never table decoding.
        ByteBuffer v1 = ByteBuffer.allocate(68).order(ByteOrder.LITTLE_ENDIAN);
        v1.putInt(0, 0x1a51504d).putInt(4, 44).putInt(8, 0).putShort(12, (short) 1).putShort(14, (short) 3);
        v1.putInt(16, 44).putInt(20, 56).putInt(24, 1).putInt(28, 1);
        Files.write(file, v1.array()); GameDataVerifier.verifyMpq(file);
        // A high-block table may not point into the hash table.
        v1.putLong(32, 48); Files.write(file, v1.array());
        fails(() -> GameDataVerifier.verifyMpq(file), "extended table overlaps hash");
        v1.putLong(32, 0).putInt(20, 43); Files.write(file, v1.array());
        fails(() -> GameDataVerifier.verifyMpq(file), "reversed v1 table ordering");
    }
    private static void folderCommit() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root);
        GameDataImporter.Result result = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT);
        check(result.copiedFiles == 10 && result.reusedFiles == 0, "all initial files copied");
        check(im.resolveCurrent().equals(result.gameDirectory), "active data points at validated generation");
        GameDataImporter.Result repeat = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT);
        check(repeat.copiedBytes == 0 && repeat.reusedFiles == 10 && repeat.generation.equals(result.generation), "repeat avoids hashing/copying");
    }
    private static void resume() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root); AtomicBoolean cancel = new AtomicBoolean();
        fails(() -> im.importFolder(source, GameDataImporter.ImportKind.BASE_CLIENT, (p,b,t,n,f) -> { if (n == 3) cancel.set(true); }, cancel::get), "cancel");
        check(im.resolveCurrent() == null, "interrupted first import must not publish");
        GameDataImporter.Result result = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT);
        check(result.reusedFiles == 3 && result.copiedFiles == 7, "resume only copies remaining files");
    }
    private static void overlayRollback() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root);
        Path old = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory;
        Path overlay = root.resolve("overlay"); write(overlay.resolve("Data/patch-3.MPQ"), new byte[]{1,2,3});
        fails(() -> folder(im, overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY), "bad patch MPQ");
        check(im.resolveCurrent().equals(old), "failed update must keep old pointer");
        check(Arrays.equals(Files.readAllBytes(old.resolve("Data/patch-3.MPQ")), mpq()), "old archive is unchanged");
    }
    private static void journalRecovery() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root); AtomicBoolean cancel = new AtomicBoolean();
        fails(() -> im.importFolder(source, GameDataImporter.ImportKind.BASE_CLIENT, (p,b,t,n,f) -> { if (n == 3) cancel.set(true); }, cancel::get), "cancel");
        Path generation;
        try (java.util.stream.Stream<Path> dirs = Files.list(root.resolve("store/generations"))) { generation = dirs.findFirst().orElseThrow(AssertionError::new); }
        Files.write(generation.resolve("journal.tsv"), "unfinished-record".getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        Path changed = generation.resolve("data/Data/common-2.MPQ");
        Files.write(changed, new byte[]{1,2,3});
        GameDataImporter.Result result = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT);
        check(result.reusedFiles == 2 && result.copiedFiles == 8, "partial journal and staged size mismatch must be recopied safely");
        check(Arrays.equals(Files.readAllBytes(result.gameDirectory.resolve("Data/common-2.MPQ")), mpq()), "recopied archive restored");
    }
    private static void overlaySuccess() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root);
        Path old = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory;
        Path overlay = root.resolve("overlay"); write(overlay.resolve("interface/addons/myaddon/config.txt"), "new config".getBytes(StandardCharsets.UTF_8));
        Path next = folder(im, overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY).gameDirectory;
        check(!next.equals(old), "new generation after overlay");
        check(new String(Files.readAllBytes(old.resolve("Interface/AddOns/MyAddon/config.txt")), StandardCharsets.UTF_8).equals("old config"), "hardlinks not mutated in place");
        check(new String(Files.readAllBytes(next.resolve("Interface/AddOns/MyAddon/config.txt")), StandardCharsets.UTF_8).equals("new config"), "case-matched overlay replaced file");
        GameDataImporter.Result repeat = folder(im, overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY);
        check(repeat.gameDirectory.equals(next) && repeat.copiedBytes == 0, "repeated same overlay avoids another generation");
    }
    private static void overlayLayout() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root);
        Path before = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory;
        String[] paths = {"patch-Z.MPQ", "patch-Z.MPQ/Esteria/EsteriaNaga.bin", "Wrapped/Data/patch-Z.MPQ", "Esteria/EsteriaNaga.bin"};
        for (int i = 0; i < paths.length; i++) {
            Path overlay = root.resolve("bad-" + i); write(overlay.resolve(paths[i]), paths[i].endsWith(".MPQ") ? mpq() : selectionCatalog());
            try {
                im.importFolder(overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY, (p,b,t,n,f) -> { throw new AssertionError("misplaced content copied"); }, GameDataImporter.NEVER_CANCELLED);
                throw new AssertionError("misplaced content accepted: " + paths[i]);
            } catch (IOException expected) {
                check(expected.getMessage().contains(i == 3 ? "Loose Esteria" : i == 2 ? "wrapper" : "under Data/"), "precise layout correction");
            }
            check(im.resolveCurrent().equals(before), "misplaced overlay changed active import");
        }
        write(source.resolve("patch-Z.MPQ"), mpq());
        Path active = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory;
        check(Files.exists(active.resolve("patch-Z.MPQ")) && Files.exists(source.resolve("patch-Z.MPQ")), "inert root archive is retained by base import and original source is preserved");
        check(!StockClientCompatibility.inspect(active, "enUS").candidateOverlays.contains("patch-Z.MPQ"), "unused root archive is not an active patch provider");
        for (String path : new String[]{"Wrapped/Data/patch-Z.MPQ", "Data/MyPack.MPQ", "Data/enUS/MyPack.MPQ", "Data/Retail/patch-Z.MPQ", "Wrapped/EsteriaServerData/manifest.properties"}) {
            Path mixed = root.resolve("mixed-" + Math.abs(path.hashCode()));
            write(mixed.resolve("Interface/AddOns/Useful/a.lua"), new byte[]{1});
            write(mixed.resolve(path), path.endsWith(".MPQ") ? mpq() : serverManifest("overlay"));
            fails(() -> im.importFolder(mixed, GameDataImporter.ImportKind.CONTENT_OVERLAY,
                    (p,b,t,n,f) -> { throw new AssertionError("provably misplaced mixed content copied"); }, GameDataImporter.NEVER_CANCELLED), "mixed supported and misplaced content");
            check(im.resolveCurrent().equals(active), "legitimate UI file masked an unused archive or wrapped server package");
        }
    }
    private static void overlayRoutes() throws Exception {
        Path root = temp(), source = client(root), overlay = root.resolve("routes"); GameDataImporter im = importer(root);
        folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT);
        write(overlay.resolve("Data/patch-MyPack.MPQ"), mpq());
        write(overlay.resolve("Data/enUS/patch-enUS-Zcustom.MPQ"), mpq());
        write(overlay.resolve("Data/patch-Z.MPQ/Esteria/EsteriaNaga.bin"), selectionCatalog());
        write(overlay.resolve("Data/patch-Z.MPQ/Character/Custom.blp"), new byte[]{1,2,3});
        write(overlay.resolve("Data/patch-Z.MPQ/World/Data/nested.blp"), new byte[]{5});
        write(overlay.resolve("Data/patch-Z.MPQ/EsteriaServerData/virtual.bin"), new byte[]{6});
        write(overlay.resolve("Data/enUS/patch-enUS-Folder.MPQ/World/Data/nested.blp"), new byte[]{7});
        write(overlay.resolve("Data/Retail/models/local.bin"), new byte[]{8});
        write(overlay.resolve("EsteriaNagaTextures.bin"), new byte[]{7,8});
        write(overlay.resolve("Fonts/FRIZQT__.TTF"), new byte[]{3});
        write(overlay.resolve("Interface/AddOns/MyAddon/config.txt"), new byte[]{4});
        GameDataImporter.Result result = folder(im, overlay, GameDataImporter.ImportKind.CONTENT_OVERLAY);
        try (java.util.stream.Stream<Path> files = Files.walk(overlay)) {
            for (Path file : (Iterable<Path>)files.filter(Files::isRegularFile)::iterator)
                check(Arrays.equals(Files.readAllBytes(file), Files.readAllBytes(result.gameDirectory.resolve(overlay.relativize(file)))), "custom route lost bytes");
        }
    }
    private static byte[] serverManifest(String mode) {
        return ("format=1\nscope=esteria-user-supplied-server-data\nserverRevision=f35f04d01689f034778e3474b3c820092f51e461\nclientBuild=12340\nmode=" + mode +
                "\nprovenance=user-supplied-format-checked\nclientProviderOrderSha256=none\n").getBytes(StandardCharsets.US_ASCII);
    }
    private static byte[] dbc(int fields, int stride) {
        return ByteBuffer.allocate(20 + stride + 1).order(ByteOrder.LITTLE_ENDIAN).putInt(0x43424457).putInt(1).putInt(fields).putInt(stride).putInt(1).array();
    }
    private static Path serverOverlay(Path root, String table) throws Exception {
        Path namespace = root.resolve("EsteriaServerData");
        write(namespace.resolve("manifest.properties"), serverManifest("overlay"));
        write(namespace.resolve("data/dbc/" + table + ".dbc"), dbc(1,4));
        write(namespace.resolve("data/dbc-continuations/" + table + ".dbc1-custom"), dbc(1,4));
        return root;
    }
    private static void serverReplacement() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root);
        folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT);
        Path old = folder(im, serverOverlay(root.resolve("old-package"), "Old"), GameDataImporter.ImportKind.CONTENT_OVERLAY).gameDirectory;
        Path update = serverOverlay(root.resolve("new-package"), "New"); AtomicBoolean cancelled = new AtomicBoolean();
        fails(() -> im.importFolder(update, GameDataImporter.ImportKind.CONTENT_OVERLAY,
                (p,b,t,n,f) -> { if (n == 1) cancelled.set(true); }, cancelled::get), "interrupted namespace replacement");
        check(im.resolveCurrent().equals(old) && Files.exists(old.resolve("EsteriaServerData/data/dbc/Old.dbc")), "interrupted update mutated old namespace");
        GameDataImporter.Result next = folder(im, update, GameDataImporter.ImportKind.CONTENT_OVERLAY);
        check(next.reusedFiles == 1 && next.copiedFiles == 2, "reserved namespace copy did not resume journaled file");
        check(Files.exists(next.gameDirectory.resolve("EsteriaServerData/data/dbc/New.dbc")) &&
                !Files.exists(next.gameDirectory.resolve("EsteriaServerData/data/dbc/Old.dbc")) &&
                !Files.exists(next.gameDirectory.resolve("EsteriaServerData/data/dbc-continuations/Old.dbc1-custom")), "obsolete namespace leaked into replacement");
        check(Files.exists(old.resolve("EsteriaServerData/data/dbc/Old.dbc")), "old generation was changed");
        Path ordinary = root.resolve("ordinary"); write(ordinary.resolve("Fonts/font.ttf"), new byte[]{1});
        Path inherited = folder(im, ordinary, GameDataImporter.ImportKind.CONTENT_OVERLAY).gameDirectory;
        check(Files.exists(inherited.resolve("EsteriaServerData/data/dbc/New.dbc")), "unrelated content update lost reserved data");
    }
    private static void serverRollback() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root);
        Path active = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory;
        for (String problem : new String[]{"missing-manifest", "wrong-server", "duplicate-key", "extra-blank", "bom", "bad-dbc", "mismatched-continuation", "unknown-group", "unknown-file", "wrong-case", "overlay-map", "unicode-file", "unicode-directory", "deep-directory"}) {
            Path update = serverOverlay(root.resolve(problem), "Test"), namespace = update.resolve("EsteriaServerData");
            Path manifest = namespace.resolve("manifest.properties");
            if (problem.equals("missing-manifest")) Files.delete(manifest);
            if (problem.equals("wrong-server")) Files.writeString(manifest, new String(serverManifest("overlay"), StandardCharsets.US_ASCII).replace("f35f04d01689f034778e3474b3c820092f51e461", "0".repeat(40)));
            if (problem.equals("duplicate-key")) Files.writeString(manifest, new String(serverManifest("overlay"), StandardCharsets.US_ASCII).replace("clientBuild=12340", "format=1"));
            if (problem.equals("extra-blank")) Files.writeString(manifest, new String(serverManifest("overlay"), StandardCharsets.US_ASCII) + "\n");
            if (problem.equals("bom")) Files.writeString(manifest, "\ufeff" + new String(serverManifest("overlay"), StandardCharsets.US_ASCII));
            if (problem.equals("bad-dbc")) Files.write(namespace.resolve("data/dbc/Test.dbc"), new byte[]{1,2});
            if (problem.equals("mismatched-continuation")) Files.write(namespace.resolve("data/dbc-continuations/Test.dbc1-custom"), dbc(2,8));
            if (problem.equals("unknown-group")) write(namespace.resolve("data/private/token.txt"), new byte[]{1});
            if (problem.equals("unknown-file")) write(namespace.resolve("data/dbc/account.txt"), new byte[]{1});
            if (problem.equals("wrong-case")) Files.move(namespace, update.resolve("esteriaserverdata"));
            if (problem.equals("overlay-map")) write(namespace.resolve("data/maps/0000000.map"), ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).putInt(0x5350414d).putInt(9).putInt(12340).array());
            if (problem.equals("unicode-file")) write(namespace.resolve("data/dbc/Tést.dbc"), dbc(1,4));
            if (problem.equals("unicode-directory")) write(namespace.resolve("data/dbc/é/Test.dbc"), dbc(1,4));
            if (problem.equals("deep-directory")) write(namespace.resolve("data/dbc/" + "nested/".repeat(16) + "Test.dbc"), dbc(1,4));
            fails(() -> folder(im, update, GameDataImporter.ImportKind.CONTENT_OVERLAY), problem);
            check(im.resolveCurrent().equals(active), "invalid server package changed active pointer: " + problem);
        }
    }
    private static Path completeServerPackage(Path root) throws Exception {
        Path namespace = serverOverlay(root, "Test").resolve("EsteriaServerData");
        write(namespace.resolve("manifest.properties"), serverManifest("complete"));
        write(namespace.resolve("data/maps/0000000.map"), ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).putInt(0x5350414d).putInt(9).putInt(12340).array());
        write(namespace.resolve("data/vmaps/000.vmtree"), "VMAP_4.8".getBytes(StandardCharsets.US_ASCII));
        write(namespace.resolve("data/mmaps/000.mmap"), new byte[28]);
        write(namespace.resolve("data/mmaps/0000000.mmtile"), ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN).putInt(0x4d4d4150).putInt(7).putInt(20).putInt(4).array());
        write(namespace.resolve("data/Cameras/test.m2"), ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0x3032444d).putInt(264).array());
        return root;
    }
    private static void serverComplete() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root);
        Path active = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory;
        for (String problem : new String[]{"missing-camera", "wrong-map-build", "overlapping-map", "wrong-vmap", "wrong-mmap-size", "wrong-mmtile-payload", "wrong-camera"}) {
            Path update = completeServerPackage(root.resolve(problem)), namespace = update.resolve("EsteriaServerData");
            if (problem.equals("missing-camera")) Files.delete(namespace.resolve("data/Cameras/test.m2"));
            if (problem.equals("wrong-map-build")) Files.write(namespace.resolve("data/maps/0000000.map"), ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).putInt(0x5350414d).putInt(9).putInt(12341).array());
            if (problem.equals("overlapping-map")) Files.write(namespace.resolve("data/maps/0000000.map"), ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN).putInt(0x5350414d).putInt(9).putInt(12340).putInt(44).putInt(8).putInt(48).putInt(4).array());
            if (problem.equals("wrong-vmap")) Files.write(namespace.resolve("data/vmaps/000.vmtree"), "VMAP_4.7".getBytes(StandardCharsets.US_ASCII));
            if (problem.equals("wrong-mmap-size")) Files.write(namespace.resolve("data/mmaps/000.mmap"), new byte[29]);
            if (problem.equals("wrong-mmtile-payload")) Files.write(namespace.resolve("data/mmaps/0000000.mmtile"), ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN).putInt(0x4d4d4150).putInt(7).putInt(20).putInt(5).array());
            if (problem.equals("wrong-camera")) Files.write(namespace.resolve("data/Cameras/test.m2"), new byte[8]);
            fails(() -> folder(im, update, GameDataImporter.ImportKind.CONTENT_OVERLAY), problem);
            check(im.resolveCurrent().equals(active), "incomplete or corrupt complete package changed active pointer");
        }
        Path valid = completeServerPackage(root.resolve("valid"));
        String crlf = new String(serverManifest("complete"), StandardCharsets.US_ASCII).replace("\n", "\r\n");
        Files.writeString(valid.resolve("EsteriaServerData/manifest.properties"), crlf, StandardCharsets.US_ASCII);
        GameDataImporter.Result installed = folder(im, valid, GameDataImporter.ImportKind.CONTENT_OVERLAY);
        check(ContentPackageLayout.inspectServerManifest(installed.gameDirectory).mode.equals("complete"), "complete package did not activate");
        check(folder(im, valid, GameDataImporter.ImportKind.CONTENT_OVERLAY).copiedBytes == 0, "identical reserved import copied again");
    }
    private static void serverManifestBinding() throws Exception {
        Path root = temp(); check(ContentPackageLayout.inspectServerManifest(root) == null, "absent namespace should be absent");
        serverOverlay(root, "Test");
        ContentPackageLayout.ServerManifest first = ContentPackageLayout.inspectServerManifest(root);
        check(first.equals(ContentPackageLayout.inspectServerManifest(root)) && first.manifestBytes == serverManifest("overlay").length && first.manifestSha256.matches("[0-9a-f]{64}"), "manifest binding is unstable");
        Path manifest = root.resolve("EsteriaServerData/manifest.properties");
        Files.writeString(manifest, new String(serverManifest("overlay"), StandardCharsets.US_ASCII).replace("clientProviderOrderSha256=none", "clientProviderOrderSha256=" + "1".repeat(64)));
        check(!first.equals(ContentPackageLayout.inspectServerManifest(root)), "manifest change was not bound");
        Files.write(manifest, new byte[2049]); fails(() -> ContentPackageLayout.inspectServerManifest(root), "oversized manifest");
        Files.write(manifest, serverManifest("overlay"));
        Path other = temp(), alias = other.resolve("alias"); Files.createSymbolicLink(alias, root);
        fails(() -> ContentPackageLayout.inspectServerManifest(alias), "linked imported root");
        Path namespace = root.resolve("EsteriaServerData"), moved = root.resolve("preserved-server-data"); Files.move(namespace, moved); Files.createSymbolicLink(namespace, moved);
        fails(() -> ContentPackageLayout.inspectServerManifest(root), "linked namespace");
    }
    private static void serverContinuationManifest() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root);
        Path active = folder(im, source, GameDataImporter.ImportKind.BASE_CLIENT).gameDirectory;
        String[] invalid = {"../Test.dbc1-custom", "/Test.dbc1-custom", "Test.dbc1-missing", "nested/../Test.dbc1-custom",
                "nested//Test.dbc1-custom", "./Test.dbc1-custom", "C:Test.dbc1-custom", "nested\\Test.dbc1-custom",
                "Test.dbc1-custom\u000bTest.dbc1-custom", "Test.dbc1-custom\rTest.dbc1-custom", "Tést.dbc1-custom"};
        for (int i = 0; i < invalid.length; i++) {
            Path update = serverOverlay(root.resolve("unsafe-order-" + i), "Test");
            write(update.resolve("EsteriaServerData/data/dbc-continuations/wxl-dbc.manifest"), (invalid[i] + "\n").getBytes(StandardCharsets.UTF_8));
            fails(() -> folder(im, update, GameDataImporter.ImportKind.CONTENT_OVERLAY), "unsafe or absent continuation manifest file");
            check(im.resolveCurrent().equals(active), "invalid continuation manifest changed active import");
        }
        Path nested = serverOverlay(root.resolve("nested-manifest"), "Test");
        write(nested.resolve("EsteriaServerData/data/dbc-continuations/nested/wxl-dbc.manifest"), "Test.dbc1-custom\n".getBytes(StandardCharsets.US_ASCII));
        fails(() -> folder(im, nested, GameDataImporter.ImportKind.CONTENT_OVERLAY), "nested continuation manifest");
        check(im.resolveCurrent().equals(active), "nested continuation manifest changed active import");
        Path ambiguous = serverOverlay(root.resolve("ambiguous-order"), "Test");
        write(ambiguous.resolve("EsteriaServerData/data/dbc-continuations/nested/Test.dbc1-custom"), dbc(1,4));
        fails(() -> folder(im, ambiguous, GameDataImporter.ImportKind.CONTENT_OVERLAY), "unordered-map continuation tie");
        check(im.resolveCurrent().equals(active), "ambiguous continuation order changed active import");
        Path continuationRoot = ambiguous.resolve("EsteriaServerData/data/dbc-continuations");
        write(continuationRoot.resolve("Test.dbc2-a"), dbc(1,4));
        write(continuationRoot.resolve("Test.dbc1-a"), dbc(1,4));
        write(continuationRoot.resolve("wxl-dbc.manifest"), ("# source tier precedes explicit positions\r\n\tTest.dbc2-a \r\nTest.dbc1-custom\n" +
                "nested/Test.dbc1-custom\nTest.dbc1-custom\nTest.dbc1-a\n").getBytes(StandardCharsets.US_ASCII));
        GameDataImporter.Result ordered = folder(im, ambiguous, GameDataImporter.ImportKind.CONTENT_OVERLAY);
        check(!ordered.gameDirectory.equals(active) && Files.exists(ordered.gameDirectory.resolve("EsteriaServerData/data/dbc-continuations/nested/Test.dbc1-custom")), "explicit continuation positions did not resolve the tie");
        Path bounded = serverOverlay(root.resolve("bounded-order"), "Test");
        byte[] lines = new byte[1 << 20]; Arrays.fill(lines, (byte)'\n');
        write(bounded.resolve("EsteriaServerData/data/dbc-continuations/wxl-dbc.manifest"), lines);
        GameDataImporter.Result manyLines = folder(im, bounded, GameDataImporter.ImportKind.CONTENT_OVERLAY);
        check(Files.size(manyLines.gameDirectory.resolve("EsteriaServerData/data/dbc-continuations/wxl-dbc.manifest")) == 1L << 20, "bounded manifest with many empty lines was not streamed safely");
    }
    private static void zipWrapper() throws Exception {
        Path root = temp(), source = client(root), archive = root.resolve("client.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive)); java.util.stream.Stream<Path> paths = Files.walk(source)) {
            for (Path file : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) {
                zip.putNextEntry(new ZipEntry("WoW335/" + source.relativize(file).toString().replace('\\', '/'))); Files.copy(file, zip); zip.closeEntry();
            }
        }
        GameDataImporter.Result result = zip(importer(root), archive); check(result.copiedFiles == 10, "single wrapper removed");
        check(Files.exists(result.gameDirectory.resolve("Wow.exe")), "client is at generation root");
    }
    private static Path zipEntries(Path root, String[] names, byte[][] data) throws Exception {
        Path file = root.resolve("inputs-" + System.nanoTime() + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (int i = 0; i < names.length; i++) {
                CRC32 crc = new CRC32(); crc.update(data[i]); ZipEntry entry = new ZipEntry(names[i]);
                entry.setMethod(ZipEntry.STORED); entry.setSize(data[i].length); entry.setCompressedSize(data[i].length); entry.setCrc(crc.getValue());
                zip.putNextEntry(entry); zip.write(data[i]); zip.closeEntry();
            }
        }
        return file;
    }
    private static void zip64() throws Exception {
        Path root = temp(), source = client(root), archive = root.resolve("zip64.zip");
        List<String> names = new ArrayList<>(); List<byte[]> content = new ArrayList<>();
        try (java.util.stream.Stream<Path> paths = Files.walk(source)) {
            for (Path file : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) { names.add(source.relativize(file).toString().replace('\\', '/')); content.add(Files.readAllBytes(file)); }
        }
        byte[] original = Files.readAllBytes(zipEntries(root, names.toArray(new String[0]), content.toArray(new byte[0][])));
        ByteBuffer input = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN);
        int end = original.length - 22, count = Short.toUnsignedInt(input.getShort(end + 10));
        long centralSize = Integer.toUnsignedLong(input.getInt(end + 12)), centralOffset = Integer.toUnsignedLong(input.getInt(end + 16));
        ByteBuffer output = ByteBuffer.allocate(original.length + 76).order(ByteOrder.LITTLE_ENDIAN); output.put(original, 0, end);
        output.putInt(0x06064b50).putLong(44).putShort((short)45).putShort((short)45).putInt(0).putInt(0).putLong(count).putLong(count).putLong(centralSize).putLong(centralOffset);
        output.putInt(0x07064b50).putInt(0).putLong(end).putInt(1);
        output.putInt(0x06054b50).putShort((short)0).putShort((short)0).putShort((short)0xffff).putShort((short)0xffff).putInt(-1).putInt(-1).putShort((short)0);
        Files.write(archive, output.array());
        check(zip(importer(root), archive).copiedFiles == 10, "ZIP64 end metadata accepted");
    }
    private static void zipPaths() throws Exception {
        for (String name : new String[]{"../escape", "/absolute", "C:/escape", "dir\\escape", "dir/../escape", "dir//file"}) {
            Path root = temp(), archive = zipEntries(root, new String[]{name}, new byte[][]{new byte[]{1}});
            fails(() -> zip(importer(root), archive), name);
        }
        Path root = temp(), archive = zipEntries(root, new String[]{"Data/x", "data/X"}, new byte[][]{new byte[0], new byte[0]});
        fails(() -> zip(importer(root), archive), "case duplicate");
        Path dirs = zipEntries(root, new String[]{"Data/x", "data/y"}, new byte[][]{new byte[0], new byte[0]});
        fails(() -> zip(importer(root), dirs), "case directory ambiguity");
        Path collision = zipEntries(root, new String[]{"Data", "Data/x"}, new byte[][]{new byte[0], new byte[0]});
        fails(() -> zip(importer(root), collision), "file parent collision");
        // Explicit directory spelling must participate even when all file paths
        // consistently use a different case; their names alone are unambiguous.
        Path source = client(root); List<String> names = new ArrayList<>(); List<byte[]> data = new ArrayList<>();
        names.add("Data/"); data.add(new byte[0]);
        try (java.util.stream.Stream<Path> files = Files.walk(source)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                String name = source.relativize(file).toString().replace('\\', '/');
                names.add(name.startsWith("Data/") ? "data/" + name.substring(5) : name); data.add(Files.readAllBytes(file));
            }
        }
        Path explicitCase = zipEntries(root, names.toArray(new String[0]), data.toArray(new byte[0][]));
        try { zip(importer(root), explicitCase); throw new AssertionError("explicit Data/ versus data/file ambiguity accepted"); }
        catch (IOException failure) { check(failure.getMessage().toLowerCase(java.util.Locale.ROOT).contains("capital"), "explicit ZIP directory collision gives its true reason: " + failure.getMessage()); }
    }
    private static void zipCorruption() throws Exception {
        Path root = temp(), source = client(root);
        List<String> names = new ArrayList<>(); List<byte[]> content = new ArrayList<>();
        try (java.util.stream.Stream<Path> paths = Files.walk(source)) {
            for (Path file : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) { names.add(source.relativize(file).toString().replace('\\', '/')); content.add(Files.readAllBytes(file)); }
        }
        Path archive = zipEntries(root, names.toArray(new String[0]), content.toArray(new byte[0][]));
        byte[] bytes = Files.readAllBytes(archive); ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int payload = 30 + Short.toUnsignedInt(header.getShort(26)) + Short.toUnsignedInt(header.getShort(28));
        bytes[payload] ^= 0x7f; Files.write(archive, bytes);
        try { zip(importer(root), archive); throw new AssertionError("CRC corruption accepted"); }
        catch (IOException expected) { check(expected.getMessage().contains("Truncated or corrupt source"), "CRC must be checked after valid inventory: " + expected.getMessage()); }
        Files.write(archive, Arrays.copyOf(bytes, bytes.length - 12)); fails(() -> zip(importer(root), archive), "truncated directory");
    }
    private static void zipSymlink() throws Exception {
        Path root = temp(), archive = zipEntries(root, new String[]{"link"}, new byte[][]{"../../outside".getBytes(StandardCharsets.UTF_8)});
        byte[] bytes = Files.readAllBytes(archive); ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int at = 0; at <= bytes.length - 46; at++) if (b.getInt(at) == 0x02014b50) { b.putShort(at + 4, (short) 0x0314); b.putInt(at + 38, 0120777 << 16); break; }
        Files.write(archive, bytes); fails(() -> zip(importer(root), archive), "Unix symlink");
    }
    private static void folderSafety() throws Exception {
        Path root = temp(), source = client(root); Files.createSymbolicLink(source.resolve("link"), root.resolve("outside"));
        fails(() -> folder(importer(root), source, GameDataImporter.ImportKind.BASE_CLIENT), "source symlink");
        Files.delete(source.resolve("link")); AtomicBoolean changed = new AtomicBoolean();
        fails(() -> importer(root).importFolder(source, GameDataImporter.ImportKind.BASE_CLIENT, (p,b,t,n,f) -> {
            if (p.equals("Data/common-2.MPQ") && changed.compareAndSet(false, true)) try { Files.setLastModifiedTime(source.resolve(p), FileTime.fromMillis(System.currentTimeMillis() + 10000)); } catch (IOException e) { throw new RuntimeException(e); }
        }, GameDataImporter.NEVER_CANCELLED), "source mtime changed during copy");
    }
    private static void sizeLimits() throws Exception {
        Path root = temp(), archive = zipEntries(root, new String[]{"huge"}, new byte[][]{new byte[64]});
        GameDataImporter im = new GameDataImporter(root.resolve("store"), new GameDataImporter.Limits(10, 32, 128));
        fails(() -> zip(im, archive), "per-file bound");
    }
    private static void concurrency() throws Exception {
        Path root = temp(), source = client(root); GameDataImporter im = importer(root); AtomicBoolean checked = new AtomicBoolean();
        im.importFolder(source, GameDataImporter.ImportKind.BASE_CLIENT, (p,b,t,n,f) -> {
            if (checked.compareAndSet(false, true)) try {
                try { folder(importer(root), source, GameDataImporter.ImportKind.BASE_CLIENT); throw new AssertionError("concurrent import accepted"); }
                catch (IOException expected) { }
            } catch (Exception e) { throw new RuntimeException(e); }
        }, GameDataImporter.NEVER_CANCELLED);
        check(checked.get(), "lock tested while first import active");
    }
    private static void boundedStreaming() throws Exception {
        Path root = temp(), source = client(root), large = source.resolve("Data/streaming-fixture.bin");
        try {
            try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(large.toFile(), "rw")) { file.setLength(64L * 1024 * 1024); }
            GameDataImporter.Result result = folder(importer(root), source, GameDataImporter.ImportKind.BASE_CLIENT);
            check(Files.size(result.gameDirectory.resolve("Data/streaming-fixture.bin")) == 64L * 1024 * 1024, "large file copied without whole-file allocation");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.deleteIfExists(path);
            }
        }
    }
    private static final class Documents implements GameDataImporter.InputSource {
        final List<GameDataImporter.InputEntry> entries = new ArrayList<>();
        final Map<String, byte[]> bytes = new LinkedHashMap<>();
        final Map<String, Long> modified = new LinkedHashMap<>();
        int snapshots, opened, closed, finalChecks;
        boolean changedRoot, truncateStreams;
        public String identity() { return "content://test-provider/tree/client"; }
        public List<GameDataImporter.InputEntry> snapshot(GameDataImporter.Cancellation cancellation) { snapshots++; return entries; }
        public InputStream open(GameDataImporter.InputEntry entry) {
            opened++;
            byte[] contents = bytes.get(entry.id);
            return new ByteArrayInputStream(contents, 0, truncateStreams ? Math.max(0, contents.length - 1) : contents.length) {
                @Override public void close() throws IOException { closed++; super.close(); }
            };
        }
        public void verifyUnchanged(GameDataImporter.InputEntry entry) throws IOException {
            byte[] data = bytes.get(entry.id);
            if (data == null || data.length != entry.size || modified.get(entry.id) != entry.modifiedMillis) throw new IOException("Document changed");
        }
        public void verifySnapshot(List<GameDataImporter.InputEntry> snapshot) throws IOException {
            finalChecks++; if (changedRoot) throw new IOException("Document root changed");
            try { snapshot.clear(); throw new AssertionError("snapshot must be immutable"); } catch (UnsupportedOperationException expected) { }
        }
        void put(String id, String path, byte[] data, long time) {
            entries.add(new GameDataImporter.InputEntry(id, path, data.length, time)); bytes.put(id, data); modified.put(id, time);
        }
    }
    private static Documents documents(Path root, String prefix, long time) throws Exception {
        Path source = client(root); Documents docs = new Documents();
        try (java.util.stream.Stream<Path> paths = Files.walk(source)) {
            for (Path file : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) {
                String relative = source.relativize(file).toString().replace('\\', '/');
                docs.put("document:" + relative, prefix + relative, Files.readAllBytes(file), time);
            }
        }
        return docs;
    }
    private static GameDataImporter.Result documentImport(GameDataImporter importer, Documents documents) throws IOException {
        return importer.importSource(documents, GameDataImporter.ImportKind.BASE_CLIENT, GameDataImporter.NO_PROGRESS, GameDataImporter.NEVER_CANCELLED);
    }
    private static void documentSource() throws Exception {
        Path root = temp(); Documents docs = documents(root, "SelectedClient/", 1234); GameDataImporter im = importer(root);
        GameDataImporter.Result result = documentImport(im, docs);
        check(docs.snapshots == 1 && docs.opened == 10 && docs.closed == 10 && docs.finalChecks == 1, "one inventory, bounded streams closed, final source check");
        check(Files.exists(result.gameDirectory.resolve("Wow.exe")), "wrapper stripped without altering source document mapping");
        GameDataImporter.Result repeated = documentImport(im, docs);
        check(repeated.copiedBytes == 0 && repeated.generation.equals(result.generation) && docs.opened == 10, "stable provider identities avoid rereading assets");
    }
    private static void documentResume() throws Exception {
        Path root = temp(); Documents docs = documents(root, "", 1234); GameDataImporter im = importer(root); AtomicBoolean cancelled = new AtomicBoolean();
        fails(() -> im.importSource(docs, GameDataImporter.ImportKind.BASE_CLIENT, (p,b,t,n,f) -> { if (n == 4) cancelled.set(true); }, cancelled::get), "document cancellation");
        check(im.resolveCurrent() == null && docs.opened == docs.closed, "cancel closes streams and preserves pointer");
        GameDataImporter.Result result = documentImport(im, docs);
        check(result.reusedFiles == 4 && result.copiedFiles == 6 && docs.opened == 10, "document resume skips four finished files");
    }
    private static void documentMutation() throws Exception {
        Path root = temp(); Documents docs = documents(root, "", 1234); GameDataImporter im = importer(root); AtomicBoolean changed = new AtomicBoolean();
        fails(() -> im.importSource(docs, GameDataImporter.ImportKind.BASE_CLIENT, (p,b,t,n,f) -> {
            if (changed.compareAndSet(false, true)) {
                String id = "document:" + p; byte[] replacement = docs.bytes.get(id).clone(); replacement[0] ^= 1;
                docs.bytes.put(id, replacement); docs.modified.put(id, 5678L);
            }
        }, GameDataImporter.NEVER_CANCELLED), "metadata changed during document read");
        check(im.resolveCurrent() == null, "changed provider source never publishes");
        Path other = temp(); Documents moved = documents(other, "", 1234); moved.changedRoot = true;
        fails(() -> documentImport(importer(other), moved), "changed provider root");
        Path truncatedRoot = temp(); Documents truncated = documents(truncatedRoot, "", 1234); truncated.truncateStreams = true;
        fails(() -> documentImport(importer(truncatedRoot), truncated), "provider stream shorter than reported document size");
    }
    private static void documentValidation() throws Exception {
        Path root = temp(); Documents docs = documents(root, "", 0); GameDataImporter im = importer(root);
        GameDataImporter.Result first = documentImport(im, docs), second = documentImport(im, docs);
        check(!first.generation.equals(second.generation) && second.copiedFiles == 10, "unversioned documents never reuse old source assumptions");
        Documents duplicate = documents(temp(), "", 1234); GameDataImporter.InputEntry entry = duplicate.entries.get(0);
        duplicate.entries.add(new GameDataImporter.InputEntry(entry.id, "different", entry.size, entry.modifiedMillis));
        fails(() -> documentImport(importer(temp()), duplicate), "duplicate opaque IDs");
        Documents unknown = new Documents(); unknown.entries.add(new GameDataImporter.InputEntry("id", "Data/file", -1, 1234));
        fails(() -> documentImport(importer(temp()), unknown), "unknown document size");
        Documents unsafe = new Documents(); unsafe.put("id", "../escape", new byte[0], 1234);
        fails(() -> documentImport(importer(temp()), unsafe), "provider path traversal");
    }
    private static void incompleteInventory() throws Exception {
        Path root = temp(); Documents incomplete = documents(root, "", 1234);
        incomplete.entries.removeIf(entry -> entry.relativePath.equals("Data/lichking.MPQ"));
        GameDataImporter im = importer(root);
        fails(() -> documentImport(im, incomplete), "missing required archive caught by snapshot layout");
        check(incomplete.opened == 0 && im.resolveCurrent() == null, "no partial copy for a visibly incomplete client");
    }
    private static void metadataBudget() throws Exception {
        // Owner report at cdd957a: the fixed 16 MiB estimate refused a 52,446-file custom client. The
        // default now admits any inventory the app's memory holds; explicit budgets keep their cap.
        StringBuilder longName = new StringBuilder(); for (int i = 0; i < 200; i++) longName.append('a');
        GameDataImporter.MetadataBudget unbounded = new GameDataImporter.MetadataBudget();
        for (int i = 0; i < 10_000; i++) unbounded.add("Data/" + longName + "/asset-" + i + ".bin", "provider:" + longName + i, false);
        check(unbounded.estimatedBytes() > GameDataImporter.MetadataBudget.DEFAULT_MAX_BYTES, "the default admits more than the former fixed estimate");
        GameDataImporter.MetadataBudget budget = new GameDataImporter.MetadataBudget(GameDataImporter.MetadataBudget.DEFAULT_MAX_BYTES);
        int accepted = 0;
        try {
            for (; accepted < 10_000; accepted++) budget.add("Data/" + longName + "/asset-" + accepted + ".bin", "provider:" + longName + accepted, false);
            throw new AssertionError("metadata budget was not enforced");
        } catch (IOException expected) {
            check(expected.getMessage().contains("memory budget") && accepted < 5000, "long names trigger a clear bounded inventory error");
            check(budget.estimatedBytes() <= GameDataImporter.MetadataBudget.DEFAULT_MAX_BYTES, "budget never overruns");
        }
        try { new GameDataImporter.MetadataBudget(GameDataImporter.MetadataBudget.DEFAULT_MAX_BYTES + 1); throw new AssertionError("odd fixed budgets stay invalid"); }
        catch (IllegalArgumentException expected) { }
        Path root = temp(), source = client(root);
        GameDataImporter.Limits small = new GameDataImporter.Limits(200_000, 32L << 30, 256L << 30, 8192);
        GameDataImporter folder = new GameDataImporter(root.resolve("small-folder"), small);
        try { folder(folder, source, GameDataImporter.ImportKind.BASE_CLIENT); throw new AssertionError("folder inventory budget ignored"); }
        catch (IOException expected) { check(expected.getMessage().contains("memory budget"), "folder rejects metadata before copying"); }
        Documents docs = documents(temp(), "", 1234);
        try { documentImport(new GameDataImporter(root.resolve("small-documents"), small), docs); throw new AssertionError("document inventory budget ignored"); }
        catch (IOException expected) { check(expected.getMessage().contains("memory budget") && docs.opened == 0, "provider metadata rejected before opening streams"); }
        Path archive = root.resolve("many-names.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (int i = 0; i < 50; i++) { zip.putNextEntry(new ZipEntry("Data/" + longName + "/entry-" + i)); zip.closeEntry(); }
        }
        try { zip(new GameDataImporter(root.resolve("small-zip"), small), archive); throw new AssertionError("ZIP metadata budget ignored"); }
        catch (IOException expected) { check(expected.getMessage().contains("memory budget"), "central-directory budget rejects before ZipFile materialization"); }
    }
}
