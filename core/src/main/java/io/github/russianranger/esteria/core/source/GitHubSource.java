package io.github.russianranger.esteria.core.source;

import io.github.russianranger.esteria.core.companion.CompanionJson;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * GitHub intake without the network (AZERROTHMULTI.md, Phase 3, revision 9): which repository and
 * commit a person means, every link the app will read or download for it, and the submodules a
 * {@code .gitmodules} file names. The app performs the requests itself, only after the person has
 * seen these links and chosen "Allow download"; builds never reach the network.
 *
 * <p>A branch or tag is only looked up: the commit it resolves to is shown, confirmed and recorded,
 * and only a 40-character commit selects a source.
 */
public final class GitHubSource {
    public static final String API = "https://api.github.com", RAW = "https://raw.githubusercontent.com", WEB = "https://github.com";

    /** The address of a server whose archive was imported without saying where it is from: it only names the commit. */
    public static String imported(String commit) { return WEB + "/imported/" + commit.substring(0, 12); }
    /** Whether an address is such a stand-in, so that nothing can be looked up there. */
    public static boolean isImported(String address) { return address != null && address.matches("https://github\\.com/imported/[0-9a-f]{12}"); }
    /** The only hosts the app contacts for GitHub intake; a redirect anywhere else is refused. */
    public static final List<String> HOSTS = Collections.unmodifiableList(Arrays.asList(
        "api.github.com", "raw.githubusercontent.com", "github.com", "codeload.github.com"));
    public static final int MAX_SUBMODULES = 32, MAX_DEPTH = 3, MAX_GITMODULES = 64 * 1024, MAX_JSON = 1 << 20;
    /**
     * GitHub's media types: the API's JSON, and for a commit lookup only the commit's 40-character SHA. GitHub's
     * full answer about a commit carries its whole diff, which for a large commit runs to megabytes (revision 10).
     */
    public static final String JSON_ANSWER = "application/vnd.github+json", SHA_ANSWER = "application/vnd.github.sha";

    private GitHubSource() { }

    /** A GitHub repository. */
    public static final class Repo {
        public final String owner, name;
        Repo(String owner, String name) { this.owner = owner; this.name = name; }
        /** The canonical form recorded as an origin: {@code https://github.com/owner/name}. */
        public String url() { return WEB + "/" + owner + "/" + name; }
        public String label() { return owner + "/" + name; }
        @Override public boolean equals(Object other) {
            return other instanceof Repo && ((Repo) other).owner.equalsIgnoreCase(owner) && ((Repo) other).name.equalsIgnoreCase(name);
        }
        @Override public int hashCode() { return (owner + "/" + name).toLowerCase(Locale.ROOT).hashCode(); }
    }

    /** A submodule a {@code .gitmodules} file names; {@code repo} is null when it is not on GitHub. */
    public static final class Submodule {
        public final String name, path, url;
        public final Repo repo;
        Submodule(String name, String path, String url, Repo repo) { this.name = name; this.path = path; this.url = url; this.repo = repo; }
    }

    private static final String OWNER = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})", NAME = "[A-Za-z0-9_.-]{1,100}";

    /**
     * The repository from {@code owner/name}, {@code https://github.com/owner/name} (with or without
     * {@code .git}, a trailing slash, or a further path such as {@code /tree/main}), or
     * {@code git@github.com:owner/name.git}.
     */
    public static Repo repo(String input) throws IOException {
        String text = input == null ? "" : input.trim();
        if (text.length() > 300 || text.chars().anyMatch(c -> c < 0x21 || c == 0x7f))
            throw new IOException("Give the repository as owner/name or its github.com address");
        if (text.startsWith("git@github.com:")) text = text.substring("git@github.com:".length());
        else if (text.matches("(?i)(https?://)?(www\\.)?github\\.com/.*")) text = text.replaceFirst("(?i)^(https?://)?(www\\.)?github\\.com/", "");
        else if (text.contains("://") || text.contains("@") || text.contains(":"))
            throw new IOException("Only repositories on github.com can be fetched; import an archive of any other source");
        String[] parts = text.split("/", -1);
        if (parts.length < 2) throw new IOException("Give the repository as owner/name");
        String owner = parts[0], name = parts[1];
        if (name.endsWith(".git")) name = name.substring(0, name.length() - 4);
        if (!owner.matches(OWNER) || !name.matches(NAME) || name.equals(".") || name.equals(".."))
            throw new IOException("That is not a GitHub owner/name: " + parts[0] + "/" + parts[1]);
        return new Repo(owner, name);
    }

    /** True for an exact commit (40 lowercase hex characters; upper case is accepted and lowered by {@link #commit}). */
    public static boolean isCommit(String ref) { return ref != null && ref.trim().matches("[0-9a-fA-F]{40}"); }

    public static String commit(String ref) throws IOException {
        if (!isCommit(ref)) throw new IOException("A source needs an exact 40-character commit");
        return ref.trim().toLowerCase(Locale.ROOT);
    }

    /** A branch or tag name to look up (git's rules, bounded): never itself a build input. */
    public static String refName(String input) throws IOException {
        String ref = input == null ? "" : input.trim();
        if (ref.isEmpty() || ref.length() > 200 || !ref.matches("[A-Za-z0-9._/+-]+") || ref.startsWith("-") || ref.startsWith("/")
                || ref.endsWith("/") || ref.endsWith(".") || ref.endsWith(".lock") || ref.contains("..") || ref.contains("//"))
            throw new IOException("Give a commit (40 hex characters), a branch or a tag");
        return ref;
    }

    /**
     * The lookup of what commit a branch or tag names now (GitHub API; counts toward its hourly limit). A name
     * with slashes keeps them: GitHub reads the rest of the path as the ref.
     */
    public static String resolveUrl(Repo repo, String ref) throws IOException {
        StringBuilder out = new StringBuilder();
        for (String part : refName(ref).split("/")) out.append(out.length() == 0 ? "" : "/").append(encode(part));
        return API + "/repos/" + repo.owner + "/" + repo.name + "/commits/" + out;
    }

    /** The commit a resolve answer names: the bare SHA GitHub sends for {@link #SHA_ANSWER}, or a commit object's "sha". */
    public static String resolvedCommit(String answer) throws IOException {
        String trimmed = answer == null ? "" : answer.trim();
        if (isCommit(trimmed)) return commit(trimmed);
        Object value = CompanionJson.parse(trimmed, MAX_JSON, "GitHub commit");
        if (!(value instanceof Map)) throw new IOException("GitHub's answer is not a commit");
        @SuppressWarnings("unchecked") String sha = CompanionJson.string((Map<String, Object>) value, "sha");
        return commit(sha);
    }

    /** The parent's {@code .gitmodules} at the commit (raw file; a 404 means no submodules). */
    public static String gitmodulesUrl(Repo repo, String commit) throws IOException {
        return RAW + "/" + repo.owner + "/" + repo.name + "/" + commit(commit) + "/.gitmodules";
    }

    /** What sits at a submodule's path in the parent's commit: GitHub answers with the commit the parent records. */
    public static String contentsUrl(Repo repo, String path, String commit) throws IOException {
        return API + "/repos/" + repo.owner + "/" + repo.name + "/contents/" + encodePath(path) + "?ref=" + commit(commit);
    }

    /** The commit a contents answer records for a submodule path. */
    public static String submoduleCommit(String json, String path) throws IOException {
        Object value = CompanionJson.parse(json, MAX_JSON, "GitHub contents");
        if (!(value instanceof Map)) throw new IOException(path + " is a folder of the parent, not a submodule");
        @SuppressWarnings("unchecked") Map<String, Object> item = (Map<String, Object>) value;
        if (!"submodule".equals(CompanionJson.string(item, "type")))
            throw new IOException(path + " is not a submodule in that commit (" + CompanionJson.string(item, "type") + ")");
        return commit(CompanionJson.string(item, "sha"));
    }

    /** The archive of a repository at a commit, as people download it (github.com redirects to codeload.github.com). */
    public static String archiveUrl(Repo repo, String commit) throws IOException {
        return WEB + "/" + repo.owner + "/" + repo.name + "/archive/" + commit(commit) + ".zip";
    }

    /**
     * One read from GitHub for a lookup, asking for {@code accept} ({@link #SHA_ANSWER}, {@link #JSON_ANSWER}, or null
     * for a raw file): the answer's text, or null when GitHub has nothing there (404).
     */
    public interface Fetch { String get(String url, String accept, int maxBytes) throws IOException; }

    /**
     * What a source needs, found with {@code fetch} (the app's own HTTPS reads, after the person allowed them):
     * the commit a branch or tag names now (only when {@code ref} is not a commit), then {@code .gitmodules}
     * and the commit each submodule records, down to {@link #MAX_DEPTH}. A submodule hosted elsewhere stops
     * the lookup: it cannot be downloaded or checked here. {@code reading} hears each link before it is read.
     */
    public static SourcePlan plan(Repo repo, String ref, Fetch fetch, java.util.function.Consumer<String> reading) throws IOException {
        String commit, resolvedFrom = "";
        if (isCommit(ref)) commit = commit(ref);
        else {
            String url = resolveUrl(repo, ref);
            reading.accept(url);
            String answer = fetch.get(url, SHA_ANSWER, MAX_JSON);
            if (answer == null) throw new IOException("GitHub shows no " + (refName(ref).equals("HEAD") ? "repository " + repo.label() : "branch or tag " + ref + " in " + repo.label())
                + ". The address may be mistyped, or the repository is private: then download its ZIP where you are signed in, and import that");
            commit = resolvedCommit(answer);
            resolvedFrom = refName(ref);
        }
        List<SourcePlan.Part> parts = new ArrayList<>();
        submodules(repo, commit, "", 1, parts, fetch, reading);
        return new SourcePlan(repo.url(), commit, resolvedFrom, System.currentTimeMillis(), parts);
    }

    private static void submodules(Repo repo, String commit, String prefix, int depth, List<SourcePlan.Part> parts, Fetch fetch,
            java.util.function.Consumer<String> reading) throws IOException {
        String url = gitmodulesUrl(repo, commit);
        reading.accept(url);
        String text = fetch.get(url, null, MAX_GITMODULES);
        if (text == null) return;
        for (Submodule submodule : parseGitmodules(text, repo)) {
            String where = prefix.isEmpty() ? submodule.path : prefix + "/" + submodule.path;
            if (submodule.repo == null)
                throw new IOException("The submodule " + where + " is not on GitHub (" + submodule.url + "), so it cannot be downloaded or "
                    + "checked here. Import an archive of the whole source instead.");
            if (parts.size() >= MAX_SUBMODULES) throw new IOException("The source has more than " + MAX_SUBMODULES + " submodules");
            String contents = contentsUrl(repo, submodule.path, commit);
            reading.accept(contents);
            String answer = fetch.get(contents, JSON_ANSWER, MAX_JSON);
            if (answer == null) throw new IOException(where + " is listed in .gitmodules but is not in commit " + commit.substring(0, 12));
            String pinned = submoduleCommit(answer, where);
            parts.add(new SourcePlan.Part(where, submodule.repo.url(), pinned));
            if (depth < MAX_DEPTH) submodules(submodule.repo, pinned, where, depth + 1, parts, fetch, reading);
        }
    }

    /** True for an HTTPS link to one of {@link #HOSTS} with no user information or port. */
    public static boolean allowedHost(String url) {
        try {
            URI uri = new URI(url);
            return "https".equals(uri.getScheme()) && uri.getRawUserInfo() == null && uri.getPort() == -1
                && uri.getHost() != null && HOSTS.contains(uri.getHost().toLowerCase(Locale.ROOT));
        } catch (URISyntaxException invalid) {
            return false;
        }
    }

    /**
     * The submodules a {@code .gitmodules} file names, in file order, with each URL resolved against
     * the parent (relative URLs such as {@code ../other.git} stay on the parent's owner).
     */
    public static List<Submodule> parseGitmodules(String text, Repo parent) throws IOException {
        if (text == null) return Collections.emptyList();
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_GITMODULES) throw new IOException(".gitmodules is too large");
        Map<String, Map<String, String>> sections = new LinkedHashMap<>();
        Map<String, String> current = null;
        for (String raw : text.split("\r?\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
            if (line.startsWith("[")) {
                current = null;
                java.util.regex.Matcher section = java.util.regex.Pattern.compile("\\[submodule\\s+\"([^\"]{1,200})\"\\]").matcher(line);
                if (section.matches()) {
                    current = new LinkedHashMap<>();
                    if (sections.put(section.group(1), current) != null) throw new IOException(".gitmodules names a submodule twice");
                    if (sections.size() > MAX_SUBMODULES) throw new IOException(".gitmodules names more than " + MAX_SUBMODULES + " submodules");
                }
                continue;
            }
            if (current == null) continue;
            int equals = line.indexOf('=');
            if (equals <= 0) continue;
            current.put(line.substring(0, equals).trim().toLowerCase(Locale.ROOT), line.substring(equals + 1).trim());
        }
        List<Submodule> out = new ArrayList<>();
        java.util.Set<String> paths = new java.util.HashSet<>();
        for (Map.Entry<String, Map<String, String>> section : sections.entrySet()) {
            String path = section.getValue().getOrDefault("path", ""), url = section.getValue().getOrDefault("url", "");
            path = relativePath(path);
            if (!paths.add(path)) throw new IOException(".gitmodules names the path " + path + " twice");
            if (url.isEmpty() || url.length() > 400) throw new IOException("The submodule " + section.getKey() + " has no usable URL");
            out.add(new Submodule(section.getKey(), path, url, submoduleRepo(url, parent)));
        }
        return Collections.unmodifiableList(out);
    }

    /** A submodule's GitHub repository, or null for one hosted elsewhere. */
    static Repo submoduleRepo(String url, Repo parent) {
        try {
            if (url.startsWith("../") || url.startsWith("./")) {
                // Relative to the parent's repository URL: ../name.git is name on the parent's owner.
                String rest = url;
                String owner = parent.owner;
                if (rest.startsWith("./")) rest = rest.substring(2);
                int ups = 0;
                while (rest.startsWith("../")) { rest = rest.substring(3); ups++; }
                if (ups == 0 || ups > 2) return null;
                String[] parts = rest.split("/");
                if (ups == 1 && parts.length == 1) return repo(owner + "/" + parts[0]);
                if (ups == 2 && parts.length == 2) return repo(parts[0] + "/" + parts[1]);
                return null;
            }
            return repo(url);
        } catch (IOException notGitHub) {
            return null;
        }
    }

    /** A path inside a source: relative, forward slashes, no empty, "." or ".." parts. */
    public static String relativePath(String input) throws IOException {
        String path = input == null ? "" : input.trim();
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.isEmpty() || path.length() > 400 || path.startsWith("/") || path.contains("\\") || path.chars().anyMatch(c -> c < 0x20))
            throw new IOException("Invalid submodule path: " + input);
        for (String part : path.split("/", -1))
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new IOException("Invalid submodule path: " + input);
        return path;
    }

    private static String encodePath(String path) throws IOException {
        StringBuilder out = new StringBuilder();
        for (String part : relativePath(path).split("/")) out.append(out.length() == 0 ? "" : "/").append(encode(part));
        return out.toString();
    }

    private static String encode(String part) {
        StringBuilder out = new StringBuilder();
        for (byte b : part.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~')
                out.append((char) c);
            else out.append(String.format(Locale.ROOT, "%%%02X", c));
        }
        return out.toString();
    }
}
