package io.github.russianranger.esteria;

import io.github.russianranger.esteria.core.source.GitHubSource;
import io.github.russianranger.esteria.core.source.SourcePlan;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.Date;
import java.util.function.BooleanSupplier;

/**
 * The app's own HTTPS reads from GitHub for source intake (AZERROTHMULTI.md, Phase 3, revision 9),
 * made only after the person chose "Allow download" for the links shown: only
 * {@link GitHubSource#HOSTS}, every redirect checked again, bounded sizes and time, cancellable.
 * Builds never use this or any network.
 */
final class SourceDownloads {
    private static final int CONNECT_MS = 20_000, READ_MS = 60_000, MAX_REDIRECTS = 5;

    private SourceDownloads() { }

    /** GitHub answered 404: the file or commit does not exist (for .gitmodules: the source has no submodules). */
    static final class NotFound extends IOException { NotFound(String url) {
        super("GitHub shows nothing at " + url + ". The commit may not exist there, or the repository is private: then download its ZIP where you are signed in, and import that"); } }

    /** An open answer from an allowed host. The caller reads and disconnects it. */
    static HttpURLConnection open(String url, String accept) throws IOException { return open(url, accept, false); }

    /**
     * A download a server's source declares, from wherever it says, by the person's word for that address: HTTPS on every
     * hop. The caller keeps the bytes only when they have the hash the source declares.
     */
    static HttpURLConnection openDeclared(String url) throws IOException { return open(url, null, true); }

    private static HttpURLConnection open(String url, String accept, boolean anywhere) throws IOException {
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (anywhere ? !current.startsWith("https://") : !GitHubSource.allowedHost(current))
                throw new IOException((anywhere ? "Refusing a link that is not HTTPS: " : "Refusing a link outside GitHub: ") + current);
            HttpURLConnection connection = (HttpURLConnection) new URL(current).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_MS);
            connection.setReadTimeout(READ_MS);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", BuildConfig.APP_NAME + "/" + BuildConfig.VERSION_NAME);
            if (accept != null) connection.setRequestProperty("Accept", accept);
            int code;
            try { code = connection.getResponseCode(); }
            catch (IOException unreachable) { connection.disconnect(); throw new IOException((anywhere ? new URL(current).getHost() : "GitHub") + " could not be reached (" + unreachable.getMessage() + ")", unreachable); }
            if (code >= 300 && code < 400) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null) throw new IOException("GitHub redirected without a location: " + current);
                current = new URL(new URL(current), location).toString();
                continue;
            }
            if (code == 200) return connection;
            String remaining = connection.getHeaderField("X-RateLimit-Remaining"), reset = connection.getHeaderField("X-RateLimit-Reset");
            connection.disconnect();
            if (code == 404) throw new NotFound(current);
            if ((code == 403 || code == 429) && "0".equals(remaining)) {
                String when = "";
                try { when = " It allows more at " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(Long.parseLong(reset) * 1000L)) + "."; }
                catch (RuntimeException unknown) { /* the time is only a hint */ }
                throw new IOException("GitHub allows 60 lookups an hour without an account, and they are used up." + when
                    + " Try again then, or choose Offline only.");
            }
            throw new IOException((anywhere ? new URL(current).getHost() : "GitHub") + " answered " + code + " for " + current);
        }
        throw new IOException("Too many redirects from " + url);
    }

    /** A small text answer (UTF-8, at most {@code max} bytes, as {@code accept}); null for a 404 when {@code missingIsNull}. */
    static String text(String url, String accept, int max, boolean missingIsNull, BooleanSupplier cancelled) throws IOException {
        HttpURLConnection connection;
        try { connection = open(url, accept); }
        catch (NotFound missing) { if (missingIsNull) return null; throw missing; }
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16 * 1024];
            for (int count; (count = input.read(buffer)) != -1; ) {
                if (cancelled != null && cancelled.getAsBoolean()) throw new java.io.InterruptedIOException("Stopped");
                if (bytes.size() + count > max) throw new IOException("GitHub's answer is larger than expected: " + url);
                bytes.write(buffer, 0, count);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        } finally { connection.disconnect(); }
    }

    /** Looks up what a source needs with the app's own reads (see {@link GitHubSource#plan}); 404 answers count as "nothing there". */
    static SourcePlan lookUp(GitHubSource.Repo repo, String ref, java.util.function.Consumer<String> reading, BooleanSupplier cancelled)
            throws IOException {
        return GitHubSource.plan(repo, ref, (url, accept, max) -> text(url, accept, max, true, cancelled), reading);
    }
}
