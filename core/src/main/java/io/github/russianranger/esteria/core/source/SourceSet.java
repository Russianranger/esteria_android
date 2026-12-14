package io.github.russianranger.esteria.core.source;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A source a build can start from (AZERROTHMULTI.md, Phase 3): a GitHub repository at an exact
 * commit and the vault object holding its archive, plus every submodule the commit records, each
 * with where it sits in the source, its own repository and commit, and its vault object. Written
 * only after every object is in the vault, so a set is always complete.
 */
public final class SourceSet {
    public static final int MAX_JSON = 64 * 1024;

    /** A submodule: where it sits (relative to the source's top), its repository, commit and vault object. */
    public static final class Part {
        public final String path, repo, commit, object;
        public Part(String path, String repo, String commit, String object) throws IOException {
            this.path = GitHubSource.relativePath(path);
            SourceVault.Origin.github(repo, commit, this.path);
            SourceVault.requireHash(object);
            this.repo = repo; this.commit = commit; this.object = object;
        }
    }

    public final String repo, commit, object;
    public final long createdAt;
    public final List<Part> parts;

    public SourceSet(String repo, String commit, String object, long createdAt, List<Part> parts) throws IOException {
        SourceVault.Origin.github(repo, commit, "");
        SourceVault.requireHash(object);
        if (parts.size() > GitHubSource.MAX_SUBMODULES) throw new IOException("A source set holds at most " + GitHubSource.MAX_SUBMODULES + " submodules");
        java.util.Set<String> paths = new java.util.HashSet<>();
        for (Part part : parts) if (!paths.add(part.path)) throw new IOException("A source set names " + part.path + " twice");
        this.repo = repo; this.commit = commit; this.object = object; this.createdAt = createdAt;
        this.parts = Collections.unmodifiableList(new ArrayList<>(parts));
    }

    /** The set's file name in the vault: one set per repository and commit. */
    public String fileName() {
        return repo.substring(GitHubSource.WEB.length() + 1).replace('/', '_').toLowerCase(Locale.ROOT) + "_" + commit + ".json";
    }

    public String label() { return repo.substring(GitHubSource.WEB.length() + 1) + " at " + commit.substring(0, 12); }

    public String json() {
        StringBuilder text = new StringBuilder("{\n  \"formatVersion\": 1,\n  \"repo\": ").append(quote(repo))
            .append(",\n  \"commit\": \"").append(commit).append("\",\n  \"object\": \"").append(object)
            .append("\",\n  \"createdAt\": ").append(createdAt).append(",\n  \"submodules\": [");
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            text.append(i == 0 ? "\n    " : ",\n    ").append("{\"path\": ").append(quote(part.path)).append(", \"repo\": ")
                .append(quote(part.repo)).append(", \"commit\": \"").append(part.commit).append("\", \"object\": \"")
                .append(part.object).append("\"}");
        }
        return text.append(parts.isEmpty() ? "]\n}\n" : "\n  ]\n}\n").toString();
    }

    public static SourceSet read(String json) throws IOException {
        Object value = CompanionJson.parse(json, MAX_JSON, "Source set");
        if (!(value instanceof Map)) throw new IOException("Invalid source set");
        @SuppressWarnings("unchecked") Map<String, Object> root = (Map<String, Object>) value;
        if (CompanionJson.integer(root, "formatVersion") != 1) throw new IOException("Unsupported source set");
        List<Part> parts = new ArrayList<>();
        for (Map<String, Object> item : CompanionJson.objects(root, "submodules"))
            parts.add(new Part(CompanionJson.string(item, "path"), CompanionJson.string(item, "repo"),
                CompanionJson.string(item, "commit"), CompanionJson.string(item, "object")));
        return new SourceSet(CompanionJson.string(root, "repo"), CompanionJson.string(root, "commit"),
            CompanionJson.string(root, "object"), CompanionJson.whole(root, "createdAt"), parts);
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
