package org.fornax4j.hub;

import org.fornax4j.Json;
import org.fornax4j.hub.HubException.Reason;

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
    /**
     * A file in a repo, with its size (-1 when the Hub didn't say) and, for an LFS file (weights), the sha256 the Hub's
     * list gives it (null for a git file, or where the list doesn't say): what a set pins it by ({@link FineTunes}).
     */
    public record RepoFile(String path, long size, String sha256) {
        public RepoFile {
            if (sha256 != null && !CacheLayout.isSha256(sha256)) sha256 = null;
        }

        public RepoFile(String path, long size) { this(path, size, null); }
    }

    /**
     * A repo's files at a revision, without any whose name has a control character; {@code commit} is the commit the
     * revision named when asked. The same answer of the Hub's carries the card's front matter and whether the repo is
     * gated, so these come with it, no request more: {@code license}, the licence as the card states it
     * ({@link #license(Object)}), null where it states none; {@code gated}, whether the Hub says the repo is gated
     * ({@link #gated(Object)}).
     */
    public record RepoInfo(String repo, String commit, List<RepoFile> files, String license, boolean gated,
                           List<String> baseModels) {
        /**
         * @param baseModels the repos its model card's {@code base_model} names ({@link RepoIndex#baseModels}), as
         *                   {@code owner/name}; empty where it names none
         */
        public RepoInfo {
            baseModels = baseModels == null ? List.of() : List.copyOf(baseModels);
        }

        public RepoInfo(String repo, String commit, List<RepoFile> files, String license, boolean gated) {
            this(repo, commit, files, license, gated, List.of());
        }

        public RepoInfo(String repo, String commit, List<RepoFile> files) { this(repo, commit, files, null, false); }

        public Optional<RepoFile> file(String path) { return files.stream().filter(f -> f.path().equals(path)).findFirst(); }
    }

    /**
     * The licence a repo's model info (the Hub's {@code /api/models/<repo>} answer) says its card states: the front
     * matter's {@code license} ({@code cardData}), several joined with ", ", and for {@code other} its
     * {@code license_name} where it has one. Null where it states none, or the answer is no object. The card is anyone's:
     * in a list only its strings are names (an object or null in it is none), and a blank {@code license_name} leaves
     * {@code other}.
     */
    public static String license(Object modelInfo) {
        Object license = Json.get(modelInfo, "cardData", "license");
        if (license instanceof List<?> l)
            license = String.join(", ", l.stream().filter(n -> n instanceof String s && !s.isBlank()).map(String.class::cast).toList());
        if ("other".equals(license) && Json.get(modelInfo, "cardData", "license_name") instanceof String named && !named.isBlank())
            license = named;
        return license instanceof String s && !s.isBlank() ? s : null;
    }

    /** The most repos {@link #baseModels} keeps: a model card names a few. */
    static final int MAX_BASE_MODELS = 16;

    private static final java.util.regex.Pattern REPO_NAME = java.util.regex.Pattern.compile("[\\w.-]{1,96}/[\\w.-]{1,96}");

    /**
     * The repos the Hub's model info says its model was made from: its card's front matter's {@code base_model}
     * ({@code cardData}), one or a list, each as {@code owner/name}; anything else in it passed over, and at most
     * {@link #MAX_BASE_MODELS}. What a fine-tune of a catalogue set is told by (#898).
     */
    public static List<String> baseModels(Object modelInfo) {
        Object v = Json.get(modelInfo, "cardData", "base_model");
        List<?> all = v instanceof List<?> l ? l : v == null ? List.of() : List.of(v);
        return all.stream().filter(String.class::isInstance).map(String.class::cast).map(String::strip)
                .filter(s -> REPO_NAME.matcher(s).matches()).distinct().limit(MAX_BASE_MODELS).toList();
    }

    /** Whether a repo's model info says it is gated: {@code "gated": "auto"} or {@code "manual"} (or {@code true}); false is not. */
    public static boolean gated(Object modelInfo) {
        Object gated = modelInfo instanceof Map<?, ?> m ? m.get("gated") : null;
        return gated instanceof String || Boolean.TRUE.equals(gated);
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
    /** What makes this index offline, as a refusal says it ({@link #OFFLINE_ENV}, say); null for online. */
    private final String offline;
    // redirects are followed by hand, so the token goes to the endpoint only (Java 22's client forwards it anywhere)
    private final HttpClient http;

    /**
     * The Hub at {@code endpoint}, with {@code token} for private and gated repos (trimmed; null or blank: none), online. An endpoint
     * {@link #endpoint(URI)} refuses is refused by {@link #info}, not here.
     */
    public RepoIndex(URI endpoint, String token) { this(endpoint, token, false); }

    /**
     * {@code offline}: {@link #info} fails at once, as {@code FornaxHub} does for a missing file under HF_HUB_OFFLINE,
     * saying the app made it offline ({@link #OFFLINE_INDEX}). An endpoint {@link #endpoint(URI)} refuses is refused by
     * {@link #info}, not here.
     */
    public RepoIndex(URI endpoint, String token, boolean offline) {
        this(Endpoint.of(() -> endpoint(endpoint), GO_OFFLINE_INDEX), HubToken.fixed(token, null),
                offline ? OFFLINE_INDEX : null, HubHttp.defaultClient());
    }

    /** What makes an index or hub offline when {@code HF_HUB_OFFLINE} does, as a refusal says it. */
    static final String OFFLINE_ENV = "HF_HUB_OFFLINE is set";

    /** What makes a hub offline when its app built it {@code offline(true)} without saying why, as a refusal says it. */
    static final String OFFLINE_GIVEN = "the app's hub is offline (offline(true))";

    /** What makes an index offline when its app made it so ({@link #RepoIndex(URI, String, boolean)}), as a refusal says it. */
    static final String OFFLINE_INDEX = "the app made its index offline";

    /** How an index or hub that reads the environment is made offline, as a Hub it can't reach says it. */
    static final String GO_OFFLINE_ENV = "with HF_HUB_OFFLINE=1";

    /** How an index made with {@link #RepoIndex(URI, String, boolean)} is made offline, as a Hub it can't reach says it. */
    static final String GO_OFFLINE_INDEX = "with the app's index made offline";

    /**
     * {@code http} must not follow redirects ({@link FornaxHub.Builder#httpClient}): they're followed by hand.
     * {@code offline}: what makes it offline, as a refusal says it; null for online.
     */
    RepoIndex(Endpoint endpoint, java.util.function.Supplier<HubToken.Found> token, String offline, HttpClient http) {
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
        return new RepoIndex(Endpoint.of(RepoIndex::endpoint, GO_OFFLINE_ENV), () -> found, offline ? OFFLINE_ENV : null,
                HubHttp.defaultClient());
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
     * longer is refused ({@link Reason#PROTOCOL}), not parsed cut short. A Hub that can't be reached is a
     * {@link HubException} of {@link Reason#UNREACHABLE}, naming it ({@link HubHttp#unreachable}).
     *
     * @throws IllegalArgumentException when the endpoint is one {@link #endpoint(URI)} refuses, with its message
     */
    public RepoInfo info(String repo, String revision) throws IOException {
        if (offline != null) throw new HubException(Reason.OFFLINE, repo, repo + ": listing its files needs the Hub, and "
                + offline + ". Turn that off to download from " + repo + "; a model already in the cache is used without "
                + "the Hub.");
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
                files.add(new RepoFile(path, size, Json.get(s, "lfs", "sha256") instanceof String sha ? sha : null));
            }
        }
        if (!(Json.get(json, "sha") instanceof String commit) || !CacheLayout.isCommit(commit))
            throw new HubException(Reason.PROTOCOL, repo, repo + ": the Hub didn't say which commit " + revision + " is");
        return new RepoInfo(repo, commit, List.copyOf(files), license(json), gated(json), baseModels(json));
    }

    /**
     * A repo the Hub lists as made from another ({@link #derived}): its {@code owner/name}, its downloads and likes as the
     * Hub counts them, whether it is gated, and its licence as its card states it ({@link #license(Object)}), null where
     * it states none. {@code adapter}: the Hub tags it an adapter of the model (a LoRA) and nothing else, which no
     * catalogue set takes in place of a part.
     */
    public record Derived(String repo, long downloads, long likes, boolean gated, String license, boolean adapter) { }

    /** The most repos {@link #derived} asks the Hub for at once. */
    public static final int MAX_DERIVED = 100;

    /**
     * The repos whose model card names {@code base} as their {@code base_model}, as the Hub's model search lists them
     * ({@code /api/models?filter=base_model:<base>}): with {@code search} (null or blank: none), only those whose name
     * holds it, as the Hub matches it; most downloaded first, {@code limit} at most (1 to {@link #MAX_DERIVED}). Read to
     * {@link #MAX_LISTING_BYTES} at most, as {@link #info} reads a file list. One page only: what the person looks for
     * is found by searching, not by paging through every repo made from a popular model.
     *
     * @throws HubException             offline, or as the Hub refuses the search ({@code ACCESS_DENIED} for the token
     *                                  sent, or for none where one is wanted, {@code RATE_LIMITED}, ...)
     * @throws IllegalArgumentException when the endpoint is one {@link #endpoint(URI)} refuses, with its message
     */
    public List<Derived> derived(String base, String search, int limit) throws IOException {
        if (offline != null) throw new HubException(Reason.OFFLINE, base, "Finding what is made from " + base
                + " needs the Hub, and " + offline + ". Turn that off to search the Hub.");
        int n = Math.max(1, Math.min(MAX_DERIVED, limit));
        String q = "filter=" + encode("base_model:" + base) + (search == null || search.isBlank() ? "" : "&search=" + encode(search.strip()))
                + "&sort=downloads&direction=-1&limit=" + n
                + "&expand%5B%5D=downloads&expand%5B%5D=likes&expand%5B%5D=gated&expand%5B%5D=cardData&expand%5B%5D=tags";
        HubToken.Found token = this.token.get();
        HttpResponse<InputStream> r = get(URI.create(this.endpoint.get() + "/api/models?" + q), base, null, null, token);
        byte[] body;
        try (InputStream in = r.body()) {
            // a search reads no repo: a 401 or 403 is the token refused (or one wanted), never a gated repo's terms to accept
            if (r.statusCode() == 401 || r.statusCode() == 403)
                throw new HubException(Reason.ACCESS_DENIED, base, "The Hub refused its search for what is made from " + base
                        + " (HTTP " + r.statusCode() + "). " + (token == null ? "It may want a token: " + HubToken.advice(this.token) + "."
                        : HubHttp.theToken(token.from()) + " was sent: check that it is current, or unset it."));
            if (r.statusCode() != 200) throw failure(r.statusCode(), base, "main", token);
            body = in.readNBytes(MAX_LISTING_BYTES + 1);
        }
        if (body.length > MAX_LISTING_BYTES) throw new HubException(Reason.PROTOCOL, base, base + ": the Hub's search answer is over "
                + (MAX_LISTING_BYTES >> 20) + " MiB, more than Fornax reads");
        if (!(Json.parse(new String(body, StandardCharsets.UTF_8)) instanceof List<?> found))
            throw new HubException(Reason.PROTOCOL, base, base + ": the Hub's search answer isn't a list");
        List<Derived> out = new ArrayList<>();
        for (Object o : found) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("id") instanceof String repo) || !REPO_NAME.matcher(repo).matches()) continue;
            List<String> tags = m.get("tags") instanceof List<?> t ? t.stream().filter(String.class::isInstance).map(String.class::cast).toList() : List.of();
            String lower = base.toLowerCase(java.util.Locale.ROOT);
            java.util.function.Predicate<String> as = kind -> tags.stream().anyMatch(t -> t.toLowerCase(java.util.Locale.ROOT)
                    .equals("base_model:" + kind + ":" + lower));
            boolean adapter = as.test("adapter") && !as.test("finetune") && !as.test("quantized") && !as.test("merge");
            out.add(new Derived(repo, count(m.get("downloads")), count(m.get("likes")), gated(m), license(m), adapter));
            if (out.size() == n) break;
        }
        return List.copyOf(out);
    }

    private static long count(Object v) { return v instanceof Number x ? Math.max(0, x.longValue()) : 0; }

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
     *                                  and offline; {@link Reason#UNREACHABLE} when the Hub can't be reached, or it or
     *                                  the CDN doesn't answer, or send the bytes, within {@link #HEADER_TIMEOUT} (an
     *                                  {@link HttpTimeoutException} its cause)
     * @throws IOException              as the connection fails otherwise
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
        byte[] head = head(repo, commit, path, MAX_HEADER_BYTES, timeout, in -> in.readNBytes(MAX_HEADER_BYTES));
        return GgufHeader.readUntil(new ByteArrayInputStream(head), stop);
    }

    /**
     * The most of a file {@link #safetensorsHeader} and {@link #ggufHeader} read: 64 MiB, the
     * {@link TextEncoders#MAX_SAFETENSORS_HEADER} a safetensors header's own length is held to, so {@link #maxRead}'s 8
     * bytes over it are exactly its length and that header. A 22B diffusion model's header is a few MB, its GGUF's
     * tensor table less; a header longer than this isn't read, rather than read cut short.
     */
    static final long MAX_TABLE_BYTES = TextEncoders.MAX_SAFETENSORS_HEADER;

    /**
     * The most bytes a header read takes from the start of a file: a GGUF's {@link #MAX_TABLE_BYTES}, and a safetensors
     * file's 8-byte length before its header too. One cap for a read from the Hub and from disk
     * ({@link PartHeader#read(java.nio.file.Path)}, {@link PartFacts#of}), so a file in the cache isn't read further
     * than its repo's copy.
     */
    static long maxRead(boolean gguf) { return gguf ? MAX_TABLE_BYTES : MAX_TABLE_BYTES + 8; }

    /**
     * A safetensors file's header in the repo, as JSON (each tensor's {@code dtype}, {@code shape} and
     * {@code data_offsets}, and {@code __metadata__}), without downloading the file: its 8-byte little-endian length,
     * then that many bytes, from a {@code Range} request with the rules {@link #ggufMetadata} has (the token to the Hub
     * alone, never to the CDN; {@link #HEADER_TIMEOUT} for the answer and for the bytes). Empty for a file whose first
     * bytes aren't a safetensors header, or whose header is over {@link #MAX_TABLE_BYTES}.
     *
     * @throws IOException as {@link #ggufMetadata} throws it (a {@link HubException} for a refusal), and an
     *                     IllegalArgumentException for an unusable endpoint or redirect
     */
    public Optional<Map<String, Object>> safetensorsHeader(String repo, String commit, String path) throws IOException {
        return head(repo, commit, path, maxRead(false), HEADER_TIMEOUT, PartHeader::safetensors);
    }

    /**
     * A GGUF's metadata and tensor table in the repo ({@link GgufHeader#table}), without downloading the file, as
     * {@link #safetensorsHeader} reads a safetensors header: its tensors' shapes are past the 256 KiB
     * {@link #ggufMetadata} reads, after a language model's tokenizer. Empty for a file that isn't a GGUF, or whose
     * header is over {@link #MAX_TABLE_BYTES}.
     *
     * @throws IOException as {@link #ggufMetadata} throws it (a {@link HubException} for a refusal), and an
     *                     IllegalArgumentException for an unusable endpoint or redirect
     */
    public Optional<GgufHeader.Table> ggufHeader(String repo, String commit, String path) throws IOException {
        return head(repo, commit, path, maxRead(true), HEADER_TIMEOUT, GgufHeader::table);
    }

    /** What reads the start of a file from its body, which it leaves open. */
    private interface HeadReader<T> { T read(InputStream in) throws IOException; }

    /**
     * {@code read} over the first {@code max} bytes of {@code path} at {@code commit}, from a {@code Range} request to the
     * Hub's {@code /<repo>/resolve/<commit>/<path>}, waiting {@code timeout} for the answer and then for the bytes: the
     * client's request timeout ends at the answer's headers, so the bytes have their own, and the body is closed when it
     * passes, which wakes the read. The rest of the file is never read: closing the body drops it.
     */
    private <T> T head(String repo, String commit, String path, long max, Duration timeout, HeadReader<T> read)
            throws IOException {
        if (offline != null) throw new HubException(Reason.OFFLINE, repo, repo + ": reading " + path + "'s header needs the Hub, and " + offline + ".");
        HubToken.Found token = this.token.get();   // once: each hop, and a refusal's message, have the same one
        HttpResponse<InputStream> r = get(URI.create(this.endpoint.get() + "/" + repo + "/resolve/" + encode(commit) + "/"
                + HubHttp.encodePath(path)), repo, "bytes=0-" + (max - 1), timeout, token);
        var late = new AtomicBoolean();
        try (InputStream in = r.body()) {   // closing it before its end drops the rest, from a server that sent it all
            if (r.statusCode() != 200 && r.statusCode() != 206) throw failure(r.statusCode(), repo, commit, token);
            var deadline = CompletableFuture.runAsync(() -> {
                late.set(true);
                try { r.body().close(); } catch (IOException e) { /* closed is all it is for */ }
            }, CompletableFuture.delayedExecutor(timeout.toNanos(), TimeUnit.NANOSECONDS));
            try { return read.read(new Capped(in, max)); }
            finally { deadline.cancel(false); }
        } catch (IOException e) {
            if (late.get()) throw HubHttp.unreachable(endpoint, r.uri(), repo,
                    new HttpTimeoutException(repo + ": " + path + "'s header didn't arrive within " + timeout));
            throw e;
        }
    }

    /**
     * A stream that ends after {@code max} bytes, as a server that ignores {@code Range} sends the whole file; and a file
     * on disk whose header is read ({@link PartHeader#read(java.nio.file.Path)}, {@link PartFacts#of}), so a hostile one
     * can't make the reader keep more than that.
     */
    static final class Capped extends java.io.FilterInputStream {
        private long left;

        Capped(InputStream in, long max) { super(in); left = max; }

        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int b = super.read();
            if (b >= 0) left--;
            return b;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }

        @Override public long skip(long n) throws IOException {
            long k = super.skip(Math.min(n, left));
            left -= k;
            return k;
        }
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
            catch (IOException e) { throw HubHttp.unreachable(this.endpoint, uri, repo, e); }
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
                    + (token == null ? "It may be private or gated: accept its terms on " + page + ", then "
                                       + HubToken.advice(this.token) + "."
                                     : (token.from() == null ? "" : HubHttp.theToken(token.from()) + " was sent. ") + "Check that the token can read " + repo + " and that you accepted its terms on " + page + "."));
            case 404 -> new HubException(Reason.NOT_FOUND, repo, repo + (revision.equals("main") ? "" : " at " + revision)
                    + ": not found on " + endpoint + " (names are case-sensitive"
                    + (token == null ? "; a private repo needs a token: " + HubToken.advice(this.token) + ")." : ")."));
            case 429 -> new HubException(Reason.RATE_LIMITED, repo, repo + ": rate limited (HTTP 429). Try again later"
                    + (token == null ? ", or " + HubToken.advice(this.token) + "." : "."));
            default -> new HubException(Reason.PROTOCOL, repo, repo + ": HTTP " + code + " from " + endpoint);
        };
    }

    /**
     * A Hub's address as {@link #endpoint(URI)} has it or, for one it refuses, the refusal, which {@link #get()} throws
     * at each use of the Hub, so that a hub with an unusable HF_ENDPOINT still serves what is on disk; and how the hub
     * or index that asks it is made offline ({@code goOffline}), as a Hub it can't reach says it
     * ({@link HubHttp#unreachable}): decided once, as the hub is built ({@link #GO_OFFLINE_ENV}, say).
     */
    record Endpoint(URI uri, String refusal, String goOffline) {
        static Endpoint of(java.util.function.Supplier<URI> address, String goOffline) {
            try { return new Endpoint(address.get(), null, goOffline); }
            catch (IllegalArgumentException e) { return new Endpoint(null, e.getMessage(), goOffline); }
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
