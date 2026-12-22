package io.github.russianranger.esteria.serverbuild;

import android.content.Context;
import io.github.russianranger.esteria.core.profile.ProfileRegistry;
import io.github.russianranger.esteria.core.profile.ServerRecipe;
import io.github.russianranger.esteria.core.serverbuild.BuiltPrograms;
import io.github.russianranger.esteria.core.serverbuild.KitManifest;
import io.github.russianranger.esteria.core.serverbuild.KitStore;
import io.github.russianranger.esteria.core.source.GitHubSource;
import io.github.russianranger.esteria.core.source.ServerSources;
import io.github.russianranger.esteria.core.source.SourceHead;
import io.github.russianranger.esteria.core.source.SourceSet;
import io.github.russianranger.esteria.core.source.SourceVault;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The versions of a profile's server that can be built on this device: the one an imported kit of this app
 * version builds, and every version whose source is stored, whose kit is made when its build starts. Each says
 * what it still needs. A profile's page also lists this version's kits for other servers.
 */
public final class BuildChoices {
    /** One version of a server. */
    public static final class Choice {
        /** The kit to build, or null while a stored source has none yet. */
        public final KitManifest kit;
        /** A stored source's repository and commit; the commit is "" when only a pinned kit builds this version. */
        public final String repository, commit;
        /** What identifies the version, when its source was committed ("" when unknown), and its server's name. */
        public final String revision, date, label;
        /** True when it is the active profile's server, so that profile can use the build. */
        public final boolean forProfile;
        /** True when a pinned kit builds it that is not imported, and no stored source stands in. */
        public final boolean needsKit;
        /** True when the version's source is not stored completely. */
        public final boolean needsSource;

        Choice(KitManifest kit, String repository, String commit, String revision, String date, String label, boolean forProfile, boolean needsKit,
                boolean needsSource) {
            this.kit = kit; this.repository = repository; this.commit = commit; this.revision = revision; this.date = date; this.label = label;
            this.forProfile = forProfile; this.needsKit = needsKit; this.needsSource = needsSource;
        }

        /** Built from a kit made here, now or when the build starts; it needs the build tools of an imported kit. */
        public boolean fromSource() { return kit == null || kit.madeHere(); }
        /** The same choice in a later reading: its kit may have been made meanwhile. */
        public String key() { return (forProfile ? "" : kit.kitId) + revision; }
        public String shortRevision() { return kit != null ? kit.shortCommit() : (commit.isEmpty() ? revision : commit).substring(0, 8); }
        public String title() { return label + " " + shortRevision() + (date.length() < 10 ? "" : " · " + date.substring(0, 10)); }
    }

    private BuildChoices() { }

    /** What stored archives say about themselves, by object; an object never changes. */
    private static final Map<String, SourceHead> HEADS = new ConcurrentHashMap<>();

    /** The choices for a profile (null: none): the version it runs or names first, its others from new to old, then other servers' pinned kits. */
    public static List<Choice> of(Context context, Path root, ProfileRegistry.Profile named) throws IOException {
        List<Choice> choices = new ArrayList<>();
        KitStore store = BuildKits.store(root);
        List<KitManifest> pinned = BuildKits.servers(context), made = store.made();
        ServerRecipe recipe = named == null || named.template().missing() || named.template().isStock() ? null : named.template().recipe();
        if (recipe != null) {
            // Every version by its commit: the one the profile names, this app's pinned kit, and the stored sources.
            Map<String, String> commits = new LinkedHashMap<>();
            String chosen = named.sourceCommit(), address = named.sourceRepository();
            if (!chosen.isEmpty()) commits.put(chosen, address);
            // An imported archive does not say where its server lives, so every stored source may be a version of it.
            if (GitHubSource.isImported(address)) address = "";
            BuiltPrograms.Version runs = running(root);
            if (runs != null && !runs.commit.isEmpty() && !commits.containsKey(runs.commit)) commits.put(runs.commit, runs.repo.isEmpty() ? address : runs.repo);
            KitManifest kit = null;
            for (KitManifest each : pinned) if (BuildKits.builds(each, recipe)) kit = each;
            if (kit != null && !commits.containsKey(kit.serverCommit)) commits.put(kit.serverCommit, address);
            for (KitManifest each : made) if (each.profile.equals(recipe.id) && !commits.containsKey(each.serverCommit)) commits.put(each.serverCommit, repository(each));
            SourceVault vault = Files.isDirectory(root.resolve("vault"), LinkOption.NOFOLLOW_LINKS) ? new SourceVault(root.resolve("vault")) : null;
            int leading = commits.isEmpty() ? 0 : 1;
            if (vault != null) for (Map.Entry<String, String> stored : stored(vault, address).entrySet())
                if (!commits.containsKey(stored.getKey())) commits.put(stored.getKey(), stored.getValue());
            for (Map.Entry<String, String> version : commits.entrySet()) {
                String commit = version.getKey(), revision = recipe.revision(commit);
                ServerSources sources = vault == null ? null : ServerSources.find(vault, recipe, version.getValue(), commit);
                boolean stored = sources != null && sources.complete();
                KitManifest use = kit != null && kit.serverRevision.equals(revision) ? kit : null;
                boolean needsKit = use != null && store.installed(use) == null;
                if (needsKit && stored && BuildKits.toolchain(root) != null) { use = null; needsKit = false; }
                if (use == null) for (KitManifest each : made) if (use == null && each.profile.equals(recipe.id) && each.serverRevision.equals(revision)) use = each;
                String date = use != null ? use.sourceDate : sources == null || sources.pieces.isEmpty() || !sources.pieces.get(0).path.isEmpty() ? "" : head(vault, sources.pieces.get(0).object).date;
                boolean source = use == null || use.madeHere();
                choices.add(new Choice(use, version.getValue(), source ? commit : "", revision, date, recipe.label, true, needsKit, source && !stored));
            }
            choices.subList(leading, choices.size()).sort((a, b) -> Long.compare(BuiltPrograms.seconds(b.date), BuiltPrograms.seconds(a.date)));
        }
        for (KitManifest kit : pinned)
            if (recipe == null || !BuildKits.builds(kit, recipe))
                choices.add(new Choice(kit, "", "", kit.serverRevision, kit.sourceDate, kit.label.replaceFirst(" [0-9a-f]{8}$", ""), false, store.installed(kit) == null, false));
        return choices;
    }

    private static BuiltPrograms.Version running(Path root) {
        try { return BuiltPrograms.read(root).current; } catch (IOException unreadable) { return null; }
    }

    private static String repository(KitManifest kit) { return kit.serverUrl.endsWith(".git") ? kit.serverUrl.substring(0, kit.serverUrl.length() - 4) : kit.serverUrl; }

    /**
     * Stored AzerothCore sources that are versions of the server at this address (commit to address): complete sets of that
     * repository, and imported archives whose folder has its name. Without an address, all of them.
     */
    private static Map<String, String> stored(SourceVault vault, String address) throws IOException {
        Map<String, String> found = new LinkedHashMap<>();
        java.util.Set<String> ofSets = new java.util.HashSet<>();
        for (SourceSet set : vault.sets()) {
            ofSets.add(set.commit);
            SourceVault.Entry top = vault.get(set.object);
            if (top != null && top.family.equals("azerothcore") && (address.isEmpty() || set.repo.equalsIgnoreCase(address))) found.put(set.commit, set.repo);
        }
        for (SourceVault.Entry entry : vault.entries()) {
            if (!entry.family.equals("azerothcore") || entry.commit.isEmpty() || ofSets.contains(entry.commit)) continue;
            boolean imported = false;
            for (SourceVault.Origin origin : entry.origins) imported |= origin.kind.equals("import");
            if (imported && (address.isEmpty() || head(vault, entry.sha256).isOf(address))) found.put(entry.commit, address.isEmpty() ? GitHubSource.imported(entry.commit) : address);
        }
        return found;
    }

    private static SourceHead head(SourceVault vault, String object) throws IOException {
        SourceHead known = HEADS.get(object);
        if (known == null) HEADS.put(object, known = SourceHead.read(vault.object(object)));
        return known;
    }
}
