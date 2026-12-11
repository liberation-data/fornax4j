package org.liberationdata.fornax.studio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.HubException;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.RepoIndex;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Adding a model by its Hugging Face reference (fornax-studio#87), over HTTP, against a Hub on localhost: what the Hub
 * says of it before anything is downloaded, its refusals, and getting it. No network, no engine, no real model.
 */
class LookupsTest {
    static final String COMMIT = "89abcdef0123456789abcdef0123456789abcdef";
    static final String TOKEN = "hf_lookup_test_token";

    @TempDir Path dir;
    private HttpServer hub;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();
    /** Each repo's files, by path. */
    private final Map<String, Map<String, byte[]>> repos = new ConcurrentHashMap<>();
    /** Each repo's card fields beside its files ({@code cardData}, {@code gated}, {@code gguf}). */
    private final Map<String, Map<String, Object>> cards = new ConcurrentHashMap<>();
    /** The Authorization each request to the Hub's API carried ("none" for none), by path. */
    private final List<String> apiAuth = new CopyOnWriteArrayList<>();
    /**
     * When set, each transfer stops after its first chunk until it is counted down: a download under way for as long as
     * a test needs it, which pacing can't promise on a busy machine (#651).
     */
    private volatile CountDownLatch hold;
    /** Whether the Hub fails to give a card (a request with no query), while still giving the file list. */
    private volatile boolean cardFails;
    /** The Hub answers a name it has no public repo for with 401, as huggingface.co does; else 404. */
    private volatile boolean missingIs401;
    /** A token the Hub doesn't take (mistyped, expired, revoked): it answers any request carrying it with 401, as huggingface.co does. */
    static final String REVOKED = "hf_revoked_test_token";
    /** The Hub answers every file list with 401, token or none: what a public repo never gets without a token. */
    private volatile boolean listsAre401;
    /** The size the Hub pads each card to (0: as it is), with a {@code pad} field after the card's own. */
    private volatile long cardBytes;
    /** The bytes of padded cards the Hub has sent: what the client read, and at most the sockets' buffers more. */
    private final AtomicLong cardServed = new AtomicLong();
    /** What the Hub sends for each card instead of the card (null: the card), with a 200. */
    private volatile String cardRaw;
    /** Whether the Hub drops the connection partway through each card's body. */
    private volatile boolean cardCut;
    /** Each GET of a file, as its path and the {@code Range} it asked for ("null" for none). */
    private final List<String> fileGets = new CopyOnWriteArrayList<>();
    /** Where the Hub redirects each GET of a file (null: it serves the file). */
    private volatile String fileRedirect;

    @BeforeEach void start() throws Exception {
        repos.put("acme/tiny-GGUF", Map.of("tiny-Q4_K_M.gguf", PullsTest.bytes(40_000, 1), "tiny-Q8_0.gguf", PullsTest.bytes(70_000, 2),
                "README.md", "card".getBytes(StandardCharsets.UTF_8)));
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", "apache-2.0"), "gated", false, "gguf", Map.of("architecture", "llama")));
        hub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        hub.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            var api = Pattern.compile("/api/models/(.+?/.+?)/revision/(.+)").matcher(path);
            if (("Bearer " + REVOKED).equals(auth)) {   // before anything else, whatever the repo: the token is what is refused
                if (path.startsWith("/api/")) apiAuth.add(path + " " + auth);
                send(ex, 401, "{\"error\":\"Invalid credentials in Authorization header\"}");
                return;
            }
            if (api.matches()) {
                apiAuth.add(path + " " + (auth == null ? "none" : auth));
                if (cardFails && ex.getRequestURI().getQuery() == null) { send(ex, 500, "{}"); return; }
                if (cardRaw != null && ex.getRequestURI().getQuery() == null) { send(ex, 200, cardRaw); return; }
                if (cardCut && ex.getRequestURI().getQuery() == null) {
                    // chunked, then the connection dropped: a handler's IOException closes it on every JDK, where a
                    // fixed-length body left short can hold it open (Java 22), and the client waits for the rest
                    ex.sendResponseHeaders(200, 0);
                    OutputStream out = ex.getResponseBody();
                    out.write("{\"gated\":".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    throw new IOException("the Hub drops the connection partway through the card");
                }
                String repo = api.group(1);
                var files = repos.get(repo);
                if (files == null) { send(ex, missingIs401 ? 401 : 404, "{}"); return; }
                if (listsAre401 && ex.getRequestURI().getQuery() != null) { send(ex, 401, "{}"); return; }
                boolean gated = Boolean.TRUE.equals(cards.get(repo).get("gated")) || cards.get(repo).get("gated") instanceof String;
                // a gated repo's file list needs a token, as the Hub's does when its terms aren't accepted; its card doesn't
                if (gated && ex.getRequestURI().getQuery() != null && !("Bearer " + TOKEN).equals(auth)) { send(ex, 403, "{}"); return; }
                List<Object> siblings = files.entrySet().stream()
                        .map(e -> (Object) Json.obj("rfilename", e.getKey(), "size", e.getValue().length)).toList();
                var body = new java.util.LinkedHashMap<String, Object>(cards.get(repo));
                body.put("id", repo);
                body.put("sha", COMMIT);
                body.put("siblings", siblings);
                if (cardBytes > 0 && ex.getRequestURI().getQuery() == null) { sendPadded(ex, Json.write(body), cardBytes); return; }
                send(ex, 200, Json.write(body));
                return;
            }
            var m = Pattern.compile("/(.+?/.+?)/resolve/[^/]+/(.+)").matcher(path);
            byte[] content = m.matches() && repos.containsKey(m.group(1)) ? repos.get(m.group(1)).get(m.group(2)) : null;
            if (content == null) { ex.sendResponseHeaders(404, -1); ex.close(); return; }
            if (ex.getRequestMethod().equals("GET")) fileGets.add(path + " " + ex.getRequestHeaders().getFirst("Range"));
            if (fileRedirect != null && ex.getRequestMethod().equals("GET")) {
                ex.getResponseHeaders().set("Location", fileRedirect);
                ex.sendResponseHeaders(302, -1);
                ex.close();
                return;
            }
            ex.getResponseHeaders().set("X-Repo-Commit", COMMIT);
            ex.getResponseHeaders().set("ETag", "\"" + PullsTest.sha256(content) + "\"");
            if (ex.getRequestMethod().equals("HEAD")) {
                ex.getResponseHeaders().set("Content-Length", String.valueOf(content.length));
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(200, content.length);
            try (OutputStream out = ex.getResponseBody()) {
                for (int i = 0; i < content.length; i += 4096) {
                    out.write(content, i, Math.min(4096, content.length - i));
                    out.flush();
                    CountDownLatch h = hold;
                    if (h != null) h.await();
                }
            } catch (IOException | InterruptedException gone) {
                // the client cancelled
            }
        });
        hub.start();
        URI endpoint = URI.create("http://127.0.0.1:" + hub.getAddress().getPort());
        Path cache = dir.resolve("hub");
        var pulls = new Pulls(PullsTest.SETS, token -> FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none())
                .endpoint(endpoint).token(token).offline(false).retryDelay(Duration.ofMillis(10)).catalogue(PullsTest.SETS).build(), endpoint);
        studio = new Studio(new Catalog(cache), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        server = new StudioServer(studio, 0, null, pulls);
        server.start();
    }

    @AfterEach void stop() {
        CountDownLatch h = hold;
        if (h != null) h.countDown();   // a transfer still held: let it go, so the Hub stops
        server.stop();
        studio.close();
        hub.stop(0);
    }

    private static void send(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(b); }
    }

    /**
     * {@code json} padded to {@code total} bytes ({@code ..., "pad": "xxx"}), sent 64 KiB at a time and counted in
     * {@link #cardServed} as each write returns; the client closing the connection ends it.
     */
    private void sendPadded(com.sun.net.httpserver.HttpExchange ex, String json, long total) throws IOException {
        byte[] head = (json.substring(0, json.length() - 1) + ",\"pad\":\"").getBytes(StandardCharsets.UTF_8);
        byte[] tail = "\"}".getBytes(StandardCharsets.UTF_8);
        byte[] pad = "x".repeat(64 << 10).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, total);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(head);
            cardServed.addAndGet(head.length);
            for (long left = total - head.length - tail.length; left > 0; ) {
                int n = (int) Math.min(pad.length, left);
                out.write(pad, 0, n);
                cardServed.addAndGet(n);
                left -= n;
            }
            out.write(tail);
            cardServed.addAndGet(tail.length);
        } catch (IOException gone) {
            // the client stopped reading and closed the connection
        }
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> lookup(String name) throws Exception { return post("/api/models/lookup", Json.obj("name", name)); }

    @Test void aReferenceSaysItsFilesSizeLicenceAndCardBeforeAnythingIsDownloaded() throws Exception {
        var r = lookup("acme/tiny-GGUF:Q4_K_M");
        assertEquals(200, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertEquals("acme/tiny-GGUF:Q4_K_M", b.get("id"));
        assertEquals("acme/tiny-GGUF", b.get("repo"));
        assertEquals(COMMIT, b.get("commit"));
        assertEquals(List.of(Map.of("path", "tiny-Q4_K_M.gguf", "size", 40_000L)), Json.list(b, "files").stream()
                .map(o -> Map.of("path", Json.get(o, "path"), "size", ((Number) Json.get(o, "size")).longValue())).toList());
        assertEquals(40_000L, ((Number) b.get("bytesTotal")).longValue());
        assertEquals("apache-2.0", b.get("license"));
        assertEquals(false, b.get("gated"));
        assertEquals("llama", b.get("architecture"));
        assertEquals("http://127.0.0.1:" + hub.getAddress().getPort() + "/acme/tiny-GGUF", b.get("cardUrl"));
        assertFalse(Files.exists(dir.resolve("hub").resolve("models--acme--tiny-GGUF")), "a lookup downloads nothing");
    }

    /** A repo of one GGUF model, {@code file}, whose header is {@code header}, and a card naming its architecture. */
    private void repo(String repo, String file, byte[] header, String architecture) {
        byte[] content = java.util.Arrays.copyOf(header, header.length + 4096);   // the tensors' data, which isn't read
        repos.put(repo, Map.of(file, content));
        cards.put(repo, Map.of("gated", false, "gguf", Map.of("architecture", architecture)));
    }

    /**
     * The lookup says what the GGUF's header says (fornax4j#541): its pooling type, and the kind the listing will give
     * the model once downloaded (LocalModels.kind, by the same code), read from the start of the file with a range
     * request, without downloading it.
     */
    @Test void aLookupSaysTheKindAndPoolingTypeItsGgufsHeaderGives() throws Exception {
        record Case(String arch, Object pooling, String poolingType, String kind) {}
        var cases = List.of(new Case("qwen3", 3L, "last", "embedding"), new Case("gemma-embedding2", 1L, "mean", "embedding"),
                new Case("bert", 2, "cls", "embedding"), new Case("qwen3", 4L, "rank", "rerank"),
                new Case("qwen3", 0L, "none", "chat"), new Case("qwen3", null, null, "chat"));
        for (Case c : cases) {
            byte[] header = c.pooling() == null
                    ? GgufHeaderTest.gguf("general.architecture", c.arch(), c.arch() + ".context_length", 32768L,
                            "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"})
                    : GgufHeaderTest.gguf("general.architecture", c.arch(), c.arch() + ".pooling_type", c.pooling(),
                            "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"});
            repo("acme/model-GGUF", "model-Q8_0.gguf", header, c.arch());
            fileGets.clear();
            var r = lookup("acme/model-GGUF:Q8_0");
            assertEquals(200, r.statusCode(), r.body());
            var b = Json.object(r.body());
            assertEquals(c.poolingType(), b.get("poolingType"), c + ": " + r.body());
            assertEquals(c.kind(), b.get("kind"), c + ": " + r.body());
            assertTrue(b.containsKey("poolingType") && b.containsKey("kind"), "both always said, null or not: " + r.body());
            assertEquals(List.of("/acme/model-GGUF/resolve/" + COMMIT + "/model-Q8_0.gguf bytes=0-262143"), fileGets,
                    "the start of the file alone is asked for");
        }
        // a header without a tokenizer is no language model llama.cpp chats with, and says nothing else: no kind, never
        // chat (#707); and a TTS model's, with a gpt2 tokenizer, is speech (#706)
        repo("acme/model-GGUF", "model-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3",
                "qwen3.context_length", 32768L), "qwen3");
        var none = lookup("acme/model-GGUF:Q8_0");
        assertEquals(200, none.statusCode(), none.body());
        assertNull(Json.object(none.body()).get("kind"), none.body());
        repo("acme/model-GGUF", "model-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3tts",
                "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"}), "qwen3tts");
        var tts = lookup("acme/model-GGUF:Q8_0");
        assertEquals(200, tts.statusCode(), tts.body());
        assertEquals("speech", Json.object(tts.body()).get("kind"), tts.body());
        assertFalse(Files.exists(dir.resolve("hub").resolve("models--acme--model-GGUF")), "a lookup downloads nothing");
    }

    /**
     * A language model whose card says it is a text encoder for image models is looked up as the chat model llama.cpp
     * loads, with the image presets its shape fits beside it (#758): {@code textEncoderFor}, from the card's front
     * matter as the Hub gives it and the start of the GGUF's header; null for any other model.
     */
    @Test void aTextEncodersLookupNamesTheImagePresetsItFits() throws Exception {
        repo("acme/te-GGUF", "te-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3vl", "qwen3vl.embedding_length", 2560L,
                "qwen3vl.block_count", 36L, "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"}), "qwen3vl");
        cards.put("acme/te-GGUF", Map.of("gated", false, "gguf", Map.of("architecture", "qwen3vl"), "cardData",
                Map.of("pipeline_tag", "text-to-image", "tags", List.of("text-encoder"), "base_model", "Qwen/Qwen3-VL-4B-Instruct")));
        var b = Json.object(lookup("acme/te-GGUF:Q8_0").body());
        assertEquals("chat", b.get("kind"), b.toString());
        assertEquals(List.of("image:flux3-klein"), b.get("textEncoderFor"), b.toString());
        var tiny = Json.object(lookup("acme/tiny-GGUF:Q8_0").body());
        assertTrue(tiny.containsKey("textEncoderFor") && tiny.get("textEncoderFor") == null, tiny.toString());

        Map<String, Object> card = Map.of("cardData", Map.of("pipeline_tag", "text-to-image", "tags", List.of("text-encoder")));
        assertEquals(List.of(), Lookups.textEncoderFor(card, Map.of("general.architecture", "qwen3", "qwen3.embedding_length", 1024L,
                "qwen3.block_count", 28L)), "no preset of its shape");
        assertEquals(List.of(), Lookups.textEncoderFor(card, null), "a header that can't be read fits none: never guessed");
        assertNull(Lookups.textEncoderFor(Map.of("cardData", Map.of("pipeline_tag", "text-generation", "tags", List.of("text-encoder"))), null));
        assertNull(Lookups.textEncoderFor(null, null));
    }

    /**
     * An embedding model a server knows by a short name is looked up as its pinned reference, in any case: the sheet
     * gets that reference, with its licence and kind said as for any other (#598).
     */
    @Test void anEmbeddingModelsShortNameIsLookedUpAsItsPinnedReference() throws Exception {
        String pinned = org.liberationdata.fornax.LocalRuntime.EMBEDDINGS.get("bge-m3");
        var ref = org.liberationdata.fornax.hub.ModelRef.parse(pinned);
        repo(ref.repo(), ref.tag(), GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2,
                "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"}), "bert");
        var r = lookup(" BGE-M3 ");
        assertEquals(200, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertEquals(pinned, b.get("id"));
        assertEquals(ref.repo(), b.get("repo"));
        assertEquals("embedding", b.get("kind"), r.body());
        assertEquals(400, lookup("bge-m4").statusCode(), "a name no server knows is still no reference");
        repos.remove(ref.repo());
        var missing = lookup("bge-m3");
        assertEquals(404, missing.statusCode(), "a refusal names the pinned reference, not the short name as no reference: "
                + missing.body());
        assertEquals(pinned, Json.object(missing.body()).get("id"), missing.body());
    }

    /**
     * The reranker a server knows by name (#745) is looked up as its pinned reference too, in any case, and said to be
     * a reranker by its header, as the server will list it.
     */
    @Test void aRerankersShortNameIsLookedUpAsItsPinnedReference() throws Exception {
        String pinned = org.liberationdata.fornax.LocalRuntime.RERANKERS.get("qwen3-reranker-0.6b");
        var ref = org.liberationdata.fornax.hub.ModelRef.parse(pinned);
        repo(ref.repo(), ref.tag(), GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L,
                "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"}), "qwen3");
        var r = lookup("Qwen3-Reranker-0.6B");
        assertEquals(200, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertEquals(pinned, b.get("id"));
        assertEquals(ref.repo(), b.get("repo"));
        assertEquals("rerank", b.get("kind"), r.body());
        assertEquals("rank", b.get("poolingType"), r.body());
    }

    /**
     * Without a pooling type, the kind is the listing's for a language model's GGUF that says none: chat, unless the
     * model's name says it embeds (an embedding model's encoder that says none is refused: #748). A model in parts is
     * read from its first part.
     */
    @Test void theKindIsTheListingsWorkedOutTheSameWay() throws Exception {
        repo("acme/qwen3-embed-GGUF", "qwen3-embed-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3",
                "tokenizer.ggml.model", "gpt2"), "qwen3");
        var b = Json.object(lookup("acme/qwen3-embed-GGUF:Q8_0").body());
        assertEquals("embedding", b.get("kind"), b.toString());
        assertNull(b.get("poolingType"), b.toString());

        byte[] first = GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 1L);
        repos.put("acme/big-GGUF", Map.of("Q8_0/big-Q8_0-00001-of-00002.gguf", java.util.Arrays.copyOf(first, first.length + 100),
                "Q8_0/big-Q8_0-00002-of-00002.gguf", PullsTest.bytes(500, 4)));
        cards.put("acme/big-GGUF", Map.of("gguf", Map.of("architecture", "qwen3")));
        fileGets.clear();
        b = Json.object(lookup("acme/big-GGUF:Q8_0").body());
        assertEquals("mean", b.get("poolingType"), b.toString());
        assertEquals("embedding", b.get("kind"), b.toString());
        assertEquals(1, fileGets.size(), fileGets.toString());
        assertTrue(fileGets.get(0).contains("-00001-of-00002.gguf"), fileGets.toString());
    }

    /**
     * A header that can't be read (the file isn't a GGUF, or the Hub won't give it) leaves the kind and pooling type
     * null, never guessed, and the lookup answers all the same.
     */
    @Test void aHeaderThatCantBeReadSaysNoKind() throws Exception {
        var r = lookup("acme/tiny-GGUF:Q4_K_M");   // its files are made-up bytes, not a GGUF's
        assertEquals(200, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertTrue(b.containsKey("kind") && b.containsKey("poolingType"), r.body());
        assertNull(b.get("kind"), r.body());
        assertNull(b.get("poolingType"), r.body());
        assertEquals("llama", b.get("architecture"));
    }

    /**
     * A file redirected where it can't be read from (another scheme, an address that isn't one) is a header that can't
     * be read: the kind and pooling type are null, and the lookup answers all the same, never a 400 or a 500.
     */
    @Test void aHeaderRedirectedWhereItCantBeReadSaysNoKind() throws Exception {
        repo("acme/model-GGUF", "model-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L), "qwen3");
        for (String to : List.of("ftp://cdn.example/model.gguf", "http://[bad", "file:///etc/passwd")) {
            fileRedirect = to;
            var r = lookup("acme/model-GGUF:Q8_0");
            assertEquals(200, r.statusCode(), to + ": " + r.body());
            var b = Json.object(r.body());
            assertNull(b.get("kind"), to + ": " + r.body());
            assertNull(b.get("poolingType"), to + ": " + r.body());
        }
        fileRedirect = null;
        assertEquals("embedding", Json.object(lookup("acme/model-GGUF:Q8_0").body()).get("kind"));
    }

    @Test void aLicenceTheCardDoesntStateIsNullNeverGuessed() throws Exception {
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of(), "gguf", Map.of("architecture", "llama")));
        assertNull(Json.object(lookup("acme/tiny-GGUF:Q8_0").body()).get("license"));
        cards.put("acme/tiny-GGUF", Map.of("gguf", Map.of("architecture", "llama")));   // no card data at all
        assertNull(Json.object(lookup("acme/tiny-GGUF:Q8_0").body()).get("license"));
    }

    @Test void aCardThatCantBeReadStatesNoLicence() throws Exception {
        cardFails = true;
        var r = lookup("acme/tiny-GGUF:Q8_0");
        assertEquals(200, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertNull(b.get("license"), "not guessed: " + r.body());
        assertNull(b.get("architecture"));
        assertEquals(70_000L, ((Number) b.get("bytesTotal")).longValue());
        assertEquals("acme/tiny-GGUF's card couldn't be read: Hugging Face answered HTTP 500.", b.get("cardUnreadable"), r.body());
    }

    @Test void aCardThatIsntJsonOrIsCutShortSaysSo() throws Exception {
        cardRaw = "[\"not\", \"an object\"]";
        var b = Json.object(lookup("acme/tiny-GGUF:Q8_0").body());
        assertNull(b.get("license"), b.toString());
        assertEquals("acme/tiny-GGUF's card couldn't be read: it isn't a JSON object.", b.get("cardUnreadable"), b.toString());
        cardRaw = null;
        cardCut = true;
        var r = lookup("acme/tiny-GGUF:Q8_0");
        assertEquals(200, r.statusCode(), r.body());
        b = Json.object(r.body());
        assertNull(b.get("license"), b.toString());
        assertEquals("acme/tiny-GGUF's card couldn't be read from Hugging Face.", b.get("cardUnreadable"), b.toString());
    }

    /** At most a card's worth of the Hub's padding is sent before Studio stops reading: the cap, plus the sockets' buffers. */
    private void assertStoppedNearTheCap() {
        long served = cardServed.get();
        assertTrue(served > Lookups.MAX_CARD_BYTES && served < Lookups.MAX_CARD_BYTES + (16L << 20),
                "Studio read past its cap: the Hub sent " + served + " bytes");
    }

    @Test void aCardOverTheCapIsUnreadableAndSaysItWasTooLargeWithoutReadingItAll() throws Exception {
        cardBytes = 256L << 20;   // far more than the cap and the sockets' buffers together
        var r = lookup("acme/tiny-GGUF:Q8_0");
        assertEquals(200, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertNull(b.get("license"), "a card cut short isn't parsed: " + r.body());
        assertNull(b.get("architecture"), r.body());
        assertEquals("acme/tiny-GGUF's card on Hugging Face is over 512 KiB, too large for Studio to read.", b.get("cardUnreadable"));
        assertEquals(70_000L, ((Number) b.get("bytesTotal")).longValue(), "the file list is read as before");
        assertStoppedNearTheCap();
    }

    @Test void aCardOfTheCapExactlyIsReadAndOneByteMoreIsNot() throws Exception {
        cardBytes = Lookups.MAX_CARD_BYTES;
        var b = Json.object(lookup("acme/tiny-GGUF:Q8_0").body());
        assertEquals("apache-2.0", b.get("license"), b.toString());
        assertEquals("llama", b.get("architecture"));
        assertNull(b.get("cardUnreadable"));
        cardBytes = Lookups.MAX_CARD_BYTES + 1;
        b = Json.object(lookup("acme/tiny-GGUF:Q8_0").body());
        assertNull(b.get("license"), b.toString());
        assertTrue(String.valueOf(b.get("cardUnreadable")).contains("too large"), b.toString());
    }

    @Test void aCardOverTheCapLeavesATokenRefusalAsTheHubGaveIt() throws Exception {
        cardBytes = 256L << 20;   // the card says "gated": false, but past the cap, where it isn't read
        var plan = post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M", "token", REVOKED));
        assertEquals(403, plan.statusCode(), plan.body());
        assertEquals("ACCESS_DENIED", Json.object(plan.body()).get("reason"), plan.body());
        assertStoppedNearTheCap();
        // a lookup says it as refused, not as no such model: the Hub has a card for it, too large to read
        cardServed.set(0);
        var lookedUp = post("/api/models/lookup", Json.obj("name", "acme/tiny-GGUF:Q4_K_M", "token", REVOKED));
        assertEquals(403, lookedUp.statusCode(), lookedUp.body());
        assertEquals("ACCESS_DENIED", Json.object(lookedUp.body()).get("reason"), lookedUp.body());
        assertStoppedNearTheCap();
        // under the cap, the same card makes it the token's refusal
        cardBytes = Lookups.MAX_CARD_BYTES;
        var under = post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M", "token", REVOKED));
        assertEquals(Lookups.TOKEN_REFUSED, Json.object(under.body()).get("reason"), under.body());
    }

    @Test void anOtherLicenceIsTheOneItNames() throws Exception {
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", "other", "license_name", "acme-community",
                "license_link", "https://example.com/LICENSE"), "gguf", Map.of("architecture", "llama")));
        var b = Json.object(lookup("acme/tiny-GGUF:Q8_0").body());
        assertEquals("acme-community", b.get("license"));
        assertEquals("https://example.com/LICENSE", b.get("licenseLink"));
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", "mit", "license_link", "javascript:alert(1)")));
        assertNull(Json.object(lookup("acme/tiny-GGUF:Q8_0").body()).get("licenseLink"), "only a web link is one the page may open");
        // a card often links its licence as a file in the repo: that file's page, at the commit shown
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", "other", "license_link", "LICENSE")));
        assertEquals("http://127.0.0.1:" + hub.getAddress().getPort() + "/acme/tiny-GGUF/blob/" + COMMIT + "/LICENSE",
                Json.object(lookup("acme/tiny-GGUF:Q8_0").body()).get("licenseLink"));
        for (String bad : List.of("../../evil", "//example.com/x", "/abs", "a b")) {
            cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", "mit", "license_link", bad)));
            assertNull(Json.object(lookup("acme/tiny-GGUF:Q8_0").body()).get("licenseLink"), bad);
        }
    }

    @Test void aCardStatingSeveralLicencesSaysThemAll() throws Exception {
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", List.of("apache-2.0", "mit")), "gguf", Map.of("architecture", "llama")));
        assertEquals("apache-2.0, mit", Json.object(lookup("acme/tiny-GGUF:Q8_0").body()).get("license"));
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", List.of()), "gguf", Map.of("architecture", "llama")));
        assertNull(Json.object(lookup("acme/tiny-GGUF:Q8_0").body()).get("license"), "an empty list states none");
    }

    @Test void theCardIsReadWithoutTheTokenAndTheFilesWithIt() throws Exception {
        var r = post("/api/models/lookup", Json.obj("name", "acme/tiny-GGUF:Q8_0", "token", TOKEN));
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(apiAuth.stream().anyMatch(a -> a.endsWith("Bearer " + TOKEN)), apiAuth.toString());
        assertEquals(2, apiAuth.size(), apiAuth.toString());
        assertTrue(apiAuth.stream().anyMatch(a -> a.endsWith(" none")), "the card goes without the token: " + apiAuth);
    }

    @Test void aGatedRepoIsRefusedWithWhereItsTermsAreAccepted() throws Exception {
        repos.put("acme/locked-GGUF", Map.of("locked-Q4_K_M.gguf", PullsTest.bytes(1000, 3)));
        cards.put("acme/locked-GGUF", Map.of("cardData", Map.of("license", "other"), "gated", "manual"));
        var r = lookup("acme/locked-GGUF:Q4_K_M");
        assertEquals(403, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertEquals("ACCESS_DENIED", b.get("reason"));
        assertEquals("acme/locked-GGUF:Q4_K_M", b.get("id"));
        assertTrue(String.valueOf(b.get("termsUrl")).endsWith("/acme/locked-GGUF"), r.body());
        assertTrue(String.valueOf(b.get("error")).contains("acme/locked-GGUF"), r.body());
        // planning it is refused the same way, under the reference
        var plan = post("/api/models/plan", Json.obj("id", "acme/locked-GGUF:Q4_K_M"));
        assertEquals(403, plan.statusCode(), plan.body());
        var p = Json.object(plan.body());
        assertEquals("ACCESS_DENIED", p.get("reason"));
        assertEquals("acme/locked-GGUF:Q4_K_M", p.get("id"));
        assertTrue(String.valueOf(p.get("termsUrl")).endsWith("/acme/locked-GGUF"), plan.body());
    }

    @Test void aGatedRepoTheTokenCanReadSaysItIsGated() throws Exception {
        repos.put("acme/locked-GGUF", Map.of("locked-Q4_K_M.gguf", PullsTest.bytes(1000, 3)));
        cards.put("acme/locked-GGUF", Map.of("cardData", Map.of("license", "mit"), "gated", "manual"));
        var r = post("/api/models/lookup", Json.obj("name", "acme/locked-GGUF:Q4_K_M", "token", TOKEN));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(true, Json.object(r.body()).get("gated"));
    }

    @Test void aTokenTheHubRefusesForAPublicRepoIsSaidAsTheTokensNotAsGated() throws Exception {
        var r = post("/api/models/lookup", Json.obj("name", "acme/tiny-GGUF:Q4_K_M", "token", REVOKED));
        assertEquals(403, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertEquals(Lookups.TOKEN_REFUSED, b.get("reason"));
        assertEquals("acme/tiny-GGUF:Q4_K_M", b.get("id"));
        assertNull(b.get("termsUrl"), "a public repo has no terms to accept: " + r.body());
        String message = b.get("message").toString();
        assertTrue(message.contains("refused the token Fornax4j Studio keeps") && message.contains("not gated")
                && message.contains("forget it"), message);
        assertEquals(message, b.get("error"));
        assertFalse(r.body().contains(REVOKED), "the token is never echoed: " + r.body());
        // planning it says the same, whether the request brings the token or the app gave it
        var plan = post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M", "token", REVOKED));
        assertEquals(403, plan.statusCode(), plan.body());
        assertEquals(Lookups.TOKEN_REFUSED, Json.object(plan.body()).get("reason"));
        assertEquals(200, post("/api/hub/token", Json.obj("token", REVOKED)).statusCode());
        var kept = Json.object(post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M")).body());
        assertEquals(Lookups.TOKEN_REFUSED, kept.get("reason"));
        assertNull(kept.get("termsUrl"));
        assertEquals(Lookups.TOKEN_REFUSED, Json.object(lookup("acme/tiny-GGUF:Q4_K_M").body()).get("reason"));
    }

    @Test void aTokenTheHubRefusesForAGatedRepoIsStillAGatedRepos() throws Exception {
        repos.put("acme/locked-GGUF", Map.of("locked-Q4_K_M.gguf", PullsTest.bytes(1000, 3)));
        cards.put("acme/locked-GGUF", Map.of("cardData", Map.of("license", "other"), "gated", "manual"));
        for (var r : List.of(post("/api/models/lookup", Json.obj("name", "acme/locked-GGUF:Q4_K_M", "token", REVOKED)),
                post("/api/models/plan", Json.obj("id", "acme/locked-GGUF:Q4_K_M", "token", REVOKED)))) {
            assertEquals(403, r.statusCode(), r.body());
            var b = Json.object(r.body());
            assertEquals("ACCESS_DENIED", b.get("reason"), r.body());
            assertTrue(String.valueOf(b.get("termsUrl")).endsWith("/acme/locked-GGUF"), r.body());
        }
    }

    @Test void aTokenRefusedWhereTheCardCantBeReadOrDoesntSayStandsAsTheHubGaveIt() throws Exception {
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", "mit"), "gguf", Map.of("architecture", "llama")));   // no "gated"
        var r = post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M", "token", REVOKED));
        assertEquals("ACCESS_DENIED", Json.object(r.body()).get("reason"), r.body());
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", "mit"), "gated", false));
        cardFails = true;
        var refused = post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M", "token", REVOKED));
        assertEquals(403, refused.statusCode(), refused.body());
        assertEquals("ACCESS_DENIED", Json.object(refused.body()).get("reason"), refused.body());
        // a lookup says a repo without a readable card as not found, as before (aRepoTheHubAnswers401For...), token or none
        var lookedUp = post("/api/models/lookup", Json.obj("name", "acme/tiny-GGUF:Q4_K_M", "token", REVOKED));
        assertEquals(404, lookedUp.statusCode(), lookedUp.body());
        assertEquals("NOT_FOUND", Json.object(lookedUp.body()).get("reason"), lookedUp.body());
    }

    @Test void aRefusalWithNoTokenSentIsNeverTheTokens() throws Exception {
        listsAre401 = true;   // the card says it isn't gated, but no token went: there is no token to blame
        for (var r : List.of(post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M")), lookup("acme/tiny-GGUF:Q4_K_M"))) {
            assertEquals(403, r.statusCode(), r.body());
            assertEquals("ACCESS_DENIED", Json.object(r.body()).get("reason"), r.body());
        }
    }

    @Test void aTokenFromHfTokenOrTheLoginIsSaidAsThatOneToRemove() throws Exception {
        // a hub that, given no token, sends its own, as one that finds HF_TOKEN or the hf login does
        URI endpoint = URI.create("http://127.0.0.1:" + hub.getAddress().getPort());
        Path cache = dir.resolve("hub-env");
        var pulls = new Pulls(PullsTest.SETS, token -> FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none())
                .endpoint(endpoint).token(token != null ? token : REVOKED, token != null ? "Fornax4j Studio" : "HF_TOKEN")
                .offline(false).retryDelay(Duration.ofMillis(10)).catalogue(PullsTest.SETS).build(), endpoint);
        var withEnvironment = new StudioServer(studio, 0, null, pulls);
        withEnvironment.start();
        try {
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + withEnvironment.port() + "/api/models/plan"))
                    .timeout(Duration.ofSeconds(30)).POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.obj("id", "acme/tiny-GGUF:Q4_K_M")))).build();
            var r = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(403, r.statusCode(), r.body());
            var b = Json.object(r.body());
            assertEquals(Lookups.TOKEN_REFUSED, b.get("reason"));
            String message = b.get("message").toString();
            assertTrue(message.contains("the token from HF_TOKEN (or HUGGING_FACE_HUB_TOKEN) or your hf login")
                    && message.contains("unset HF_TOKEN or HUGGING_FACE_HUB_TOKEN") && message.contains("hf auth logout")
                    && !message.contains("forget"), message);
            assertFalse(r.body().contains(REVOKED), r.body());
        } finally {
            withEnvironment.stop();
        }
    }

    @Test void onlyAnAccessDeniedForANamedRepoWithATokenSentAndAUsableHubIsAskedOfTheCard() {
        URI endpoint = URI.create("http://127.0.0.1:" + hub.getAddress().getPort());
        var denied = new HubException(HubException.Reason.ACCESS_DENIED, "acme/tiny-GGUF", "acme/tiny-GGUF: access denied");
        assertNotNull(new Lookups(endpoint).tokenRefused(denied, Lookups.TokenFrom.STUDIO), "the card says it isn't gated");
        apiAuth.clear();
        assertNull(new Lookups(endpoint).tokenRefused(denied, null), "no token sent");
        assertNull(new Lookups(null).tokenRefused(denied, Lookups.TokenFrom.STUDIO), "no usable Hub address");
        assertNull(new Lookups(endpoint).tokenRefused(new HubException(HubException.Reason.ACCESS_DENIED, null,
                "the token can't be sent"), Lookups.TokenFrom.STUDIO), "no repo named");
        assertNull(new Lookups(endpoint).tokenRefused(new HubException(HubException.Reason.NOT_FOUND, "acme/tiny-GGUF",
                "acme/tiny-GGUF: not found"), Lookups.TokenFrom.STUDIO), "not a refusal");
        assertEquals(List.of(), apiAuth, "none of them reads the card");
    }

    /** Under HF_HUB_OFFLINE a lookup is refused as a download of what isn't on disk is, and nothing goes to the Hub. */
    @Test void offlineALookupIsRefusedAndTheHubIsntAsked() {
        URI endpoint = URI.create("http://127.0.0.1:" + hub.getAddress().getPort());
        var offline = new Lookups(endpoint, true, (e, token) -> { throw new AssertionError("the Hub's file list was asked for"); });
        var e = assertThrows(HubException.class, () -> offline.lookup("acme/tiny-GGUF", TOKEN));
        assertEquals(HubException.Reason.OFFLINE, e.reason());
        assertEquals("acme/tiny-GGUF", e.repo());
        assertTrue(e.getMessage().contains("HF_HUB_OFFLINE is set"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> offline.lookup("not a reference", null), "a bad name is still a 400");
        var denied = new HubException(HubException.Reason.ACCESS_DENIED, "acme/tiny-GGUF", "acme/tiny-GGUF: access denied");
        assertNull(offline.tokenRefused(denied, Lookups.TokenFrom.STUDIO), "the card isn't read offline");
        assertEquals(List.of(), apiAuth, "nothing went to the Hub");
    }

    /** The route says an offline refusal as the Hub's own OFFLINE is said: 503, not a gateway's failure. */
    @Test void offlineTheRouteAnswers503WithReasonOffline() throws Exception {
        server.lookups = new Lookups(URI.create("http://127.0.0.1:" + hub.getAddress().getPort()), true, RepoIndex::new);
        var r = lookup("acme/tiny-GGUF:Q4_K_M");
        assertEquals(503, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertEquals("OFFLINE", b.get("reason"));
        assertEquals("acme/tiny-GGUF:Q4_K_M", b.get("id"));
        assertTrue(((String) b.get("error")).contains("HF_HUB_OFFLINE is set"), b.toString());
        assertEquals(List.of(), apiAuth, "nothing went to the Hub");
    }

    @Test void aRepoWithoutAGgufIsRefused() throws Exception {
        repos.put("acme/weights", Map.of("model.safetensors", PullsTest.bytes(1000, 4), "config.json", new byte[2]));
        cards.put("acme/weights", Map.of("cardData", Map.of("license", "mit")));
        var r = lookup("acme/weights");
        assertEquals(422, r.statusCode(), r.body());
        assertEquals(Lookups.NOT_GGUF, Json.object(r.body()).get("reason"));
        assertTrue(Json.object(r.body()).get("error").toString().contains("no GGUF"), r.body());
    }

    @Test void anArchitectureTheEngineDoesntRunIsRefused() throws Exception {
        cards.put("acme/tiny-GGUF", Map.of("cardData", Map.of("license", "mit"), "gguf", Map.of("architecture", "not-a-real-arch")));
        var r = lookup("acme/tiny-GGUF:Q8_0");
        assertEquals(422, r.statusCode(), r.body());
        assertEquals(Lookups.ARCHITECTURE, Json.object(r.body()).get("reason"));
        assertTrue(Json.object(r.body()).get("error").toString().contains("not-a-real-arch"), r.body());
        // a vision projector's, which the Hub may report for a repo with one, refuses nothing
        cards.put("acme/tiny-GGUF", Map.of("gguf", Map.of("architecture", "clip")));
        assertEquals(200, lookup("acme/tiny-GGUF:Q8_0").statusCode());
    }

    /**
     * A GGUF whose header says it is an encoder for another model to use (UMT5-XXL's t5encoder, which image and video
     * models use, or a clip encoder) is refused, saying what it is, though its architecture is one llama.cpp knows and
     * its header would otherwise say chat: it has no use of its own (#590). Nothing is downloaded.
     */
    @Test void anEncoderIsRefusedSayingWhatItIs() throws Exception {
        repo("city96/umt5-xxl-encoder-gguf", "umt5-xxl-encoder-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "t5encoder",
                "tokenizer.ggml.model", "t5", "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"}), "t5encoder");
        var r = lookup("city96/umt5-xxl-encoder-gguf:Q8_0");
        assertEquals(422, r.statusCode(), r.body());
        assertEquals(Lookups.ENCODER, Json.object(r.body()).get("reason"));
        assertEquals("city96/umt5-xxl-encoder-gguf:Q8_0 is a text encoder that image and video models use (t5encoder), not a model"
                + " to run on its own.", Json.object(r.body()).get("error"));
        repo("acme/clip-GGUF", "clip-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "clip"), "clip");
        r = lookup("acme/clip-GGUF:Q8_0");
        assertEquals(422, r.statusCode(), r.body());
        assertEquals(Lookups.ENCODER, Json.object(r.body()).get("reason"));
        assertTrue(Json.object(r.body()).get("error").toString().startsWith("acme/clip-GGUF:Q8_0 is an encoder that other models use"),
                r.body());
        // an embedding model's encoder with no pooling type, as an older MiniLM conversion, pools nothing: refused as
        // the server refuses it, not said to be an embedding model to download (#748)
        repo("acme/all-MiniLM-L6-v2-GGUF", "all-MiniLM-L6-v2-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "bert",
                "tokenizer.ggml.model", "bert", "tokenizer.ggml.tokens", new String[] {"a", "b"}), "bert");
        r = lookup("acme/all-MiniLM-L6-v2-GGUF:Q8_0");
        assertEquals(422, r.statusCode(), r.body());
        assertEquals(Lookups.ENCODER, Json.object(r.body()).get("reason"));
        assertEquals("acme/all-MiniLM-L6-v2-GGUF:Q8_0 is " + LocalModels.unpooled("bert") + ".",
                Json.object(r.body()).get("error"));
        assertFalse(Files.exists(dir.resolve("hub").resolve("models--city96--umt5-xxl-encoder-gguf")), "a lookup downloads nothing");
    }

    /**
     * A vision model's repo: its model is looked up as any other, the mmproj beside it not read, while its mmproj named
     * alone by its tag is refused as the encoder its header says it is (#590).
     */
    @Test void aVisionModelIsLookedUpButItsMmprojAloneIsRefused() throws Exception {
        byte[] model = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"});
        byte[] mmproj = GgufHeaderTest.gguf("general.architecture", "clip", "clip.has_vision_encoder", true);
        repos.put("acme/vision-GGUF", Map.of("vision-Q8_0.gguf", java.util.Arrays.copyOf(model, model.length + 4096),
                "mmproj-F16.gguf", java.util.Arrays.copyOf(mmproj, mmproj.length + 4096)));
        cards.put("acme/vision-GGUF", Map.of("gated", false, "gguf", Map.of("architecture", "clip")));
        var r = lookup("acme/vision-GGUF:Q8_0");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("chat", Json.object(r.body()).get("kind"));
        r = lookup("acme/vision-GGUF:mmproj-F16.gguf");
        assertEquals(422, r.statusCode(), r.body());
        assertEquals(Lookups.ENCODER, Json.object(r.body()).get("reason"));
    }

    /** A GGUF file's content: {@code header}, then the tensors' data, which isn't read. */
    private static byte[] file(byte[] header) { return java.util.Arrays.copyOf(header, header.length + 4096); }

    /** UMT5-XXL's encoder as city96 quantizes it: a t5encoder header. */
    private static final byte[] T5ENCODER = GgufHeaderTest.gguf("general.architecture", "t5encoder", "tokenizer.ggml.model", "t5",
            "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"});

    /**
     * A repo of only encoders, several quantizations of them, named without a tag, is refused as encoders, worded for
     * the repo, not asked to have one named (#594): by its first model's header, one range read, whatever the Hub's
     * card gives (t5encoder, none, or clip, as a vision model's mmproj may make it), or an odd card gives (a list, a
     * number, a string for the whole). Nothing is downloaded.
     */
    @Test void aRepoOfOnlyEncodersIsRefusedAsEncodersNotAskedToNameOne() throws Exception {
        String repo = "city96/umt5-xxl-encoder-gguf";
        repos.put(repo, Map.of("umt5-xxl-encoder-Q8_0.gguf", file(T5ENCODER), "umt5-xxl-encoder-F16.gguf", file(T5ENCODER),
                "umt5-xxl-encoder-Q4_K_M.gguf", file(T5ENCODER), "README.md", "card".getBytes(StandardCharsets.UTF_8)));
        for (Map<String, Object> card : List.of(Map.<String, Object>of("gated", false, "gguf", Map.of("architecture", "t5encoder")),
                Map.<String, Object>of("gated", false), Map.<String, Object>of("gguf", Map.of("architecture", "clip")),
                Map.<String, Object>of("gguf", Map.of("architecture", List.of("t5encoder"))), Map.<String, Object>of("gguf", Map.of("architecture", 5)),
                Map.<String, Object>of("gguf", "t5encoder"))) {
            cards.put(repo, card);
            fileGets.clear();
            var r = lookup(repo);
            assertEquals(422, r.statusCode(), card + ": " + r.body());
            assertEquals(Lookups.ENCODER, Json.object(r.body()).get("reason"));
            assertEquals(repo + " holds text encoders that image and video models use (t5encoder), not models to run on their own.",
                    Json.object(r.body()).get("error"));
            // one header, the first model's, by range
            assertEquals(List.of("/" + repo + "/resolve/" + COMMIT + "/umt5-xxl-encoder-F16.gguf"),
                    fileGets.stream().map(g -> g.substring(0, g.indexOf(' '))).toList(), card.toString());
            assertTrue(fileGets.stream().allMatch(g -> g.contains(" bytes=")), fileGets.toString());
        }
        repos.put("acme/clip-GGUF", Map.of("clip-Q8_0.gguf", file(GgufHeaderTest.gguf("general.architecture", "clip")),
                "clip-F16.gguf", file(GgufHeaderTest.gguf("general.architecture", "clip"))));
        cards.put("acme/clip-GGUF", Map.of("gguf", Map.of("architecture", "clip")));
        var r = lookup("acme/clip-GGUF");
        assertEquals(422, r.statusCode(), r.body());
        assertTrue(Json.object(r.body()).get("error").toString().startsWith("acme/clip-GGUF holds encoders that other models use (clip"),
                r.body());
        assertFalse(Files.exists(dir.resolve("hub").resolve("models--city96--umt5-xxl-encoder-gguf")), "a lookup downloads nothing");
        assertFalse(Files.exists(dir.resolve("hub").resolve("models--acme--clip-GGUF")), "a lookup downloads nothing");
    }

    /**
     * A vision model's repo of several quantizations is asked to have one named, as before #594: its mmproj, an
     * encoder, is no model of the repo's, and the clip the Hub may give for it says nothing, so its model's header
     * (never the mmproj's, though it sorts first) decides.
     */
    @Test void aVisionRepoOfSeveralQuantizationsIsStillAskedToNameOne() throws Exception {
        byte[] model = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"});
        byte[] mmproj = GgufHeaderTest.gguf("general.architecture", "clip", "clip.has_vision_encoder", true);
        repos.put("acme/vision-GGUF", Map.of("vision-Q4_K_M.gguf", file(model), "vision-Q8_0.gguf", file(model),
                "mmproj-F16.gguf", file(mmproj)));
        cards.put("acme/vision-GGUF", Map.of("gated", false, "gguf", Map.of("architecture", "clip")));
        var r = lookup("acme/vision-GGUF");
        assertEquals(400, r.statusCode(), r.body());
        assertNull(Json.object(r.body()).get("reason"), r.body());
        assertTrue(Json.object(r.body()).get("error").toString().contains("name one"), r.body());
        assertTrue(fileGets.stream().noneMatch(g -> g.contains("mmproj")), fileGets.toString());
    }

    /**
     * A repo that mixes encoders and models is asked to have one named: the Hub's card gives a model's architecture, or
     * gives none, or gives t5encoder, the Hub's reading of one of its files, and the first model's header is a model's
     * (#594). A card that gives an architecture as no header spells it (empty, or another case) refuses nothing. A card
     * that gives a model's architecture, or one no header spells, spares the header read; any other card doesn't.
     */
    @Test void aRepoMixingEncodersAndModelsIsAskedToNameOne() throws Exception {
        byte[] model = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"});
        repos.put("acme/mixed-GGUF", Map.of("a-model-Q8_0.gguf", file(model), "umt5-xxl-encoder-Q8_0.gguf", file(T5ENCODER)));
        for (Map<String, Object> card : List.of(Map.<String, Object>of("gguf", Map.of("architecture", "qwen3")), Map.<String, Object>of(),
                Map.<String, Object>of("gguf", Map.of("architecture", "t5encoder")), Map.<String, Object>of("gguf", Map.of("architecture", "")),
                Map.<String, Object>of("gguf", Map.of("architecture", "T5Encoder")))) {
            cards.put("acme/mixed-GGUF", card);
            fileGets.clear();
            var r = lookup("acme/mixed-GGUF");
            assertEquals(400, r.statusCode(), card + ": " + r.body());
            assertNull(Json.object(r.body()).get("reason"), r.body());
            String error = Json.object(r.body()).get("error").toString();
            assertTrue(error.contains("name one") && error.contains("a-model-Q8_0") && error.contains("umt5-xxl-encoder-Q8_0"), error);
            boolean spared = Json.get(card, "gguf", "architecture") instanceof String a && !a.equals("t5encoder");
            assertEquals(spared ? List.of() : List.of("/acme/mixed-GGUF/resolve/" + COMMIT + "/a-model-Q8_0.gguf"),
                    fileGets.stream().map(g -> g.substring(0, g.indexOf(' '))).toList(), card.toString());
        }
    }

    /**
     * A tag that matches several models is refused as encoders, worded for the tag, when the models it matches are
     * encoders, whatever else the repo holds or its card gives, and asked to have one named when they aren't all (#594).
     */
    @Test void aTagMatchingSeveralEncodersIsRefusedAsEncoders() throws Exception {
        byte[] model = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"});
        repos.put("acme/mixed-GGUF", Map.of("a-model-Q8_0.gguf", file(model), "umt5-xxl-encoder-Q8_0.gguf", file(T5ENCODER),
                "umt5-xxl-encoder-F16.gguf", file(T5ENCODER)));
        // the card's architecture is the repo's, a model's here or the encoders', never the tag's matches'
        for (String arch : List.of("qwen3", "t5encoder")) {
            cards.put("acme/mixed-GGUF", Map.of("gguf", Map.of("architecture", arch)));
            fileGets.clear();
            apiAuth.clear();
            var r = lookup("acme/mixed-GGUF:umt5");
            assertEquals(422, r.statusCode(), arch + ": " + r.body());
            assertEquals(Lookups.ENCODER, Json.object(r.body()).get("reason"));
            assertEquals("acme/mixed-GGUF:umt5 matches text encoders that image and video models use (t5encoder), not models to run on"
                    + " their own.", Json.object(r.body()).get("error"));
            // one header, the first match's, and the file list alone of the API: the card isn't read
            assertEquals(List.of("/acme/mixed-GGUF/resolve/" + COMMIT + "/umt5-xxl-encoder-F16.gguf"),
                    fileGets.stream().map(g -> g.substring(0, g.indexOf(' '))).toList(), arch);
            assertEquals(1, apiAuth.size(), apiAuth.toString());
        }
        var r = lookup("acme/mixed-GGUF:Q8_0");   // a model, and an encoder
        assertEquals(400, r.statusCode(), r.body());
        assertNull(Json.object(r.body()).get("reason"), r.body());
        assertEquals("Q8_0 matches several models in acme/mixed-GGUF; name one:\n  acme/mixed-GGUF:a-model-Q8_0.gguf\n"
                + "  acme/mixed-GGUF:umt5-xxl-encoder-Q8_0.gguf", Json.object(r.body()).get("error"));
    }

    /**
     * A repo of several GGUFs whose card gives no architecture and whose header can't be read is asked to have one named,
     * as before #594, in the same words: what can't be read is never guessed an encoder.
     */
    @Test void aRepoOfSeveralWhoseHeaderCantBeReadIsAskedToNameOne() throws Exception {
        cards.put("acme/tiny-GGUF", Map.of("gated", false));   // its files are made-up bytes, not a GGUF's
        var r = lookup("acme/tiny-GGUF");
        assertEquals(400, r.statusCode(), r.body());
        assertNull(Json.object(r.body()).get("reason"), r.body());
        assertEquals("acme/tiny-GGUF has several GGUF models; name one:\n  acme/tiny-GGUF:tiny-Q4_K_M.gguf\n"
                + "  acme/tiny-GGUF:tiny-Q8_0.gguf", Json.object(r.body()).get("error"));
        assertEquals(1, fileGets.size(), "one header tried: " + fileGets);
        fileGets.clear();
        r = lookup("acme/tiny-GGUF:tiny");   // a tag matching both: the same, worded for the tag
        assertEquals(400, r.statusCode(), r.body());
        assertNull(Json.object(r.body()).get("reason"), r.body());
        assertEquals("tiny matches several models in acme/tiny-GGUF; name one:\n  acme/tiny-GGUF:tiny-Q4_K_M.gguf\n"
                + "  acme/tiny-GGUF:tiny-Q8_0.gguf", Json.object(r.body()).get("error"));
        assertEquals(1, fileGets.size(), "one header tried: " + fileGets);
    }

    /**
     * A repo of encoders in parts, several quantizations of them, is refused as encoders by the header of the first
     * part of its first model, the one header read, named without a tag or with one that matches several (#594).
     */
    @Test void aRepoOfEncodersInPartsIsRefusedByItsFirstPartsHeader() throws Exception {
        String repo = "acme/umt5-split-GGUF";
        repos.put(repo, Map.of("Q8_0/umt5-Q8_0-00001-of-00002.gguf", file(T5ENCODER), "Q8_0/umt5-Q8_0-00002-of-00002.gguf",
                PullsTest.bytes(500, 4), "F16/umt5-F16-00001-of-00002.gguf", file(T5ENCODER), "F16/umt5-F16-00002-of-00002.gguf",
                PullsTest.bytes(500, 5)));
        cards.put(repo, Map.of("gguf", Map.of("architecture", "t5encoder")));
        for (String name : List.of(repo, repo + ":umt5")) {
            fileGets.clear();
            var r = lookup(name);
            assertEquals(422, r.statusCode(), name + ": " + r.body());
            assertEquals(Lookups.ENCODER, Json.object(r.body()).get("reason"));
            assertEquals(name + (name.equals(repo) ? " holds" : " matches") + " text encoders that image and video models use"
                    + " (t5encoder), not models to run on their own.", Json.object(r.body()).get("error"));
            assertEquals(List.of("/" + repo + "/resolve/" + COMMIT + "/F16/umt5-F16-00001-of-00002.gguf"),
                    fileGets.stream().map(g -> g.substring(0, g.indexOf(' '))).toList(), name);
        }
    }

    @Test void aRepoTheHubDoesntHaveIsNotFound() throws Exception {
        var r = lookup("acme/nothing-GGUF:Q4_K_M");
        assertEquals(404, r.statusCode(), r.body());
        assertEquals("NOT_FOUND", Json.object(r.body()).get("reason"));
    }

    @Test void aRepoTheHubAnswers401ForWithNoPublicCardIsNotFoundNotGated() throws Exception {
        missingIs401 = true;
        var r = lookup("acme/nothing-GGUF:Q4_K_M");
        assertEquals(404, r.statusCode(), r.body());
        var b = Json.object(r.body());
        assertEquals("NOT_FOUND", b.get("reason"));
        assertNull(b.get("termsUrl"), r.body());
        assertTrue(b.get("error").toString().contains("no public model"), r.body());
    }

    @Test void onlyAReferenceIsLookedUp() throws Exception {
        for (String name : List.of("https://huggingface.co/acme/tiny-GGUF", "/etc/passwd", "acme", "acme/tiny-GGUF:Q4 K", "",
                "../..", "acme/..", "./tiny-GGUF")) {
            var r = lookup(name);
            assertEquals(400, r.statusCode(), name + ": " + r.body());
        }
        assertTrue(apiAuth.isEmpty(), "nothing went to the Hub: " + apiAuth);
    }

    @Test void aTagThatMatchesSeveralModelsNamesThem() throws Exception {
        var r = lookup("acme/tiny-GGUF");   // no tag, two quantisations
        assertEquals(400, r.statusCode(), r.body());
        String error = Json.object(r.body()).get("error").toString();
        assertTrue(error.contains("Q4_K_M") && error.contains("Q8_0"), error);
    }

    @Test void aReferenceIsGotThenListedAsAModelInTheCache() throws Exception {
        var r = post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M"));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(40_000L, ((Number) Json.object(r.body()).get("bytesToDownload")).longValue());
        String stream = post("/api/models/pull", Json.obj("id", "acme/tiny-GGUF:Q4_K_M")).body();
        assertTrue(stream.contains("event: done"), stream);
        assertTrue(stream.contains("\"id\":\"acme/tiny-GGUF:Q4_K_M\""), stream);
        assertTrue(Json.object(post("/api/models/plan", Json.obj("id", "acme/tiny-GGUF:Q4_K_M")).body()).get("complete").equals(true));
    }

    @Test void theReferencePinnedToTheCommitTheLookupShowedIsGot() throws Exception {
        String pinned = "acme/tiny-GGUF@" + COMMIT + ":Q4_K_M";
        // a chat model's GGUF, of the size the other tests' made-up bytes have: Studio lists it as chat by its header (#715)
        var files = new java.util.HashMap<>(repos.get("acme/tiny-GGUF"));
        files.put("tiny-Q4_K_M.gguf", ModelFiles.chat(40_000 - ModelFiles.chat().length));
        repos.put("acme/tiny-GGUF", files);
        var b = Json.object(lookup(pinned).body());
        assertEquals(pinned, b.get("id"));
        assertEquals(COMMIT, b.get("commit"));
        String stream = post("/api/models/pull", Json.obj("id", pinned)).body();
        assertTrue(stream.contains("event: done"), stream);
        assertTrue(stream.contains("\"id\":\"" + pinned + "\""), stream);
        assertTrue(studio.catalog().find("chat:acme/tiny-GGUF/tiny-Q4_K_M.gguf").isPresent(), "it is in the model list, as Chat's");
    }

    @Test void aReferenceTheHubRefusesIsAnErrorBeforeAnythingDownloads() throws Exception {
        String several = post("/api/models/pull", Json.obj("id", "acme/tiny-GGUF")).body();   // two quantisations
        assertTrue(several.contains("event: error") && several.contains("\"reason\":\"INVALID\""), several);
        assertFalse(several.contains("event: start"), several);
        String missing = post("/api/models/pull", Json.obj("id", "acme/nothing-GGUF:Q4_K_M")).body();
        assertTrue(missing.contains("event: error") && missing.contains("\"reason\":\"NOT_FOUND\""), missing);
        assertEquals(List.of(), Json.object(client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                + "/api/catalogue")).build(), HttpResponse.BodyHandlers.ofString()).body()).get("following"));
    }

    @Test void aReferenceDownloadingIsFollowedAndCancelled() throws Exception {
        hold = new CountDownLatch(1);
        var events = new CopyOnWriteArrayList<String>();
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull"))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.obj("id", "acme/tiny-GGUF:Q8_0")))).build();
        var done = client.sendAsync(req, HttpResponse.BodyHandlers.ofLines()).thenAccept(s -> s.body().forEach(events::add));
        PullsTest.await(() -> events.stream().anyMatch(l -> l.equals("event: progress")));
        var catalogue = Json.object(client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/catalogue")).build(),
                HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(List.of("acme/tiny-GGUF:Q8_0"), catalogue.get("following"));
        assertEquals(true, Json.object(post("/api/models/pull/cancel", Json.obj("id", "acme/tiny-GGUF:Q8_0")).body()).get("cancelled"));
        done.get(20, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(events.contains("event: cancelled"), events.toString());
    }

    @Test void theArchitecturesAreThoseOfThePinnedEngine() throws Exception {
        var pins = new Properties();
        try (var in = Files.newInputStream(Path.of("..", "native", "engines.properties"))) { pins.load(in); }
        String listed;
        try (InputStream in = Lookups.class.getResourceAsStream("llama-architectures.txt")) {
            listed = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(listed.contains("# commit " + pins.getProperty("llama.cpp.commit") + "\n"),
                "llama-architectures.txt is for another llama.cpp than native/engines.properties pins: regenerate it as it says");
        assertTrue(Lookups.ARCHITECTURES.containsAll(List.of("llama", "qwen3", "gemma3")));
        assertFalse(Lookups.ARCHITECTURES.contains("clip"));
    }
}
