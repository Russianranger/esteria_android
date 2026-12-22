package io.github.russianranger.esteria.runtime;

import android.content.Context;
import io.github.russianranger.esteria.BuildConfig;
import io.github.russianranger.esteria.core.runtime.install.ClientLaunchView;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.windowsclient.WindowsClientFolder;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What runs a server's own Windows client: the runner (runtime/windows_client.py) and the Direct3D 9 layer it
 * installs into the client's Wine prefix, both from this APK. The x86 translators are part of the packaged Wine.
 */
public final class WindowsClientSetup {
    private static final Set<String> HELPERS = Set.of("windows_client.py");
    private static final String LAYERS = "windows-client-layers", PREPARED = "prepared.txt";
    private final Context context;
    private final Path root;

    public WindowsClientSetup(Context context, Path root) { this.context = context.getApplicationContext(); this.root = root; }

    public static boolean packaged() {
        return BuildConfig.WINDOWS_CLIENT_PACKAGED && BuildConfig.PROOT_PACKAGED && BuildConfig.GUEST_BRIDGES_PACKAGED && BuildConfig.TURNIP_PACKAGED;
    }

    /** The runner and layers as installed, and the one client they are for. */
    public static final class Launch {
        public final WindowsClientFolder client;
        public final String digest, locale;
        /** Identifies the runner, the layers and the Wine they were installed for. */
        final String tools;
        public final Path helpers, layers;
        public final ClientLaunchView.BundledAddOns addOns;
        private Launch(WindowsClientFolder client, String digest, String locale, String tools, Path helpers, Path layers, ClientLaunchView.BundledAddOns addOns) {
            this.client = client; this.digest = digest; this.locale = locale; this.tools = tools; this.helpers = helpers; this.layers = layers; this.addOns = addOns;
        }
    }

    /** Installs the runner and its layers and binds them to the client the owner allowed, checked by its digest now. */
    public Launch prepare(WindowsClientFolder client, String locale, ClientLaunchView.BundledAddOns addOns, String wineArchive,
            RuntimeWork.Cancellation cancelled) throws IOException {
        if (!packaged()) throw new IOException("This build does not include what servers' own Windows clients need");
        String digest = client.sha256();
        if (!WindowsClientFolder.allowed(root.resolve("state")).same(client, digest))
            throw new IOException(client.name() + " in the linked folder is new or has changed. Allow it in Setup → 2 Client first.");
        Path store = GuestHelperAssets.directory(root, "runtimes/windows-client");
        Path helpers = GuestHelperAssets.directory(store, "helpers");
        String generation = GuestHelperAssets.install(context, "windows-client", helpers, HELPERS);
        Path layers = installLayers(GuestHelperAssets.directory(store, "layers"), cancelled);
        return new Launch(client, digest, locale, generation + " " + layers.getFileName() + " " + wineArchive, helpers.resolve(generation), layers, addOns);
    }

    /** Whether the client's Wine prefix was completed with exactly these tools; the runner itself checks again. */
    static boolean prefixPrepared(Path work, Launch launch) {
        try {
            Path record = work.resolve("windows-client").resolve(PREPARED);
            return Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS) && Files.size(record) < 1024 &&
                launch.tools.equals(new String(Files.readAllBytes(record), StandardCharsets.UTF_8).trim());
        } catch (IOException unreadable) { return false; }
    }
    static void recordPrefix(Path work, Launch launch) throws IOException {
        Path folder = work.resolve("windows-client"), pending = Files.createTempFile(folder, ".prepared", ".tmp");
        try {
            Files.write(pending, (launch.tools + "\n").getBytes(StandardCharsets.UTF_8));
            Files.move(pending, folder.resolve(PREPARED), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(pending); }
    }
    /** Whether a prefix exists for this profile at all; for the setup steps, which only read. */
    public static boolean prefixRecorded(Path root) {
        return Files.isRegularFile(root.resolve("state/client-work/windows-client").resolve(PREPARED), LinkOption.NOFOLLOW_LINKS);
    }

    private Path installLayers(Path store, RuntimeWork.Cancellation cancelled) throws IOException {
        byte[] descriptor = asset(LAYERS + "/layers.json", 64 << 10);
        String generation = hash(descriptor);
        if (BuildConfig.WINDOWS_CLIENT_LAYERS_SHA256.isEmpty() || !generation.equals(BuildConfig.WINDOWS_CLIENT_LAYERS_SHA256))
            throw new IOException("The Direct3D layer differs from this build's");
        Path folder = GuestHelperAssets.directory(store, generation);
        try {
            JSONObject files = new JSONObject(new String(descriptor, StandardCharsets.UTF_8)).getJSONObject("files");
            for (Iterator<String> names = files.keys(); names.hasNext();) {
                String name = names.next(); JSONObject pin = files.getJSONObject(name);
                if (!name.matches("(x32/|x64/)?[A-Za-z0-9._-]{1,64}") || name.contains("..")) throw new IOException("Invalid Direct3D layer file");
                if (cancelled != null && cancelled.isCancelled()) throw new RuntimeWork.CancelledException();
                int slash = name.indexOf('/');
                Path target = (slash < 0 ? folder : GuestHelperAssets.directory(folder, name.substring(0, slash))).resolve(name.substring(slash + 1));
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.size(target) == pin.getLong("bytes") && hash(Files.readAllBytes(target)).equals(pin.getString("sha256"))) continue;
                byte[] bytes = asset(LAYERS + "/" + name, 32 << 20);
                if (bytes.length != pin.getLong("bytes") || !hash(bytes).equals(pin.getString("sha256"))) throw new IOException("The Direct3D layer in this app is damaged: " + name);
                Path pending = Files.createTempFile(folder, ".layer", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try (OutputStream output = Files.newOutputStream(pending)) { output.write(bytes); }
                Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (JSONException invalid) { throw new IOException("Invalid Direct3D layer descriptor", invalid); }
        return folder;
    }

    private byte[] asset(String name, int maximum) throws IOException {
        try (InputStream input = context.getAssets().open(name); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] block = new byte[1 << 16];
            for (int count; (count = input.read(block)) != -1;) {
                if (output.size() + count > maximum) throw new IOException("An app file is larger than expected: " + name);
                output.write(block, 0, count);
            }
            return output.toByteArray();
        }
    }
    private static String hash(byte[] bytes) throws IOException {
        try {
            StringBuilder text = new StringBuilder(64);
            for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) text.append(String.format(Locale.ROOT, "%02x", value & 255));
            return text.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 unavailable", impossible); }
    }
}
