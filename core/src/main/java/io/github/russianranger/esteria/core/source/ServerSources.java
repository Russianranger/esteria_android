package io.github.russianranger.esteria.core.source;

import io.github.russianranger.esteria.core.profile.ServerRecipe;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The stored archives one version of a recipe's server is made of: the server's own source, its submodules, and the
 * modules the recipe adds from repositories of their own (with theirs). The build kit and the server's content are
 * both made from exactly these, so programs and database files always belong together.
 */
public final class ServerSources {
    /** One archive: where it stands below the server's source ("" for the server itself), where it came from and its vault object. */
    public static final class Piece {
        public final String path, repo, commit, object;
        Piece(String path, String repo, String commit, String object) { this.path = path; this.repo = repo; this.commit = commit; this.object = object; }
    }

    /** A repository at a commit the vault does not hold yet. */
    public static final class Wanted {
        public final String repo, commit, what;
        Wanted(String repo, String commit, String what) { this.repo = repo; this.commit = commit; this.what = what; }
    }

    public final String commit, revision;
    /** Complete only when {@link #missing} is empty. */
    public final List<Piece> pieces;
    public final List<Wanted> missing;

    private ServerSources(String commit, String revision, List<Piece> pieces, List<Wanted> missing) {
        this.commit = commit; this.revision = revision;
        this.pieces = Collections.unmodifiableList(pieces); this.missing = Collections.unmodifiableList(missing);
    }

    public boolean complete() { return missing.isEmpty(); }

    /**
     * What the vault holds of this version. {@code repository} is where the server's source comes from (a GitHub address,
     * or "" when unknown); an archive the owner imported counts by the commit GitHub wrote into it.
     */
    public static ServerSources find(SourceVault vault, ServerRecipe recipe, String repository, String commit) throws IOException {
        List<Piece> pieces = new ArrayList<>();
        List<Wanted> missing = new ArrayList<>();
        String revision = recipe.revision(commit);
        String address = repository == null || repository.isEmpty() ? recipe.repository.isEmpty() ? "" : GitHubSource.WEB + "/" + recipe.repository : repository;
        collect(vault, "", address, commit, "azerothcore", recipe.label, pieces, missing);
        for (ServerRecipe.Module module : recipe.modules)
            collect(vault, module.path(), GitHubSource.WEB + "/" + module.repository, module.commit, "", module.name, pieces, missing);
        return new ServerSources(commit, revision, pieces, missing);
    }

    private static void collect(SourceVault vault, String path, String repository, String commit, String family, String what,
            List<Piece> pieces, List<Wanted> missing) throws IOException {
        SourceSet found = null;
        for (SourceSet set : vault.sets()) {
            if (!set.commit.equals(commit) || found != null && !set.repo.equalsIgnoreCase(repository)) continue;
            SourceVault.Entry top = vault.get(set.object);
            if (family.isEmpty() || top != null && top.family.equals(family)) found = set;
        }
        if (found != null) {
            pieces.add(new Piece(path, found.repo, commit, found.object));
            for (SourceSet.Part part : found.parts) pieces.add(new Piece(path.isEmpty() ? part.path : path + "/" + part.path, part.repo, part.commit, part.object));
            return;
        }
        for (SourceVault.Entry entry : vault.entries())
            if (entry.commit.equals(commit) && (family.isEmpty() || entry.family.equals(family))) {
                pieces.add(new Piece(path, repository.isEmpty() ? GitHubSource.WEB + "/imported/" + commit.substring(0, 12) : repository, commit, entry.sha256));
                return;
            }
        missing.add(new Wanted(repository, commit, what));
    }
}
