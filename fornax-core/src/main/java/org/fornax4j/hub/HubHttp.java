package org.fornax4j.hub;

import org.fornax4j.api.Secret;
import org.fornax4j.hub.HubException.Reason;
import org.fornax4j.hub.ModelSet.Source;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Hugging Face Hub's file endpoints, as {@code huggingface_hub} uses them: a HEAD on
 * {@code /<repo>/resolve/<revision>/<path>} for a file's commit, etag and size, and a GET (with {@code Range} to resume)
 * that redirects to the CDN. The token goes to the Hub's own scheme, host and port only, never to the CDN it redirects to.
 */
final class HubHttp {
    /**
     * A file as the Hub describes it. {@code etag} is its blob name in the cache: the sha256 for LFS files
     * ({@code X-Linked-Etag}), the git blob id otherwise ({@code ETag}). {@code size} is -1 when the Hub didn't say.
     */
    record RemoteFile(Source source, String commit, String etag, long size) {}

    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d+)-\\d+/(\\d+|\\*)");
    private static final int ATTEMPTS = 5;

    private final RepoIndex.Endpoint endpoint;
    /** The token now and where it came from, or null for none: read as each request is made, so it may change. */
    private final java.util.function.Supplier<HubToken.Found> token;
    private final HttpClient http;
    private final Duration retryDelay;

    /** An {@code endpoint} that was refused is refused again by {@link #head} and {@link #download}, not here. */
    HubHttp(RepoIndex.Endpoint endpoint, java.util.function.Supplier<HubToken.Found> token, HttpClient http, Duration retryDelay) {
        this.endpoint = endpoint;
        this.token = token;
        this.http = http;
        this.retryDelay = retryDelay;
    }

    static HttpClient defaultClient() {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(30)).build();
    }

    RepoIndex.Endpoint endpoint() { return endpoint; }

    boolean hasToken() { return token.get() != null; }

    /** The file's commit, etag and size, following the Hub's own redirects (a renamed repo) but not the CDN's. */
    RemoteFile head(Source s, Cancel cancel) throws IOException {
        URI uri = URI.create(endpoint.get() + "/" + s.repo() + "/resolve/" + encode(s.revision()) + "/" + encodePath(s.file()));
        HubToken.Found token = this.token.get();   // once: each hop, and a refusal's message, have the same one
        for (int hops = 0; hops < 10; hops++) {
            cancel.check();
            HttpResponse<Void> r;
            try {
                r = send(request(uri, token).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.discarding(), cancel);
            } catch (IOException e) { throw unreachable(endpoint, uri, s.repo(), e); }
            int code = r.statusCode();
            HttpHeaders h = r.headers();
            Optional<String> commit = h.firstValue("X-Repo-Commit");
            if (code >= 200 && code < 300 || code >= 300 && code < 400 && commit.isPresent()) {
                String etag = h.firstValue("X-Linked-Etag").or(() -> h.firstValue("ETag")).map(HubHttp::unquote).orElse(null);
                long size = h.firstValue("X-Linked-Size").or(() -> code < 300 ? h.firstValue("Content-Length") : Optional.empty())
                        .map(Long::parseLong).orElse(-1L);
                // both name paths in the cache (snapshots/<commit>, blobs/<etag>), so neither may be "..", say
                if (commit.isEmpty() || !CacheLayout.isCommit(commit.get()) || etag == null || !etag.matches("\\w[\\w.-]*"))
                    throw new HubException(Reason.PROTOCOL, s.repo(), s.repo() + " " + s.file() + ": the Hub didn't give its commit and etag");
                return new RemoteFile(s, commit.get(), etag, size);
            }
            if (code >= 300 && code < 400) {
                uri = uri.resolve(h.firstValue("Location").orElseThrow(() ->
                        new HubException(Reason.PROTOCOL, s.repo(), s.repo() + ": a redirect without a Location")));
                continue;
            }
            throw failure(code, s.repo(), s.file(), h, token);
        }
        throw new HubException(Reason.PROTOCOL, s.repo(), s.repo() + " " + s.file() + ": too many redirects");
    }

    /**
     * Downloads {@code f} into {@code part}, resuming from what is already there, retrying a dropped connection (until
     * five tries in a row add nothing), and checking its size and hash: sha256 for an LFS etag, git's blob sha1 for a git
     * etag. A mismatch deletes {@code part}. {@code progress} receives the file's bytes on disk so far. A Hub that can't
     * be reached once the tries are used up is {@link #unreachable}'s.
     */
    void download(RemoteFile f, Path part, LongConsumer progress, Cancel cancel) throws IOException {
        URI uri = URI.create(endpoint.get() + "/" + f.source().repo() + "/resolve/" + f.commit() + "/" + encodePath(f.source().file()));
        Digest digest = Digest.of(f);
        // a dropped connection resumes from what we have; it gives up after ATTEMPTS drops in a row that got no further
        // than the furthest any try reached (not just the last: a server ignoring Range restarts from zero each time)
        long furthest = Files.exists(part) ? Files.size(part) : 0;
        URI[] asked = {uri};   // the last address asked, a redirect's (the CDN's), as a Hub it can't reach names it
        for (int stalled = 0; ; ) {
            try {
                fetch(uri, asked, f, part, digest, progress, cancel);
                break;
            } catch (HubException e) {   // the Hub's refusal, or the disk's: never a dropped connection, which fetch leaves as it is
                throw e;
            } catch (IOException e) {
                cancel.check();   // a cancel closes the stream, which lands here
                long now = Files.exists(part) ? Files.size(part) : 0;
                stalled = now > furthest ? 0 : stalled + 1;
                furthest = Math.max(furthest, now);
                if (stalled == ATTEMPTS) throw unreachable(endpoint, asked[0], f.source().repo(), e);
                cancel.sleep(retryDelay.multipliedBy(stalled + 1));
            }
        }
        long have = Files.size(part);
        if (f.size() >= 0 && have != f.size()) {
            Files.deleteIfExists(part);
            throw new HubException(Reason.PROTOCOL, f.source().repo(), f.source().file() + ": got " + have + " bytes, expected " + f.size());
        }
        if (digest != null && !digest.matches(f.etag())) {
            Files.deleteIfExists(part);
            throw new HubException(Reason.CHECKSUM_MISMATCH, f.source().repo(), f.source().repo() + " " + f.source().file()
                    + ": the download's " + digest.name + " is " + digest.hex() + ", but the Hub says " + f.etag()
                    + ". The partial file was deleted; pull again.");
        }
    }

    private void fetch(URI uri, URI[] asked, RemoteFile f, Path part, Digest digest, LongConsumer progress, Cancel cancel) throws IOException {
        long have = Files.exists(part) ? Files.size(part) : 0;
        if (f.size() >= 0 && have > f.size()) { Files.delete(part); have = 0; }
        if (digest != null) { digest.reset(); if (have > 0) digest.hash(part, cancel); }
        progress.accept(have);
        if (f.size() >= 0 && have == f.size()) {
            if (have == 0) { Files.createDirectories(part.getParent()); Files.write(part, new byte[0]); }   // an empty file
            return;
        }

        HttpResponse<InputStream> r = null;
        HubToken.Found token = this.token.get();   // once: each hop, and a refusal's message, have the same one
        for (int hops = 0; hops < 10; hops++) {
            HttpRequest.Builder req = request(uri, token);
            if (have > 0) req.header("Range", "bytes=" + have + "-");
            asked[0] = uri;
            r = send(req.build(), HttpResponse.BodyHandlers.ofInputStream(), cancel);
            int code = r.statusCode();
            if (code < 300 || code >= 400) break;
            String loc = r.headers().firstValue("Location").orElse(null);
            r.body().close();
            if (loc == null) throw new HubException(Reason.PROTOCOL, f.source().repo(), "a redirect without a Location");
            uri = uri.resolve(loc);
        }
        int code = r.statusCode();
        if (code == 416 && f.size() >= 0 && have == f.size()) { r.body().close(); return; }
        if (code != 200 && code != 206) {
            r.body().close();
            throw failure(code, f.source().repo(), f.source().file(), r.headers(), token);
        }
        boolean append = code == 206;
        if (append) {
            Matcher m = CONTENT_RANGE.matcher(r.headers().firstValue("Content-Range").orElse(""));
            if (!m.matches() || Long.parseLong(m.group(1)) != have) {   // not the bytes asked for: start over
                r.body().close();
                Files.deleteIfExists(part);
                throw new IOException("the server resumed at the wrong offset");
            }
        } else if (have > 0) {   // the server sent the whole file: start over
            have = 0;
            if (digest != null) digest.reset();
            progress.accept(0);
        }
        Files.createDirectories(part.getParent());
        try (InputStream in = cancel.track(r.body());
             OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                     append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] buf = new byte[1 << 20];
            for (int n; (n = in.read(buf)) > 0; ) {
                cancel.check();
                out.write(buf, 0, n);
                if (digest != null) digest.update(buf, n);
                have += n;
                progress.accept(have);
            }
        } finally {
            cancel.untrack();
        }
        // a body that ends cleanly but short (no Content-Length to hold it to): resume it, as for a dropped connection
        if (f.size() >= 0 && have < f.size()) throw new IOException("the transfer ended at " + have + " of " + f.size() + " bytes");
    }

    /** A request to {@code uri}, with {@code token} (null for none) if it {@linkplain #sendsToken may carry it}. */
    private HttpRequest.Builder request(URI uri, HubToken.Found token) throws HubException {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).header("User-Agent", userAgent());
        if (token != null && sendsToken(uri, endpoint.get())) authorize(b, token.token(), token.from());
        return b;
    }

    /** Adds the token. One no header can carry is refused here, with a message of our own that doesn't repeat it. */
    static void authorize(HttpRequest.Builder b, Secret token, String from) throws HubException {
        try { b.header("Authorization", "Bearer " + token.reveal()); }
        catch (IllegalArgumentException e) {   // not as the cause, which would print it too
            throw new HubException(Reason.ACCESS_DENIED, null, theToken(from) + " can't be sent: it has a character that no HTTP header can carry.");
        }
    }

    /** The token a refused request sent, named by where it came from when that is known. */
    static String theToken(String from) { return from == null ? "A token" : "The token from " + from; }

    /**
     * Whether a request to {@code uri} may carry the token: only to the endpoint's own scheme, host and port, so a
     * redirect to the CDN, or from https to http on the same host, never sends it elsewhere or in the clear.
     */
    static boolean sendsToken(URI uri, URI endpoint) {
        return uri.getHost() != null && uri.getHost().equalsIgnoreCase(endpoint.getHost()) && uri.getPort() == endpoint.getPort()
                && uri.getScheme() != null && uri.getScheme().equalsIgnoreCase(endpoint.getScheme());
    }

    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler, Cancel cancel) throws IOException {
        try { return http.send(req, handler); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancel.check();
            throw new IOException("interrupted", e);
        }
    }

    /**
     * {@code cause} as a Hub that couldn't be reached ({@link Reason#UNREACHABLE}) when it is one: a connection refused
     * or a host that doesn't resolve ({@link java.net.ConnectException}, {@link java.net.UnknownHostException}), a
     * timeout ({@link java.net.http.HttpTimeoutException}, connecting or waiting), or a TLS handshake that failed
     * ({@link javax.net.ssl.SSLHandshakeException}: a mirror whose certificate isn't trusted, say), as
     * {@code ServerUnreachableException} sorts them. Its message names {@code endpoint}, or the address {@code asked}
     * by its scheme, host and port only (a CDN's holds a signature) where a redirect sent it elsewhere, why (the first message in its
     * causes, else its class's name), and how its hub is made offline ({@link RepoIndex.Endpoint#goOffline}), decided
     * as the hub was built; the cause is kept. Any other {@link IOException} is {@code cause} itself.
     */
    static IOException unreachable(RepoIndex.Endpoint endpoint, URI asked, String repo, IOException cause) {
        if (!(cause instanceof java.net.ConnectException || cause instanceof java.net.UnknownHostException
                || cause instanceof java.net.http.HttpTimeoutException || cause instanceof javax.net.ssl.SSLHandshakeException))
            return cause;
        Throwable t = cause;
        while (t.getMessage() == null && t.getCause() != null) t = t.getCause();
        String where = asked == null || asked.getHost() == null || sendsToken(asked, endpoint.get()) ? endpoint.toString()
                : asked.getScheme() + "://" + asked.getHost() + (asked.getPort() < 0 ? "" : ":" + asked.getPort())
                  + ", where " + endpoint + " sent it";
        return new HubException(Reason.UNREACHABLE, repo, "couldn't reach " + where + " ("
                + (t.getMessage() != null ? t.getMessage() : cause.getClass().getSimpleName()) + "). Check the network "
                + "connection; " + endpoint.goOffline() + ", Fornax4j uses only what is already downloaded.", cause);
    }

    /** {@code token}: the one the refused request was made with, null for none. */
    private HubException failure(int code, String repo, String path, HttpHeaders h, HubToken.Found token) {
        String what = repo + " " + path;
        String errorCode = h.firstValue("X-Error-Code").orElse("");
        String page = endpoint + "/" + repo;
        if ((code == 401 || code == 404) && errorCode.equals("RepoNotFound"))
            return new HubException(Reason.NOT_FOUND, repo, repo + ": no such repo on " + endpoint
                    + (token == null ? ", or it is private (" + HubToken.advice(this.token) + ", with a token that can read it)."
                       : " that your token can read."));
        return switch (code) {
            case 401, 403 -> new HubException(Reason.ACCESS_DENIED, repo, what + ": access denied (HTTP " + code + "). "
                    + (token == null
                       ? repo + " is gated or private. Accept its terms on " + page + ", then " + HubToken.advice(this.token)
                         + ", with a token from " + endpoint + "/settings/tokens."
                       : theToken(token.from()) + " was sent. Check that you accepted " + repo + "'s terms on " + page + " and that the token can read it."));
            case 404 -> new HubException(Reason.NOT_FOUND, repo, what + ": not found on " + endpoint
                    + " (" + (errorCode.equals("RevisionNotFound") ? "no such revision" : "no such file at that revision") + ").");
            case 429 -> new HubException(Reason.RATE_LIMITED, repo, what + ": rate limited (HTTP 429). Try again later"
                    + (token == null ? ", or " + HubToken.advice(this.token) + "." : "."));
            default -> new HubException(Reason.PROTOCOL, repo, what + ": HTTP " + code
                    + h.firstValue("X-Error-Message").map(m -> ": " + m).orElse(""));
        };
    }

    static String encode(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }

    static String encodePath(String path) {
        StringBuilder b = new StringBuilder();
        for (String seg : path.split("/")) { if (!b.isEmpty()) b.append('/'); b.append(encode(seg)); }
        return b.toString();
    }

    private static String unquote(String etag) {
        String e = etag.trim();
        if (e.startsWith("W/")) e = e.substring(2);
        if (e.length() >= 2 && e.startsWith("\"") && e.endsWith("\"")) e = e.substring(1, e.length() - 1);
        return e.toLowerCase(Locale.ROOT);
    }

    private static String userAgent() {
        String v = HubHttp.class.getPackage().getImplementationVersion();
        return "fornax/" + (v == null ? "dev" : v) + "; java/" + Runtime.version().feature();
    }

    /** The hash an etag names: sha256 of the content (LFS), or git's sha1 of "blob <size>\0" and the content. */
    static final class Digest {
        final String name;
        private final MessageDigest md;
        private final byte[] prefix;
        private String hex;

        private Digest(String name, String algorithm, byte[] prefix) {
            this.name = name;
            this.prefix = prefix;
            try { this.md = MessageDigest.getInstance(algorithm); }
            catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
            reset();
        }

        /** The digest to check {@code f} against, or null when its etag is neither kind (or a git blob of unknown size). */
        static Digest of(RemoteFile f) {
            if (CacheLayout.isSha256(f.etag())) return sha256();
            if (f.etag().matches("[0-9a-f]{40}") && f.size() >= 0)
                return new Digest("git blob sha1", "SHA-1", ("blob " + f.size() + "\0").getBytes(StandardCharsets.US_ASCII));
            return null;
        }

        /** A sha256 of a file's contents, as an LFS file's etag is: what an import is checked against. */
        static Digest sha256() { return new Digest("sha256", "SHA-256", new byte[0]); }

        void reset() { md.reset(); md.update(prefix); hex = null; }

        void update(byte[] b, int n) { md.update(b, 0, n); }

        void hash(Path file, Cancel cancel) throws IOException { hash(file, cancel, n -> {}); }

        /** {@link #update}s with the file's bytes, {@code read} told how many so far after each chunk. */
        void hash(Path file, Cancel cancel, LongConsumer read) throws IOException {
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[1 << 20];
                long done = 0;
                for (int n; (n = in.read(buf)) > 0; ) {
                    cancel.check();
                    md.update(buf, 0, n);
                    read.accept(done += n);
                }
            }
        }

        String hex() { if (hex == null) hex = HexFormat.of().formatHex(md.digest()); return hex; }

        boolean matches(String etag) { return hex().equalsIgnoreCase(etag); }
    }

    /** A pull's cancel switch: a flag the loops check, and the stream in flight, closed to unblock a read. */
    static final class Cancel {
        private volatile boolean cancelled;
        private volatile InputStream current;

        void cancel() {
            cancelled = true;
            InputStream in = current;
            if (in != null) try { in.close(); } catch (IOException ignored) {}
        }

        boolean cancelled() { return cancelled || Thread.currentThread().isInterrupted(); }

        void check() {
            if (cancelled()) throw new CancellationException("the pull was cancelled");
        }

        void sleep(Duration d) {
            try { Thread.sleep(d); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            check();
        }

        InputStream track(InputStream in) {
            current = in;
            if (cancelled) cancel();
            return in;
        }

        void untrack() { current = null; }
    }
}
