package org.liberationdata.fornax.hub;

import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.hub.HubException.Reason;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * A repo's file list from the Hub's API: what {@link FornaxHub#fetch} picks a model reference's files from, and
 * {@code fornax pull org/name}'s GGUF picker, tags and globs; and the start of a GGUF's header
 * ({@link #ggufMetadata}), for what a model is before it is downloaded. Only those: {@link FornaxHub} downloads the files.
 */
public final class RepoIndex {
    /** A file in a repo, with its size (-1 when the Hub didn't say). */
    public record RepoFile(String path, long size) {}

    /** A repo's files at a revision, without any whose name has a control character; {@code commit} is the commit the revision named when asked. */
    public record RepoInfo(String repo, String commit, List<RepoFile> files) {
        public Optional<RepoFile> file(String path) { return files.stream().filter(f -> f.path().equals(path)).findFirst(); }
    }

    static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\u2028\\u2029]");

    /**
     * The most of a file list {@link #info} reads: 4 MiB. A repo's list is tens of KB (a GGUF repo of every
     * quantization, shards included, is under 40 KB), and this still holds one of several thousand files, while a Hub
     * that sends a huge or endless body costs this much memory at most. The read stops one byte past it, and a list
     * that long is refused ({@link Reason#PROTOCOL}), never parsed cut short.
     */
    static final int MAX_LISTING_BYTES = 4 << 20;

    private final Endpoint endpoint;
    /** The token now and where it came from, or null for none: read as each request is made, so it may change. */
    private final java.util.function.Supplier<HubToken.Found> token;
    private final boolean offline;
    // redirects are followed by hand, so the token goes to the endpoint only (Java 22's client forwards it anywhere)
    private final HttpClient http;

    /**
     * The Hub at {@code endpoint}, with {@code token} for private and gated repos (trimmed; null or blank: none), online. An endpoint
     * {@link #endpoint(URI)} refuses is refused by {@link #info}, not here.
     */
    public RepoIndex(URI endpoint, String token) { this(endpoint, token, false); }

    /**
     * {@code offline}: {@link #info} fails at once, as {@code FornaxHub} does for a missing file under HF_HUB_OFFLINE.
     * An endpoint {@link #endpoint(URI)} refuses is refused by {@link #info}, not here.
     */
    public RepoIndex(URI endpoint, String token, boolean offline) {
        this(Endpoint.of(() -> endpoint(endpoint)), HubToken.fixed(token, null), offline, HubHttp.defaultClient());
    }

    /** {@code http} must not follow redirects ({@link FornaxHub.Builder#httpClient}): they're followed by hand. */
    RepoIndex(Endpoint endpoint, java.util.function.Supplier<HubToken.Found> token, boolean offline, HttpClient http) {
        this.http = http;
        this.endpoint = endpoint;
        this.token = token;
        this.offline = offline;
    }

    /** {@code HF_ENDPOINT} (default https://huggingface.co), the token {@link HubToken#find()} finds and HF_HUB_OFFLINE, as FornaxHub uses. */
    public static RepoIndex standard() {
        String off = System.getenv("HF_HUB_OFFLINE");
        boolean offline = off != null && java.util.Set.of("1", "true", "yes", "on").contains(off.trim().toLowerCase(java.util.Locale.ROOT));
        HubToken.Found found = HubToken.found().orElse(null);
        return new RepoIndex(Endpoint.of(RepoIndex::endpoint), () -> found, offline, HubHttp.defaultClient());
    }

    /**
     * {@code HF_ENDPOINT}, else https://huggingface.co, as {@link #endpoint(URI)} has it.
     *
     * @throws IllegalArgumentException for a value that isn't a URL with a host, or has an {@code @} after its host,
     *         saying which without repeating it
     */
    public static URI endpoint() { return endpoint(System.getenv("HF_ENDPOINT")); }

    /**
     * The setting's value. One that can't be used is refused with what is wrong with it, as {@link #endpoint(URI)}
     * says, but none of it: it may hold a password.
     */
    static URI endpoint(String setting) {
        if (setting == null || setting.isBlank()) return endpoint(URI.create("https://huggingface.co"));
        try {
            return endpoint(new URI(setting.strip()));
        } catch (Refused r) {
            throw new IllegalArgumentException(r.ofTheSetting);
        } catch (java.net.URISyntaxException | IllegalArgumentException e) {   // any other message may hold the value
            throw new IllegalArgumentException("HF_ENDPOINT isn't a URL; set it to one such as https://huggingface.co");
        }
    }

    /** {@link #endpoint(URI)}'s refusals: fixed words, which never hold the address, so HF_ENDPOINT's can say them too. */
    private static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        final String ofTheSetting;

        private Refused(String message, String ofTheSetting) {
            super(message);
            this.ofTheSetting = ofTheSetting;
        }
    }

    /**
     * A Hub's address as Fornax uses it, and puts in messages: without a trailing slash, or a user name and password,
     * which Java's HTTP client never sends anyway. One with no host part ({@code user:password@mirror}), or with an
     * {@code @} after it (a password whose {@code /}, {@code ?} or {@code #} isn't percent-encoded ends the host part
     * early, and would be kept), is refused unrepeated.
     * A {@link FornaxHub} or {@code RepoIndex} given a refused address is still made, and serves what is on disk: the
     * refusal is thrown by each use of the Hub (a listing, a download), and {@link FornaxHub#toString()} doesn't show it.
     *
     * @throws IllegalArgumentException for an address without a host, or with an {@code @} after it, without repeating it
     */
    public static URI endpoint(URI given) {
        String authority = given.getRawAuthority();
        // no authority, or none but a port after its last @ (https://user:password@/path, ...@:8443): no host either way
        if (authority == null || authority.substring(authority.lastIndexOf('@') + 1).replaceFirst("^:\\d*$", "").isEmpty())
            throw new Refused("a Hub's URL has a host, as https://huggingface.co has",
                    "HF_ENDPOINT has no host; set it to a URL that starts with https://, such as https://huggingface.co");
        if (java.util.stream.Stream.of(given.getRawPath(), given.getRawQuery(), given.getRawFragment()).anyMatch(p -> p != null && p.contains("@")))
            throw new Refused("a Hub's URL has no @ after its host: percent-encode a /, ? or # in its password",
                    "HF_ENDPOINT has an @ after its host; percent-encode a /, ? or # in its password");
        String s = given.toString().replaceAll("/+$", "");
        if (authority.contains("@"))
            s = s.replaceFirst(java.util.regex.Pattern.quote("//" + authority), java.util.regex.Matcher.quoteReplacement("//" + authority.substring(authority.lastIndexOf('@') + 1)));
        return URI.create(s);
    }

    /**
     * The repo's files at {@code revision} (a branch, tag or commit). The Hub's list is read to 4 MiB at most: one
     * longer is refused ({@link Reason#PROTOCOL}), not parsed cut short.
     *
     * @throws IllegalArgumentException when the endpoint is one {@link #endpoint(URI)} refuses, with its message
     */
    public RepoInfo info(String repo, String revision) throws IOException {
        if (offline) throw new HubException(Reason.OFFLINE, repo, repo + ": listing its files needs the Hub, and HF_HUB_OFFLINE "
                + "is set. Unset it to download from " + repo + "; a model already in the cache is used without the Hub.");
        HubToken.Found token = this.token.get();   // once: each hop, and a refusal's message, have the same one
        HttpResponse<InputStream> r = get(URI.create(this.endpoint.get() + "/api/models/" + repo + "/revision/" + encode(revision)
                + "?blobs=true"), repo, null, null, token);
        byte[] body;
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) throw failure(r.statusCode(), repo, revision, token);
            body = in.readNBytes(MAX_LISTING_BYTES + 1);
        }
        if (body.length > MAX_LISTING_BYTES) throw new HubException(Reason.PROTOCOL, repo, repo + ": the Hub's file list is over "
                + (MAX_LISTING_BYTES >> 20) + " MiB, more than Fornax reads");
        Object json = Json.parse(new String(body, StandardCharsets.UTF_8));
        List<RepoFile> files = new ArrayList<>();
        if (Json.get(json, "siblings") instanceof List<?> siblings) {
            for (Object o : siblings) {
                if (!(o instanceof Map<?, ?> s) || !(s.get("rfilename") instanceof String path) || CONTROL.matcher(path).find()) continue;
                long size = s.get("size") instanceof Number n ? n.longValue() : -1;
                if (Json.get(s, "lfs", "size") instanceof Number n) size = n.longValue();
                files.add(new RepoFile(path, size));
            }
        }
        if (!(Json.get(json, "sha") instanceof String commit) || !CacheLayout.isCommit(commit))
            throw new HubException(Reason.PROTOCOL, repo, repo + ": the Hub didn't say which commit " + revision + " is");
        return new RepoInfo(repo, commit, List.copyOf(files));
    }

    /**
     * The most of a GGUF {@link #ggufMetadata} reads: 256 KiB, asked for with a {@code Range}. The keys before a header's
     * tokenizer (its architecture, hyperparameters and pooling type) are a few KB; the tokenizer's arrays after them
     * are megabytes, and aren't read.
     */
    static final int MAX_HEADER_BYTES = 256 << 10;

    /**
     * How long {@link #ggufMetadata} waits for the file's answer, and then for its bytes: what it reads only adds to a
     * listing, which shouldn't wait on a Hub or CDN that never answers, or sends the bytes a few at a time.
     */
    static final Duration HEADER_TIMEOUT = Duration.ofSeconds(20);

    /**
     * The metadata at the start of a GGUF in the repo, up to the first key {@code stop} takes
     * ({@link GgufHeader#readUntil}), read from its first {@link #MAX_HEADER_BYTES} at most, without downloading the
     * file: a {@code Range} request to the Hub's {@code /<repo>/resolve/<commit>/<path>}, with the token, which goes to
     * the Hub alone, never to the CDN it redirects to. Empty when those bytes aren't a GGUF, or end before {@code stop}
     * or the metadata does.
     *
     * @throws HubException             as the Hub refuses the file ({@code NOT_FOUND}, {@code ACCESS_DENIED}, ...),
     *                                  and offline
     * @throws IOException              when the Hub can't be reached, or it or the CDN doesn't answer, or send the
     *                                  bytes, within {@link #HEADER_TIMEOUT} ({@link HttpTimeoutException})
     * @throws IllegalArgumentException when the endpoint is one {@link #endpoint(URI)} refuses, with its message, or a
     *                                  redirect is to an address the client can't ask (not HTTP, or not an address)
     */
    public Optional<Map<String, Object>> ggufMetadata(String repo, String commit, String path, Predicate<String> stop)
            throws IOException {
        return ggufMetadata(repo, commit, path, stop, HEADER_TIMEOUT);
    }

    /**
     * {@link #ggufMetadata(String, String, String, Predicate)}, waiting {@code timeout} for each answer and for the
     * bytes after it. The client's request timeout ends at the answer's headers, so the bytes have their own: the body
     * is closed when it passes, which wakes the read.
     */
    Optional<Map<String, Object>> ggufMetadata(String repo, String commit, String path, Predicate<String> stop, Duration timeout)
            throws IOException {
        if (offline) throw new HubException(Reason.OFFLINE, repo, repo + ": reading " + path + "'s header needs the Hub, and HF_HUB_OFFLINE is set.");
        HubToken.Found token = this.token.get();   // once: each hop, and a refusal's message, have the same one
        HttpResponse<InputStream> r = get(URI.create(this.endpoint.get() + "/" + repo + "/resolve/" + encode(commit) + "/"
                + HubHttp.encodePath(path)), repo, "bytes=0-" + (MAX_HEADER_BYTES - 1), timeout, token);
        byte[] head;
        var late = new AtomicBoolean();
        try (InputStream in = r.body()) {   // closing it read to the cap drops the rest, from a server that sent it all
            if (r.statusCode() != 200 && r.statusCode() != 206) throw failure(r.statusCode(), repo, commit, token);
            var deadline = CompletableFuture.runAsync(() -> {
                late.set(true);
                try { r.body().close(); } catch (IOException e) { /* closed is all it is for */ }
            }, CompletableFuture.delayedExecutor(timeout.toNanos(), TimeUnit.NANOSECONDS));
            try { head = in.readNBytes(MAX_HEADER_BYTES); }
            finally { deadline.cancel(false); }
        } catch (IOException e) {
            if (late.get()) throw new HttpTimeoutException(repo + ": " + path + "'s header didn't arrive within " + timeout);
            throw e;
        }
        return GgufHeader.readUntil(new ByteArrayInputStream(head), stop);
    }

    /**
     * A GET of {@code uri} (with {@code range}, and waiting {@code timeout} for each answer, unless null), following
     * redirects by hand: the Hub's own (a renamed repo) keep {@code token} (null for none), others (the CDN) don't get it. A redirect's body
     * is never read.
     */
    private HttpResponse<InputStream> get(URI uri, String repo, String range, Duration timeout, HubToken.Found token) throws IOException {
        URI endpoint = this.endpoint.get();
        for (int hops = 0; hops < 10; hops++) {
            HttpRequest.Builder req = HttpRequest.newBuilder(uri).header("User-Agent", "fornax");
            if (range != null) req.header("Range", range);
            if (timeout != null) req.timeout(timeout);
            if (token != null && HubHttp.sendsToken(uri, endpoint)) HubHttp.authorize(req, token.token(), token.from());
            HttpResponse<InputStream> r;
            try { r = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream()); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted", e); }
            if (r.statusCode() < 300 || r.statusCode() >= 400) return r;
            r.body().close();
            String loc = r.headers().firstValue("Location").orElseThrow(() ->
                    new HubException(Reason.PROTOCOL, repo, repo + ": a redirect without a Location"));
            uri = uri.resolve(loc);
        }
        throw new HubException(Reason.PROTOCOL, repo, repo + ": too many redirects");
    }

    /** {@code token}: the one the refused request was made with, null for none. */
    private HubException failure(int code, String repo, String revision, HubToken.Found token) {
        String page = endpoint + "/" + repo;
        return switch (code) {
            case 401, 403 -> new HubException(Reason.ACCESS_DENIED, repo, repo + ": access denied (HTTP " + code + "). "
                    + (token == null ? "It may be private or gated: accept its terms on " + page + ", then set HF_TOKEN "
                                       + "(or run `hf auth login`)."
                                     : (token.from() == null ? "" : HubHttp.theToken(token.from()) + " was sent. ") + "Check that the token can read " + repo + " and that you accepted its terms on " + page + "."));
            case 404 -> new HubException(Reason.NOT_FOUND, repo, repo + (revision.equals("main") ? "" : " at " + revision)
                    + ": not found on " + endpoint + " (names are case-sensitive"
                    + (token == null ? "; a private repo needs HF_TOKEN)." : ")."));
            case 429 -> new HubException(Reason.RATE_LIMITED, repo, repo + ": rate limited (HTTP 429). Try again later"
                    + (token == null ? ", or set HF_TOKEN." : "."));
            default -> new HubException(Reason.PROTOCOL, repo, repo + ": HTTP " + code + " from " + endpoint);
        };
    }

    /**
     * A Hub's address as {@link #endpoint(URI)} has it or, for one it refuses, the refusal, which {@link #get()} throws
     * at each use of the Hub, so that a hub with an unusable HF_ENDPOINT still serves what is on disk.
     */
    record Endpoint(URI uri, String refusal) {
        static Endpoint of(java.util.function.Supplier<URI> address) {
            try { return new Endpoint(address.get(), null); }
            catch (IllegalArgumentException e) { return new Endpoint(null, e.getMessage()); }
        }

        /** The address, or the refusal, thrown again (its message never holds the address). */
        URI get() {
            if (uri == null) throw new IllegalArgumentException(refusal);
            return uri;
        }

        /** The address, or for a refused one, words that don't repeat it. */
        @Override public String toString() { return uri != null ? uri.toString() : "an unusable Hub URL"; }
    }

    private static String encode(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }
}
