package org.fornax4j.studio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Getting models from inside the studio, over HTTP, from a Hub on localhost: no network, no engine. */
class PullsTest {
    static final String PASSWORD = "pa55-in-the-endpoint";
    static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    static final String TOKEN = "hf_studio_test_token";

    @TempDir Path dir;
    private HttpServer hub;
    private Studio studio;
    private StudioServer server;
    private Pulls pulls;
    private final HttpClient client = HttpClient.newHttpClient();
    private final Map<String, byte[]> files = new java.util.concurrent.ConcurrentHashMap<>();
    private final List<String> gets = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    /** Bytes sent between pauses, and the pause, to make a download slow enough to watch or cancel. */
    private volatile int chunk = 1 << 20;
    private volatile long pauseMillis = 0;
    /**
     * When set, each transfer stops after its first chunk until it is counted down: a download under way for as long
     * as a test needs it, where pacing alone ({@link #pauseMillis}) lets a busy machine finish it first (#651).
     */
    private volatile CountDownLatch hold;
    private volatile long reserveBytes = 0;

    static final List<ModelSet> SETS = List.of(
            ModelSet.of("tiny", Kind.SONG, "Tiny", "acestep.cpp",
                    Part.of("dit", "o/tiny", "dit.gguf"), Part.of("vae", "o/tiny", "vae.gguf")).withLicense("CC BY-NC 4.0").withAliases("song:tiny")
                    // an optional group, pulled only when asked for, as FLUX 3 Image Klein's prompt upsampler is
                    .withOptional(new ModelSet.OptionalGroup("extra", "Tiny extra", Kind.VISION, "llama.cpp", "MIT",
                            List.of(Part.of("extra", "o/tiny", "extra.gguf")))),
            ModelSet.of("locked", Kind.VIDEO, "Locked", "stable-diffusion.cpp", Part.of("diffusion_model", "gated/locked", "model.safetensors"))
                    .withGated(true));

    @BeforeEach void start() throws Exception {
        files.put("o/tiny/dit.gguf", bytes(300_000, 1));
        files.put("o/tiny/vae.gguf", bytes(100_000, 2));
        files.put("o/tiny/extra.gguf", bytes(70_000, 4));
        files.put("gated/locked/model.safetensors", bytes(50_000, 3));
        hub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        hub.createContext("/", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth != null) authorizations.add(auth);
            var m = java.util.regex.Pattern.compile("/(.+?/.+?)/resolve/[^/]+/(.+)").matcher(ex.getRequestURI().getPath());
            byte[] content = m.matches() ? files.get(m.group(1) + "/" + m.group(2)) : null;
            if (content == null) { ex.sendResponseHeaders(404, -1); ex.close(); return; }
            if (m.group(1).startsWith("gated/") && !("Bearer " + TOKEN).equals(auth)) { ex.sendResponseHeaders(401, -1); ex.close(); return; }
            ex.getResponseHeaders().set("X-Repo-Commit", COMMIT);
            ex.getResponseHeaders().set("ETag", "\"" + sha256(content) + "\"");
            if (ex.getRequestMethod().equals("HEAD")) {
                ex.getResponseHeaders().set("Content-Length", String.valueOf(content.length));
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            gets.add(m.group(2));
            int from = 0;
            String range = ex.getRequestHeaders().getFirst("Range");
            if (range != null && range.startsWith("bytes=")) from = Integer.parseInt(range.substring(6, range.indexOf('-')));
            if (from > 0) ex.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + (content.length - 1) + "/" + content.length);
            ex.sendResponseHeaders(from > 0 ? 206 : 200, content.length - from);
            try (OutputStream out = ex.getResponseBody()) {
                for (int i = from; i < content.length; i += chunk) {
                    out.write(content, i, Math.min(chunk, content.length - i));
                    out.flush();
                    CountDownLatch h = hold;
                    if (h != null) h.await();
                    if (pauseMillis > 0) Thread.sleep(pauseMillis);
                }
            } catch (Exception gone) { /* the client cancelled */ }
        });
        hub.start();
        // with a user and password, as HF_ENDPOINT may have, which no answer may hold
        URI endpoint = URI.create("http://someone:" + PASSWORD + "@127.0.0.1:" + hub.getAddress().getPort());
        Path cache = dir.resolve("hub");
        pulls = new Pulls(SETS, token -> FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none())
                .endpoint(endpoint).token(token).offline(false).reserveBytes(reserveBytes).retryDelay(Duration.ofMillis(10))
                .catalogue(SETS).build(), endpoint);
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

    static byte[] bytes(int n, int seed) {
        byte[] b = new byte[n];
        new java.util.Random(seed).nextBytes(b);
        return b;
    }

    static String sha256(byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception { return call(server.port(), method, path, body); }

    private HttpResponse<String> call(int port, String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(30));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        var r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertFalse(r.body().contains(PASSWORD), r.body());
        return r;
    }

    /** A pull's stream, read as it arrives: each event as "name data". */
    private CompletableFuture<Void> pullStreaming(String body, List<String> events) {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.sendAsync(req, HttpResponse.BodyHandlers.ofLines()).thenAccept(r -> {
            String[] name = {null};
            r.body().forEach(line -> {
                if (line.startsWith("event: ")) name[0] = line.substring(7);
                else if (line.startsWith("data: ")) events.add(name[0] + " " + line.substring(6));
                assertFalse(line.contains(PASSWORD), line);
            });
        });
    }

    /** The data of the last event of that name in a stream. */
    private static Map<String, Object> event(String stream, String name) {
        Map<String, Object> found = null;
        for (String block : stream.split("\n\n")) {
            if (block.startsWith("event: " + name + "\n")) found = Json.object(block.substring(block.indexOf("data: ") + 6));
        }
        assertNotNull(found, "no " + name + " event in:\n" + stream);
        return found;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> entry(String id) throws Exception {
        var all = Json.list(Json.object(call("GET", "/api/catalogue", null).body()), "models");
        return all.stream().map(m -> (Map<String, Object>) m).filter(m -> m.get("id").equals(id)).findFirst().orElseThrow();
    }

    static void await(java.util.function.BooleanSupplier until) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!until.getAsBoolean()) {
            if (System.nanoTime() > end) fail("timed out");
            Thread.sleep(10);
        }
    }

    @Test void theCatalogueSaysWhatIsOnDiskWithItsLicenceAndTerms() throws Exception {
        var tiny = entry("tiny");
        assertEquals("MISSING", tiny.get("state"));
        assertEquals("CC BY-NC 4.0", tiny.get("license"));
        assertEquals(List.of("song:tiny"), tiny.get("aliases"));
        assertEquals("song", tiny.get("kind"));
        assertEquals(false, tiny.get("downloading"));
        var locked = entry("locked");
        assertEquals(true, locked.get("gated"));
        assertTrue(((String) locked.get("termsUrl")).endsWith("/gated/locked"), locked.toString());
        assertTrue(gets.isEmpty());   // from the disk alone
    }

    @Test void aPlanSaysWhatADownloadWouldTakeWithoutDownloading() throws Exception {
        var plan = Json.object(call("POST", "/api/models/plan", "{\"id\": \"song:tiny\"}").body());
        assertEquals("tiny", plan.get("id"));
        assertEquals(400_000.0, ((Number) plan.get("bytesToDownload")).doubleValue());
        assertTrue(((Number) plan.get("freeBytes")).doubleValue() > 0);
        assertEquals(false, plan.get("complete"));
        assertTrue(gets.isEmpty());
    }

    @Test void aPlanForAGatedModelWithoutATokenSaysWhereToAcceptItsTerms() throws Exception {
        var denied = call("POST", "/api/models/plan", "{\"id\": \"locked\"}");
        assertEquals(403, denied.statusCode(), denied.body());
        var error = Json.object(denied.body());
        assertEquals("ACCESS_DENIED", error.get("reason"));
        assertTrue(((String) error.get("termsUrl")).endsWith("/gated/locked"), error.toString());
        assertNotNull(error.get("error"));

        var ok = call("POST", "/api/models/plan", "{\"id\": \"locked\", \"token\": \"" + TOKEN + "\"}");
        assertEquals(200, ok.statusCode(), ok.body());
        assertEquals(50_000.0, ((Number) Json.object(ok.body()).get("bytesToDownload")).doubleValue());
        assertFalse(ok.body().contains(TOKEN), "the token is never sent back");
        assertTrue(gets.isEmpty());
    }

    @Test void aPullStreamsProgressThenItsFilesAndTheModelIsOnDisk() throws Exception {
        chunk = 20_000;
        String stream = call("POST", "/api/models/pull", "{\"id\": \"song:tiny\"}").body();
        assertEquals(false, event(stream, "start").get("attached"));
        assertEquals("CC BY-NC 4.0", event(stream, "start").get("license"));
        var progress = event(stream, "progress");
        assertEquals(400_000.0, ((Number) progress.get("setBytesTotal")).doubleValue());
        assertTrue(stream.contains("\"phase\":\"DOWNLOADING\"") || stream.contains("\"phase\": \"DOWNLOADING\""), stream);
        @SuppressWarnings("unchecked") var files = (Map<String, Object>) event(stream, "done").get("files");
        assertArrayEquals(this.files.get("o/tiny/dit.gguf"), Files.readAllBytes(Path.of((String) files.get("dit"))));
        assertEquals("PRESENT", entry("tiny").get("state"));
        // and a second pull downloads nothing
        int before = gets.size();
        assertTrue(call("POST", "/api/models/pull", "{\"id\": \"tiny\"}").body().contains("event: done"));
        assertEquals(before, gets.size());
    }

    /**
     * A completed download is told of ({@link Pulls#onPulled}), so Studio reads the model's description (fornax4j#678);
     * a listener that throws fails nothing, and a download that fails isn't told of.
     */
    @Test void aCompletedPullIsToldOfAndAListenerThatThrowsFailsNothing() throws Exception {
        List<String> told = new CopyOnWriteArrayList<>();
        pulls.onPulled(s -> {
            told.add(s.id());
            throw new IllegalStateException("the listener broke");
        });
        String stream = call("POST", "/api/models/pull", "{\"id\": \"song:tiny\"}").body();
        assertNotNull(event(stream, "done").get("files"), stream);
        await(() -> told.equals(List.of("tiny")));
        assertEquals("PRESENT", entry("tiny").get("state"));
        assertNotNull(event(call("POST", "/api/models/pull", "{\"id\": \"locked\"}").body(), "error"));
        assertFalse(told.contains("locked"), told.toString());
    }

    @Test void aGatedModelWithoutATokenSaysWhereToAcceptItsTerms() throws Exception {
        String stream = call("POST", "/api/models/pull", "{\"id\": \"locked\"}").body();
        var error = event(stream, "error");
        assertEquals("ACCESS_DENIED", error.get("reason"));
        assertTrue(((String) error.get("termsUrl")).endsWith("/gated/locked"), error.toString());

        String ok = call("POST", "/api/models/pull", "{\"id\": \"locked\", \"token\": \"" + TOKEN + "\"}").body();
        assertTrue(ok.contains("event: done"), ok);
        assertFalse(ok.contains(TOKEN), "the token is never sent back");
        assertTrue(authorizations.contains("Bearer " + TOKEN));
    }

    @Test void theAppsTokenIsUsedForRequestsWithoutOneAndNeverSentBack() throws Exception {
        assertEquals(false, Json.object(call("GET", "/api/hub", null).body()).get("tokenSet"));
        String set = call("POST", "/api/hub/token", "{\"token\": \" " + TOKEN + " \"}").body();
        assertEquals(true, Json.object(set).get("tokenSet"));
        assertFalse(set.contains(TOKEN));
        assertEquals(true, Json.object(call("GET", "/api/hub", null).body()).get("tokenSet"));

        assertEquals(200, call("POST", "/api/models/plan", "{\"id\": \"locked\"}").statusCode());
        assertEquals(false, Json.object(call("POST", "/api/hub/token", "{\"token\": \"\"}").body()).get("tokenSet"));
        assertEquals(403, call("POST", "/api/models/plan", "{\"id\": \"locked\"}").statusCode());   // cleared: no token again
        call("POST", "/api/hub/token", "{\"token\": \"" + TOKEN + "\"}");
        String ok = call("POST", "/api/models/pull", "{\"id\": \"locked\"}").body();
        assertTrue(ok.contains("event: done"), ok);
        assertFalse(ok.contains(TOKEN));
        assertTrue(authorizations.contains("Bearer " + TOKEN), "trimmed, and sent to the Hub");
    }

    @Test void aMalformedTokenIsRefusedWithoutBeingEchoed() throws Exception {
        String bad = "hf_secret\\nInjected: yes";   // a newline inside: no header can carry it
        call("POST", "/api/hub/token", "{\"token\": \"" + TOKEN + "\"}");
        for (String body : List.of("{\"token\": \"" + bad + "\"}", "{\"token\": \"hf_a b\"}", "{\"token\": 12345}",
                "{\"token\": {\"t\": \"hf_secret\"}}", "hf_secret")) {
            var r = call("POST", "/api/hub/token", body);
            assertEquals(400, r.statusCode(), body + " -> " + r.body());
            assertFalse(r.body().contains("hf_secret") || r.body().contains("12345"), r.body());
        }
        assertEquals(true, Json.object(call("GET", "/api/hub", null).body()).get("tokenSet"), "the app's token is kept");

        var plan = call("POST", "/api/models/plan", "{\"id\": \"locked\", \"token\": \"" + bad + "\"}");
        assertEquals(400, plan.statusCode(), plan.body());
        assertFalse(plan.body().contains("hf_secret"), plan.body());
        var pull = call("POST", "/api/models/pull", "{\"id\": \"locked\", \"token\": \"" + bad + "\"}");
        assertEquals(400, pull.statusCode(), "refused before the stream begins: " + pull.body());
        assertFalse(pull.body().contains("hf_secret"), pull.body());

        for (String path : List.of("/api/models/plan", "/api/models/pull")) {   // not a string: refused, not sent to the Hub
            int before = authorizations.size();
            var r = call("POST", path, "{\"id\": \"locked\", \"token\": {\"t\": \"hf_secret\"}}");
            assertEquals(400, r.statusCode(), path + " -> " + r.body());
            assertFalse(r.body().contains("hf_secret"), r.body());
            assertEquals(before, authorizations.size(), authorizations.toString());
        }
    }

    @Test void tooLittleDiskFailsBeforeAnyDownload() throws Exception {
        reserveBytes = Long.MAX_VALUE / 4;
        var error = event(call("POST", "/api/models/pull", "{\"id\": \"tiny\"}").body(), "error");
        assertEquals("DISK_SPACE", error.get("reason"));
        assertTrue(gets.isEmpty());
    }

    @Test void cancelStopsTheDownloadAndKeepsWhatArrived() throws Exception {
        chunk = 10_000;
        hold = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();
        var done = pullStreaming("{\"id\": \"tiny\"}", events);
        await(() -> events.stream().anyMatch(e -> e.startsWith("progress ") && e.contains("DOWNLOADING")));
        var downloading = entry("tiny");
        assertEquals(true, downloading.get("downloading"));
        assertNotNull(downloading.get("progress"), downloading.toString());
        assertEquals(true, Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"tiny\"}").body()).get("cancelled"));
        done.get(20, TimeUnit.SECONDS);
        assertTrue(events.stream().anyMatch(e -> e.startsWith("cancelled ")), events.toString());
        assertEquals("PARTIAL", entry("tiny").get("state"));
        assertEquals(false, entry("tiny").get("downloading"));
        assertEquals(false, Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"tiny\"}").body()).get("cancelled"));
        // the next pull resumes it
        hold.countDown();
        hold = null;
        assertTrue(call("POST", "/api/models/pull", "{\"id\": \"tiny\"}").body().contains("event: done"));
        assertEquals("PRESENT", entry("tiny").get("state"));
    }

    // ---- the files view (#749) ----

    @SuppressWarnings("unchecked")
    private Map<String, Object> filesListed() throws Exception {
        var r = call("GET", "/api/models/files", null);
        assertEquals(200, r.statusCode(), r.body());
        return Json.object(r.body());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Map<String, Object> listing, String key) {
        return (List<Map<String, Object>>) (List<?>) Json.list(listing, key);
    }

    private HttpResponse<String> delete(String body) throws Exception { return call("POST", "/api/models/files/delete", body); }

    @Test void filesListsWhatIsCachedWithSizesAndNothingPartialWhenComplete() throws Exception {
        assertTrue(call("POST", "/api/models/pull", "{\"id\": \"tiny\"}").body().contains("event: done"));
        var listing = filesListed();
        assertEquals(false, listing.get("onServer"));
        var files = listOf(listing, "files");
        assertEquals(List.of("dit.gguf", "vae.gguf"), files.stream().map(f -> f.get("file")).toList());
        assertEquals(300_000L, ((Number) files.get(0).get("size")).longValue());
        assertEquals("o/tiny", files.get(0).get("repo"));
        assertTrue(listOf(listing, "partials").isEmpty());
    }

    @Test void anUnreadableGgufIsListedWithWhy() throws Exception {
        ModelFiles.put(dir.resolve("hub"), "o/broken", "broken.gguf", ModelFiles.unreadable(64));
        ModelFiles.put(dir.resolve("hub"), "o/fine", "fine-Q4_K_M.gguf", ModelFiles.chat());
        var files = listOf(filesListed(), "files");
        var broken = files.stream().filter(f -> f.get("repo").equals("o/broken")).findFirst().orElseThrow();
        assertEquals("unreadable", broken.get("state"));
        assertTrue(String.valueOf(broken.get("reason")).contains("GGUF header"), broken.toString());
        var fine = files.stream().filter(f -> f.get("repo").equals("o/fine")).findFirst().orElseThrow();
        assertEquals("ready", fine.get("state"));
        assertNull(fine.get("reason"));
    }

    @Test void aDownloadUnderWayIsAPartialThatCantBeDeletedUntilCancelledThenDiscarded() throws Exception {
        chunk = 10_000;
        hold = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();
        var done = pullStreaming("{\"id\": \"tiny\"}", events);
        await(() -> events.stream().anyMatch(e -> e.startsWith("progress ") && e.contains("DOWNLOADING")));
        var partial = listOf(filesListed(), "partials").getFirst();
        assertEquals(true, partial.get("downloading"));
        assertEquals("tiny", partial.get("resume"), "a set's file resumes the set");
        String body = "{\"repo\": \"o/tiny\", \"etag\": \"" + partial.get("etag") + "\"}";
        var busy = delete(body);
        assertEquals(409, busy.statusCode(), busy.body());
        assertEquals("DOWNLOADING", Json.object(busy.body()).get("code"));
        call("POST", "/api/models/pull/cancel", "{\"id\": \"tiny\"}");
        done.get(20, TimeUnit.SECONDS);
        var kept = listOf(filesListed(), "partials");
        assertEquals(1, kept.size(), "cancelling keeps the partial");
        assertEquals(false, kept.getFirst().get("downloading"));
        var discarded = delete(body);
        assertEquals(200, discarded.statusCode(), discarded.body());
        assertEquals(1, ((Number) Json.object(discarded.body()).get("removed")).intValue());
        assertTrue(listOf(filesListed(), "partials").isEmpty());
        assertEquals(404, delete(body).statusCode(), "nothing left to discard");
    }

    @Test void deletingAFileFreesItsBytesAndTheSetIsPartialAgain() throws Exception {
        assertTrue(call("POST", "/api/models/pull", "{\"id\": \"tiny\"}").body().contains("event: done"));
        var r = delete("{\"repo\": \"o/tiny\", \"file\": \"vae.gguf\"}");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(100_000L, ((Number) Json.object(r.body()).get("bytesFreed")).longValue());
        assertEquals(List.of("dit.gguf"), listOf(filesListed(), "files").stream().map(f -> f.get("file")).toList());
        assertEquals("PARTIAL", entry("tiny").get("state"));
        assertEquals(404, delete("{\"repo\": \"o/tiny\", \"file\": \"vae.gguf\"}").statusCode());
    }

    @Test void aLoadedModelsFileIsntDeleted() throws Exception {
        ModelFiles.put(dir.resolve("hub"), "o/fine", "fine-Q4_K_M.gguf", ModelFiles.chat());
        String id = "{\"id\": \"chat:o/fine/fine-Q4_K_M.gguf\"}", file = "{\"repo\": \"o/fine\", \"file\": \"fine-Q4_K_M.gguf\"}";
        var load = call("POST", "/api/models/load", id);
        assertEquals(200, load.statusCode(), load.body());
        var r = delete(file);
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("IN_USE", Json.object(r.body()).get("code"));
        // the same file on a case-insensitive disk (macOS, Windows)
        assertEquals(409, delete("{\"repo\": \"o/FINE\", \"file\": \"FINE-q4_k_m.gguf\"}").statusCode());
        assertEquals(200, call("POST", "/api/models/unload", id).statusCode());
        assertEquals(200, delete(file).statusCode());
    }

    @Test void aLoadedSplitModelsOtherShardIsntDeletedEither() throws Exception {
        ModelFiles.put(dir.resolve("hub"), "o/big", "q4/Big-00001-of-00002.gguf", ModelFiles.chat(5));
        ModelFiles.put(dir.resolve("hub"), "o/big", "q4/Big-00002-of-00002.gguf", bytes(7, 4));
        String id = "{\"id\": \"chat:o/big/q4/Big-00001-of-00002.gguf\"}";
        var load = call("POST", "/api/models/load", id);
        assertEquals(200, load.statusCode(), load.body());
        var r = delete("{\"repo\": \"o/big\", \"file\": \"q4/Big-00002-of-00002.gguf\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("IN_USE", Json.object(r.body()).get("code"));
    }

    @Test void aDeleteNeedsARepoAndOneOfFileOrEtag() throws Exception {
        for (String body : List.of("{}", "{\"repo\": \"o/tiny\"}", "{\"file\": \"dit.gguf\"}",
                "{\"repo\": \"o/tiny\", \"file\": \"dit.gguf\", \"etag\": \"abc\"}",
                "{\"repo\": \"../x\", \"file\": \"dit.gguf\"}", "{\"repo\": \"o/tiny\", \"file\": \"../../x\"}", "{\"repo\": \"../x\", \"etag\": \"abc\"}",
                "{\"repo\": \"o/tiny\", \"file\": [\"dit.gguf\"]}", "{\"repo\": \"o/tiny\", \"etag\": 123}",
                "{\"repo\": {\"o\": \"tiny\"}, \"file\": \"dit.gguf\"}")) {
            assertEquals(400, delete(body).statusCode(), body);
        }
    }

    @Test void aFileNoSetUsesResumesByItsReference() {
        var files = new CachedFiles(new Catalog(dir.resolve("hub")), pulls::hub, SETS, java.util.Set::of);
        assertEquals("tiny", files.resumeId("o/tiny", "vae.gguf"));
        assertEquals("o/other:sub/model-Q4_K_M.gguf", files.resumeId("o/other", "sub/model-Q4_K_M.gguf"));
        // an embedding set isn't got on this computer (Pulls.offered): a pull of its id is refused, so its file resumes by reference
        var embedder = ModelSet.of("emb", Kind.EMBEDDING, "Emb", "llama.cpp", Part.of("model", "o/emb", "emb.gguf"));
        var withEmbedder = new CachedFiles(new Catalog(dir.resolve("hub")), pulls::hub, List.of(embedder), java.util.Set::of);
        assertEquals("o/emb:emb.gguf", withEmbedder.resumeId("o/emb", "emb.gguf"));
    }

    /**
     * {@code with} gets a set's optional groups with it, as {@code fornax pull tiny --with extra} does
     * (fornax-studio#226): a plan counts them, and the pull's done has their files among the set's; without it a
     * pull leaves them out.
     */
    @Test void withGetsASetsOptionalGroupsToo() throws Exception {
        var plan = Json.object(call("POST", "/api/models/plan", "{\"id\": \"tiny\", \"with\": [\"extra\"]}").body());
        assertEquals(470_000.0, ((Number) plan.get("bytesToDownload")).doubleValue(), plan.toString());
        assertTrue(gets.isEmpty(), "a plan downloads nothing");
        String plain = call("POST", "/api/models/pull", "{\"id\": \"tiny\"}").body();
        assertFalse(event(plain, "done").get("files").toString().contains("extra"), plain);
        assertFalse(gets.contains("extra.gguf"));
        String stream = call("POST", "/api/models/pull", "{\"id\": \"song:tiny\", \"with\": [\"extra\"]}").body();
        assertEquals("tiny", event(stream, "start").get("id"), "the set's download, by its id");
        @SuppressWarnings("unchecked") var files = (Map<String, Object>) event(stream, "done").get("files");
        assertArrayEquals(this.files.get("o/tiny/extra.gguf"), Files.readAllBytes(Path.of((String) files.get("extra"))));
        assertEquals(List.of("dit.gguf", "vae.gguf", "extra.gguf"), gets, "the set's files once, then the group's");
        assertTrue(pulls.hub().status(SETS.getFirst().group("extra")).available());
    }

    /** A with that isn't a list of strings, names a group the set hasn't, or is for no catalogue set is a 400. */
    @Test void aWithTheSetCantTakeIsA400() throws Exception {
        for (var bad : Map.of(
                "{\"id\": \"tiny\", \"with\": \"extra\"}", "with is a list of strings",
                "{\"id\": \"tiny\", \"with\": [\"nope\"]}", "tiny has no optional nope; it has extra",
                "{\"id\": \"locked\", \"with\": [\"extra\"]}", "locked has no optional extra; it has no optional parts",
                "{\"id\": \"o/tiny:dit.gguf\", \"with\": [\"extra\"]}", "with is for a catalogue set's optional groups").entrySet()) {
            for (String route : List.of("/api/models/pull", "/api/models/plan")) {
                var r = call("POST", route, bad.getKey());
                assertEquals(400, r.statusCode(), route + " " + bad.getKey() + ": " + r.body());
                assertTrue(r.body().contains(bad.getValue()), route + " " + bad.getKey() + ": " + r.body());
            }
        }
        assertTrue(gets.isEmpty());
    }

    /**
     * A pull with a group while the set's download without it is under way would end without it: the stream's error,
     * saying so; the download under way goes on.
     */
    @Test void aPullWithAGroupDoesntWatchADownloadWithoutIt() throws Exception {
        chunk = 10_000;
        hold = new CountDownLatch(1);
        List<String> first = new CopyOnWriteArrayList<>();
        var a = pullStreaming("{\"id\": \"tiny\"}", first);
        await(() -> first.stream().anyMatch(e -> e.startsWith("progress ")));
        String second = call("POST", "/api/models/pull", "{\"id\": \"tiny\", \"with\": [\"extra\"]}").body();
        var error = event(second, "error");
        assertEquals("INVALID", error.get("reason"));
        assertEquals("tiny is downloading without extra: once that download ends, pull it again with extra, or cancel it first",
                error.get("message"));
        hold.countDown();
        a.get(30, TimeUnit.SECONDS);
        assertTrue(first.stream().anyMatch(e -> e.startsWith("done ")), first.toString());
    }

    /**
     * A pull with a group while the set's download with it is under way watches it, as does one without the group:
     * one download, the group's files in each done.
     */
    @Test void aPullWithAGroupWatchesADownloadWithIt() throws Exception {
        chunk = 10_000;
        hold = new CountDownLatch(1);
        List<String> first = new CopyOnWriteArrayList<>(), second = new CopyOnWriteArrayList<>(), plain = new CopyOnWriteArrayList<>();
        var a = pullStreaming("{\"id\": \"tiny\", \"with\": [\"extra\"]}", first);
        await(() -> first.stream().anyMatch(e -> e.startsWith("progress ")));
        var b = pullStreaming("{\"id\": \"song:tiny\", \"with\": [\"extra\"]}", second);
        var c = pullStreaming("{\"id\": \"tiny\"}", plain);
        await(() -> !second.isEmpty() && !plain.isEmpty());   // attached while the first is held
        hold.countDown();
        a.get(30, TimeUnit.SECONDS);
        b.get(30, TimeUnit.SECONDS);
        c.get(30, TimeUnit.SECONDS);
        for (var watcher : List.of(second, plain)) {
            assertTrue(watcher.getFirst().startsWith("start ") && watcher.getFirst().contains("\"attached\":true"), watcher.toString());
            assertTrue(watcher.stream().anyMatch(e -> e.startsWith("done ") && e.contains("extra.gguf")), watcher.toString());
        }
        assertEquals(List.of("dit.gguf", "vae.gguf", "extra.gguf"), gets, "one download: " + gets);
    }

    @Test void aSecondRequestWatchesTheDownloadUnderWay() throws Exception {
        chunk = 10_000;
        hold = new CountDownLatch(1);
        List<String> first = new CopyOnWriteArrayList<>(), second = new CopyOnWriteArrayList<>();
        var a = pullStreaming("{\"id\": \"tiny\"}", first);
        await(() -> first.stream().anyMatch(e -> e.startsWith("progress ")));
        var b = pullStreaming("{\"id\": \"song:tiny\"}", second);
        await(() -> !second.isEmpty());   // attached while the first is held
        hold.countDown();
        a.get(30, TimeUnit.SECONDS);
        b.get(30, TimeUnit.SECONDS);
        assertTrue(first.getFirst().startsWith("start "), first.toString());
        assertTrue(second.getFirst().startsWith("start ") && second.getFirst().contains("\"attached\":true"), second.toString());
        assertTrue(first.stream().anyMatch(e -> e.startsWith("done ")));
        assertTrue(second.stream().anyMatch(e -> e.startsWith("done ")));
        assertEquals(2, gets.size(), "one download: " + gets);
    }

    @Test void aPageThatLeavesDoesntStopTheDownload() throws Exception {
        chunk = 10_000;
        pauseMillis = 20;
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\": \"tiny\"}")).build();
        try (Stream<String> lines = client.send(req, HttpResponse.BodyHandlers.ofLines()).body()) {
            lines.filter(l -> l.contains("DOWNLOADING")).findFirst();   // then the page goes
        }
        await(() -> {
            try { return "PRESENT".equals(entry("tiny").get("state")); } catch (Exception e) { return false; }
        });
    }

    @Test void stoppingTheServerStopsItsDownloads() throws Exception {
        chunk = 10_000;
        hold = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();
        pullStreaming("{\"id\": \"tiny\"}", events);
        await(() -> events.stream().anyMatch(e -> e.startsWith("progress ") && e.contains("DOWNLOADING")));
        server.stop();
        @SuppressWarnings("unchecked") java.util.function.Supplier<Map<String, Object>> tiny = () -> pulls.catalogue().stream()
                .map(m -> (Map<String, Object>) m).filter(m -> m.get("id").equals("tiny")).findFirst().orElseThrow();
        await(() -> tiny.get().get("downloading").equals(false));
        assertEquals("PARTIAL", tiny.get().get("state"), "cancelled, not finished");
    }

    @Test void anUnknownModelIsRefused() throws Exception {
        var r = call("POST", "/api/models/pull", "{\"id\": \"nothing\"}");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("no model set named nothing"), r.body());
        assertEquals(400, call("POST", "/api/models/plan", "{}").statusCode());
        assertEquals(400, call("POST", "/api/models/pull/cancel", "{\"id\": \"nothing\"}").statusCode());
    }

    @Test void aPlanTheHubCantAnswerIsABadGateway() throws Exception {
        files.remove("o/tiny/vae.gguf");
        var r = call("POST", "/api/models/plan", "{\"id\": \"tiny\"}");
        assertEquals(502, r.statusCode(), r.body());
        var error = Json.object(r.body());
        assertEquals("NOT_FOUND", error.get("reason"));
        assertNull(error.get("termsUrl"), error.toString());
        assertNotNull(error.get("error"));
    }

    /** Under HF_HUB_OFFLINE a plan of a model not on disk is a 503 (reason OFFLINE), as a lookup is: no gateway failed. */
    @Test void anOfflinePlanOfAModelNotOnDiskIs503() throws Exception {
        URI endpoint = URI.create("http://127.0.0.1:" + hub.getAddress().getPort());
        var offline = new StudioServer(studio, 0, null, new Pulls(SETS, token -> FornaxHub.builder().cacheRoot(dir.resolve("hub"))
                .modelFolders(ModelFolders.none()).endpoint(endpoint).token(token).offline(true).catalogue(SETS).build(), endpoint));
        offline.start();
        try {
            var r = call(offline.port(), "POST", "/api/models/plan", "{\"id\": \"tiny\"}");
            assertEquals(503, r.statusCode(), r.body());
            assertEquals("OFFLINE", Json.object(r.body()).get("reason"), r.body());
        } finally {
            offline.stop();
        }
    }

    /** A pull that can't reach the Hub says so, naming it (#1274), as reason UNREACHABLE. */
    @Test void aPullThatCantReachTheHubSaysSo() throws Exception {
        int port = hub.getAddress().getPort();
        hub.stop(0);
        var error = event(call("POST", "/api/models/pull", "{\"id\": \"tiny\"}").body(), "error");
        assertEquals("UNREACHABLE", error.get("reason"), error.toString());
        assertEquals("tiny", error.get("id"));
        assertTrue(String.valueOf(error.get("message")).startsWith("couldn't reach http://127.0.0.1:" + port + " ("), error.toString());
    }

    @Test void aPullThatFailsToStartSaysSoInItsStream() throws Exception {
        var broken = new StudioServer(studio, 0, null, new Pulls(SETS, token -> { throw new IllegalStateException("no hub"); },
                URI.create("http://127.0.0.1:1")));
        broken.start();
        try {
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + broken.port() + "/api/models/pull"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"id\": \"tiny\"}")).build();
            var error = event(client.send(req, HttpResponse.BodyHandlers.ofString()).body(), "error");
            assertEquals("IO", error.get("reason"), error.toString());
            assertEquals("tiny", error.get("id"));
            assertEquals("no hub", error.get("message"));
        } finally {
            broken.stop();
        }
    }

    /**
     * A Hub address without a host (user, password and all) doesn't stop the studio: its list works, with no terms page
     * for a gated set, a set on disk is still got, and a pull or plan that needs the Hub says the address is unusable.
     */
    @Test void anUnusableEndpointKeepsTheStudioWorkingAndIsRefusedWhenTheHubIsNeeded() throws Exception {
        assertTrue(call("POST", "/api/models/pull", "{\"id\": \"tiny\"}").body().contains("event: done"));
        int got = gets.size();
        URI bad = URI.create("someone:" + PASSWORD + "@hub.example");
        Path cache = dir.resolve("hub");
        var unusable = new StudioServer(studio, 0, null, new Pulls(SETS, token -> FornaxHub.builder().cacheRoot(cache)
                .modelFolders(ModelFolders.none()).endpoint(bad).token(token).offline(false).catalogue(SETS).build(), bad));
        unusable.start();
        try {
            int port = unusable.port();
            @SuppressWarnings("unchecked") var models = Json.list(Json.object(call(port, "GET", "/api/catalogue", null).body()), "models")
                    .stream().map(m -> (Map<String, Object>) m).toList();
            assertEquals("PRESENT", models.get(0).get("state"), models.toString());
            assertEquals(true, models.get(1).get("gated"));
            assertNull(models.get(1).get("termsUrl"), models.toString());
            assertTrue(call(port, "POST", "/api/models/pull", "{\"id\": \"tiny\"}").body().contains("event: done"));
            var error = event(call(port, "POST", "/api/models/pull", "{\"id\": \"locked\"}").body(), "error");
            assertEquals("a Hub's URL has a host, as https://huggingface.co has", error.get("message"), error.toString());
            assertNull(error.get("termsUrl"), error.toString());
            var plan = call(port, "POST", "/api/models/plan", "{\"id\": \"locked\", \"token\": \"" + TOKEN + "\"}");
            assertEquals(400, plan.statusCode(), plan.body());
            assertTrue(plan.body().contains("a Hub's URL has a host"), plan.body());
            assertEquals(got, gets.size());
        } finally {
            unusable.stop();
        }
    }

    /** The standard studio server, with HF_ENDPOINT as set: its catalogue, then a pull of a gated set; in a JVM of its own. */
    static final class StandardWithHfEndpoint {
        public static void main(String[] a) throws Exception {
            var studio = new Studio(new Catalog(Path.of(a[0]), List.of(Path.of(a[1]))), 1L << 30, null,
                    EnumSet.allOf(Catalog.Kind.class), Path.of(a[2]));
            var server = new StudioServer(studio, 0, null);
            server.start();
            try {
                var client = HttpClient.newHttpClient();
                String at = "http://127.0.0.1:" + server.port();
                System.out.println(client.send(HttpRequest.newBuilder(URI.create(at + "/api/catalogue")).build(),
                        HttpResponse.BodyHandlers.ofString()).body().replace('\n', ' '));
                System.out.println(client.send(HttpRequest.newBuilder(URI.create(at + "/api/models/pull"))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"id\": \"" + a[3] + "\"}")).build(), HttpResponse.BodyHandlers.ofString()).body());
            } finally {
                server.stop();
                studio.close();
            }
        }
    }

    /** An HF_ENDPOINT that can't be used doesn't stop the studio's server from starting, or listing what is on disk. */
    @Test void theStudioStartsWithAnUnusableHfEndpoint() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("models"));
        ModelSet onDisk = org.fornax4j.hub.ModelCatalog.all().getFirst();
        for (Part p : onDisk.parts()) {
            Path f = folder.resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[] {1});
        }
        ModelSet gated = org.fornax4j.hub.ModelCatalog.all().stream().filter(ModelSet::gated).findFirst().orElseThrow();
        // with native access, as the backend is started (applicationDefaultJvmArgs): on macOS, reading free memory calls
        // sysctl through FFM, and without it the JDK's warning on stderr comes first in the output read here
        var pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--enable-native-access=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path"), StandardWithHfEndpoint.class.getName(), dir.resolve("hub").toString(), folder.toString(), dir.resolve("out").toString(), gated.id())
                .redirectErrorStream(true);
        for (String k : List.of("HF_TOKEN", "HUGGING_FACE_HUB_TOKEN", "HF_HUB_OFFLINE")) pb.environment().remove(k);
        pb.environment().put("HF_TOKEN_PATH", dir.resolve("no-login").toString());
        pb.environment().put("HF_ENDPOINT", "someone:" + PASSWORD + "@hub.example");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), out);
        assertFalse(out.contains(PASSWORD), out);
        String catalogue = out.substring(0, out.indexOf('\n'));
        @SuppressWarnings("unchecked") var models = Json.list(Json.object(catalogue), "models").stream().map(m -> (Map<String, Object>) m).toList();
        assertEquals("PRESENT", models.stream().filter(m -> m.get("id").equals(onDisk.id())).findFirst().orElseThrow().get("state"), catalogue);
        assertTrue(models.stream().filter(m -> m.get("gated").equals(true)).allMatch(m -> m.get("termsUrl") == null), catalogue);
        var error = event(out.substring(out.indexOf('\n') + 1), "error");
        assertEquals("HF_ENDPOINT has no host; set it to a URL that starts with https://, such as https://huggingface.co", error.get("message"), error.toString());
    }

    @Test void theStandardPullsLookInTheStudiosModelFolders() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("models"));
        ModelSet set = org.fornax4j.hub.ModelCatalog.all().getFirst();
        for (Part p : set.parts()) {
            Path f = folder.resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[] {1});
        }
        @SuppressWarnings("unchecked") var entry = Pulls.standard(new Catalog(dir.resolve("hub"), List.of(folder))).catalogue().stream()
                .map(m -> (Map<String, Object>) m).filter(m -> m.get("id").equals(set.id())).findFirst().orElseThrow();
        assertEquals("PRESENT", entry.get("state"), entry.toString());
    }

    /**
     * Studio runs no embedding model or reranker on this computer, only on a Fornax4j Server (#671, #745): its local
     * catalogue doesn't offer the catalogue's embedding sets or its reranker, and a plan or pull of one is refused,
     * saying where to get it, before the Hub is asked; every other kind is offered, detection and the voice activity
     * detector among them.
     */
    @Test void theEmbeddingSetsArentOfferedOnThisComputer() throws Exception {
        var standard = Pulls.standard(new Catalog(dir.resolve("hub"), List.of()));
        @SuppressWarnings("unchecked") var ids = standard.catalogue().stream().map(m -> ((Map<String, Object>) m).get("id")).toList();
        for (String id : List.of("all-minilm-l6-v2", "bge-small-en-v1.5", "nomic-embed-text-v1.5", "qwen3-embedding-0.6b", "bge-m3",
                "qwen3-reranker-0.6b"))
            assertFalse(ids.contains(id), id + ": " + ids);
        assertTrue(ids.containsAll(List.of("qwen3-4b", "grounding-dino-tiny", "silero-vad")), ids.toString());
        long serverOnly = org.fornax4j.hub.ModelCatalog.all().stream()
                .filter(m -> m.kind() == org.fornax4j.hub.ModelSet.Kind.EMBEDDING
                        || m.kind() == org.fornax4j.hub.ModelSet.Kind.RERANK).count();
        assertEquals(org.fornax4j.hub.ModelCatalog.all().size() - serverOnly, ids.size(),
                "all but the embedding sets and the reranker");
        for (String id : List.of("bge-m3", "Qwen3-Embedding-0.6B")) {
            var e = assertThrows(IllegalArgumentException.class, () -> standard.id(id));
            assertTrue(e.getMessage().endsWith(" isn't downloaded to this computer: Studio runs embedding models on a Fornax4j "
                    + "Server, so get it there"), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> standard.plan(id, null));
        }
        var reranker = assertThrows(IllegalArgumentException.class, () -> standard.id("Qwen3-Reranker-0.6B"));
        assertEquals("qwen3-reranker-0.6b isn't downloaded to this computer: Studio runs rerankers on a Fornax4j Server, so "
                + "get it there", reranker.getMessage());
        assertThrows(IllegalArgumentException.class, () -> standard.plan("qwen3-reranker-0.6b", null));
        assertTrue(standard.sets().stream().anyMatch(s -> s.id().equals("bge-m3")), "still the server's to offer");
        assertTrue(standard.sets().stream().anyMatch(s -> s.id().equals("qwen3-reranker-0.6b")), "the server's too");
    }

    /** Plans the gated set with the app's token, then with it forgotten; in a JVM of its own, to set hf's login. */
    static final class KeptThenForgotten {
        public static void main(String[] a) throws Exception {
            URI endpoint = URI.create(a[0]);
            Pulls p = new Pulls(SETS, Pulls.hubs(new Catalog(Path.of(a[1]), List.of()), endpoint), endpoint);
            p.token("hf_cannot_read_it");
            try { System.out.println("kept " + p.plan("locked", null)); }
            catch (HubException e) { System.out.println("kept " + e.getMessage()); }
            p.token(null);
            System.out.println("forgotten " + p.plan("locked", null).get("bytesToDownload"));
        }
    }

    @Test void aKeptTokenTheHubRefusesIsForgottenForHfsLogin() throws Exception {
        var pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
                KeptThenForgotten.class.getName(), "http://127.0.0.1:" + hub.getAddress().getPort(), dir.resolve("hub").toString()).redirectErrorStream(true);
        for (String k : List.of("HF_TOKEN", "HUGGING_FACE_HUB_TOKEN", "HF_HUB_OFFLINE")) pb.environment().remove(k);
        pb.environment().put("HF_TOKEN_PATH", Files.writeString(dir.resolve("login"), TOKEN).toString());
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), out);
        assertTrue(out.contains("The token from Fornax4j Studio was sent"), out);
        assertTrue(out.contains("forgotten 50000"), out);
        assertFalse(out.contains(TOKEN) || out.contains("hf_cannot_read_it"), out);
    }
}
