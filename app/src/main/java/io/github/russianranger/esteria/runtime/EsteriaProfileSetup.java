package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import io.github.russianranger.esteria.BuildConfig;
import io.github.russianranger.esteria.core.runtime.install.EmbeddedArchiveCache;
import io.github.russianranger.esteria.core.runtime.install.RuntimeInstaller;
import io.github.russianranger.esteria.core.runtime.install.RuntimePackagePlan;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import io.github.russianranger.esteria.core.runtime.process.ProotLaunch;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Installs the Esteria profile's server bundle from the APK: the programs, the content and the
 * map tools built from the profile's pinned EsteriaWoW source (tools/esteria_profile_bundle.py).
 * The bundle descriptor's SHA-256 is compiled into the build; every archive and required file is
 * pinned by it. The runtimes land in the profile-owned runtime directories, so they are parked
 * with the profile. Preparation executes nothing.
 */
public final class EsteriaProfileSetup implements ServerPackage {
    public enum Component {
        PROGRAMS("programs", "server-programs-arm64", "server-programs.archive", "/esteria-server-programs"),
        CONTENT("content", "server-content-arm64", "server-content.archive", "/esteria-server-content"),
        EXTRACTORS("extractors", "server-extractors-arm64", "server-extractors.archive", "/esteria-server-extractors");
        final String key, packageId, asset, guestMount;
        Component(String key, String packageId, String asset, String guestMount) {
            this.key = key; this.packageId = packageId; this.asset = asset; this.guestMount = guestMount;
        }
    }
    static final String PREFIX = "profiles/esteria-custom/";
    private static final int MAX_DESCRIPTOR = 4 << 20;

    private final Context context;
    private final AssetManager assets;
    private final Path root;
    private final Map<Component, RuntimePackagePlan> plans = new EnumMap<>(Component.class);
    public final String serverRevision, clientRevision, sourceLockSha256, buildRun;
    public final int questLogSlots;
    private final io.github.russianranger.esteria.core.profile.ServerRecipe recipe;

    public static boolean packaged() { return BuildConfig.ESTERIA_PROFILE_PACKAGED; }

    public EsteriaProfileSetup(Context context, Path root) throws IOException {
        this(context, root, io.github.russianranger.esteria.core.profile.ServerProfile.ESTERIA.recipe());
    }

    /** The bundle under another recipe for the same server (its own settings, the same programs and content). */
    public EsteriaProfileSetup(Context context, Path root, io.github.russianranger.esteria.core.profile.ServerRecipe recipe) throws IOException {
        if (!packaged()) throw new IOException("This build does not include the Esteria custom profile");
        if (!root.equals(context.getFilesDir().getCanonicalFile().toPath()))
            throw new IOException("The Esteria profile requires private canonical application storage");
        this.context = context.getApplicationContext(); this.root = root;
        this.recipe = recipe;
        assets = this.context.getAssets();
        byte[] raw = asset(PREFIX + "profile-bundle.json", MAX_DESCRIPTOR);
        if (!sha256(raw).equals(BuildConfig.ESTERIA_BUNDLE_SHA256))
            throw new IOException("Esteria profile bundle differs from the one this build pinned");
        try {
            JSONObject bundle = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            if (bundle.getInt("formatVersion") != 1 || !"esteria-profile-server-bundle".equals(bundle.getString("scope")) ||
                    !"esteria-custom".equals(bundle.getString("profile")) || bundle.getBoolean("androidRuntimeQualified") ||
                    bundle.getBoolean("gameplayQualified") || bundle.getBoolean("sqlExecuted"))
                throw new IOException("Unexpected Esteria profile bundle scope");
            serverRevision = revision(bundle.getString("serverRevision"));
            clientRevision = revision(bundle.getString("clientRevision"));
            sourceLockSha256 = hash(bundle.getString("sourceLockSha256"));
            buildRun = bundle.getString("buildRun");
            questLogSlots = bundle.getJSONObject("compatibility").getInt("quest_log_slots");
            if (!serverRevision.equals(BuildConfig.ESTERIA_SERVER_REVISION) || questLogSlots != recipe.questLogSlots)
                throw new IOException("Esteria profile bundle revision or quest capacity differs");
            JSONObject archives = bundle.getJSONObject("archives");
            for (Component component : Component.values()) {
                JSONObject entry = archives.getJSONObject(component.key), archive = entry.getJSONObject("archive");
                JSONObject required = entry.getJSONObject("requiredFiles");
                Map<String, RuntimePackagePlan.RequiredFile> files = new TreeMap<>();
                long largest = 1;
                for (Iterator<String> names = required.keys(); names.hasNext(); ) {
                    String name = names.next(); JSONObject pin = required.getJSONObject(name);
                    long bytes = pin.getLong("bytes");
                    files.put(name, new RuntimePackagePlan.RequiredFile(bytes, hash(pin.getString("sha256")), pin.optInt("elfMachine", 0), 0));
                    largest = Math.max(largest, bytes);
                }
                long entries = entry.getLong("entries"), fileBytes = entry.getLong("fileBytes");
                RuntimePackagePlan.Limits limits = new RuntimePackagePlan.Limits((int) Math.min(100000, Math.max(entries, 1)),
                        1L << 30, Math.max(fileBytes, 1L << 30), 512, 32L << 20);
                plans.put(component, new RuntimePackagePlan(component.packageId, sourceLockSha256, archive.getString("file"),
                        archive.getLong("bytes"), hash(archive.getString("sha256")), entries, fileBytes, limits, files));
                try (AssetFileDescriptor descriptor = assets.openFd(PREFIX + component.asset)) {
                    if (descriptor.getLength() != archive.getLong("bytes"))
                        throw new IOException("Esteria " + component.key + " archive is not stored as pinned APK bytes");
                }
            }
        } catch (JSONException | IllegalArgumentException error) {
            throw new IOException("Invalid Esteria profile bundle", error);
        }
    }

    @Override public io.github.russianranger.esteria.core.profile.ServerRecipe recipe() { return recipe; }
    @Override public String serverRevision() { return serverRevision; }
    @Override public EsteriaProfileSetup mapTools() { return this; }

    /** Installs or reuses each runtime; resumable through the embedded archive cache. */
    @Override public void prepare(RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        prepare(progress, cancelled, Component.values());
    }

    /** Some of the runtimes only: another recipe's profile uses the map tools and nothing else of this bundle. */
    void prepare(RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled, Component... components) throws IOException {
        for (Component component : components) {
            RuntimePackagePlan plan = plans.get(component);
            RuntimeInstaller installer = installer(component);
            if (installer.resolveCurrent(plan) != null) continue;
            Path cache = root.resolve("runtime-embedded-cache").resolve("esteria-" + component.packageId);
            Path archive = new EmbeddedArchiveCache(cache).obtain(plan.archiveName, plan.archiveBytes, plan.archiveSha256,
                    offset -> openArchive(component, plan.archiveBytes, offset), progress, cancelled);
            installer.install(archive, plan, progress, cancelled);
        }
    }

    @Override public boolean prepared() throws IOException {
        for (Component component : Component.values()) if (current(component) == null) return false;
        return true;
    }

    public Path current(Component component) throws IOException { return installer(component).resolveCurrent(plans.get(component)); }

    public RuntimePackagePlan plan(Component component) { return plans.get(component); }

    /** The pinned SHA-256 of one installed file, from the verified bundle descriptor. */
    public String requiredSha256(Component component, String name) throws IOException {
        RuntimePackagePlan.RequiredFile file = plans.get(component).required.get(name);
        if (file == null) throw new IOException("The Esteria " + component.key + " runtime pins no " + name);
        return file.sha256;
    }

    /**
     * Read-only guest views of the installed programs and content. When the person chose the server
     * built on this device (Server builds), its programs folder stands in for the bundled programs;
     * the bundled runtime stays installed underneath.
     */
    @Override public List<ProotLaunch.Mount> serverMounts() throws IOException {
        List<ProotLaunch.Mount> mounts = new ArrayList<>();
        for (Component component : new Component[]{Component.PROGRAMS, Component.CONTENT}) {
            Path installed = current(component);
            if (installed == null) throw new IOException("Prepare the Esteria profile runtimes first");
            Path built = component == Component.PROGRAMS
                ? io.github.russianranger.esteria.serverbuild.ServerBuild.programsOverride(root, serverRevision) : null;
            mounts.add(new ProotLaunch.Mount(built != null ? built : installed, component.guestMount));
        }
        return Collections.unmodifiableList(mounts);
    }

    private RuntimeInstaller installer(Component component) throws IOException {
        return new RuntimeInstaller(root.resolve("runtimes").resolve(component.packageId));
    }

    private InputStream openArchive(Component component, long bytes, long offset) throws IOException {
        AssetFileDescriptor descriptor = assets.openFd(PREFIX + component.asset); InputStream stream = null;
        try {
            if (offset < 0 || offset > bytes || descriptor.getLength() != bytes) throw new IOException("Invalid Esteria archive resume offset");
            stream = descriptor.createInputStream(); long remaining = offset;
            while (remaining > 0) {
                long count = stream.skip(remaining);
                if (count > 0) remaining -= count;
                else if (stream.read() < 0) throw new IOException("Truncated Esteria archive");
                else remaining--;
            }
            return stream;
        } catch (IOException | RuntimeException error) { if (stream != null) stream.close(); else descriptor.close(); throw error; }
    }

    private byte[] asset(String name, int maximum) throws IOException {
        try (InputStream input = assets.open(name); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) != -1; ) {
                if (output.size() + count > maximum) throw new IOException("Esteria profile metadata exceeds its bound");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    static boolean regular(Path path) { return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS); }

    private static String revision(String value) throws IOException {
        if (value == null || !value.matches("[0-9a-f]{40}")) throw new IOException("Invalid source revision");
        return value;
    }

    private static String hash(String value) throws IOException {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw new IOException("Invalid SHA-256 pin");
        return value;
    }

    static String sha256(byte[] bytes) throws IOException {
        try {
            StringBuilder text = new StringBuilder(64);
            for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) text.append(String.format(Locale.ROOT, "%02x", value & 255));
            return text.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 unavailable", impossible); }
    }
}
