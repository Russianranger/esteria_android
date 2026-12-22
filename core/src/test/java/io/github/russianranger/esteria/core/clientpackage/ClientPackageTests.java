package io.github.russianranger.esteria.core.clientpackage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Client packages: what their descriptor must say, imports that match it to the byte, the owner's word and a profile's choice. */
public final class ClientPackageTests {
    private static final String REVISION = "f54f5c1a" + "0".repeat(32);

    public static void main(String[] args) throws Exception {
        descriptors();
        importsAndChoices();
        System.out.println("ClientPackageTests passed");
    }

    private static Map<String, byte[]> files(boolean translator) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("client-runtime/client-arm64.archive", "client".getBytes(StandardCharsets.UTF_8));
        files.put("client-runtime/provider.json", "{}".getBytes(StandardCharsets.UTF_8));
        files.put("client-runtime/NOTICE.txt", "notice".getBytes(StandardCharsets.UTF_8));
        if (translator) for (String name : new String[]{"bundle.json", "provider.json", "shader-tools-arm64.archive"}) files.put("shader-tools/" + name, name.getBytes(StandardCharsets.UTF_8));
        return files;
    }

    private static String descriptor(Map<String, byte[]> files, int quests, int bags) throws IOException {
        StringBuilder pins = new StringBuilder();
        for (Map.Entry<String, byte[]> file : files.entrySet())
            pins.append(pins.length() == 0 ? "" : ", ").append("\"").append(file.getKey()).append("\": {\"bytes\": ").append(file.getValue().length).append(", \"sha256\": \"")
                .append(ClientPackage.hex(ClientPackage.sha256().digest(file.getValue()))).append("\"}");
        return "{\"formatVersion\": 1, \"scope\": \"esteria-client-bundle\", \"profile\": \"esteria-custom\", \"clientRevision\": \"" + REVISION + "\", \"sourceLockSha256\": \"" + "1".repeat(64)
            + "\", \"requiredWineArchiveSha256\": \"" + "2".repeat(64) + "\", \"protocol\": {\"build\": 12340, \"container_slots\": " + bags + ", \"max_class_id\": 32, \"quest_slots\": " + quests
            + "}, \"shaderTools\": {\"clientRevision\": \"" + REVISION + "\", \"inputLockSha256\": \"" + "3".repeat(64) + "\", \"toolManifestSha256\": \"" + "4".repeat(64) + "\"}, \"files\": {" + pins + "}}";
    }

    private static ClientPackage parse(String text) throws IOException { return ClientPackage.parse(text.getBytes(StandardCharsets.UTF_8)); }

    private static void descriptors() throws Exception {
        String good = descriptor(files(true), 1000, 254);
        ClientPackage esteria = parse(good);
        check(esteria.ownTranslator && esteria.fits(1000, 254) && !esteria.fits(25, 36) && esteria.files.size() == 6 && esteria.id.length() == 64
            && esteria.label().equals("Esteria client f54f5c1 (1000 quests, bags of 254)"), esteria.label());
        check(!parse(descriptor(files(false), 25, 36)).ownTranslator, "a client that uses the app's translator");
        fails(() -> parse(good.replace("esteria-client-bundle", "native-client-v2")), "cannot run this kind of client package (native-client-v2, format 1)");
        fails(() -> parse(good.replace("\"formatVersion\": 1", "\"formatVersion\": 2")), "format 2");
        fails(() -> parse("{}"), "it names none");
        fails(() -> parse(good.replace("12340", "8606")), "another game version");
        fails(() -> parse(good.replace(REVISION, "main")), "clientRevision");
        fails(() -> parse(good.replace("client-runtime/NOTICE.txt", "../NOTICE.txt")), "where none belongs");
        fails(() -> parse(good.replace("client-runtime/provider.json", "client-runtime/other.json")), "has no client-runtime/provider.json");
        fails(() -> parse(good.replace("shader-tools/bundle.json", "shader-tools/else.json")), "incomplete");
    }

    private static Path zip(Path target, String prefix, Map<String, byte[]> files, String descriptor) throws IOException {
        try (OutputStream output = Files.newOutputStream(target); ZipOutputStream zip = new ZipOutputStream(output)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) { zip.putNextEntry(new ZipEntry(prefix + file.getKey())); zip.write(file.getValue()); zip.closeEntry(); }
            if (descriptor != null) { zip.putNextEntry(new ZipEntry(prefix + "client-bundle.json")); zip.write(descriptor.getBytes(StandardCharsets.UTF_8)); zip.closeEntry(); }
        }
        return target;
    }

    private static void importsAndChoices() throws Exception {
        Path root = Files.createTempDirectory("client-packages").toRealPath();
        ClientPackageStore store = new ClientPackageStore(root);
        check(store.list().isEmpty() && ClientPackageStore.chosen(root) == null, "nothing imported");
        Map<String, byte[]> files = files(true);
        String descriptor = descriptor(files, 1000, 254);
        fails(() -> store.add(zip(root.resolve("none.zip"), "", files, null), null), "not a client package");
        Map<String, byte[]> changed = new LinkedHashMap<>(files); changed.put("client-runtime/client-arm64.archive", "clienT".getBytes(StandardCharsets.UTF_8));
        fails(() -> store.add(zip(root.resolve("changed.zip"), "", changed, descriptor), null), "differs from its descriptor");
        Map<String, byte[]> more = new LinkedHashMap<>(files); more.put("client-runtime/extra.dll", new byte[1]);
        fails(() -> store.add(zip(root.resolve("more.zip"), "", more, descriptor), null), "does not list");
        Map<String, byte[]> fewer = new LinkedHashMap<>(files); fewer.remove("client-runtime/NOTICE.txt");
        fails(() -> store.add(zip(root.resolve("fewer.zip"), "", fewer, descriptor), null), "lacks client-runtime/NOTICE.txt");
        check(store.list().isEmpty(), "a refused package leaves nothing");
        ClientPackage added = store.add(zip(root.resolve("good.zip"), "esteria-client-bundle/", files, descriptor), null);
        check(store.list().size() == 1 && store.get(added.id).clientRevision.equals(REVISION) && Files.isRegularFile(store.folder(added).resolve("shader-tools/provider.json")), "stored");
        check(store.add(root.resolve("good.zip"), null).id.equals(added.id), "the same package again");
        fails(() -> { ClientPackageStore.choose(root, added); return null; }, "Allow this client package first");
        store.allow(added);
        ClientPackageStore.choose(root, added);
        check(ClientPackageStore.chosen(root).id.equals(added.id), "the profile plays with it");
        Files.write(store.folder(added).resolve("client-runtime/provider.json"), "{ }".getBytes(StandardCharsets.UTF_8));
        fails(() -> ClientPackageStore.chosen(root), "incomplete; import it again");
        check(store.list().isEmpty(), "an incomplete package is not offered");
        store.add(root.resolve("good.zip"), null);
        fails(() -> ClientPackageStore.chosen(root), "Allow the client package");
        ClientPackageStore.choose(root, null);
        check(ClientPackageStore.chosen(root) == null, "back to the app's own");
        store.remove(added);
        fails(() -> store.get(added.id), "not on this device");
    }

    private interface Body { Object run() throws Exception; }
    private static void fails(Body body, String expected) {
        try { body.run(); }
        catch (Exception error) {
            if (error.getMessage() == null || !error.getMessage().contains(expected)) throw new AssertionError("expected \"" + expected + "\", got " + error);
            return;
        }
        throw new AssertionError("accepted: " + expected);
    }
    private static void check(boolean condition, String what) { if (!condition) throw new AssertionError(what); }
}
