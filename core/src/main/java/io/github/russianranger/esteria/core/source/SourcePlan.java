package io.github.russianranger.esteria.core.source;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What a GitHub source needs, before anything is downloaded (AZERROTHMULTI.md, Phase 3, revision
 * 9): the repository at an exact commit and every submodule its commit records (path, repository,
 * commit), found by reading {@code .gitmodules} and GitHub's contents listing. The person sees the
 * archive links it implies and chooses "Allow download" or "Offline only"; offline, the plan waits
 * in the vault until imported archives carrying those commits arrive, then it becomes a
 * {@link SourceSet}. {@code resolvedFrom} keeps the branch or tag a commit was looked up from, for
 * the record only: it never selects anything.
 */
public final class SourcePlan {
    public static final int MAX_JSON = 64 * 1024;

    /** One archive the source needs: where it sits ("" for the top), its repository and its commit. */
    public static final class Part {
        public final String path, repo, commit;
        public Part(String path, String repo, String commit) throws IOException {
            String where = path == null || path.isEmpty() ? "" : GitHubSource.relativePath(path);
            SourceVault.Origin.github(repo, commit, where);
            this.path = where; this.repo = repo; this.commit = commit;
        }
        /** The link to download it from. */
        public String archiveUrl() throws IOException { return GitHubSource.archiveUrl(GitHubSource.repo(repo), commit); }
    }

    public final String repo, commit, resolvedFrom;
    public final long createdAt;
    /** The submodules, in the order they were found (parents before their own submodules). */
    public final List<Part> submodules;

    public SourcePlan(String repo, String commit, String resolvedFrom, long createdAt, List<Part> submodules) throws IOException {
        SourceVault.Origin.github(repo, commit, "");
        if (resolvedFrom != null && !resolvedFrom.isEmpty()) GitHubSource.refName(resolvedFrom);
        if (submodules.size() > GitHubSource.MAX_SUBMODULES) throw new IOException("A source needs at most " + GitHubSource.MAX_SUBMODULES + " submodules here");
        java.util.Set<String> paths = new java.util.HashSet<>();
        for (Part part : submodules) {
            if (part.path.isEmpty()) throw new IOException("A submodule needs its path");
            if (!paths.add(part.path)) throw new IOException("A source plan names " + part.path + " twice");
        }
        this.repo = repo; this.commit = commit; this.resolvedFrom = resolvedFrom == null ? "" : resolvedFrom; this.createdAt = createdAt;
        this.submodules = Collections.unmodifiableList(new ArrayList<>(submodules));
    }

    /** The top archive, then every submodule's. */
    public List<Part> parts() throws IOException {
        List<Part> all = new ArrayList<>();
        all.add(new Part("", repo, commit));
        all.addAll(submodules);
        return all;
    }

    /** Every archive link, in download order. */
    public List<String> archiveUrls() throws IOException {
        List<String> urls = new ArrayList<>();
        for (Part part : parts()) urls.add(part.archiveUrl());
        return urls;
    }

    /** One plan per repository and commit, named like its set. */
    public String fileName() {
        return repo.substring(GitHubSource.WEB.length() + 1).replace('/', '_').toLowerCase(Locale.ROOT) + "_" + commit + ".json";
    }

    public String label() { return repo.substring(GitHubSource.WEB.length() + 1) + " at " + commit.substring(0, 12); }

    public String json() {
        StringBuilder text = new StringBuilder("{\n  \"formatVersion\": 1,\n  \"repo\": ").append(quote(repo))
            .append(",\n  \"commit\": \"").append(commit).append('"');
        if (!resolvedFrom.isEmpty()) text.append(",\n  \"resolvedFrom\": ").append(quote(resolvedFrom));
        text.append(",\n  \"createdAt\": ").append(createdAt).append(",\n  \"submodules\": [");
        for (int i = 0; i < submodules.size(); i++) {
            Part part = submodules.get(i);
            text.append(i == 0 ? "\n    " : ",\n    ").append("{\"path\": ").append(quote(part.path)).append(", \"repo\": ")
                .append(quote(part.repo)).append(", \"commit\": \"").append(part.commit).append("\"}");
        }
        return text.append(submodules.isEmpty() ? "]\n}\n" : "\n  ]\n}\n").toString();
    }

    public static SourcePlan read(String json) throws IOException {
        Object value = CompanionJson.parse(json, MAX_JSON, "Source plan");
        if (!(value instanceof Map)) throw new IOException("Invalid source plan");
        @SuppressWarnings("unchecked") Map<String, Object> root = (Map<String, Object>) value;
        if (CompanionJson.integer(root, "formatVersion") != 1) throw new IOException("Unsupported source plan");
        List<Part> parts = new ArrayList<>();
        for (Map<String, Object> item : CompanionJson.objects(root, "submodules"))
            parts.add(new Part(CompanionJson.string(item, "path"), CompanionJson.string(item, "repo"), CompanionJson.string(item, "commit")));
        return new SourcePlan(CompanionJson.string(root, "repo"), CompanionJson.string(root, "commit"),
            CompanionJson.string(root, "resolvedFrom"), CompanionJson.whole(root, "createdAt"), parts);
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }
}
