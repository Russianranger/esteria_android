package io.github.russianranger.esteria.runtime;

import android.content.Context;
import android.content.res.AssetManager;
import io.github.russianranger.esteria.BuildConfig;
import io.github.russianranger.esteria.core.clientpackage.ClientPackage;
import io.github.russianranger.esteria.core.clientpackage.ClientPackageStore;
import io.github.russianranger.esteria.core.runtime.install.EmbeddedArchiveCache;
import io.github.russianranger.esteria.core.runtime.install.ClientLaunchView;
import io.github.russianranger.esteria.core.runtime.install.LocalAccountHandoff;
import io.github.russianranger.esteria.core.runtime.install.RuntimeInstaller;
import io.github.russianranger.esteria.core.runtime.install.RuntimePackagePlan;
import io.github.russianranger.esteria.core.runtime.install.RuntimeWork;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Iterator;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Installs the source-matched reconstructed PE files, separately from imported game data.
 * The stock client, or a build of the newer client pinned by its bundle descriptor: the Esteria
 * profile's with the 1000-slot quest protocol (profiles/esteria-custom/), or the one for servers that
 * keep the ordinary 3.3.5a layout (profiles/standard-client/), which uses the Esteria build's shader
 * translator; or an imported client package of either kind, which the profile chose and its owner allowed.
 * All use runtimes/client-arm64, which the profile store keeps with each profile. */
public final class ClientRuntimeSetup {
    /** A packaged client build: where it lies, its cache, and the protocol the server must speak. */
    private enum Build {
        STOCK("", "client-arm64", 25, 254), ESTERIA(ShaderToolsSetup.ESTERIA_ASSETS, "esteria-client-arm64", 1000, 254),
        STANDARD("profiles/standard-client/", "standard-client-arm64", 25, 36);
        final String assets, cache; final int quests, containers;
        Build(String assets, String cache, int quests, int containers) {
            this.assets = assets; this.cache = cache; this.quests = quests; this.containers = containers;
        }
    }
    private static final String ARCHIVE = "client-runtime/client-arm64.archive";
    private final ClientFiles source;
    private final Path store, cache;
    private final RuntimePackagePlan plan;
    private final String revision, buildId, wineArchive;
    private final boolean newer;
    private final RendererCompatibility compatibility;
    private final long freshFreeBytes;
    private final boolean localAccountHandoff;

    public ClientRuntimeSetup(Context context, Path privateRoot) throws IOException { this(context, privateRoot, Build.STOCK, null); }

    /** This app's client for the active profile's recipe: the package it chose, else the one that comes with the app; an exception says why there is none. */
    public static ClientRuntimeSetup forRecipe(Context context, Path privateRoot, io.github.russianranger.esteria.core.profile.ServerRecipe recipe) throws IOException {
        ClientPackage chosen = ClientPackageStore.chosen(privateRoot);
        if (chosen != null) {
            if (!chosen.fits(recipe.questLogSlots, recipe.containerSlots))
                throw new IOException("The chosen client package speaks another server's layout: " + chosen.label() + ". Choose another client build in Setup → step 2.");
            return new ClientRuntimeSetup(context, privateRoot, null, chosen);
        }
        Build build = build(recipe);
        if (build == null) throw new IOException("This app's own client does not speak " + recipe.label + "'s layout ("
                + recipe.questLogSlots + " quest slots, " + recipe.containerSlots + " container slots). Choose the Windows client in Setup → Client.");
        if (!packaged(build)) throw new IOException("This build does not include the client " + recipe.label + " needs. Install a build that includes it.");
        return new ClientRuntimeSetup(context, privateRoot, build, null);
    }
    /** Whether the active profile can play its recipe's server with this app's client: a packaged build, or the package it chose. */
    public static boolean available(Path privateRoot, io.github.russianranger.esteria.core.profile.ServerRecipe recipe) {
        try {
            ClientPackage chosen = ClientPackageStore.chosen(privateRoot);
            if (chosen != null) return chosen.fits(recipe.questLogSlots, recipe.containerSlots);
        } catch (IOException unusable) { return true; /* Preparing says what is wrong with the chosen one. */ }
        return packagedFor(recipe);
    }
    /** Whether this installation carries a client of its own for the recipe's server. */
    public static boolean packagedFor(io.github.russianranger.esteria.core.profile.ServerRecipe recipe) {
        Build build = build(recipe); return build != null && packaged(build);
    }
    private static Build build(io.github.russianranger.esteria.core.profile.ServerRecipe recipe) {
        for (Build build : new Build[]{Build.ESTERIA, Build.STANDARD})
            if (build.quests == recipe.questLogSlots && build.containers == recipe.containerSlots) return build;
        return null;
    }
    private static boolean packaged(Build build) {
        // The standard build translates shaders with the Esteria bundle's tools, so it needs both.
        return BuildConfig.ESTERIA_CLIENT_PACKAGED && (build == Build.ESTERIA || build == Build.STANDARD && BuildConfig.STANDARD_CLIENT_PACKAGED);
    }

    /** {@code build}: a packaged one, or null for the imported package {@code chosen}. */
    private ClientRuntimeSetup(Context context, Path privateRoot, Build build, ClientPackage chosen) throws IOException {
        AssetManager assets = context.getApplicationContext().getAssets();
        newer = build != Build.STOCK;
        source = chosen != null ? ClientFiles.folder(new ClientPackageStore(privateRoot).folder(chosen)) : ClientFiles.packaged(assets, build.assets);
        int quests = chosen != null ? chosen.questLogSlots : build.quests, containers = chosen != null ? chosen.containerSlots : build.containers;
        byte[] raw = source.small("client-runtime/provider.json", 128 * 1024);
        try {
            JSONObject proof = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            if (proof.getInt("formatVersion") != 1 || !"android-reconstructed-client-install-only".equals(proof.getString("scope")) ||
                    !"client-arm64".equals(proof.getString("packageKey")) || !proof.getBoolean("archiveVerified") ||
                    !proof.getBoolean("peHeadersAndDirectImportsVerified") || proof.getBoolean("androidRuntimeQualified") ||
                    proof.getBoolean("gameInitializationQualified") || proof.getBoolean("gameLoginQualified"))
                throw new IOException("Unexpected reconstructed client provider scope");
            revision = proof.getString("sourceRevision"); buildId = proof.getString("buildId");
            if (!buildId.matches("[A-Za-z0-9._-]{1,96}")) throw new IOException("Invalid client build identity");
            if (newer) {
                // The descriptor this app compiled in, or the one its owner allowed, pins the provider; its revision and source lock are the client's.
                byte[] bundle = source.small(ClientPackage.DESCRIPTOR, ClientPackage.MAX_DESCRIPTOR);
                String pinned = chosen != null ? chosen.id : build == Build.ESTERIA ? BuildConfig.ESTERIA_CLIENT_BUNDLE_SHA256 : BuildConfig.STANDARD_CLIENT_BUNDLE_SHA256;
                if (pinned.isEmpty() || !hash(bundle).equals(pinned))
                    throw new IOException("Client bundle descriptor differs from this build");
                JSONObject descriptor = new JSONObject(new String(bundle, StandardCharsets.UTF_8));
                boolean ownTranslator = chosen != null ? chosen.ownTranslator : build == Build.ESTERIA;
                if (descriptor.getInt("formatVersion") != 1 || !ClientPackage.SCOPE.equals(descriptor.getString("scope")) ||
                        chosen == null && !(build == Build.ESTERIA ? "esteria-custom" : "standard-client").equals(descriptor.getString("profile")) ||
                        !hash(raw).equals(descriptor.getJSONObject("files").getJSONObject("client-runtime/provider.json").getString("sha256")))
                    throw new IOException("Client provider differs from its bundle descriptor");
                compatibility = ownTranslator
                    ? RendererCompatibility.select(descriptor.getString("clientRevision"), descriptor.getString("sourceLockSha256"),
                        io.github.russianranger.esteria.core.content.ContentProfile.CUSTOM_ID, proof, "", null, null)
                    : RendererCompatibility.paired(descriptor, proof, BuildConfig.ESTERIA_SHADER_TOOLS_REVISION, BuildConfig.ESTERIA_SHADER_TOOLS_PIN);
            } else {
                String approved = BuildConfig.RENDERER_COMPATIBILITY_SHA256;
                boolean hasDescriptor = Arrays.asList(assets.list("client-runtime")).contains("renderer-compatibility.json");
                byte[] compatibilityBytes = hasDescriptor ? source.small("client-runtime/renderer-compatibility.json", 128 * 1024) : null;
                JSONObject shaderTools = approved.isEmpty() ? null : new JSONObject(new String(source.small("shader-tools/provider.json", 128 * 1024), StandardCharsets.UTF_8));
                compatibility = RendererCompatibility.select(BuildConfig.CLIENT_REVISION, hash(source.small("sources.lock.json", 128 * 1024)),
                        BuildConfig.CONTENT_PROFILE, proof, approved, compatibilityBytes, shaderTools);
            }
            JSONObject protocol = proof.getJSONObject("protocol");
            if (protocol.length() != 4 || protocol.getInt("build") != 12340 || protocol.getInt("container_slots") != containers ||
                    protocol.getInt("quest_slots") != quests || protocol.getInt("max_class_id") != 32)
                throw new IOException("Reconstructed client protocol does not match the selected server");
            localAccountHandoff = proof.has("capabilities");
            if (localAccountHandoff) requireLocalLoginCapability(proof.getJSONObject("capabilities"));
            wineArchive = proof.getString("requiredWineArchiveSha256");
            if (!wineArchive.matches("[0-9a-f]{64}") ||
                    !wineArchive.equals(proof.getJSONObject("requiredWineRuntime").getString("archiveSha256")))
                throw new IOException("Invalid reconstructed client Wine identity");
            JSONObject archive = proof.getJSONObject("archive"), bounds = proof.getJSONObject("limits");
            if (!ARCHIVE.equals(archive.getString("assetPath"))) throw new IOException("Invalid client archive path");
            Map<String, RuntimePackagePlan.RequiredFile> files = new TreeMap<>();
            JSONObject required = proof.getJSONObject("requiredFiles");
            for (Iterator<String> keys = required.keys(); keys.hasNext();) {
                String name = keys.next(); JSONObject pin = required.getJSONObject(name);
                int pe = pin.has("peMachine") ? Integer.decode(pin.getString("peMachine")) : 0;
                files.put(name, new RuntimePackagePlan.RequiredFile(pin.getLong("bytes"), pin.getString("sha256"), 0, pe));
            }
            for (String name : new String[]{"bin/WowClient64.exe", "bin/XvidDecoder.dll"})
                if (!files.containsKey(name) || files.get(name).peMachine != 0xaa64)
                    throw new IOException("Missing reconstructed ARM64 client binary pin");
            for (String name : new String[]{"client-runtime.json", "metadata/client-build.json", "metadata/limits.json", "metadata/sources.lock.json"})
                if (!files.containsKey(name)) throw new IOException("Missing client provenance: " + name);
            if (!files.get("metadata/sources.lock.json").sha256.equals(proof.getString("sourceLockSha256")))
                throw new IOException("Installed client source provenance differs");
            RuntimePackagePlan.Limits limits = new RuntimePackagePlan.Limits(bounds.getInt("entries"), bounds.getLong("memberBytes"),
                    bounds.getLong("fileBytes"), bounds.getInt("pathBytes"), bounds.getLong("metadataBytes"));
            plan = new RuntimePackagePlan("client-arm64", hash(raw), "client-arm64.tar.gz", archive.getLong("bytes"),
                    archive.getString("sha256"), proof.getLong("archiveEntries"), proof.getLong("archiveFileBytes"), limits, files);
            freshFreeBytes = proof.getLong("freshSetupFreeBytes");
            if (plan.expectedEntries != files.size() || proof.getLong("maximumHardLinkCopies") != 0 ||
                    proof.getLong("maximumHardLinkCopyBytes") != 0 || proof.getLong("maximumPhysicalFileBytes") != plan.expectedFileBytes ||
                    freshFreeBytes != plan.archiveBytes + plan.expectedFileBytes + limits.maxMetadataBytes + (64L << 20))
                throw new IOException("Invalid client inventory or storage reserve");
            store = privateRoot.resolve("runtimes/client-arm64");
            cache = privateRoot.resolve("runtime-embedded-cache/" + (chosen != null ? "package-client-arm64" : build.cache));
            if (source.length(ARCHIVE) != plan.archiveBytes) throw new IOException("Bundled client archive size differs");
        } catch (JSONException | IllegalArgumentException error) { throw new IOException("Invalid reconstructed client provider", error); }
    }

    public RuntimeInstaller.Result prepare(RuntimeWork.Progress progress, RuntimeWork.Cancellation cancelled) throws IOException {
        RuntimeInstaller installer = new RuntimeInstaller(store);
        if (installer.resolveCurrent(plan) != null)
            return installer.install(cache.resolve("unused-completed-generation"), plan, progress, cancelled);
        Path archive = new EmbeddedArchiveCache(cache).obtain(plan.archiveName, plan.archiveBytes, plan.archiveSha256,
                offset -> source.open(ARCHIVE, offset), progress, cancelled);
        if (!Files.exists(store.resolve("staging").resolve(plan.generation), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(store.resolve("generations").resolve(plan.generation), LinkOption.NOFOLLOW_LINKS) &&
                store.toFile().getUsableSpace() < freshFreeBytes - plan.archiveBytes)
            throw new IOException("Insufficient storage for reconstructed client files");
        return installer.install(archive, plan, progress, cancelled);
    }
    public Path current() throws IOException { return new RuntimeInstaller(store).resolveCurrent(plan); }
    public RuntimePackagePlan packagePlan() { return plan; }
    public String generation() { return plan.generation; }
    public String archiveSha256() { return plan.archiveSha256; }
    public String sourceRevision() { return revision; }
    public String preparedSourceRevision() { return compatibility.preparedRevision; }
    public void requirePreparedShaders(ShaderSetup.Result shaders) throws IOException {
        if (shaders == null) throw new IOException("Prepared shaders are required");
        compatibility.requirePreparedShaders(shaders.clientRevision, shaders.toolManifestSha256);
    }
    public String buildId() { return buildId; }
    /** One of the newer client's builds (Esteria's, the standard one or an imported package), not the stock profile's. */
    public boolean esteria() { return newer; }

    /** The live session owner must establish the owned account and both local services first. */
    public LocalAccountHandoff prepareLocalLogin(ClientLaunchView.Plan viewPlan, ClientLaunchView.Result view, char[] username, char[] password) throws IOException {
        localLoginArguments();
        if (viewPlan == null || view == null || !generation().equals(viewPlan.clientGeneration) || !viewPlan.generation.equals(view.generation))
            throw new IOException("Prepared client view does not match the local login provider");
        // The launch view verifies/copies this provider's PE files separately.
        return LocalAccountHandoff.create(view, username, password);
    }

    public List<String> localLoginArguments() throws IOException {
        if (!localAccountHandoff) throw new IOException("Selected reconstructed client does not support private local login");
        Path root = current();
        if (root == null) throw new IOException("Reconstructed client is not installed");
        Path manifest = root.resolve("metadata/client-build.json");
        RuntimePackagePlan.RequiredFile pin = plan.required.get("metadata/client-build.json");
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) || pin.bytes > 128 * 1024 || Files.size(manifest) != pin.bytes)
            throw new IOException("Installed reconstructed client manifest differs");
        byte[] raw;
        try (InputStream input = Files.newInputStream(manifest, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (output.size() + count > 128 * 1024) throw new IOException("Installed client manifest exceeds limit");
                output.write(buffer, 0, count);
            }
            raw = output.toByteArray();
        }
        if (raw.length != pin.bytes || !hash(raw).equals(pin.sha256)) throw new IOException("Installed reconstructed client manifest differs");
        try { requireLocalLoginCapability(new JSONObject(new String(raw, StandardCharsets.UTF_8)).getJSONObject("capabilities")); }
        catch (JSONException error) { throw new IOException("Invalid installed local login capability", error); }
        return Collections.unmodifiableList(Arrays.asList("--local-offline", "--local-login"));
    }

    private static void requireLocalLoginCapability(JSONObject all) throws IOException, JSONException {
        JSONObject capability = all.getJSONObject("local_account_handoff");
        if (all.length() != 1 || capability.length() != 7 || !Integer.valueOf(1).equals(capability.get("version")) ||
                !Integer.valueOf(LocalAccountHandoff.BYTES).equals(capability.get("bytes")) ||
                !"--local-login".equals(capability.get("flag")) || !LocalAccountHandoff.FILENAME.equals(capability.get("filename")) ||
                !"ESTLOGN1".equals(capability.get("format")) || !"127.0.0.1:3724".equals(capability.get("endpoint")) ||
                capability.getJSONArray("requires").length() != 1 || !"--local-offline".equals(capability.getJSONArray("requires").get(0)))
            throw new IOException("Unsupported reconstructed client local login capability");
    }
    public void requireWineArchive(String actual) throws IOException {
        if (!wineArchive.equals(actual)) throw new IOException("Reconstructed client requires a different pinned Wine runtime");
    }
    static String hash(byte[] bytes) throws IOException {
        try {
            StringBuilder value = new StringBuilder(64);
            for (byte part : MessageDigest.getInstance("SHA-256").digest(bytes))
                value.append(String.format(java.util.Locale.ROOT, "%02x", part & 255));
            return value.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 unavailable", impossible); }
    }
}
