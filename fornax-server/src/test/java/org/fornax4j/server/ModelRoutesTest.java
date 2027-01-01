package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;
import org.fornax4j.LocalRuntime;
import org.fornax4j.MemoryReader;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.http.TestHttpServers;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;
import org.fornax4j.internal.CatalogueFigures;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.fornax4j.Json.get;

/**
 * {@code POST /v1/models/{id}/load}, {@code /unload}, {@code /pin} and {@code DELETE /v1/models/{id}/pin}, over the
 * server's own engines and pool with a provider that loads nothing ({@link Fake}). Four catalogue
 * models are "downloaded" (files of a header), each counted as 300 MB in the 1 GB budget, whose pin cap is half of it:
 * three fit, and one pinned beside another doesn't. The machine is a made-up one ({@link #machine}), a 16 GiB one with
 * 6 GiB free, whose floor is 4 GiB: what the routes do doesn't hang on the memory free where the test runs. Its pins are
 * saved in a data directory in the test's own ({@link #data}), and a restart is a new server on the same one.
 */
class ModelRoutesTest {
    static final String KEY = "the-key";
    static final long MB = 1L << 20;
    static final String CHAT = "qwen3-0.6b", IMAGE = "flux2-klein", SPEECH = "kokoro", TRANSCRIPTION = "whisper-base.en",
            SONG = "ace-step-turbo", VIDEO = "ltx-2.5-distilled";

    @TempDir Path dir;
    private Fake fake;
    private ProviderEngines engines;
    private FornaxServer server;
    private final List<String> logged = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();
    /** The server's data directory, where its pins are saved; null for none. */
    private Path data;
    /** The Hub the server downloads from, a test's own on loopback; null for an offline one. */
    private URI hubEndpoint;
    /** The clock video jobs expire by: moved by a test, never by itself. */
    private final java.util.concurrent.atomic.AtomicReference<java.time.Instant> now =
            new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.parse("2026-12-09T00:00:00Z"));
    /** The most the server's kept clips may take. */
    private long videoStorage = 1L << 30;
    /** Told of each provider made, before its server starts: for a test to set it up. */
    private java.util.function.Consumer<Fake> made = f -> {};

    /** Writes the made-up machine's /proc/meminfo: 16 GiB, of which {@code availableBytes} is free. */
    private void free(long availableBytes) throws Exception {
        Path meminfo = dir.resolve("machine/proc/meminfo");
        Files.createDirectories(meminfo.getParent());
        Files.writeString(meminfo, "MemTotal: " + (16L << 20) + " kB\nMemAvailable: " + (availableBytes >> 10) + " kB\n");
    }

    @BeforeEach void start() throws Exception {
        data = dir.resolve("data");
        free(6L << 30);
        for (String id : List.of(CHAT, IMAGE, SPEECH, TRANSCRIPTION, SONG))
            for (var p : ModelCatalog.require(id).parts()) {
                Path f = dir.resolve("models").resolve(p.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, ProviderEnginesTest.header(1024));
            }
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), false);
    }

    /**
     * The engines and the server over them, with models loaded as {@code loading} says, started with these models, and
     * downloads allowed or not; any server before them closed, with its engines.
     */
    private void start(LocalRuntime.Loading loading, List<String> models, boolean allowDownloads) throws Exception {
        if (server != null) server.close();
        var hubs = org.fornax4j.hub.FreeSpace.of(FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new ModelFolders(List.of(dir.resolve("models")))), DISK_FREE);
        FornaxHub hub = hubEndpoint == null ? hubs.offline(true).build()
                : hubs.offline(false).token(null).endpoint(hubEndpoint).build();
        LocalProvider.Factory factory = (config, shared) -> {
            fake = new Fake(shared);
            fake.extra = f -> 300 * MB;
            made.accept(fake);
            return fake;
        };
        var d = ProviderEnginesTest.settings(hub, models, 0, 1, PullListener.NONE, logged::add, allowDownloads);
        var settings = new LocalRuntime.Settings(d.hub(), d.budgetBytes(), d.pinCapBytes(), d.idleTimeout(), d.contextSize(),
                d.parallel(), d.models(), d.allowDownloads(), loading, d.embeddings(), d.embeddingSha256(),
                ProviderEngines.wording(loading), d.pulls(), d.log());
        engines = new ProviderEngines(settings, FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory),
                MemoryReader.linux(dir.resolve("machine")));
        engines.ffmpeg(() -> "ffmpeg");   // the stand-in engine writes no mp4: an ffmpeg to say there is one
        server = FornaxServer.builder().port(0).engines(engines).loading(loading).apiKey(KEY).dataDir(data).log(logged::add)
                .clock(now::get).videoStorageBytes(videoStorage).build().start();
    }

    /** {@link #start(LocalRuntime.Loading, List, boolean)} with models loaded only when told to, and no models of its own. */
    private void explicit() throws Exception { start(LocalRuntime.Loading.EXPLICIT, List.of(), false); }

    @AfterEach void stop() { server.close(); }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).header("Authorization", "Bearer " + KEY);
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        return http.send(request(path).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path) throws Exception { return send("POST", path); }

    /** A JSON request to a route, as a client sends one. */
    private HttpResponse<String> post(String path, String json) throws Exception {
        return http.send(request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> chat(String model, boolean stream) throws Exception {
        return post("/v1/chat/completions", "{\"model\": \"" + model + "\", \"stream\": " + stream
                + ", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
    }

    private static Object json(HttpResponse<String> r) { return org.fornax4j.Json.parse(r.body()); }

    /** The pool keys loaded now. */
    private Set<String> loaded() {
        return engines.runtime().pool().entries().stream().filter(e -> e.loaded()).map(e -> e.key()).collect(Collectors.toSet());
    }

    /** A request's own load: a chat, an image, speech or a transcription, on the engines the routes run. */
    private void use(String model) {
        switch (model) {
            case CHAT -> engines.chat(CHAT, "{}", false, false, null, new Stopper(), LoadListener.NONE);
            case IMAGE -> engines.images(IMAGE, ProviderEnginesTest.JOB);
            case SPEECH -> engines.speak(SPEECH, "Hi", null, 0);
            default -> engines.transcribe(TRANSCRIPTION, ProviderEnginesTest.AUDIO, "en", null);
        }
    }

    /**
     * A load puts the model in the pool, through its provider, as a request's would (its "loading" line), and answers
     * with the model as /v1/models lists it; a second load of it loads nothing and answers the same.
     */
    @Test void loadLoadsTheModelOnceAndAnswersWithItsListing() throws Exception {
        var r = post("/v1/models/" + CHAT + "/load");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(CHAT, get(json(r), "id"));
        assertEquals("loaded", get(json(r), "state", "status"));
        assertEquals(true, get(json(r), "loaded"));
        assertEquals(false, get(json(r), "pinned"));
        assertTrue(((Number) get(json(r), "resident_bytes")).longValue() >= 300 * MB, r.body());
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
        assertTrue(logged.contains("loading " + CHAT + " for chat"), logged.toString());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("loaded " + CHAT + " in ")), logged.toString());

        var again = post("/v1/models/" + CHAT + "/load");
        assertEquals(200, again.statusCode(), again.body());
        assertEquals(r.body(), again.body(), "idempotent");
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "not loaded again");
    }

    /**
     * An explicit load makes room as a request's load does (#733): a fourth 300 MB model in the 1 GB budget unloads the
     * idle one used longest ago, a pinned one never, and the server's log says which it unloaded for it. The answer is
     * the model's listing, as ever.
     */
    @Test void loadRouteUnloadsIdleModels() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        for (String m : List.of(IMAGE, SPEECH)) assertEquals(200, post("/v1/models/" + m + "/load").statusCode());
        var r = post("/v1/models/" + TRANSCRIPTION + "/load");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("loaded", get(json(r), "state", "status"));
        assertEquals(Set.of("CHAT:" + CHAT, "SPEECH:" + SPEECH, "TRANSCRIPTION:" + TRANSCRIPTION), loaded(),
                "the idle unpinned one used longest ago went, the pinned one stayed");
        assertTrue(logged.contains("unloaded " + IMAGE + " to make room for " + TRANSCRIPTION), logged.toString());

        var pinned = post("/v1/models/" + IMAGE + "/load");
        assertEquals(200, pinned.statusCode(), pinned.body());
        assertEquals(Set.of("CHAT:" + CHAT, "TRANSCRIPTION:" + TRANSCRIPTION, "IMAGE:" + IMAGE), loaded());
        assertTrue(logged.contains("unloaded " + SPEECH + " to make room for " + IMAGE), logged.toString());
    }

    /**
     * A load that would go over the budget, with no idle model left to unload, while leaving the machine less than its
     * free-memory floor (4 GiB on a 16 GiB machine), is a 409 that says what it needs, which models hold the rest and why
     * it can't go over; nothing is loaded or unloaded for it. With more free, it loads over the budget.
     */
    @Test void aLoadThatWouldBreakTheFloorIsA409NamingTheHolders() throws Exception {
        fake.extra = f -> f.id().equals(TRANSCRIPTION) ? 900 * MB : 300 * MB;
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        free((4L << 30) + 100 * MB);   // 0.9 GB more would leave under 4 GiB
        var r = post("/v1/models/" + TRANSCRIPTION + "/load");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.startsWith(TRANSCRIPTION + " needs 0.9 GB"), message);
        assertTrue(message.contains(CHAT + " (pinned, "), message);
        assertTrue(message.contains("under the 4 GB kept for the rest of it"), message);
        assertFalse(r.body().contains("CHAT:"), "named by id, not pool key: " + r.body());
        assertEquals(TRANSCRIPTION, get(json(r), "id"));
        assertEquals(get(listed(TRANSCRIPTION), "size_bytes"), get(json(r), "needed_bytes"),
                "what the listing says loading it takes");
        assertEquals(false, get(json(r), "pinned"));
        assertEquals("false", r.headers().firstValue("x-should-retry").orElseThrow());
        assertEquals(List.of("error", "id", "pinned", "needed_bytes", "available_bytes", "budget_bytes", "holders",
                "limit"), List.copyOf(((Map<?, ?>) json(r)).keySet()), "its fields as before, and limit last (#1222)");
        assertEquals("budget", get(json(r), "limit"), "the budget's refusal, the floor kept");
        assertEquals(Set.of("CHAT:" + CHAT), loaded(), "nothing loaded or unloaded for it");

        free(6L << 30);
        assertEquals(200, post("/v1/models/" + TRANSCRIPTION + "/load").statusCode());
        assertEquals(Set.of("CHAT:" + CHAT, "TRANSCRIPTION:" + TRANSCRIPTION), loaded(), "over the budget, the floor held");
    }

    /**
     * A load that fits in the budget but would leave the machine less than its free-memory floor (4 GiB on a 16 GiB
     * machine) is a 409 that says so, and nothing is loaded; a pin is held to it too, and an estimate says it doesn't
     * fit (#733, "A: every load holds the floor"). With more free, it loads.
     */
    @Test void aLoadThatWouldBreakTheFloorIsA409() throws Exception {
        free((4L << 30) + 100 * MB);   // 0.3 GB more would leave under 4 GiB
        var r = post("/v1/models/" + CHAT + "/load");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.contains("under the 4 GB kept for the rest of it"), message);
        assertEquals("budget", get(json(r), "limit"), "the budget's refusal, the floor kept");
        assertEquals(false, get(json(r), "pinned"));
        assertEquals(409, post("/v1/models/" + CHAT + "/pin").statusCode(), "a pin is held to it too");
        var estimate = estimate(CHAT, "?context_length=2048");
        assertEquals(200, estimate.statusCode(), estimate.body());
        assertEquals(false, get(json(estimate), 0, "fits"), "the estimate agrees: " + estimate.body());
        assertEquals(List.of(), fake.loaded);

        free(6L << 30);
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode());
    }

    /**
     * An unload while a stream runs on the model waits for it: the reply finishes whole, then the model is unloaded,
     * and the next request loads it again.
     */
    @Test void unloadWaitsForTheRunningStreamAndTheNextRequestLoadsItAgain() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode());
        fake.block = true;
        CompletableFuture<HttpResponse<String>> stream = http.sendAsync(request("/v1/chat/completions")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\": \"" + CHAT + "\", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(fake.started.await(10, TimeUnit.SECONDS), "the stream is running");
        CompletableFuture<HttpResponse<String>> unload = http.sendAsync(request("/v1/models/" + CHAT + "/unload")
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        Thread.sleep(300);
        assertFalse(unload.isDone(), "the unload waits for the reply");
        assertEquals(Set.of("CHAT:" + CHAT), loaded());
        fake.block = false;

        var streamed = stream.get(10, TimeUnit.SECONDS);
        assertEquals(200, streamed.statusCode());
        assertTrue(streamed.body().contains("\"content\":\"Hi.\"") && streamed.body().strip().endsWith("data: [DONE]"),
                "the reply finished whole: " + streamed.body());
        var r = unload.get(10, TimeUnit.SECONDS);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("not_loaded", get(json(r), "state", "status"));
        assertEquals(0L, ((Number) get(json(r), "resident_bytes")).longValue());
        assertEquals(false, get(json(r), "pinned"));
        assertEquals(Set.of(), loaded());

        use(CHAT);
        assertEquals(List.of("CHAT:" + CHAT, "CHAT:" + CHAT), fake.loaded, "loaded again for the next request");
    }

    /**
     * A load of a model loaded already answers at once, as a pin of it does: it doesn't wait for the request running on
     * it, whose reply may take minutes.
     */
    @Test void aLoadOfALoadedModelDoesntWaitForItsRunningRequest() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode());
        fake.block = true;
        CompletableFuture<HttpResponse<String>> stream = http.sendAsync(request("/v1/chat/completions")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\": \"" + CHAT + "\", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        try {
            assertTrue(fake.started.await(10, TimeUnit.SECONDS), "the stream is running");
            var load = http.sendAsync(request("/v1/models/" + CHAT + "/load").POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            var r = load.get(10, TimeUnit.SECONDS);
            assertEquals(200, r.statusCode(), r.body());
            assertEquals("loaded", get(json(r), "state", "status"));
            assertFalse(stream.isDone(), "answered while the reply runs");
        } finally { fake.block = false; }
        assertEquals(200, stream.get(10, TimeUnit.SECONDS).statusCode());
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "not loaded again");
    }

    /**
     * A pinned model is never unloaded to make room for a request's load; the idle unpinned ones are, least recently
     * used first.
     */
    @Test void aPinnedModelIsNeverEvictedAndIdleOnesGoOldestFirst() throws Exception {
        var pinned = post("/v1/models/" + CHAT + "/pin");
        assertEquals(200, pinned.statusCode(), pinned.body());
        assertEquals(true, get(json(pinned), "pinned"));
        assertEquals("loaded", get(json(pinned), "state", "status"));
        use(IMAGE);
        use(SPEECH);
        use(TRANSCRIPTION);   // a fourth 300 MB: the oldest unpinned goes
        assertEquals(Set.of("CHAT:" + CHAT, "SPEECH:" + SPEECH, "TRANSCRIPTION:" + TRANSCRIPTION), loaded());
        use(IMAGE);           // again: speech is the oldest unpinned now
        assertEquals(Set.of("CHAT:" + CHAT, "TRANSCRIPTION:" + TRANSCRIPTION, "IMAGE:" + IMAGE), loaded());
        use(SPEECH);
        assertEquals(Set.of("CHAT:" + CHAT, "IMAGE:" + IMAGE, "SPEECH:" + SPEECH), loaded(), "the pinned one stays");
        assertEquals(1, fake.loaded.stream().filter(k -> k.equals("CHAT:" + CHAT)).count(), "never reloaded");
    }

    /**
     * A pin past the pin cap is refused with a 409 that names the pinned models holding it, before the model is loaded;
     * the body says it isn't pinned.
     */
    @Test void aPinOverThePinCapIsA409NamingThePinnedHolders() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        var r = post("/v1/models/" + IMAGE + "/pin");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.startsWith(IMAGE + " can't be pinned"), message);
        assertTrue(message.contains(CHAT + " (pinned, "), message);
        assertTrue(message.contains("pin cap"), message);
        assertEquals(IMAGE, get(json(r), "id"));
        assertEquals(false, get(json(r), "pinned"));
        assertEquals(1L << 29, ((Number) get(json(r), "pin_cap_bytes")).longValue(), "the cap's refusal says the cap");
        assertEquals("pin_cap", get(json(r), "limit"), "and says so by its limit (#1222)");
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "not loaded for a pin refused");
    }

    /**
     * Unpinning leaves the model loaded, and evictable; unloading a pinned model unpins it; each answer says pinned.
     * Pinning a pinned model is fine, and pins a loaded model without loading it again.
     */
    @Test void unpinLeavesItLoadedAndUnloadingAPinnedModelUnpinsIt() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode());
        var pinned = post("/v1/models/" + CHAT + "/pin");
        assertEquals(true, get(json(pinned), "pinned"));
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode(), "pinned already");
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "pinned where it was");

        var unpinned = send("DELETE", "/v1/models/" + CHAT + "/pin");
        assertEquals(200, unpinned.statusCode(), unpinned.body());
        assertEquals(false, get(json(unpinned), "pinned"));
        assertEquals("loaded", get(json(unpinned), "state", "status"), "still loaded");

        assertEquals(true, get(json(post("/v1/models/" + CHAT + "/pin")), "pinned"));
        var unloaded = post("/v1/models/" + CHAT + "/unload");
        assertEquals(200, unloaded.statusCode(), unloaded.body());
        assertEquals(false, get(json(unloaded), "pinned"), "unloading it unpinned it");
        assertEquals("not_loaded", get(json(unloaded), "state", "status"));
        assertFalse(engines.runtime().pool().entries().getFirst().pinned());

        var again = post("/v1/models/" + CHAT + "/unload");
        assertEquals(200, again.statusCode(), "unloading a model that isn't loaded: " + again.body());
    }

    /** With a key set, each route needs it, as every /v1 route does; nothing is loaded for a request without it. */
    @Test void theRoutesNeedTheKey() throws Exception {
        for (var mp : List.of(List.of("POST", "load"), List.of("POST", "unload"), List.of("POST", "pin"), List.of("DELETE", "pin"),
                List.of("POST", "import"))) {
            var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models/" + CHAT + "/" + mp.get(1)))
                    .method(mp.get(0), HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, r.statusCode(), mp + ": " + r.body());
            assertEquals("invalid_api_key", get(json(r), "error", "code"));
        }
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * An import through the real runtime and hub (#1415): bytes that aren't the catalogue's pin for MiniLM are a 400
     * ({@code checksum_mismatch}), nothing is left in the server's cache, and the listing says why, as a failed
     * download's does, until the next. A name the catalogue doesn't pin, by reference, is a 400 before anything is read.
     */
    @Test void anImportOfBytesThatArentTheCataloguesIsRefusedAndLeavesNothing() throws Exception {
        Path app = dir.resolve("app/all-MiniLM-L6-v2.Q8_0.gguf");
        Files.createDirectories(app.getParent());
        Files.write(app, ProviderEnginesTest.header(1024));
        String model = "all-minilm-l6-v2";
        var r = post("/v1/models/" + model + "/import", "{\"path\": " + org.fornax4j.api.internal.Json.write(app.toString()) + "}");
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("checksum_mismatch", get(json(r), "error", "code"));
        assertEquals("path", get(json(r), "error", "param"));
        Path repo = dir.resolve("hf/models--leliuga--all-MiniLM-L6-v2-GGUF");
        if (Files.exists(repo)) {
            try (var w = Files.walk(repo)) { assertEquals(List.of(), w.filter(Files::isRegularFile).toList()); }
        }
        var listed = request("/v1/models/" + model).GET().build();
        var l = http.send(listed, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, l.statusCode(), l.body());
        assertEquals("checksum_mismatch", get(json(l), "state", "error", "code"));

        var unpinned = post("/v1/models/someone%2Fsome-GGUF:Q4_K_M/import", "{\"path\": " + org.fornax4j.api.internal.Json.write(app.toString()) + "}");
        assertEquals(400, unpinned.statusCode(), unpinned.body());
        assertEquals(Engines.NOT_IMPORTABLE, get(json(unpinned), "error", "code"));
        assertTrue(Files.exists(app), "the app's file is left as it is");
    }

    /**
     * A model that isn't on disk is a 404 for every route, never downloaded: a catalogue model not downloaded, and a
     * reference that isn't in the cache. The body says the model, not pinned.
     */
    @Test void aModelNotOnDiskIsA404() throws Exception {
        for (String id : List.of("qwen3-4b", "someone/some-model-GGUF:Q4_K_M", "no-such-model"))
            for (var mp : List.of(List.of("POST", "load"), List.of("POST", "unload"), List.of("POST", "pin"), List.of("DELETE", "pin"))) {
                var r = send(mp.get(0), "/v1/models/" + id + "/" + mp.get(1));
                assertEquals(404, r.statusCode(), id + " " + mp + ": " + r.body());
                assertEquals("model_not_found", get(json(r), "error", "code"));
                assertEquals(id, get(json(r), "id"));
                assertEquals(false, get(json(r), "pinned"));
            }
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * A model the server was started with but hasn't downloaded yet (a request would download it) is a 404 for every
     * route: they never download, and it isn't in memory to unload or unpin.
     */
    @Test void aModelStartedWithButNotDownloadedIsA404ToLoadOrPin() {
        LocalProvider.Factory factory = (config, shared) -> new Fake(shared);
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new ModelFolders(List.of(dir.resolve("models")))).offline(true).build();
        try (var e = new ProviderEngines(ProviderEnginesTest.settings(hub, List.of("qwen3-4b"), 0, 1, PullListener.NONE,
                s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory))) {
            for (var action : List.of(LocalProvider.Action.LOAD, LocalProvider.Action.PIN)) {
                var x = assertThrows(ApiError.class, () -> e.manage("qwen3-4b", action));
                assertEquals(404, x.status);
                assertEquals("model_not_found", x.code);
                assertTrue(x.getMessage().startsWith("no model qwen3-4b on disk here: it isn't downloaded"), x.getMessage());
                assertTrue(x.getMessage().contains("fornax pull qwen3-4b"), x.getMessage());
            }
            for (var action : List.of(LocalProvider.Action.UNLOAD, LocalProvider.Action.UNPIN))
                assertEquals(404, assertThrows(ApiError.class, () -> e.manage("qwen3-4b", action)).status);
            assertFalse(e.runtime().models().downloaded("qwen3-4b", org.fornax4j.api.Capability.CHAT));
            assertTrue(e.runtime().pool().entries().isEmpty(), "nothing loaded");
            var listed = e.models().stream().filter(m -> m.id().equals("qwen3-4b")).findFirst().orElseThrow();
            assertEquals(-1, listed.sizeBytes(), "listed, as started with it, but not on disk: no size to say");
            assertEquals(-1, listed.diskBytes());
        }
    }

    /** The image set that needs a picture to edit, on disk in the test's model folder. */
    private static final String EDIT = "qwen-image-edit";

    private void editSetOnDisk() throws Exception { onDisk(EDIT); }

    /** A catalogue set's files, each a header, in the test's model folder. */
    private void onDisk(String set) throws Exception {
        for (var p : ModelCatalog.require(set).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, ProviderEnginesTest.header(1024));
        }
    }

    /** A 64x48 PNG edited by the model, sent to /v1/images/edits with the key, or without it. */
    private HttpResponse<String> edit(String model, boolean key) throws Exception {
        var r = FornaxServerTest.multipartRequest("http://127.0.0.1:" + server.port() + "/v1/images/edits", List.of(
                FornaxServerTest.FormPart.field("model", model), FornaxServerTest.FormPart.field("prompt", "make it night"),
                FornaxServerTest.FormPart.file("image", FornaxServerTest.picture("png", 64, 48))));
        var b = HttpRequest.newBuilder(r, (name, value) -> true);
        if (key) b.header("Authorization", "Bearer " + KEY);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * An image set that needs a picture to edit, which /v1/images/edits runs, loads and pins as an image model (one
     * pool key, IMAGE), listed with image_edit alone; an edit runs on the model pinned, and /v1/images/generations still
     * refuses it, saying where it runs. The edit route needs the key, as every route does.
     */
    @Test void anEditModelLoadsAndPinsAndEditsThroughTheRoutes() throws Exception {
        editSetOnDisk();
        var load = post("/v1/models/" + EDIT + "/load");
        assertEquals(200, load.statusCode(), load.body());
        assertEquals(List.of("image_edit"), get(json(load), "capabilities"));
        assertEquals("image", get(json(load), "kind"));
        var pin = post("/v1/models/" + EDIT + "/pin");
        assertEquals(200, pin.statusCode(), pin.body());
        assertEquals(true, get(json(pin), "pinned"));
        assertEquals(List.of("image_edit"), get(listed(EDIT), "capabilities"));

        assertEquals(401, edit(EDIT, false).statusCode(), "no key");
        var r = edit(EDIT, true);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("64x64", get(json(r), "size"), "the image's, each side at least 64");
        assertEquals(List.of(EDIT + "|1|64x48"), fake.edited);
        assertEquals(List.of("IMAGE:" + EDIT), fake.loaded, "the pinned model, loaded once");

        var drawn = post("/v1/images/generations", "{\"model\": \"" + EDIT + "\", \"prompt\": \"a kiln\", \"size\": \"64x64\"}");
        assertEquals(400, drawn.statusCode(), drawn.body());
        assertEquals("model", get(json(drawn), "error", "param"));
        String said = (String) get(json(drawn), "error", "message");
        assertTrue(said.startsWith(EDIT + " edits an image, which /v1/images/generations doesn't take"), said);
        assertTrue(said.contains("POST /v1/images/edits"), said);
    }

    /**
     * flux2-klein draws and edits on one load: an edit and a generation share its pool key. A set that edits nothing is
     * a 400 on model, before it loads.
     */
    @Test void aSetThatDrawsAndEditsLoadsOnceForBoth() throws Exception {
        assertEquals(List.of("image", "image_edit"), get(listed(IMAGE), "capabilities"));
        assertEquals(200, edit(IMAGE, true).statusCode());
        use(IMAGE);
        assertEquals(List.of("IMAGE:" + IMAGE), fake.loaded);
        onDisk("z-image-turbo");
        var none = edit("z-image-turbo", true);
        assertEquals(400, none.statusCode(), none.body());
        assertEquals("model", get(json(none), "error", "param"));
        assertTrue(((String) get(json(none), "error", "message")).contains("edits no image"), none.body());
        assertEquals(List.of("IMAGE:" + IMAGE), fake.loaded, "refused before it loads");
    }

    /** /v1/models gives each model's resident bytes (0 unless loading or loaded) and whether it is pinned. */
    @Test void theListingSaysEachModelsResidentBytesAndPin() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        assertEquals(200, post("/v1/models/" + IMAGE + "/load").statusCode());
        var r = send("GET", "/v1/models");
        assertEquals(200, r.statusCode(), r.body());
        Map<String, Map<?, ?>> byId = new java.util.HashMap<>();
        for (Object m : (List<?>) get(json(r), "data")) byId.put((String) ((Map<?, ?>) m).get("id"), (Map<?, ?>) m);
        long size = engines.runtime().pool().entries().stream().filter(e -> e.key().equals("CHAT:" + CHAT)).findFirst()
                .orElseThrow().sizeBytes();
        assertEquals(size, ((Number) byId.get(CHAT).get("resident_bytes")).longValue());
        assertEquals(true, byId.get(CHAT).get("pinned"));
        assertTrue(((Number) byId.get(IMAGE).get("resident_bytes")).longValue() >= 300 * MB);
        assertEquals(false, byId.get(IMAGE).get("pinned"));
        assertEquals(0L, ((Number) byId.get(SPEECH).get("resident_bytes")).longValue());
        assertEquals(false, byId.get(SPEECH).get("pinned"));
        assertEquals("not_loaded", get(byId.get(SPEECH), "state", "status"));
    }

    /**
     * /v1/models gives what loading each model on disk takes of the budget (size_bytes) and its files' bytes
     * (disk_bytes), loaded or not: a loaded model's size is what it holds, and a model not loaded's is what its load then
     * holds, and what a load that doesn't fit says it needs ({@link #aLoadThatWouldBreakTheFloorIsA409NamingTheHolders}).
     * (A model not on disk has neither:
     * {@link #aModelStartedWithButNotDownloadedIsA404ToLoadOrPin}.)
     */
    @Test void theListingSaysWhatLoadingEachModelTakes() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode());
        Map<String, Map<?, ?>> byId = new java.util.HashMap<>();
        for (Object m : (List<?>) get(json(send("GET", "/v1/models")), "data")) byId.put((String) ((Map<?, ?>) m).get("id"), (Map<?, ?>) m);
        assertEquals(poolSize("CHAT:" + CHAT), ((Number) byId.get(CHAT).get("size_bytes")).longValue(), "loaded: what it holds");
        for (String id : List.of(IMAGE, SPEECH, TRANSCRIPTION)) {
            long disk = 0;
            for (var p : ModelCatalog.require(id).parts()) disk += Files.size(dir.resolve("models").resolve(p.primary().file()));
            assertEquals(disk, ((Number) byId.get(id).get("disk_bytes")).longValue(), id);
            assertEquals(disk + 300 * MB, ((Number) byId.get(id).get("size_bytes")).longValue(), id);
        }
        long image = ((Number) byId.get(IMAGE).get("size_bytes")).longValue();
        assertEquals(200, post("/v1/models/" + IMAGE + "/load").statusCode());
        assertEquals(image, poolSize("IMAGE:" + IMAGE), "what its load then held");
        assertEquals(200, post("/v1/models/" + SPEECH + "/load").statusCode());
        assertEquals(200, post("/v1/models/" + TRANSCRIPTION + "/load").statusCode(), "the idle chat model unloaded for it");
        assertEquals(((Number) byId.get(TRANSCRIPTION).get("size_bytes")).longValue(), poolSize("TRANSCRIPTION:" + TRANSCRIPTION),
                "what its load then held");
    }

    /**
     * While a model loads, its listing says the memory it holds of the budget already, as the pool counts its
     * reservation and a 409 names it holding it: not 0, so a host sees what is taking the memory.
     */
    @Test void aLoadingModelsResidentBytesAreWhatItHoldsOfTheBudget() throws Exception {
        var gate = new java.util.concurrent.CountDownLatch(1);
        fake.loadGate = gate;
        CompletableFuture<HttpResponse<String>> load = http.sendAsync(request("/v1/models/" + CHAT + "/load")
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        try {
            assertTrue(fake.loadStarted.await(10, TimeUnit.SECONDS), "the load is under way");
            fake.loadGate = null;   // the other loads go straight through
            var r = send("GET", "/v1/models/" + CHAT);
            assertEquals(200, r.statusCode(), r.body());
            assertEquals("loading", get(json(r), "state", "status"));
            assertTrue(((Number) get(json(r), "resident_bytes")).longValue() >= 300 * MB, r.body());
            // a loading model is in use, and a pinned one stays: neither is unloaded to make room
            assertEquals(200, post("/v1/models/" + IMAGE + "/pin").statusCode());
            fake.extra = f -> f.id().equals(TRANSCRIPTION) ? 600 * MB : 300 * MB;
            free((4L << 30) + 100 * MB);   // going over the budget would break the machine's floor
            var r409 = post("/v1/models/" + TRANSCRIPTION + "/load");
            assertEquals(409, r409.statusCode(), r409.body());
            assertTrue(((String) get(json(r409), "error", "message")).contains(CHAT + " (in use, 0.3 GB)"), r409.body());
        } finally { gate.countDown(); }
        assertEquals(200, load.get(10, TimeUnit.SECONDS).statusCode());
    }
    // ---- --load explicit ----

    /** The pool size of a model the pool has held: what a 409 for it says loading it takes. */
    private long poolSize(String key) {
        return engines.runtime().pool().entries().stream().filter(e -> e.key().equals(key)).findFirst().orElseThrow().sizeBytes();
    }

    /** A reranker GGUF in the test's directory: a header whose pooling type is rank. */
    private Path reranker() throws Exception {
        return Files.write(dir.resolve("scorer.gguf"),
                org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L));
    }

    private HttpResponse<String> rerank(Path model) throws Exception {
        return post("/v1/rerank", "{\"model\": " + org.fornax4j.Json.quote(model.toString())
                + ", \"query\": \"a kiln\", \"documents\": [\"a furnace\", \"a tax return\"]}");
    }

    /**
     * /v1/rerank goes through the one seam every route's request does: found, admitted and leased from the pool as a
     * reranker (its own pool key), loaded on request, listed as a reranker (and not chat) once loaded, and loaded,
     * pinned and unloaded by the model routes; the key is checked first.
     */
    @Test void aRerankLoadsItsRerankerAsEveryRequestDoes() throws Exception {
        Path reranker = reranker();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        var r = rerank(reranker);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of(1L, 0L), ((List<?>) get(json(r), "results")).stream().map(x -> get(x, "index")).toList());
        // the provider's count, through the route: "a kiln" with "a furnace" and with "a tax return", 5 each besides
        assertEquals(Map.of("prompt_tokens", 43L, "total_tokens", 43L), get(json(r), "usage"));
        assertEquals(List.of("RERANK:" + reranker), fake.loaded);
        assertTrue(logged.contains("loading " + reranker + " for reranking"), logged.toString());
        Object listed = ((List<?>) get(json(send("GET", "/v1/models")), "data")).stream()
                .filter(m -> reranker.toString().equals(get(m, "id"))).findFirst().orElseThrow();
        assertEquals(List.of("rerank"), get(listed, "capabilities"));
        assertEquals("rerank", get(listed, "kind"));
        assertEquals(true, get(listed, "loaded"));

        assertEquals(200, post("/v1/models/" + reranker + "/pin").statusCode());
        assertEquals(true, engines.pinned(reranker.toString()));
        assertEquals(200, post("/v1/models/" + reranker + "/unload").statusCode());
        assertEquals(Set.of(), loaded());

        var noKey = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/rerank"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, noKey.statusCode(), noKey.body());
    }

    /** The chat and embeddings routes refuse a reranker, and /v1/rerank a chat or embedding model: a 400 on model. */
    @Test void aRerankerIsRefusedByTheOtherRoutesAndTheirModelsByRerank() throws Exception {
        Path reranker = reranker();
        Path embedding = Files.write(dir.resolve("embed.gguf"),
                org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L));
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        String r = org.fornax4j.Json.quote(reranker.toString());
        for (var q : List.of(
                List.of("/v1/chat/completions", "{\"model\": " + r + ", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"),
                List.of("/v1/chat/completions", "{\"model\": " + r + ", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"),
                List.of("/v1/embeddings", "{\"model\": " + r + ", \"input\": \"Hi\"}"),
                List.of("/v1/rerank", "{\"model\": \"" + CHAT + "\", \"query\": \"Hi\", \"documents\": [\"Hello\"]}"),
                List.of("/v1/rerank", "{\"model\": " + org.fornax4j.Json.quote(embedding.toString())
                        + ", \"query\": \"Hi\", \"documents\": [\"Hello\"]}"))) {
            var res = post(q.get(0), q.get(1));
            assertEquals(400, res.statusCode(), q + ": " + res.body());
            assertEquals("model", get(json(res), "error", "param"), q.get(1));
        }
        var unknown = rerank(dir.resolve("no-such.gguf"));
        assertEquals(404, unknown.statusCode(), unknown.body());
        assertEquals(List.of(), fake.loaded, "nothing loaded");
    }

    /**
     * A GGUF that is an encoder for another model to use (a text encoder that image and video models use, a clip
     * encoder) is a 400 on model by path, saying what it is, for chat, embeddings, a rerank, a load, a pin and an
     * estimate alike: it has no use of its own, where its header, with no pooling type, would have had it loaded for chat
     * (#590). Nothing is loaded.
     */
    @Test void anEncoderGgufIsRefusedByPathSayingWhatItIs() throws Exception {
        Path umt5 = Files.write(dir.resolve("umt5-xxl-encoder-Q8_0.gguf"), org.fornax4j.hub.GgufHeaderTest.gguf(
                "general.architecture", "t5encoder", "tokenizer.ggml.model", "t5"));
        Path clip = Files.write(dir.resolve("clip-l-Q8_0.gguf"),
                org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "clip"));
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        for (Path p : List.of(umt5, clip)) {
            String m = org.fornax4j.Json.quote(p.toString());
            String said = p + " is " + (p == umt5 ? "a text encoder that image and video models use (t5encoder)"
                    : "an encoder that other models use (clip: a vision or audio model's projector, or an image model's text encoder)")
                    + ", not a model to run on its own";
            for (var res : List.of(
                    post("/v1/chat/completions", "{\"model\": " + m + ", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"),
                    post("/v1/embeddings", "{\"model\": " + m + ", \"input\": \"Hi\"}"),
                    rerank(p), post("/v1/models/" + p + "/load"), post("/v1/models/" + p + "/pin"),
                    estimate(p.toString(), "?context_length=4096"))) {
                assertEquals(400, res.statusCode(), res.body());
                assertEquals("model", get(json(res), "error", "param"), res.body());
                assertEquals(said, get(json(res), "error", "message"), res.body());
            }
        }
        assertEquals(List.of(), fake.loaded, "nothing loaded");
    }

    /**
     * A rerank whose reranker is past the budget, and won't fit beside the machine's floor either (3 GB of the 6 GiB
     * free would leave under 4 GiB), is the 409 every request's load gives.
     */
    @Test void aRerankerThatDoesntFitIsA409() throws Exception {
        Path reranker = reranker();
        made = f -> f.extra = found -> found.use() == org.fornax4j.api.Capability.RERANK ? 3L << 30 : 300 * MB;
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        var r = rerank(reranker);
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals("model", get(json(r), "error", "param"));
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * A reranker's pin is saved, and a new server pins it again at start, before anything else has read its header:
     * loaded for reranking (its own pool key), not chat, and the request that follows uses it.
     */
    @Test void aRerankersPinSurvivesARestart() throws Exception {
        Path reranker = reranker();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        assertEquals(200, post("/v1/models/" + reranker + "/pin").statusCode());
        assertEquals(List.of(reranker.toString()), saved());

        logged.clear();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        assertEquals(List.of("RERANK:" + reranker), fake.loaded, "pinned again at start, for reranking");
        assertEquals(true, get(listed(reranker.toString()), "pinned"));
        assertEquals("rerank", get(listed(reranker.toString()), "kind"));
        assertEquals(200, rerank(reranker).statusCode());
        assertEquals(List.of("RERANK:" + reranker), fake.loaded, "the request used the pinned one");
    }

    /** A stems.cpp GGUF in the test's directory: a header as HTDemucs' has it. */
    private Path htdemucs() throws Exception {
        return Files.write(dir.resolve("htdemucs.gguf"), org.fornax4j.hub.GgufHeaderTest.gguf(
                "general.architecture", "htdemucs", "stems.model", "htdemucs", "stems.samplerate", 44100));
    }

    /** A song to split, a tenth of a second of stereo at 44.1 kHz, sent to /v1/audio/stems with the key. */
    private HttpResponse<String> stems(String model) throws Exception {
        var r = FornaxServerTest.multipartRequest("http://127.0.0.1:" + server.port() + "/v1/audio/stems", Map.of("model", model),
                FornaxServerTest.song(44100, 4410));
        return http.send(HttpRequest.newBuilder(r, (name, value) -> true).header("Authorization", "Bearer " + KEY).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** A tenth of a second of audio at 16 kHz, sent to /v1/audio/transcriptions with the key. */
    private HttpResponse<String> transcribe(String model) throws Exception {
        var r = FornaxServerTest.multipartRequest("http://127.0.0.1:" + server.port() + "/v1/audio/transcriptions",
                Map.of("model", model), FornaxServerTest.song(16000, 1600));
        return http.send(HttpRequest.newBuilder(r, (name, value) -> true).header("Authorization", "Bearer " + KEY).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * /v1/audio/stems goes through the one seam every route's request does: found, admitted and leased from the pool as
     * a stems model (its own pool key), loaded on request, listed as one once loaded, and loaded, pinned and unloaded by
     * the model routes; the key is checked first.
     */
    @Test void aStemsRequestLoadsItsModelAsEveryRequestDoes() throws Exception {
        Path demucs = htdemucs();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        var r = stems(demucs.toString());
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of("a", "b"), List.copyOf(((Map<?, ?>) get(json(r), "stems")).keySet()), "the provider's stems");
        assertEquals(List.of("STEMS:" + demucs), fake.loaded);
        assertTrue(logged.contains("loading " + demucs + " for stem separation"), logged.toString());
        Object listed = listed(demucs.toString());
        assertEquals(List.of("stems"), get(listed, "capabilities"));
        assertEquals("stems", get(listed, "kind"));
        assertEquals(true, get(listed, "loaded"));

        assertEquals(200, post("/v1/models/" + demucs + "/pin").statusCode());
        assertEquals(true, engines.pinned(demucs.toString()));
        assertEquals(200, post("/v1/models/" + demucs + "/unload").statusCode());
        assertEquals(Set.of(), loaded());

        var noKey = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/stems"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, noKey.statusCode(), noKey.body());
        var badKey = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/stems"))
                .header("Authorization", "Bearer not-the-key").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, badKey.statusCode(), badKey.body());
    }

    /**
     * Every other route refuses a stems model, and /v1/audio/stems a chat model, a reranker or a transcription model: a
     * 400 on model, before anything loads; a path with no file a 404.
     */
    @Test void aStemsModelIsRefusedByTheOtherRoutesAndTheirModelsByStems() throws Exception {
        Path demucs = htdemucs();
        Path reranker = reranker();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        String d = org.fornax4j.Json.quote(demucs.toString());
        for (var q : List.of(
                List.of("/v1/chat/completions", "{\"model\": " + d + ", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"),
                List.of("/v1/chat/completions", "{\"model\": " + d + ", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"),
                List.of("/v1/embeddings", "{\"model\": " + d + ", \"input\": \"Hi\"}"),
                List.of("/v1/rerank", "{\"model\": " + d + ", \"query\": \"Hi\", \"documents\": [\"Hello\"]}"),
                List.of("/v1/images/generations", "{\"model\": " + d + ", \"prompt\": \"a kiln\", \"size\": \"64x64\"}"),
                List.of("/v1/audio/speech", "{\"model\": " + d + ", \"input\": \"Hi\"}"))) {
            var res = post(q.get(0), q.get(1));
            assertEquals(400, res.statusCode(), q + ": " + res.body());
            assertEquals("model", get(json(res), "error", "param"), q.get(1));
        }
        var transcription = transcribe(demucs.toString());
        assertEquals(400, transcription.statusCode(), transcription.body());
        assertEquals("model", get(json(transcription), "error", "param"));
        for (String other : List.of(CHAT, reranker.toString(), TRANSCRIPTION, IMAGE)) {
            var res = stems(other);
            assertEquals(400, res.statusCode(), other + ": " + res.body());
            assertEquals("model", get(json(res), "error", "param"), other);
        }
        var unknown = stems(dir.resolve("no-such.gguf").toString());
        assertEquals(404, unknown.statusCode(), unknown.body());
        assertEquals(List.of(), fake.loaded, "nothing loaded");
    }

    /** A second of a song in a style, sent to /v1/audio/songs with the key. */
    private HttpResponse<String> song(String model) throws Exception {
        return post("/v1/audio/songs", "{\"model\": " + org.fornax4j.Json.quote(model) + ", \"prompt\": \"folk\", "
                + "\"duration\": 1, \"seed\": 7}");
    }

    /**
     * /v1/audio/songs goes through the one seam every route's request does: found, admitted and leased from the pool as
     * a song model (its own pool key), loaded on request, listed as one once loaded, and loaded, pinned and unloaded by
     * the model routes; the key is checked first.
     */
    @Test void aSongRequestLoadsItsModelAsEveryRequestDoes() throws Exception {
        var r = song(SONG);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(7L, get(json(r), "seed"));
        assertEquals(0.07f, Audio.readWav(java.util.Base64.getDecoder().decode((String) get(json(r), "audio"))).left()[0], 1e-3f,
                "the provider's song");
        assertEquals(List.of("SONG:" + SONG), fake.loaded);
        assertTrue(logged.contains("loading " + SONG + " for song generation"), logged.toString());
        Object listed = listed(SONG);
        assertEquals(List.of("song"), get(listed, "capabilities"));
        assertEquals("song", get(listed, "kind"));
        assertEquals(true, get(listed, "loaded"));

        assertEquals(200, post("/v1/models/" + SONG + "/pin").statusCode());
        assertEquals(true, engines.pinned(SONG));
        assertEquals(200, post("/v1/models/" + SONG + "/unload").statusCode());
        assertEquals(Set.of(), loaded());

        var noKey = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/songs"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, noKey.statusCode(), noKey.body());
    }

    /**
     * A stems request whose model is past the budget, and won't fit beside the machine's floor either (3 GB of the 6 GiB
     * free would leave under 4 GiB), is the 409 every request's load gives.
     */
    @Test void aStemsModelThatDoesntFitIsA409() throws Exception {
        Path demucs = htdemucs();
        made = f -> f.extra = found -> found.use() == org.fornax4j.api.Capability.STEMS ? 3L << 30 : 300 * MB;
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        var r = stems(demucs.toString());
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals("model", get(json(r), "error", "param"));
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * A stems model's pin is saved, and a new server pins it again at start, before anything else has read its header:
     * loaded for stem separation (its own pool key), not chat, and the request that follows uses it.
     */
    @Test void aStemsModelsPinSurvivesARestart() throws Exception {
        Path demucs = htdemucs();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        assertEquals(200, post("/v1/models/" + demucs + "/pin").statusCode());
        assertEquals(List.of(demucs.toString()), saved());

        logged.clear();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        assertEquals(List.of("STEMS:" + demucs), fake.loaded, "pinned again at start, for stem separation");
        assertEquals(true, get(listed(demucs.toString()), "pinned"));
        assertEquals("stems", get(listed(demucs.toString()), "kind"));
        assertEquals(200, stems(demucs.toString()).statusCode());
        assertEquals(List.of("STEMS:" + demucs), fake.loaded, "the request used the pinned one");
    }

    /**
     * By default a request loads the model it names, and /health says models load on request; it says too that a load
     * or pin takes a context size, which a server from before sizes doesn't say (fornax-api asks it first), and that
     * a CPU-light model loads on the CPU where there's no GPU, which a server before 0.4.13 refused (#1465).
     */
    @Test void onRequestARequestLoadsItsModel() throws Exception {
        assertEquals("on-request", get(json(send("GET", "/health")), "load"));
        assertEquals(true, get(json(send("GET", "/health")), "context_sizes"));
        assertEquals(true, get(json(send("GET", "/health")), "cpu_light"));
        var r = chat(CHAT, false);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
    }

    /**
     * With models loaded only when told to, a request for a model on disk but not loaded is a 409 that says it isn't
     * loaded and what loading it takes, and nothing is loaded for it, streaming or not; /health says so.
     */
    @Test void explicitRefusesARequestForAModelNotLoadedWithItsSize() throws Exception {
        explicit();
        assertEquals("explicit", get(json(send("GET", "/health")), "load"));
        for (boolean stream : List.of(false, true)) {
            var r = chat(CHAT, stream);
            assertEquals(409, r.statusCode(), r.body());
            assertEquals("model_not_loaded", get(json(r), "error", "code"));
            assertEquals("model", get(json(r), "error", "param"));
            assertEquals("invalid_request_error", get(json(r), "error", "type"));
            String message = (String) get(json(r), "error", "message");
            assertTrue(message.startsWith(CHAT + " is not loaded; load it first (it needs 0.3 GB)"), message);
            assertTrue(message.contains("POST /v1/models/{id}/load"), message);
            assertFalse(r.body().contains("CHAT:"), "named by id, not pool key: " + r.body());
            assertEquals(CHAT, get(json(r), "id"));
            assertEquals(false, get(json(r), "pinned"));
            long size = ((Number) get(json(r), "size_bytes")).longValue();
            assertTrue(size >= 300 * MB && size < 301 * MB, "its files and the 300 MB it takes besides: " + size);
            var listed = send("GET", "/v1/models/" + CHAT);   // what a client checks before it asks
            assertEquals(size, ((Number) get(json(listed), "size_bytes")).longValue(), "the listing said the same");
            assertEquals(size - 300 * MB, ((Number) get(json(listed), "disk_bytes")).longValue());
            assertEquals("false", r.headers().firstValue("x-should-retry").orElseThrow());
        }
        assertEquals(List.of(), fake.loaded, "nothing loaded");
        assertEquals(Set.of(), loaded());

        var load = post("/v1/models/" + CHAT + "/load");   // what the 409 said it takes is what it took
        assertEquals(200, load.statusCode(), load.body());
        assertEquals(poolSize("CHAT:" + CHAT), ((Number) get(json(load), "resident_bytes")).longValue());
    }

    /** A request for a model, and the pool key the model is loaded under for it: its kind and id. */
    private record Request(String model, String key, java.util.concurrent.Callable<HttpResponse<String>> send) {}

    /**
     * A server that loads models only when told to, with a model of every kind on disk and served, none loaded (an
     * embedding model, a reranker and a stems model by path, started with them and unloaded again), and a request of
     * each kind for its model, by the model's id: chat, embeddings, rerank, images, image edits, speech, transcription,
     * songs and stems, each over HTTP as a client sends it.
     */
    private List<Request> explicitWithARequestOfEachKind() throws Exception {
        Path embedding = Files.write(dir.resolve("embed.gguf"),
                org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L));
        Path reranker = reranker(), demucs = htdemucs();
        editSetOnDisk();
        var paths = List.of(embedding.toString(), reranker.toString(), demucs.toString());
        start(LocalRuntime.Loading.EXPLICIT, paths, false);   // started with them, so served
        for (String p : paths) assertEquals(200, post("/v1/models/" + p + "/unload").statusCode(), "loaded at start: unloaded here");
        fake.loaded.clear();
        String embedder = embedding.toString(), rank = reranker.toString(), stems = demucs.toString();
        return List.of(
                new Request(CHAT, "CHAT:" + CHAT, () -> chat(CHAT, false)),
                new Request(embedder, "EMBEDDING:" + embedder, () -> post("/v1/embeddings", "{\"model\": "
                        + org.fornax4j.Json.quote(embedder) + ", \"input\": \"Hi\"}")),
                new Request(rank, "RERANK:" + rank, () -> rerank(reranker)),
                new Request(IMAGE, "IMAGE:" + IMAGE, () -> post("/v1/images/generations",
                        "{\"model\": \"" + IMAGE + "\", \"prompt\": \"a kiln\", \"size\": \"64x64\"}")),
                new Request(EDIT, "IMAGE:" + EDIT, () -> edit(EDIT, true)),
                new Request(SPEECH, "SPEECH:" + SPEECH, () -> post("/v1/audio/speech", "{\"model\": \"" + SPEECH + "\", \"input\": \"Hi\"}")),
                new Request(TRANSCRIPTION, "TRANSCRIPTION:" + TRANSCRIPTION, () -> transcribe(TRANSCRIPTION)),
                new Request(SONG, "SONG:" + SONG, () -> song(SONG)),
                new Request(stems, "STEMS:" + stems, () -> stems(stems)));
    }

    /**
     * The request for the model was refused as one not loaded: a 409 {@code model_not_loaded} on {@code model}, naming
     * the model, not pinned, with what loading it takes, as the listing says it.
     */
    private void assertNotLoaded(String model, HttpResponse<String> r) throws Exception {
        assertEquals(409, r.statusCode(), model + ": " + r.body());
        assertEquals("model_not_loaded", get(json(r), "error", "code"), model);
        assertEquals("model", get(json(r), "error", "param"), model);
        assertEquals(model, get(json(r), "id"));
        assertEquals(false, get(json(r), "pinned"), model);
        long size = ((Number) get(json(r), "size_bytes")).longValue();
        assertTrue(size > 0, r.body());
        assertEquals(size, ((Number) get(listed(model), "size_bytes")).longValue(), model + ": the listing said the same");
    }

    /**
     * Every request that would load a model is refused alike, over HTTP: chat, embeddings, rerank, images, image edits,
     * speech, transcription, songs and stems ({@link #explicitWithARequestOfEachKind}); nothing is loaded for any.
     */
    @Test void explicitRefusesEveryKindOfRequestForAModelNotLoaded() throws Exception {
        for (var q : explicitWithARequestOfEachKind()) assertNotLoaded(q.model(), q.send().call());
        assertEquals(List.of(), fake.loaded, "nothing loaded");
        assertEquals(Set.of(), loaded());
    }

    /**
     * With models loaded only when told to, a model of each kind loaded with /load serves its request, on the model
     * /load loaded; once it is unloaded, a request for it is refused again, as before, and loads nothing.
     */
    @Test void explicitServesEachKindOnceLoadedAndRefusesItOnceUnloaded() throws Exception {
        var each = explicitWithARequestOfEachKind();
        for (var q : each) {
            String model = q.model();
            assertEquals(200, post("/v1/models/" + model + "/load").statusCode(), model);
            int loads = fake.loaded.size();
            assertEquals(q.key(), fake.loaded.getLast(), model + ": loaded by /load for its kind");
            var served = q.send().call();
            assertEquals(200, served.statusCode(), model + ": " + served.body());
            assertEquals(Set.of(q.key()), loaded(), model + ": served by the model /load loaded");
            assertEquals(200, post("/v1/models/" + model + "/unload").statusCode(), model);
            assertNotLoaded(model, q.send().call());
            assertEquals(loads, fake.loaded.size(), model + ": served by /load's model, and nothing loaded since");
        }
        assertEquals(each.size(), fake.loaded.size(), "each loaded once, by /load: " + fake.loaded);
        assertEquals(Set.of(), loaded());
    }

    /**
     * With models loaded only when told to, a model loaded with /load and one pinned with /pin serve requests as ever;
     * once one is unloaded, a request for it is refused again.
     */
    @Test void explicitServesAModelLoadedOrPinnedAndRefusesItOnceUnloaded() throws Exception {
        explicit();
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode());
        assertEquals(200, post("/v1/models/" + IMAGE + "/pin").statusCode());
        for (int i = 0; i < 2; i++) {
            var r = chat(CHAT, i == 1);
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.body().contains("Hi."), r.body());
            use(IMAGE);
        }
        assertEquals(List.of("CHAT:" + CHAT, "IMAGE:" + IMAGE), fake.loaded, "loaded once each, by the routes");

        assertEquals(200, post("/v1/models/" + CHAT + "/unload").statusCode());
        var r = chat(CHAT, false);
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("model_not_loaded", get(json(r), "error", "code"));
        assertEquals(200, post("/v1/models/" + IMAGE + "/unload").statusCode(), "a pinned one too");
        assertThrows(org.fornax4j.NotLoadedException.class, () -> use(IMAGE));
        assertEquals(List.of("CHAT:" + CHAT, "IMAGE:" + IMAGE), fake.loaded, "nothing loaded again");
    }

    /**
     * A request for a model that /load is loading waits for that load, and is then served on it; one waiting on a load
     * that fails is refused, and loads nothing itself.
     */
    @Test void explicitARequestForAModelBeingLoadedWaitsForTheLoad() throws Exception {
        explicit();
        for (boolean fails : List.of(false, true)) {
            String model = fails ? IMAGE : CHAT;
            var gate = new java.util.concurrent.CountDownLatch(1);
            fake.loadStarted = new java.util.concurrent.CountDownLatch(1);
            fake.loadGate = gate;
            if (fails) fake.loadFailure = new IllegalStateException("the engine failed to load it");
            CompletableFuture<HttpResponse<String>> load = http.sendAsync(request("/v1/models/" + model + "/load")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            CompletableFuture<Void> asked;
            try {
                assertTrue(fake.loadStarted.await(10, TimeUnit.SECONDS), "the load is under way");
                asked = CompletableFuture.runAsync(() -> {
                    if (fails) assertThrows(org.fornax4j.NotLoadedException.class, () -> use(IMAGE));
                    else {
                        try { assertEquals(200, chat(CHAT, false).statusCode()); }
                        catch (Exception x) { throw new AssertionError(x); }
                    }
                });
                Thread.sleep(300);
                assertFalse(asked.isDone(), "the request waits for the load");
            } finally {
                fake.loadGate = null;
                gate.countDown();
            }
            asked.get(10, TimeUnit.SECONDS);
            assertEquals(fails ? 500 : 200, load.get(10, TimeUnit.SECONDS).statusCode());
            fake.loadFailure = null;
        }
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "the load's own, and nothing for the failed one");
        assertEquals(Set.of("CHAT:" + CHAT), loaded());
    }

    /** With models loaded only when told to, the models the server starts with load at start and serve requests. */
    @Test void explicitLoadsTheModelsItStartsWith() throws Exception {
        start(LocalRuntime.Loading.EXPLICIT, List.of(CHAT), false);
        engines.warm();   // what start() runs for a server that makes its own engines
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
        for (boolean stream : List.of(false, true)) {
            var r = chat(CHAT, stream);
            assertEquals(200, r.statusCode(), r.body());
        }
        assertThrows(org.fornax4j.NotLoadedException.class, () -> use(IMAGE), "the others aren't loaded");
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "loaded once, at start");
    }

    /**
     * With models loaded only when told to and no downloads, a 404 for a model this server won't serve says what does
     * work: a catalogue model is pulled, then loaded or pinned; another is named at start or with --allow-downloads.
     * Neither says a request downloads it, as none does here; with models loaded on request, it says so as ever.
     */
    @Test void explicitSaysToPullAndLoadAModelNotServed() throws Exception {
        explicit();
        var catalogue = chat("qwen3-4b", false);
        assertEquals(404, catalogue.statusCode(), catalogue.body());
        String message = (String) get(json(catalogue), "error", "message");
        assertTrue(message.contains("Download it first (fornax pull qwen3-4b), then load or pin it: POST "
                + "/v1/models/{id}/load or /pin"), message);
        assertFalse(message.contains("on first use"), message);
        var reference = chat("someone/some-model-GGUF:Q4_K_M", false);
        assertEquals(404, reference.statusCode(), reference.body());
        message = (String) get(json(reference), "error", "message");
        assertTrue(message.contains("Download it first (fornax pull someone/some-model-GGUF:Q4_K_M), then load or pin it: "
                + "POST /v1/models/{id}/load or /pin"), message);
        assertFalse(message.contains("on first use"), message);
        assertEquals(List.of(), fake.loaded);

        start(LocalRuntime.Loading.ON_REQUEST, List.of(), false);
        message = (String) get(json(chat("qwen3-4b", false)), "error", "message");
        assertTrue(message.contains("--allow-downloads to let requests name any model (downloaded on first use)"), message);
    }

    /**
     * With models loaded only when told to, no request downloads, on any route, even with downloads allowed and a Hub that
     * has the model: one not on disk is a 404 that says to download it, and nothing is downloaded or loaded. Each route
     * names a model of its kind that isn't on disk: chat a catalogue model and a reference, rerank and stems references
     * the Hub here would serve, and the others catalogue models (bge-m3 by name).
     */
    @Test void explicitNeverDownloadsForARequest() throws Exception {
        var api = hub(rankAndStems());
        try {
            hubEndpoint = URI.create("http://127.0.0.1:" + api.getAddress().getPort());
            start(LocalRuntime.Loading.EXPLICIT, List.of(), true);
            Map<String, java.util.concurrent.Callable<HttpResponse<String>>> each = new java.util.LinkedHashMap<>();
            each.put("qwen3-4b", () -> chat("qwen3-4b", false));
            each.put("someone/some-model-GGUF:Q4_K_M", () -> chat("someone/some-model-GGUF:Q4_K_M", false));
            each.put("bge-m3", () -> post("/v1/embeddings", "{\"model\": \"bge-m3\", \"input\": \"Hi\"}"));
            each.put(RANK_REF, () -> rerank(RANK_REF));
            each.put("z-image-turbo", () -> post("/v1/images/generations",
                    "{\"model\": \"z-image-turbo\", \"prompt\": \"a kiln\", \"size\": \"64x64\"}"));
            each.put(EDIT, () -> edit(EDIT, true));
            each.put("voxcpm2", () -> post("/v1/audio/speech", "{\"model\": \"voxcpm2\", \"input\": \"Hi\"}"));
            each.put("whisper-large-v3-turbo", () -> transcribe("whisper-large-v3-turbo"));
            each.put("yue2", () -> song("yue2"));
            each.put(STEMS_REF, () -> stems(STEMS_REF));
            for (var q : each.entrySet()) {
                var r = q.getValue().call();
                assertEquals(404, r.statusCode(), q.getKey() + ": " + r.body());
                assertEquals("model_not_found", get(json(r), "error", "code"), q.getKey());
                String message = (String) get(json(r), "error", "message");
                assertTrue(message.contains("isn't downloaded") && message.contains("fornax pull"), q.getKey() + ": " + message);
            }
            for (String ref : List.of(RANK_REF, STEMS_REF)) assertFalse(isListed(ref), ref + ": not downloaded");
        } finally {
            server.close();
            TestHttpServers.stop(api);
            hubEndpoint = null;
        }
        assertEquals(List.of(), fake.loaded);
        Path cache = dir.resolve("hf");
        if (Files.exists(cache))
            try (var files = Files.walk(cache)) {
                assertEquals(List.of(), files.filter(Files::isRegularFile).toList(), "nothing downloaded");
            }
    }

    // ---- pins saved ----

    /** The ids the saved pins file holds. */
    private List<String> saved() throws Exception { return SavedPins.read(data.resolve(SavedPins.FILE)); }

    /** The model as /v1/models lists it. */
    private Object listed(String model) throws Exception {
        var r = send("GET", "/v1/models/" + model);
        assertEquals(200, r.statusCode(), r.body());
        return json(r);
    }

    /** A new server on the same data directory: the old one stopped, its models unloaded. */
    private void restart(LocalRuntime.Loading loading) throws Exception {
        logged.clear();
        start(loading, List.of(), false);
    }

    /**
     * A pin is saved, by the model's canonical id, and a new server on the same data directory pins the model again
     * at start, before it listens: loaded, through its provider, and pinned.
     */
    @Test void pinsSurviveARestart() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        assertEquals(List.of(CHAT), saved());

        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "loaded at start");
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals("loaded", get(listed(CHAT), "state", "status"));
        assertTrue(logged.contains("pinned " + CHAT + " again, as saved in " + data.resolve(SavedPins.FILE)), logged.toString());
        assertEquals(List.of(CHAT), saved());
    }

    /** A pin saved under a name that isn't the model's canonical id is pinned at start, and saved again by its id. */
    @Test void aPinSavedByAnotherNameIsSavedAgainByItsId() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + CHAT.toUpperCase(java.util.Locale.ROOT) + "\"]}");
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals(List.of(CHAT), saved());
    }

    /** An unpin, and an unload of a pinned model, are saved: after a restart the model is neither pinned nor loaded. */
    @Test void unpinAndUnloadingAPinnedModelAreRememberedAcrossARestart() throws Exception {
        for (var undo : List.of(List.of("DELETE", "pin"), List.of("POST", "unload"))) {
            assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
            assertEquals(List.of(CHAT), saved());
            var r = send(undo.get(0), "/v1/models/" + CHAT + "/" + undo.get(1));
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(List.of(), saved(), undo.toString());

            restart(LocalRuntime.Loading.ON_REQUEST);
            assertEquals(false, get(listed(CHAT), "pinned"), undo.toString());
            assertEquals("not_loaded", get(listed(CHAT), "state", "status"), undo.toString());
            assertEquals(List.of(), fake.loaded, undo.toString());
        }
    }

    /**
     * An unload of a pinned model that unpins it and then fails (its engine's close throws, an {@link Error} too) is
     * saved too: the route fails, but the model is no longer pinned, so a restart doesn't pin it again.
     */
    @Test void anUnloadThatUnpinsAndThenFailsIsSaved() throws Exception {
        for (boolean error : List.of(false, true)) {
            assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
            assertEquals(List.of(CHAT), saved());
            if (error) fake.closeError = new InternalError("the engine crashed closing");
            else fake.closeFailure = new IllegalStateException("the engine won't close");
            var r = post("/v1/models/" + CHAT + "/unload");
            assertNotEquals(200, r.statusCode(), r.body());
            assertEquals(false, get(json(r), "pinned"), error + ": " + r.body());
            assertEquals(List.of(), saved(), error + ": unpinned, so saved");
            fake.closeFailure = null;
            fake.closeError = null;
        }
    }

    /**
     * A saved pin that can't be honoured at start is logged with its reason and kept in the file, and the server starts
     * with the rest: a model gone from disk, a name that names nothing here, one that no longer fits the pin cap. One on
     * disk is listed pinned and not loaded; one that isn't is not listed. A load or unload of a model that isn't pinned
     * leaves the file alone.
     */
    @Test void aSavedPinThatCantBeHonouredIsLoggedAndKept() throws Exception {
        for (var p : ModelCatalog.require(TRANSCRIPTION).parts())
            Files.delete(dir.resolve("models").resolve(p.primary().file()));
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE),
                "{\"pinned\": [\"" + TRANSCRIPTION + "\", \"" + CHAT + "\", \"no-such-model\", \"" + IMAGE + "\"]}");

        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(200, send("GET", "/health").statusCode(), "started");
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals(true, get(listed(IMAGE), "pinned"), "pinned, as saved, though not honoured");
        assertEquals("not_loaded", get(listed(IMAGE), "state", "status"));
        assertEquals(false, get(listed(SPEECH), "pinned"));
        assertEquals(404, send("GET", "/v1/models/no-such-model").statusCode(), "not listed: nothing here to serve");
        String said = String.join("\n", logged);
        assertTrue(said.contains("not pinning " + TRANSCRIPTION + " again, as saved in " + data.resolve(SavedPins.FILE) + ": "), said);
        assertTrue(said.contains("not pinning no-such-model again"), said);
        assertTrue(said.contains("not pinning " + IMAGE + " again") && said.contains("pin cap"), said);
        assertEquals(3, logged.stream().filter(l -> l.contains("(kept in the saved pins")).count(), said);
        assertEquals(List.of(TRANSCRIPTION, CHAT, "no-such-model", IMAGE), saved(), "kept");

        Files.setLastModifiedTime(data.resolve(SavedPins.FILE), java.nio.file.attribute.FileTime.fromMillis(0));
        assertEquals(200, post("/v1/models/" + SPEECH + "/load").statusCode());
        assertEquals(200, post("/v1/models/" + SPEECH + "/unload").statusCode());
        assertEquals(0, Files.getLastModifiedTime(data.resolve(SavedPins.FILE)).toMillis(), "not saved");
    }

    /**
     * An unpin, or an unload, of a model saved as pinned that isn't on disk now, or that names nothing here, lets its
     * saved pin go and answers 200, its id unpinned and not loaded; by another name for it too. Once let go, the name
     * is a 404 again, as any other that isn't here.
     */
    @Test void anUnpinOrUnloadOfASavedPinNotOnDiskClearsIt() throws Exception {
        for (var p : ModelCatalog.require(TRANSCRIPTION).parts())
            Files.delete(dir.resolve("models").resolve(p.primary().file()));
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE),
                "{\"pinned\": [\"" + TRANSCRIPTION + "\", \"no-such-model\", \"" + CHAT + "\"]}");
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of(TRANSCRIPTION, "no-such-model", CHAT), saved());

        var r = send("DELETE", "/v1/models/no-such-model/pin");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("no-such-model", get(json(r), "id"));
        assertEquals(false, get(json(r), "pinned"));
        assertEquals("not_loaded", get(json(r), "state", "status"));
        assertEquals(List.of(TRANSCRIPTION, CHAT), saved());

        r = post("/v1/models/" + TRANSCRIPTION.toUpperCase(java.util.Locale.ROOT) + "/unload");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(TRANSCRIPTION, get(json(r), "id"), "by its id");
        assertEquals(false, get(json(r), "pinned"));
        assertEquals("not_loaded", get(json(r), "state", "status"));
        assertEquals(List.of(CHAT), saved());

        assertEquals(404, send("DELETE", "/v1/models/no-such-model/pin").statusCode(), "let go already");
        assertEquals(404, post("/v1/models/" + TRANSCRIPTION + "/unload").statusCode(), "let go already");
        assertEquals(404, post("/v1/models/" + TRANSCRIPTION + "/pin").statusCode(), "a pin of it fails as before");
        assertEquals(List.of(CHAT), saved());
        assertEquals(true, get(listed(CHAT), "pinned"), "the other pin untouched");
    }

    /**
     * fornax-api's client reads that 200 (an id, unpinned and not loaded, without capabilities) as the model not loaded
     * and unpinned: {@code Fornax.unpin} and {@code unload} of a saved pin not on disk let it go, as the routes do.
     */
    @Test void fornaxApiReadsTheLetGoOfASavedPinNotOnDiskAsNotLoadedAndUnpinned() throws Exception {
        for (var p : ModelCatalog.require(TRANSCRIPTION).parts())
            Files.delete(dir.resolve("models").resolve(p.primary().file()));
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + TRANSCRIPTION + "\", \"no-such-model\"]}");
        restart(LocalRuntime.Loading.ON_REQUEST);
        try (var fornax = org.fornax4j.api.Fornax.open(org.fornax4j.api.FornaxConfig.builder()
                .server(URI.create("http://127.0.0.1:" + server.port()), KEY).build())) {
            var unpinned = fornax.unpin("no-such-model");
            assertEquals(new org.fornax4j.api.ModelInfo("no-such-model", Set.of()), unpinned);
            var unloaded = fornax.unload(TRANSCRIPTION);
            assertEquals(new org.fornax4j.api.ModelInfo(TRANSCRIPTION, Set.of()), unloaded);
            assertEquals(List.of(), saved());
            assertThrows(org.fornax4j.api.UnknownModelException.class, () -> fornax.unpin("no-such-model"),
                    "let go already");
        }
    }

    /**
     * A pin kept from a start that couldn't honour it, its model gone from disk (a disk not mounted), is honoured at a
     * later start once the model is back: loaded and pinned.
     */
    @Test void aPinKeptFromAFailedStartIsHonouredOnceTheModelIsBack() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        Path models = dir.resolve("models"), away = Files.createDirectories(dir.resolve("unmounted")).resolve("models");
        Files.move(models, away);
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of(), fake.loaded);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("not pinning " + CHAT + " again")), logged.toString());
        assertEquals(List.of(CHAT), saved(), "kept");

        Files.move(away, models);
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals("loaded", get(listed(CHAT), "state", "status"));
        assertEquals(List.of(CHAT), saved());
    }

    /** The saved pins are pinned again before the models the server starts with ({@code -m}) load. */
    @Test void theSavedPinsAreRestoredBeforeTheModelsItStartsWith() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        logged.clear();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(IMAGE), false);
        assertEquals(List.of("CHAT:" + CHAT, "IMAGE:" + IMAGE), fake.loaded, "the pin first");
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals("loaded", get(listed(IMAGE), "state", "status"));
    }

    /**
     * Pins win the budget: a model the server starts with ({@code -m}) that doesn't fit beside the saved pins fails the
     * start, as such a model does, its message naming the pinned model that holds the memory; and the pin stays saved.
     * The other way round the model would load and the pin would not: alone, it fits in the budget.
     */
    @Test void aModelItStartsWithThatDoesntFitBesideThePinsFailsTheStart() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        free(9L << 29);   // 4.5 GiB, over the 4 GiB floor by less than the image model takes
        made = f -> f.extra = found -> found.id().equals(IMAGE) ? 800 * MB : 300 * MB;
        var e = assertThrows(IllegalStateException.class, () -> start(LocalRuntime.Loading.ON_REQUEST, List.of(IMAGE), false));
        assertTrue(e.getMessage().contains("IMAGE:" + IMAGE + " needs 0.8 GB"), e.getMessage());
        assertTrue(e.getMessage().contains("CHAT:" + CHAT + " (pinned, 0.3 GB) holds it"), e.getMessage());
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "the pin loaded, the model it starts with not");
        assertEquals(List.of(CHAT), saved());

        restart(LocalRuntime.Loading.ON_REQUEST);   // without it, for the next test's close
        assertEquals(true, get(listed(CHAT), "pinned"));
    }

    /**
     * A pins file that isn't one, or can't be read (a directory where it should be), is logged, and the server starts
     * with nothing pinned; a bad file is left as it is until the next pin replaces it.
     */
    @Test void aCorruptOrUnreadableFileIsLoggedAndTheServerStarts() throws Exception {
        Files.createDirectories(data);
        for (String content : List.of("not json", "{\"pinned\": \"" + CHAT + "\"}", "{\"pinned\": [1]}", "[]")) {
            Files.writeString(data.resolve(SavedPins.FILE), content);
            restart(LocalRuntime.Loading.ON_REQUEST);
            assertEquals(200, send("GET", "/health").statusCode(), content);
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("can't read the saved pins in " + data.resolve(SavedPins.FILE))),
                    content + ": " + logged);
            assertEquals(List.of(), fake.loaded, content);
            assertEquals(content, Files.readString(data.resolve(SavedPins.FILE)), "left alone");
        }
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        assertEquals(List.of(CHAT), saved(), "replaced by the next save");

        Files.delete(data.resolve(SavedPins.FILE));
        Files.createDirectory(data.resolve(SavedPins.FILE));
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(200, send("GET", "/health").statusCode());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("can't read the saved pins")), logged.toString());
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * A saved pin whose load throws an {@link Error} (a native library that won't link, say), as a route's would be a
     * 500, is logged and kept as any other: the server starts, and the next start tries it again.
     */
    @Test void aSavedPinWhoseLoadThrowsAnErrorIsLoggedAndKept() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        made = f -> f.loadError = new UnsatisfiedLinkError("no libllama here");
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(200, send("GET", "/health").statusCode(), "started");
        String said = String.join("\n", logged);
        assertTrue(said.contains("not pinning " + CHAT + " again") && said.contains("no libllama here"), said);
        assertEquals(List.of(CHAT), saved(), "kept");

        made = f -> {};
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals("loaded", get(listed(CHAT), "state", "status"));
    }

    /**
     * A pins file that is a FIFO, which no one writes, is refused as one that isn't a pins file, rather than opened: an
     * open would wait for a writer, and the server would never start.
     */
    @Test void aPinsFileThatIsAFifoIsLoggedAndTheServerStarts() throws Exception {
        Files.createDirectories(data);
        ApiKeysTest.mkfifo(data.resolve(SavedPins.FILE));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> restart(LocalRuntime.Loading.ON_REQUEST));
        assertEquals(200, send("GET", "/health").statusCode());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("can't read the saved pins in " + data.resolve(SavedPins.FILE))),
                logged.toString());
    }

    /**
     * The file is replaced whole, by a rename of a temporary file beside it (a new file each save, not the old one
     * written over), and no temporary file is left.
     */
    @Test void theFileIsWrittenAtomically() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        Path file = data.resolve(SavedPins.FILE);
        Object first = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        assertEquals(200, send("DELETE", "/v1/models/" + CHAT + "/pin").statusCode());
        Object second = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        if (first != null) assertNotEquals(first, second, "a new file, renamed into place");
        assertEquals("{\"pinned\":[]}\n", Files.readString(file));
        try (var listed = Files.list(data)) {
            assertEquals(List.of(SavedPins.FILE), listed.map(p -> p.getFileName().toString()).toList(), "no temporary file left");
        }
    }

    /**
     * A save that fails is logged as a warning, and the pin holds, its route a 200; once the directory can be written,
     * the next pin saves the whole set.
     */
    @Test void aSaveThatFailsIsLoggedAndThePinHolds() throws Exception {
        Files.writeString(data, "a file where the data directory should be");
        var r = post("/v1/models/" + CHAT + "/pin");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(true, get(json(r), "pinned"));
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("warning: couldn't save the pins in " + data.resolve(SavedPins.FILE))),
                logged.toString());

        Files.delete(data);
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        assertEquals(List.of(CHAT), saved());
    }

    /** Without a data directory, nothing is saved, and pins last until the server stops. */
    @Test void withoutADataDirNothingIsSaved() throws Exception {
        data = null;
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        assertEquals(200, send("DELETE", "/v1/models/" + CHAT + "/pin").statusCode());
        try (var all = Files.walk(dir)) {
            assertEquals(List.of(), all.filter(p -> p.getFileName().toString().contains(SavedPins.FILE)).toList());
        }
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(false, get(listed(CHAT), "pinned"), "gone with the server");
    }

    /**
     * A server closed while it pins the saved models again, whose engines then refuse every pin, drops none of them
     * from the file: they aren't pins that can't be honoured, and the next start pins them all again.
     */
    @Test void aServerClosedWhileRestoringKeepsItsSavedPins() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"a\", \"b\"]}");
        FornaxServer[] closing = new FornaxServer[1];
        var stub = new StubEngines() {
            @Override public Listed manage(String model, LocalProvider.Action action) {
                if (closed) throw new IllegalStateException("pool is closed");
                closing[0].close();   // as the first saved pin loads
                return super.manage(model, action);
            }
        };
        closing[0] = FornaxServer.builder().port(0).engines(stub).dataDir(data).log(logged::add).build();
        try { closing[0].start(); }
        catch (IllegalStateException e) { /* started after its close: its HTTP server can't be */ }
        assertEquals(List.of("a", "b"), saved(), logged.toString());
    }

    /** With models loaded only when told to, the saved pins are pinned at start all the same, and serve requests. */
    @Test void explicitRestoresPins() throws Exception {
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        restart(LocalRuntime.Loading.EXPLICIT);
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
        assertEquals(true, get(listed(CHAT), "pinned"));
        var r = chat(CHAT, false);
        assertEquals(200, r.statusCode(), r.body());
    }

    /** A server whose saved pins are the image model's, honoured, then the chat model's, kept: over the pin cap beside it. */
    private void chatPinKeptOverTheCap(LocalRuntime.Loading loading, List<String> models) throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + IMAGE + "\", \"" + CHAT + "\"]}");
        logged.clear();
        start(loading, models, false);
    }

    /**
     * A load of a model whose saved pin was kept, not honoured, is a pin: refused with the pin's 409 while the pin can't be
     * honoured (the model not loaded, its pin kept), and pinned once it can be. Each answer's {@code pinned} is the
     * listing's, a 409 on a pin of it too.
     */
    @Test void aLoadOfAModelWithAKeptSavedPinPinsIt() throws Exception {
        chatPinKeptOverTheCap(LocalRuntime.Loading.ON_REQUEST, List.of());
        assertEquals(true, get(listed(CHAT), "pinned"));
        for (String route : List.of("load", "pin")) {
            var r = post("/v1/models/" + CHAT + "/" + route);
            assertEquals(409, r.statusCode(), route + ": " + r.body());
            assertTrue(r.body().contains("pin cap"), r.body());
            assertEquals(true, get(json(r), "pinned"), route + ": as listed");
        }
        assertEquals("not_loaded", get(listed(CHAT), "state", "status"));
        assertEquals(List.of("IMAGE:" + IMAGE), fake.loaded);
        assertEquals(List.of(IMAGE, CHAT), saved(), "kept");

        assertEquals(200, send("DELETE", "/v1/models/" + IMAGE + "/pin").statusCode());
        var r = post("/v1/models/" + CHAT + "/load");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(true, get(json(r), "pinned"));
        assertEquals(true, engines.pinned(CHAT), "pinned in the pool");
        assertEquals("loaded", get(listed(CHAT), "state", "status"));
        assertEquals(List.of(CHAT), saved());
    }

    /**
     * A request's own load of a model whose saved pin was kept is a pin too, streaming or not: the pin's 409 while it
     * can't be honoured, nothing loaded; once it can be, the request loads the model pinned.
     */
    @Test void aRequestsLoadOfAModelWithAKeptSavedPinPinsIt() throws Exception {
        chatPinKeptOverTheCap(LocalRuntime.Loading.ON_REQUEST, List.of());
        for (boolean stream : List.of(false, true)) {
            var r = chat(CHAT, stream);
            assertEquals(409, r.statusCode(), stream + ": " + r.body());
            assertTrue(r.body().contains("pin cap"), r.body());
        }
        assertEquals(List.of("IMAGE:" + IMAGE), fake.loaded);
        assertEquals(List.of(IMAGE, CHAT), saved());

        assertEquals(200, send("DELETE", "/v1/models/" + IMAGE + "/pin").statusCode());
        var r = chat(CHAT, false);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(true, engines.pinned(CHAT), "pinned in the pool");
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals(List.of(CHAT), saved());
    }

    /**
     * With models loaded only when told to, a request for a model whose saved pin was kept still loads nothing, even
     * once its pin could be honoured: it is refused as not loaded, its error saying it is pinned, as the listing does,
     * and only a load or pin route pins it.
     */
    @Test void explicitRefusesARequestForAModelWithAKeptSavedPin() throws Exception {
        chatPinKeptOverTheCap(LocalRuntime.Loading.EXPLICIT, List.of());
        assertEquals(200, send("DELETE", "/v1/models/" + IMAGE + "/pin").statusCode());
        for (boolean stream : List.of(false, true)) {
            var r = chat(CHAT, stream);
            assertEquals(409, r.statusCode(), stream + ": " + r.body());
            assertEquals("model_not_loaded", get(json(r), "error", "code"));
            assertEquals(true, get(json(r), "pinned"), stream + ": as listed");
        }
        assertEquals(List.of("IMAGE:" + IMAGE), fake.loaded, "nothing loaded for the request");
        assertEquals(false, engines.pinned(CHAT));
        assertEquals(List.of(CHAT), saved(), "kept");
    }

    /**
     * With downloads allowed, a request for a model whose saved pin was kept because it wasn't on disk downloads it and
     * loads it pinned, as any request's load of a saved pin is a pin. The Hub is the test's own, on loopback, which
     * answers for the file itself, as huggingface.co does for a small one.
     */
    @Test void aRequestThatDownloadsAModelWithAKeptSavedPinPinsIt() throws Exception {
        String ref = "someone/tiny-GGUF:tiny-Q8_0.gguf", commit = "c".repeat(40);
        byte[] gguf = ProviderEnginesTest.header(1024);
        var blob = new java.io.ByteArrayOutputStream();
        blob.write(("blob " + gguf.length + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        blob.write(gguf);
        String etag = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(blob.toByteArray()));
        var api = TestHttpServers.loopback();
        api.createContext("/", x -> {
            try (x) {
                byte[] body = x.getRequestURI().getPath().startsWith("/api/models/")
                        ? ("{\"sha\":\"" + commit + "\",\"siblings\":[{\"rfilename\":\"tiny-Q8_0.gguf\",\"size\":"
                                + gguf.length + "}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8)
                        : gguf;
                x.getResponseHeaders().set("X-Repo-Commit", commit);
                x.getResponseHeaders().set("ETag", "\"" + etag + "\"");
                if (x.getRequestMethod().equals("HEAD")) {
                    x.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
                    x.sendResponseHeaders(200, -1);
                } else {
                    x.sendResponseHeaders(200, body.length);
                    x.getResponseBody().write(body);
                }
            }
        });
        api.start();
        try {
            hubEndpoint = URI.create("http://127.0.0.1:" + api.getAddress().getPort());
            Files.createDirectories(data);
            Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + ref + "\"]}");
            logged.clear();
            start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("not pinning " + ref + " again")), logged.toString());
            assertEquals(List.of(), fake.loaded, "not on disk at start: kept");

            var r = chat(ref, false);
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(List.of("CHAT:" + ref), fake.loaded, "downloaded and loaded");
            assertEquals(true, engines.pinned(ref), "pinned in the pool");
            assertEquals(List.of(ref), saved());
        } finally {
            server.close();
            TestHttpServers.stop(api);
        }
    }

    /**
     * A model the server starts with ({@code -m}) whose saved pin can't be honoured loads as a pin, so one over the pin
     * cap fails the start, saying why, and the pin stays saved.
     */
    @Test void aModelItStartsWithWhosePinCantBeHonouredFailsTheStart() throws Exception {
        var e = assertThrows(IllegalStateException.class,
                () -> chatPinKeptOverTheCap(LocalRuntime.Loading.ON_REQUEST, List.of(CHAT)));
        assertTrue(e.getMessage().contains(CHAT + " is saved as pinned") && e.getMessage().contains("pin cap"),
                e.getMessage());
        assertEquals(List.of(IMAGE, CHAT), saved());

        restart(LocalRuntime.Loading.ON_REQUEST);   // without it, for the next test's close
        assertEquals(true, get(listed(CHAT), "pinned"));
    }

    /**
     * A model the server starts with ({@code -m}) whose saved pin couldn't be honoured at restore, but can be once it is
     * loaded, is pinned then: its load is a pin, loaded once, and the pin stays saved. Here the pin is refused at restore
     * as over the pin cap by the size first asked of it, and fits by the size its load then takes.
     */
    @Test void aModelItStartsWithWhosePinCanBeHonouredOnceLoadedIsPinned() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + CHAT + "\"]}");
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        made = f -> f.extra = found -> asked.getAndIncrement() == 0 ? 600 * MB : 300 * MB;
        logged.clear();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(CHAT), false);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("not pinning " + CHAT + " again")), logged.toString());
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "loaded once, by the model it starts with");
        assertEquals(true, engines.pinned(CHAT), "pinned in the pool");
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals("loaded", get(listed(CHAT), "state", "status"));
        assertEquals(List.of(CHAT), saved());
    }

    /**
     * A start with a data directory and no saved pins reads no model's files: re-pinning the saved models that
     * are loaded goes over the saved pins, not over every model on disk (#1122).
     */
    @Test void aStartWithNoSavedPinsReadsNoModel() throws Exception {
        var read = new CopyOnWriteArrayList<String>();
        made = f -> f.voices = found -> { read.add(found.id()); return List.of(); };
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of(), read, "no model's files read at start");
    }

    /** A start with a data directory and no saved pins doesn't ask its engines for their listing (#1122). */
    @Test void aStartWithNoSavedPinsAsksForNoListing() throws Exception {
        var listings = new java.util.concurrent.atomic.AtomicInteger();
        var stub = new StubEngines() {
            @Override public List<Listed> models() { listings.incrementAndGet(); return super.models(); }
        };
        var other = FornaxServer.builder().port(0).engines(stub).dataDir(data).log(logged::add).build().start();
        try { assertEquals(0, listings.get(), "nothing listed at start"); }
        finally { other.close(); }
    }

    /**
     * A saved pin of a model the server starts with ({@code -m}) is pinned once it is loaded, and of the models on disk
     * only that one is read for it (#1122).
     */
    @Test void aSavedPinOfAModelItStartsWithIsPinnedReadingNoOther() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + CHAT + "\"]}");
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var read = new CopyOnWriteArrayList<String>();
        made = f -> {
            f.extra = found -> asked.getAndIncrement() == 0 ? 600 * MB : 300 * MB;   // refused at restore, as over the cap
            f.voices = found -> { read.add(found.id()); return List.of(); };
        };
        logged.clear();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(CHAT), false);
        assertEquals(true, engines.pinned(CHAT), "pinned in the pool");
        assertEquals(List.of(CHAT), read.stream().distinct().toList(), "no other model read");
        assertEquals(List.of(CHAT), saved());
    }

    /**
     * A model the server starts with by another name than the id its pin is saved by (a catalogue alias, here in
     * capitals) is still found loaded by that id, and pinned once loaded (#1122).
     */
    @Test void aSavedPinOfAModelItStartsWithByAnotherNameIsPinned() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + CHAT + "\"]}");
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        made = f -> f.extra = found -> asked.getAndIncrement() == 0 ? 600 * MB : 300 * MB;   // refused at restore
        logged.clear();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(CHAT.toUpperCase(java.util.Locale.ROOT)), false);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("not pinning " + CHAT + " again")), logged.toString());
        assertEquals(true, engines.pinned(CHAT), "pinned in the pool");
        assertEquals(List.of(CHAT), saved());
    }

    /**
     * {@code pinLoaded} pins a saved model only if it is loaded and not pinned: one not loaded, and one pinned already,
     * are left, and one saved is the only one asked about (#1122).
     */
    @Test void pinLoadedPinsOnlyTheSavedThatAreLoadedAndNotPinned() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"idle\", \"held\", \"wanted\"]}");
        var stub = new StubEngines() {
            @Override public boolean loaded(String model) { return !model.equals("idle"); }
            @Override public boolean pinned(String model) { return model.equals("held"); }
        };
        var pins = new SavedPins(data, logged::add);
        pins.restore(stub);
        stub.managed.clear();
        pins.pinLoaded(stub);
        assertEquals(List.of("PIN wanted"), stub.managed);
    }

    /** A saved model that is loaded but can't be pinned fails the start, naming the model (#1122). */
    @Test void pinLoadedFailsForASavedModelThatCantBePinned() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"wanted\"]}");
        var refuse = new java.util.concurrent.atomic.AtomicBoolean();
        var stub = new StubEngines() {
            @Override public boolean loaded(String model) { return true; }
            @Override public Listed manage(String model, LocalProvider.Action action, int contextLength) {
                if (refuse.get()) throw new IllegalStateException("over the pin cap");
                return super.manage(model, action, contextLength);
            }
        };
        var pins = new SavedPins(data, logged::add);
        pins.restore(stub);
        refuse.set(true);
        var e = assertThrows(IllegalStateException.class, () -> pins.pinLoaded(stub));
        assertTrue(e.getMessage().startsWith("wanted is saved as pinned"), e.getMessage());
        assertTrue(e.getMessage().contains("over the pin cap"), e.getMessage());
    }

    // ---- context sizes ----

    /** The trained window of the test's language models' files ({@link ProviderEnginesTest#header}). */
    static final int WINDOW = 32768;
    /**
     * What a token of context takes, by the fake engines' KV cache: enough that the window's (the default here, as
     * {@code --ctx} is 0) doesn't fit the budget beside the model's files.
     */
    static final long KV = 30_000;

    /** A server whose language models' KV cache takes {@link #KV} bytes a token of context. */
    private void sized() throws Exception {
        made = f -> f.kv = (found, c) -> c.size() * KV;
        restart(LocalRuntime.Loading.ON_REQUEST);
    }

    private HttpResponse<String> manage(String model, String action, int contextLength) throws Exception {
        return post("/v1/models/" + model + "/" + action, "{\"context_length\": " + contextLength + "}");
    }

    /** The whole number at {@code path} in a reply's JSON, or in a listing. */
    private static int number(Object doc, Object... path) {
        Object json = doc instanceof HttpResponse<?> r ? org.fornax4j.Json.parse((String) r.body()) : doc;
        return ((Number) get(json, path)).intValue();
    }

    /** The contexts the fake engines loaded the chat model with. */
    private List<String> chatContexts() {
        return fake.contexts.stream().filter(c -> c.startsWith("CHAT:" + CHAT + "@")).toList();
    }

    /**
     * A load with a {@code context_length} loads the model with it, its KV cache counted, and answers with it, as
     * {@code GET /v1/models} lists it, beside the window it was trained for; a model not loaded is listed with what a
     * load without a size would give it, here the window ({@code --ctx 0}). The same size again, or none, loads
     * nothing; another is a 409 that says the size it has, and the model is kept.
     */
    @Test void aLoadWithAContextLengthLoadsTheModelWithIt() throws Exception {
        sized();
        assertEquals(WINDOW, number(listed(CHAT), "context_length"), "not loaded: what a load would give it");
        assertEquals(WINDOW, number(listed(CHAT), "max_context_length"));
        assertNull(get(listed(IMAGE), "context_length"), "an image model has none");
        assertNull(get(listed(IMAGE), "max_context_length"));

        var r = manage(CHAT, "load", 4096);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(4096, number(r, "context_length"));
        assertEquals(WINDOW, number(r, "max_context_length"));
        assertTrue(((Number) get(json(r), "resident_bytes")).longValue() >= 300 * MB + 4096 * KV, r.body());
        assertEquals(List.of("CHAT:" + CHAT + "@4096"), chatContexts());
        assertEquals(4096, number(listed(CHAT), "context_length"));

        assertEquals(200, manage(CHAT, "load", 4096).statusCode());
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode(), "no size: whatever it has");
        assertEquals(200, post("/v1/models/" + CHAT + "/load", "{}").statusCode(), "no size: whatever it has");
        assertEquals(1, chatContexts().size(), "loaded once");

        var other = manage(CHAT, "load", 8192);
        assertEquals(409, other.statusCode(), other.body());
        assertEquals("context_mismatch", get(json(other), "error", "code"));
        assertEquals(4096, number(other, "context_length"), other.body());
        assertEquals(CHAT, get(json(other), "id"));
        assertEquals(4096, number(listed(CHAT), "context_length"), "kept as it was");
        assertEquals(1, chatContexts().size());

        assertEquals(200, post("/v1/models/" + CHAT + "/unload").statusCode());
        assertEquals(200, manage(CHAT, "load", 8192).statusCode(), "once unloaded, any size");
        assertEquals(List.of("CHAT:" + CHAT + "@4096", "CHAT:" + CHAT + "@8192"), chatContexts());
    }

    /**
     * A {@code context_length} that isn't a whole number of 1 or more, as a load's or a pin's, is a 400 on it, and
     * nothing is loaded; so is a body that isn't JSON. An unload's or unpin's body is left alone.
     */
    @Test void aBadContextLengthIsA400() throws Exception {
        for (String action : List.of("load", "pin"))
            for (String bad : List.of("\"4096\"", "0", "-1", "1.5", "true", "null2", "2147483648", "[4096]")) {
                var r = post("/v1/models/" + CHAT + "/" + action, "{\"context_length\": " + bad + "}");
                assertEquals(400, r.statusCode(), action + " " + bad + ": " + r.body());
                if (!bad.equals("null2")) assertEquals("context_length", get(json(r), "error", "param"), bad);
                // as every answer of these routes, the model's id and its pin beside the error
                assertEquals(CHAT, get(json(r), "id"), bad);
                assertEquals(false, get(json(r), "pinned"), bad);
            }
        assertEquals(List.of(), fake.loaded);
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode());
        assertEquals(200, post("/v1/models/" + CHAT + "/unload", "{\"context_length\": 4096}").statusCode());
    }

    /**
     * A size past the model's trained window is a 400 that says the window; one for a model that takes no size (an
     * image, speech or transcription model) a 400 that says so. Nothing is loaded.
     */
    @Test void aSizePastTheWindowOrForAModelThatTakesNoneIsA400() throws Exception {
        for (String action : List.of("load", "pin")) {
            var r = manage(CHAT, action, WINDOW + 1);
            assertEquals(400, r.statusCode(), r.body());
            assertEquals("context_too_large", get(json(r), "error", "code"));
            assertEquals("context_length", get(json(r), "error", "param"));
            assertEquals(WINDOW, number(r, "max_context_length"), r.body());
            for (String model : List.of(IMAGE, SPEECH, TRANSCRIPTION)) {
                r = manage(model, action, 4096);
                assertEquals(400, r.statusCode(), model + ": " + r.body());
                assertEquals("context_length_unsupported", get(json(r), "error", "code"), model);
                assertEquals("context_length", get(json(r), "error", "param"), model);
            }
        }
        assertEquals(List.of(), fake.loaded);
        assertFalse(Files.exists(data.resolve(SavedPins.FILE)), "nothing pinned");
    }

    /**
     * A size whose KV cache doesn't fit in the budget is a 409 for want of memory that says the budget it was refused
     * within and the model's window, for the caller to ask for less; a smaller one loads.
     */
    @Test void aSizeThatDoesntFitIsA409WithTheBudgetAndTheWindow() throws Exception {
        sized();
        // every load keeps the machine's 4 GiB floor: the 16384 tokens' 0.77 GiB within the budget would, going over
        // it with the window's 1.2 GiB wouldn't
        free((4L << 30) + 900 * MB);
        for (String action : List.of("load", "pin")) {
            var r = manage(CHAT, action, WINDOW);
            assertEquals(409, r.statusCode(), r.body());
            assertEquals("insufficient_memory", get(json(r), "error", "code"));
            assertEquals(1L << 30, ((Number) get(json(r), "budget_bytes")).longValue(), r.body());
            assertEquals(WINDOW, number(r, "max_context_length"), r.body());
            assertEquals(false, get(json(r), "pinned"));
        }
        assertEquals(List.of(), fake.loaded);
        assertEquals(200, manage(CHAT, "load", 16384).statusCode());
    }

    /** The saved pins file, as JSON. */
    private Map<String, Object> pinsFile() throws Exception {
        return Json.object(Files.readString(data.resolve(SavedPins.FILE)));
    }

    /**
     * A pin with a size is saved with it, and pinned again with it at start: loaded with that size, listed with it,
     * and logged. Its unpin lets the size go with the pin; a pin without a size saves none (on a server whose KV cache
     * for the default, the window, fits the pin cap).
     */
    @Test void aPinsSizeSurvivesARestart() throws Exception {
        sized();
        var r = manage(CHAT, "pin", 4096);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(4096, number(r, "context_length"));
        assertEquals(Map.of(CHAT, 4096L), pinsFile().get(SavedPins.CONTEXTS), pinsFile().toString());

        sized();
        assertEquals(List.of("CHAT:" + CHAT + "@4096"), chatContexts());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("pinned " + CHAT + " again with a context of 4096 tokens")),
                logged.toString());
        assertEquals(4096, number(listed(CHAT), "context_length"));
        assertEquals(true, get(listed(CHAT), "pinned"));
        var other = manage(CHAT, "pin", 8192);
        assertEquals(409, other.statusCode(), "pinned with another size: " + other.body());

        assertEquals(200, send("DELETE", "/v1/models/" + CHAT + "/pin").statusCode());
        assertNull(pinsFile().get(SavedPins.CONTEXTS), pinsFile().toString());
        made = f -> {};
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        assertEquals(List.of(CHAT), saved());
        assertNull(pinsFile().get(SavedPins.CONTEXTS), "no size asked, none saved: " + pinsFile());
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of("CHAT:" + CHAT + "@" + WINDOW), chatContexts(), "the default");
    }

    /**
     * A pin without a size of a model loaded with one chosen for it saves that size, as the size it is pinned with: so
     * it is pinned again with it at start. A load without a size of it saves nothing.
     */
    @Test void aPinOfAModelLoadedWithASizeSavesThatSize() throws Exception {
        sized();
        assertEquals(200, manage(CHAT, "load", 4096).statusCode());
        assertFalse(Files.exists(data.resolve(SavedPins.FILE)), "a load pins nothing");
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        assertEquals(Map.of(CHAT, 4096L), pinsFile().get(SavedPins.CONTEXTS), pinsFile().toString());
        sized();
        assertEquals(List.of("CHAT:" + CHAT + "@4096"), chatContexts(), "pinned again with it");
    }

    /**
     * A pinned model that failed, loaded again by a load with another size, is pinned with that size from then on: it
     * is saved with it, and pinned again with it at start, not with the dead model's.
     */
    @Test void aSizedLoadOfAPinnedModelThatFailedSavesItsNewSize() throws Exception {
        sized();
        assertEquals(200, manage(CHAT, "pin", 2048).statusCode());
        fake.engines.getLast().broken = true;
        var r = manage(CHAT, "load", 4096);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(4096, number(r, "context_length"));
        assertEquals(true, get(json(r), "pinned"));
        assertEquals(Map.of(CHAT, 4096L), pinsFile().get(SavedPins.CONTEXTS), pinsFile().toString());
        sized();
        assertEquals(List.of("CHAT:" + CHAT + "@4096"), chatContexts(), "pinned again with its new size");
    }

    /**
     * A pin with a size that is refused (over the pin cap) saves nothing of it: a pin without a size that then
     * succeeds, of the model loaded with the default, saves none, and follows {@code --ctx}.
     */
    @Test void aRefusedPinWithASizeSavesNothingOfIt() throws Exception {
        assertEquals(200, post("/v1/models/" + IMAGE + "/pin").statusCode());   // 300 MB of the 512 MB pin cap
        assertEquals(200, post("/v1/models/" + CHAT + "/load").statusCode());
        var refused = manage(CHAT, "pin", WINDOW);
        assertEquals(409, refused.statusCode(), refused.body());
        assertEquals("insufficient_memory", get(json(refused), "error", "code"));
        assertEquals(List.of(IMAGE), saved());
        assertEquals(200, send("DELETE", "/v1/models/" + IMAGE + "/pin").statusCode());
        assertEquals(200, post("/v1/models/" + CHAT + "/pin").statusCode());
        assertEquals(List.of(CHAT), saved());
        assertNull(pinsFile().get(SavedPins.CONTEXTS), "the default: no size saved: " + pinsFile());
    }

    /**
     * A pin with a size beside a load without one under way, both giving the model the same size, saves that size: it
     * was asked for, whatever else loads the model with it. Here the load is held while it is sized, before the pool
     * has anything of it, so the pin loads the model.
     */
    @Test void aPinWithASizeBesideALoadWithoutOneSavesItsSize() throws Exception {
        var sizing = new java.util.concurrent.CountDownLatch(1);
        var go = new java.util.concurrent.CountDownLatch(1);
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        fake.extra = f -> {
            if (f.use() == org.fornax4j.api.Capability.CHAT && once.compareAndSet(false, true)) {
                sizing.countDown();
                try { go.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return 300 * MB;
        };
        CompletableFuture<HttpResponse<String>> load = http.sendAsync(request("/v1/models/" + CHAT + "/load")
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> pinned;
        try {
            assertTrue(sizing.await(10, TimeUnit.SECONDS), "the load is being sized");
            pinned = manage(CHAT, "pin", WINDOW);
        } finally { go.countDown(); }
        assertEquals(200, pinned.statusCode(), pinned.body());
        assertEquals(200, load.get(10, TimeUnit.SECONDS).statusCode());
        assertEquals(Map.of(CHAT, (long) WINDOW), pinsFile().get(SavedPins.CONTEXTS), pinsFile().toString());
        assertEquals(List.of("CHAT:" + CHAT + "@" + WINDOW), chatContexts(), "loaded once");
    }

    /**
     * A pin saved with a size, restored by a server whose engine takes none (jitllm's), is pinned at the default, and
     * its size is kept in the file for a start that takes it; a size asked of it now is refused.
     */
    @Test void aSavedSizeAnEngineTakesNoneOfIsKeptAndThePinHonouredAtTheDefault() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + CHAT + "\"], \"" + SavedPins.CONTEXTS
                + "\": {\"" + CHAT + "\": 4096}}");
        made = f -> f.chatTakesASize = false;
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of("CHAT:" + CHAT + "@" + WINDOW), chatContexts(), "the default");
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("pinned " + CHAT + " again, as saved")), logged.toString());
        assertEquals(true, get(listed(CHAT), "pinned"));
        assertEquals(WINDOW, number(listed(CHAT), "context_length"));
        assertEquals(Map.of(CHAT, 4096L), pinsFile().get(SavedPins.CONTEXTS), "kept");
        var r = manage(CHAT, "load", 4096);
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("context_length_unsupported", get(json(r), "error", "code"));
        // pinned again (a load of it is a pin), still at the default: the size is kept still
        for (String action : List.of("pin", "load")) {
            assertEquals(200, post("/v1/models/" + CHAT + "/" + action).statusCode(), action);
            assertEquals(Map.of(CHAT, 4096L), pinsFile().get(SavedPins.CONTEXTS), "kept after a " + action);
        }
    }

    /** A pins file written before pins had sizes is read as it was: each model pinned again at the default size. */
    @Test void anOldPinsFileRestoresAtTheDefaultSize() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + CHAT + "\"]}");
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of("CHAT:" + CHAT + "@" + WINDOW), chatContexts());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("pinned " + CHAT + " again, as saved")), logged.toString());
        assertEquals(WINDOW, number(listed(CHAT), "context_length"));
    }

    /**
     * Saved sizes that aren't whole numbers of 1 or more by model make the file unreadable as any other bad file: it
     * is logged, and the server starts with nothing pinned.
     */
    @Test void badSavedSizesAreLoggedAndTheServerStarts() throws Exception {
        Files.createDirectories(data);
        for (String sizes : List.of("[4096]", "{\"" + CHAT + "\": 0}", "{\"" + CHAT + "\": \"4096\"}",
                "{\"" + CHAT + "\": 1.5}", "{\"" + CHAT + "\": 2147483648}")) {
            Files.writeString(data.resolve(SavedPins.FILE),
                    "{\"pinned\": [\"" + CHAT + "\"], \"" + SavedPins.CONTEXTS + "\": " + sizes + "}");
            restart(LocalRuntime.Loading.ON_REQUEST);
            assertEquals(200, send("GET", "/health").statusCode(), sizes);
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("can't read the saved pins")), sizes + ": " + logged);
            assertEquals(List.of(), fake.loaded, sizes);
        }
    }

    /**
     * A saved pin with a size that can't be honoured at start (the machine short of memory) is listed with the size
     * it was saved with: what its load would give it. Its size is kept in the file with it.
     */
    @Test void aSavedPinNotHonouredIsListedWithItsSavedSize() throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve(SavedPins.FILE), "{\"pinned\": [\"" + CHAT + "\"], \"" + SavedPins.CONTEXTS
                + "\": {\"" + CHAT + "\": 16384}}");
        free((4L << 30) + 100 * MB);
        sized();
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("not pinning " + CHAT + " again")), logged.toString());
        assertEquals("not_loaded", get(listed(CHAT), "state", "status"));
        assertEquals(16384, number(listed(CHAT), "context_length"));
        assertEquals(Map.of(CHAT, 16384L), pinsFile().get(SavedPins.CONTEXTS), "kept");
    }

    private HttpResponse<String> estimate(String model, String query) throws Exception {
        return send("GET", "/v1/models/" + model + "/estimate" + query);
    }

    /**
     * An estimate says, for each size asked in order, what a load with it would take, the budget, and whether it
     * fits, with the reason where it doesn't: past the window, or short of memory. Nothing is loaded.
     */
    @Test void anEstimateSaysWhatEachSizeTakesAndWhetherItFits() throws Exception {
        sized();
        // every load keeps the machine's 4 GiB floor: the sizes within the budget would, going over it wouldn't
        free((4L << 30) + 900 * MB);
        var r = estimate(CHAT, "?context_length=4096");
        assertEquals(200, r.statusCode(), r.body());
        List<?> one = (List<?>) json(r);
        assertEquals(1, one.size());
        assertEquals(4096, number(r, 0, "context_length"));
        long bytes = ((Number) get(json(r), 0, "memory_bytes")).longValue();
        assertTrue(bytes >= 300 * MB + 4096 * KV && bytes < 301 * MB + 4096 * KV, "its files and KV cache: " + bytes);
        assertEquals(true, get(json(r), 0, "fits"));
        assertEquals(1L << 30, ((Number) get(json(r), 0, "budget_bytes")).longValue());
        assertEquals(1L << 30, ((Number) get(json(r), 0, "available_bytes")).longValue(), "nothing loaded");
        assertNull(get(json(r), 0, "reason"));

        r = estimate(CHAT, "?context_length=16384&context_length=" + WINDOW + "&other=1&context_length=" + (WINDOW + 1));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(3, ((List<?>) json(r)).size());
        assertEquals(true, get(json(r), 0, "fits"));
        assertEquals(false, get(json(r), 1, "fits"));
        assertEquals("insufficient_memory", get(json(r), 1, "reason"));
        assertTrue(((Number) get(json(r), 1, "memory_bytes")).longValue() >= 300 * MB + WINDOW * KV, r.body());
        assertEquals(false, get(json(r), 2, "fits"));
        assertEquals("context_too_large", get(json(r), 2, "reason"));
        assertEquals(List.of(), fake.loaded, "nothing loaded");
    }

    /** The bytes free on the made-up disk the server's model cache is on. */
    static final long DISK_FREE = 100L << 30;

    /**
     * A catalogue model not downloaded is estimated from the catalogue (#1408): each size up to what the catalogue
     * measured at by its measured peak, weighed as a model on disk is, said to be {@code measured}; one past that can't
     * be sized before the download. Each says what the download takes, the bytes free where the model cache is, and
     * that they hold it. A model on disk is sized from its files, with nothing to download.
     */
    @Test void aCatalogueModelNotDownloadedIsEstimatedFromTheCatalogue() throws Exception {
        sized();
        String id = "qwen3-4b";
        var r = estimate(id, "?context_length=4096&context_length=" + (CatalogueFigures.CONTEXT + 1));
        assertEquals(200, r.statusCode(), r.body());
        Object doc = json(r);
        assertEquals(CatalogueFigures.memory(id).orElseThrow().bytes(), ((Number) get(doc, 0, "memory_bytes")).longValue());
        assertEquals("measured", get(doc, 0, "sized"));
        assertEquals(false, get(doc, 0, "fits"), "a 5 GB peak in a 1 GB budget");
        assertEquals("insufficient_memory", get(doc, 0, "reason"));
        assertEquals(-1, number(doc, 1, "memory_bytes"));
        assertEquals("context_too_large", get(doc, 1, "reason"));
        for (int i = 0; i < 2; i++) {
            assertEquals(ModelsContract.download(id), ((Number) get(doc, i, "download_bytes")).longValue(), r.body());
            assertEquals(DISK_FREE, ((Number) get(doc, i, "disk_free_bytes")).longValue(), r.body());
            assertEquals(true, get(doc, i, "disk_fits"), r.body());
        }
        var here = json(estimate(CHAT, "?context_length=4096"));
        assertEquals("files", get(here, 0, "sized"));
        assertEquals(0, number(here, 0, "download_bytes"));
        assertEquals(true, get(here, 0, "disk_fits"));
        assertEquals(List.of(), fake.loaded, "nothing loaded");
    }

    /**
     * An estimate's sizes are checked as a load's are: none, one that isn't a whole number of 1 or more, or more than
     * {@code Requests.MAX_CONTEXT_ESTIMATES}, is a 400 on {@code context_length}; a model not on disk a 404, one that
     * takes no size a 400; any method but GET a 405.
     */
    @Test void anEstimateRefusesBadSizesAndModels() throws Exception {
        String many = "?" + String.join("&", java.util.Collections.nCopies(
                org.fornax4j.api.internal.Requests.MAX_CONTEXT_ESTIMATES + 1, "context_length=4096"));
        for (String query : List.of("", "?other=1", "?context_length=", "?context_length=abc", "?context_length=0",
                "?context_length=-1", "?context_length=1.5", "?context_length=4096&context_length=x",
                "?context_length=2147483648", many)) {
            var r = estimate(CHAT, query);
            assertEquals(400, r.statusCode(), query + ": " + r.body());
            assertEquals("context_length", get(json(r), "error", "param"), query);
        }
        assertEquals(200, estimate(CHAT, many.substring(0, many.lastIndexOf('&'))).statusCode(), "the most it takes");
        assertEquals(404, estimate("no-such-model", "?context_length=4096").statusCode());
        var image = estimate(IMAGE, "?context_length=4096");
        assertEquals(400, image.statusCode(), image.body());
        assertEquals("context_length_unsupported", get(json(image), "error", "code"));
        var posted = post("/v1/models/" + CHAT + "/estimate?context_length=4096");
        assertEquals(405, posted.statusCode(), posted.body());
        assertEquals("GET, HEAD", posted.headers().firstValue("Allow").orElseThrow());
    }

    // ---- /v1/videos (#554) ----

    /** The video set's files, "downloaded". */
    private void videoOnDisk() throws Exception {
        for (var p : ModelCatalog.require(VIDEO).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, ProviderEnginesTest.header(1024));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(HttpResponse<String> r) { return (Map<String, Object>) json(r); }

    /** {@code POST /v1/videos} of the distilled set, with these JSON fields besides ({@code , "seed": 7}). */
    private HttpResponse<String> video(String fields) throws Exception {
        return post("/v1/videos", "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln at dusk\", \"frames\": 9" + fields + "}");
    }

    /** A video job asked for, as its POST answered it. */
    private Map<String, Object> asked(String fields) throws Exception {
        var r = video(fields);
        assertEquals(200, r.statusCode(), r.body());
        return map(r);
    }

    /** Where the job's mp4 is kept: in this server's own folder in the data directory's {@code videos}. */
    private Path keptClip(String id) throws java.io.IOException {
        try (var runs = Files.newDirectoryStream(data.resolve("videos"), VideoJobs.RUN + "*")) {
            var dirs = new java.util.ArrayList<Path>();
            runs.forEach(dirs::add);
            assertEquals(1, dirs.size(), "one folder, this server's: " + dirs);
            return dirs.getFirst().resolve(id + ".mp4");
        }
    }

    /** The job, as {@code GET /v1/videos/{id}} has it, once {@code until} holds (within 30 s). */
    private Map<String, Object> job(String id, java.util.function.Predicate<Map<String, Object>> until) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            var r = send("GET", "/v1/videos/" + id);
            assertEquals(200, r.statusCode(), r.body());
            var job = map(r);
            if (until.test(job)) return job;
            assertTrue(System.nanoTime() < deadline, "still " + job);
            Thread.sleep(5);
        }
    }

    private static java.util.function.Predicate<Map<String, Object>> status(String s) { return j -> s.equals(j.get("status")); }

    /**
     * A video set on disk is served (#554): listed with {@code ["video"]} as a video model, and loaded and pinned as its
     * own use, its routes those of any model.
     */
    @Test void aVideoSetIsListedWithVideoAndLoadsAsItsOwnUse() throws Exception {
        videoOnDisk();
        var one = send("GET", "/v1/models/" + VIDEO);
        assertEquals(200, one.statusCode(), one.body());
        assertEquals(List.of("video"), get(json(one), "capabilities"));
        assertEquals("video", get(json(one), "kind"));
        assertTrue(send("GET", "/v1/models").body().contains(VIDEO));
        assertEquals(200, post("/v1/models/" + VIDEO + "/pin").statusCode());
        assertEquals(List.of("VIDEO:" + VIDEO), fake.loaded);
    }

    /**
     * A clip's life as a job (#554): queued or already in progress when asked for; in progress while it samples, with its
     * phase, step and stage; completed with the clip's size (twice the draft, for the distilled set's two stages) and its
     * draft's, the seed picked for it, and its mp4 at {@code /content}, kept in the data directory; listed; then, an hour
     * after it was done, gone, with its file. Asked before it is done, its content is a 409.
     */
    @Test void aVideoJobIsQueuedMadeKeptAndExpires() throws Exception {
        videoOnDisk();
        var hold = new java.util.concurrent.CountDownLatch(1);
        fake.videoHold = hold;
        var asked = asked("");
        String id = (String) asked.get("id");
        assertTrue(id.matches("video_[0-9a-f]{24}"), id);
        assertEquals("video", asked.get("object"));
        assertEquals(VIDEO, asked.get("model"));
        assertTrue(List.of("queued", "in_progress").contains(asked.get("status")), asked.toString());
        assertEquals("1344x896", asked.get("size"));
        assertEquals("672x448", asked.get("draft_size"));
        assertEquals(2, ((Number) asked.get("stages")).intValue());
        assertInstanceOf(Number.class, asked.get("seed"), "a seed picked, to say");
        assertEquals(now.get().getEpochSecond(), ((Number) asked.get("created_at")).longValue());
        assertNull(asked.get("expires_at"));

        var sampling = job(id, j -> "generating".equals(j.get("phase")));
        assertEquals("in_progress", sampling.get("status"));
        assertEquals(List.of(1L, 2L, 1L, 2L, 0L), List.of(sampling.get("step"), sampling.get("steps"), sampling.get("stage"),
                sampling.get("stages"), sampling.get("queue_position")));
        assertEquals(25, ((Number) sampling.get("progress")).intValue(), "a step of four");
        assertEquals(30.0, ((Number) sampling.get("remaining_seconds")).doubleValue(), "three steps left, of 10 s each");
        var early = send("GET", "/v1/videos/" + id + "/content");
        assertEquals(409, early.statusCode(), early.body());
        assertEquals("video_not_ready", get(json(early), "error", "code"));

        hold.countDown();
        var done = job(id, status("completed"));
        assertEquals(100, ((Number) done.get("progress")).intValue());
        assertNull(done.get("phase"));
        assertNull(done.get("error"));
        assertNull(done.get("remaining_seconds"), "done: no time left to say");
        assertEquals("1344x896", done.get("size"));
        assertEquals(List.of(9L, 24L, true), List.of(done.get("frames"), done.get("fps"), done.get("audio")));
        assertEquals(now.get().plus(VideoJobs.KEPT).getEpochSecond(), ((Number) done.get("expires_at")).longValue());
        long seed = ((Number) asked.get("seed")).longValue();
        assertEquals(seed, ((Number) done.get("seed")).longValue());
        assertEquals(seed, fake.filmed.getFirst().seed(), "the seed said is the seed made with");

        var mp4 = http.send(request("/v1/videos/" + id + "/content").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, mp4.statusCode());
        assertEquals("video/mp4", mp4.headers().firstValue("Content-Type").orElseThrow());
        assertArrayEquals(Fake.mp4(seed), mp4.body());
        assertTrue(Files.exists(keptClip(id)), "kept in the data directory");
        var variant = send("GET", "/v1/videos/" + id + "/content?variant=thumbnail");
        assertEquals(400, variant.statusCode(), variant.body());
        assertEquals("variant", get(json(variant), "error", "param"));

        var list = send("GET", "/v1/videos");
        assertEquals("list", get(json(list), "object"));
        assertEquals(List.of(id), ((List<?>) get(json(list), "data")).stream().map(j -> ((Map<?, ?>) j).get("id")).toList());

        now.set(now.get().plus(VideoJobs.KEPT).minusSeconds(1));
        assertEquals(200, send("GET", "/v1/videos/" + id).statusCode(), "kept for the hour");
        now.set(now.get().plusSeconds(1));
        var gone = send("GET", "/v1/videos/" + id);
        assertEquals(404, gone.statusCode(), gone.body());
        assertEquals("video_not_found", get(json(gone), "error", "code"));
        assertEquals(404, send("GET", "/v1/videos/" + id + "/content").statusCode());
        assertFalse(Files.exists(keptClip(id)), "its file deleted");
        assertEquals(List.of(), get(json(send("GET", "/v1/videos")), "data"));
    }

    /**
     * {@code DELETE} of a job being made stops its engine between steps, and the job is gone at once; the next clip is
     * made after it. One queued is taken out of the line.
     */
    @Test void deletingAVideoJobStopsItMidRun() throws Exception {
        videoOnDisk();
        fake.videoHold = new java.util.concurrent.CountDownLatch(1);   // held until stopped
        String running = (String) asked("").get("id");
        job(running, j -> "generating".equals(j.get("phase")));
        String waiting = (String) asked("").get("id");
        assertEquals(1, ((Number) job(waiting, status("queued")).get("queue_position")).intValue());
        var deleted = send("DELETE", "/v1/videos/" + waiting);
        assertEquals(200, deleted.statusCode(), deleted.body());

        deleted = send("DELETE", "/v1/videos/" + running);
        assertEquals(200, deleted.statusCode(), deleted.body());
        assertEquals(Map.of("id", running, "object", "video.deleted", "deleted", true), map(deleted));
        assertTrue(fake.videoStopped.await(30, TimeUnit.SECONDS), "the engine stopped between steps");
        assertEquals(404, send("GET", "/v1/videos/" + running).statusCode());
        assertEquals(404, send("DELETE", "/v1/videos/" + running).statusCode());

        fake.videoHold = null;
        String next = (String) asked("").get("id");
        job(next, status("completed"));
        assertEquals(2, fake.filmed.size(), "the deleted waiter was never made");
    }

    /**
     * A clip the engine ends as cancelled, though no one deleted the job (the provider stopping it), fails rather than
     * staying in progress for ever, which its client would poll without end; the next clip is made after it.
     */
    @Test void aClipCancelledByNoOneFailsTheJob() throws Exception {
        videoOnDisk();
        fake.videoFailure = new java.util.concurrent.CancellationException("the clip was stopped");
        var failed = job((String) asked("").get("id"), status("failed"));
        assertEquals("server_error", get(failed, "error", "code"), failed.toString());
        assertNotNull(failed.get("expires_at"), "kept for the hour, as any failed job");
        fake.videoFailure = null;
        job((String) asked("").get("id"), status("completed"));
    }

    /**
     * One clip is made at a time, and four more may wait, each told its place; a fifth waiting is a 429
     * {@code video_queue_full} with a {@code Retry-After}, before anything is queued.
     */
    @Test void aFullVideoQueueIsA429WithRetryAfter() throws Exception {
        videoOnDisk();
        var hold = new java.util.concurrent.CountDownLatch(1);
        fake.videoHold = hold;
        String running = (String) asked("").get("id");
        job(running, status("in_progress"));
        for (int place = 1; place <= VideoJobs.MAX_WAITING; place++)
            assertEquals(place, ((Number) asked("").get("queue_position")).intValue());
        var full = video("");
        assertEquals(429, full.statusCode(), full.body());
        assertEquals("video_queue_full", get(json(full), "error", "code"));
        assertEquals(String.valueOf(VideoJobs.QUEUE_RETRY_SECONDS), full.headers().firstValue("Retry-After").orElseThrow());
        assertEquals(1 + VideoJobs.MAX_WAITING, ((List<?>) get(json(send("GET", "/v1/videos")), "data")).size());
        hold.countDown();
    }

    /**
     * While the clips kept take the most the server keeps, a new job is a 429 {@code video_storage_full}, its
     * {@code Retry-After} when the first expires; deleting one makes room.
     */
    @Test void fullVideoStorageIsA429UntilAClipGoes() throws Exception {
        videoStorage = 16;   // less than one stand-in mp4
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), false);
        videoOnDisk();
        String kept = (String) asked("").get("id");
        job(kept, status("completed"));
        var full = video("");
        assertEquals(429, full.statusCode(), full.body());
        assertEquals("video_storage_full", get(json(full), "error", "code"));
        assertEquals("3600", full.headers().firstValue("Retry-After").orElseThrow());
        now.set(now.get().plusSeconds(1800));
        assertEquals("1800", video("").headers().firstValue("Retry-After").orElseThrow());
        assertEquals(200, send("DELETE", "/v1/videos/" + kept).statusCode());
        assertEquals(200, video("").statusCode());
    }

    /**
     * Without ffmpeg a clip is a 400 that says so before anything is queued or loaded, and {@code /health} says video
     * isn't made here; with it, both say it is.
     */
    @Test void withoutFfmpegAVideoIsRefusedAndHealthSaysSo() throws Exception {
        videoOnDisk();
        assertEquals(true, get(json(send("GET", "/health")), "video"));
        engines.ffmpeg(() -> null);
        assertEquals(false, get(json(send("GET", "/health")), "video"));
        var refused = video("");
        assertEquals(400, refused.statusCode(), refused.body());
        assertEquals("ffmpeg_not_found", get(json(refused), "error", "code"));
        assertTrue(((String) get(json(refused), "error", "message")).contains("ffmpeg"), refused.body());
        assertEquals(List.of(), get(json(send("GET", "/v1/videos")), "data"));
        assertEquals(List.of(), fake.loaded);
    }

    /** Where models load only when told to, a clip of a set not loaded is a 409 before it is queued; loaded, it is made. */
    @Test void aVideoOfASetNotLoadedIsA409WhereModelsLoadWhenTold() throws Exception {
        explicit();
        videoOnDisk();
        var refused = video("");
        assertEquals(409, refused.statusCode(), refused.body());
        assertEquals("model_not_loaded", get(json(refused), "error", "code"));
        assertEquals(List.of(), get(json(send("GET", "/v1/videos")), "data"));
        assertEquals(200, post("/v1/models/" + VIDEO + "/load").statusCode());
        job((String) asked("").get("id"), status("completed"));
        assertEquals(List.of("VIDEO:" + VIDEO), fake.loaded, "made with the set loaded, not loaded again");
    }

    /**
     * What a clip asks for is checked before anything is queued, each a 400 on its own parameter; a first or end frame
     * may be base64 or a data: URL, and reaches the engine as sent.
     */
    @Test void aVideoRequestIsCheckedBeforeItIsQueued() throws Exception {
        videoOnDisk();
        String sliver = java.util.Base64.getEncoder().encodeToString(FornaxServerTest.picture("png", 500, 60));
        for (var bad : List.of(List.of(", \"size\": \"672\"", "size"), List.of(", \"size\": \"670x448\"", "size"),
                List.of(", \"frames\": 10", "frames"), List.of(", \"frames\": 321", "frames"),
                List.of(", \"size\": \"1536x1536\", \"frames\": 57", "frames"), List.of(", \"fps\": 61", "fps"), List.of(", \"audio\": \"no\"", "audio"),
                List.of(", \"cfg_scale\": 3", "cfg_scale"), List.of(", \"input_reference\": \"not a png\"", "input_reference"),
                List.of(", \"input_reference\": \"data:image/jpeg;base64,AAAA\"", "input_reference"),
                List.of(", \"input_reference\": \"" + sliver + "\"", "input_reference"),
                List.of(", \"end_image\": \"not a png\"", "end_image"), List.of(", \"end_image\": 7", "end_image"),
                List.of(", \"end_image\": \"data:image/jpeg;base64,AAAA\"", "end_image"),
                List.of(", \"end_image\": \"" + sliver + "\"", "end_image"))) {
            var r = video(bad.get(0));
            assertEquals(400, r.statusCode(), bad + ": " + r.body());
            assertEquals(bad.get(1), get(json(r), "error", "param"), r.body());
        }
        var model = post("/v1/videos", "{\"model\": \"" + CHAT + "\", \"prompt\": \"a kiln\"}");
        assertEquals(400, model.statusCode(), model.body());
        assertEquals("model", get(json(model), "error", "param"));
        assertEquals(404, post("/v1/videos", "{\"model\": \"no-such-model\", \"prompt\": \"a kiln\"}").statusCode());
        assertEquals(List.of(), get(json(send("GET", "/v1/videos")), "data"), "nothing queued");

        byte[] png = FornaxServerTest.picture("png", 672, 448);
        String b64 = java.util.Base64.getEncoder().encodeToString(png);
        job((String) asked(", \"input_reference\": \"" + b64 + "\", \"audio\": false, \"seed\": 3").get("id"), status("completed"));
        job((String) asked(", \"input_reference\": \"data:image/png;base64," + b64 + "\"").get("id"), status("completed"));
        for (var r : fake.filmed) assertArrayEquals(png, r.image().png());
        for (var r : fake.filmed) assertNull(r.endImage());
        assertEquals(List.of(false, 3L), List.of(fake.filmed.getFirst().audio(), fake.filmed.getFirst().seed()));
        var tooSmall = video(", \"end_image\": \"" + sliver + "\"");
        assertTrue(get(json(tooSmall), "error", "message").toString().startsWith("the end frame is too small"), tooSmall.body());

        // an end frame beside the first, or alone; the same picture for both makes a loop
        byte[] last = FornaxServerTest.picture("png", 640, 448);
        String b64Last = java.util.Base64.getEncoder().encodeToString(last);
        job((String) asked(", \"input_reference\": \"" + b64 + "\", \"end_image\": \"data:image/png;base64," + b64Last
                + "\"").get("id"), status("completed"));
        job((String) asked(", \"end_image\": \"" + b64Last + "\"").get("id"), status("completed"));
        job((String) asked(", \"input_reference\": \"" + b64 + "\", \"end_image\": \"" + b64 + "\"").get("id"),
                status("completed"));
        var both = fake.filmed.get(2);
        assertArrayEquals(png, both.image().png());
        assertArrayEquals(last, both.endImage().png());
        assertNull(fake.filmed.get(3).image());
        assertArrayEquals(last, fake.filmed.get(3).endImage().png());
        assertArrayEquals(fake.filmed.get(4).image().png(), fake.filmed.get(4).endImage().png());
    }

    /**
     * A client that hangs up once its clip is under way doesn't stop it: the job is made while no one is connected, and
     * kept for whoever asks after it. A job is any key's, so a client that comes back finds it in the list.
     */
    @Test void aVideoJobOutlivesTheClientThatAskedForIt() throws Exception {
        videoOnDisk();
        var hold = new java.util.concurrent.CountDownLatch(1);
        fake.videoHold = hold;
        String body = "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln\", \"frames\": 9}";
        try (var socket = new java.net.Socket("127.0.0.1", server.port())) {
            socket.getOutputStream().write(("POST /v1/videos HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nAuthorization: Bearer " + KEY
                    + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n" + body)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),
                    java.nio.charset.StandardCharsets.UTF_8)).readLine();
            assertEquals("HTTP/1.1 200 OK", status);
            assertTrue(fake.videoStepped.await(30, TimeUnit.SECONDS), "under way");
        }   // hung up mid-run, the rest of its reply unread
        hold.countDown();
        List<?> data = (List<?>) get(json(send("GET", "/v1/videos")), "data");
        assertEquals(1, data.size(), data.toString());
        var done = job((String) ((Map<?, ?>) data.getFirst()).get("id"), status("completed"));
        assertEquals(1, fake.videoStopped.getCount(), "never stopped");
        assertEquals("1344x896", done.get("size"));
    }

    /**
     * Closing the server with a clip being made and more waiting ends promptly: the clip is stopped between its steps,
     * the waiting are never made, and the kept clips' directory goes with the jobs.
     */
    @Test void closingTheServerStopsTheClipAndDropsTheLine() throws Exception {
        videoOnDisk();
        String kept = (String) asked("").get("id");
        job(kept, status("completed"));
        fake.videoHold = new java.util.concurrent.CountDownLatch(1);   // held until stopped
        String running = (String) asked("").get("id");
        job(running, j -> "generating".equals(j.get("phase")));
        asked("");
        asked("");
        long t0 = System.nanoTime();
        server.close();
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(10), "closed promptly");
        assertTrue(fake.videoStopped.await(30, TimeUnit.SECONDS), "the clip stopped between steps");
        try (var runs = Files.list(data.resolve("videos"))) {
            assertEquals(List.of(), runs.toList(), "the kept clips deleted with their jobs, and the server's folder");
        }
        Thread.sleep(200);   // a waiting job the maker started late would be filmed by now
        assertEquals(2, fake.filmed.size(), "the waiting were never made");
    }

    /**
     * An estimate says whether a pin at each size would be let in (#539), by the names {@code pin_fits},
     * {@code pin_reason}, {@code pin_cap_bytes} and {@code pinned_bytes}: 8192 tokens load in the 1 GB budget but are
     * over the 512 MB pin cap, and the pin is the 409 the estimate said, {@code insufficient_memory} with the cap; 4096
     * are pinned.
     */
    @Test void anEstimateSaysWhetherAPinFitsAndThePinAgrees() throws Exception {
        sized();
        var r = estimate(CHAT, "?context_length=4096&context_length=8192&context_length=" + (WINDOW + 1));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(true, get(json(r), 0, "pin_fits"));
        assertNull(get(json(r), 0, "pin_reason"));
        assertEquals(1L << 29, ((Number) get(json(r), 0, "pin_cap_bytes")).longValue());
        assertEquals(0L, ((Number) get(json(r), 0, "pinned_bytes")).longValue());
        assertEquals(true, get(json(r), 1, "fits"), "it would load");
        assertEquals(false, get(json(r), 1, "pin_fits"), "but not pin");
        assertEquals("pin_cap_exceeded", get(json(r), 1, "pin_reason"));
        assertNull(get(json(r), 1, "reason"));
        assertEquals("context_too_large", get(json(r), 2, "pin_reason"));

        var refused = manage(CHAT, "pin", 8192);
        assertEquals(409, refused.statusCode(), refused.body());
        assertEquals("insufficient_memory", get(json(refused), "error", "code"), "the code clients match on");
        assertEquals(1L << 29, ((Number) get(json(refused), "pin_cap_bytes")).longValue(), refused.body());
        assertEquals(200, manage(CHAT, "pin", 4096).statusCode());

        var pinned = estimate(CHAT, "?context_length=4096");
        assertEquals(true, get(json(pinned), 0, "pin_fits"), "its own pin is free: " + pinned.body());
        assertEquals(0L, ((Number) get(json(pinned), 0, "pinned_bytes")).longValue());
        // a pin refused for the budget, not the cap, with models in use: ModelsContract's
        // aPinShortOfMemoryIsRefusedForTheBudgetNotTheCap, over these routes in RemoteModelsTest
    }

    /**
     * A loaded model's own memory is free for its estimate: what fits is what would fit once it is unloaded. So is an
     * idle model's, as a load unloads it to make room (#733); a pinned one's isn't.
     */
    @Test void aLoadedModelsOwnMemoryCountsAsFreeInItsEstimate() throws Exception {
        sized();
        assertEquals(200, post("/v1/models/" + IMAGE + "/pin").statusCode());
        assertEquals(200, post("/v1/models/" + SPEECH + "/load").statusCode());
        long others = ((Number) get(listed(IMAGE), "resident_bytes")).longValue();
        String q = "?context_length=4096";
        var before = estimate(CHAT, q);
        assertEquals((1L << 30) - others, ((Number) get(json(before), 0, "available_bytes")).longValue(), before.body());
        assertEquals(true, get(json(before), 0, "fits"), "300 MB + 117 MB beside 600 MB");
        assertEquals(200, manage(CHAT, "load", 4096).statusCode());
        var after = estimate(CHAT, q);
        assertEquals(before.body(), after.body(), "its own counted as free");
    }

    // ---- models downloaded by reference, across a restart ----

    /** A reranker and a stems model named by Hub reference, as a client adds them. */
    static final String RANK_REF = "someone/tiny-reranker-GGUF:reranker-Q8_0.gguf",
            STEMS_REF = "someone/demucs-GGUF:htdemucs.gguf";

    /**
     * The Hub the test downloads from, on loopback, answering for each repo's one file (the file itself, as
     * huggingface.co does for a small one), by the file's name: {@code repo -> gguf}.
     */
    private com.sun.net.httpserver.HttpServer hub(Map<String, byte[]> files) throws Exception {
        String commit = "c".repeat(40);
        var api = TestHttpServers.loopback();
        api.createContext("/", x -> {
            try (x) {
                String path = x.getRequestURI().getPath();
                boolean info = path.startsWith("/api/models/");
                String[] parts = path.substring(info ? "/api/models/".length() : 1).split("/");
                var file = files.entrySet().stream().filter(e -> e.getKey().startsWith(parts[0] + "/" + parts[1] + ":"))
                        .findFirst().orElse(null);
                if (file == null) { x.sendResponseHeaders(404, -1); return; }
                byte[] gguf = file.getValue();
                String name = file.getKey().substring(file.getKey().indexOf(':') + 1);
                var blob = new java.io.ByteArrayOutputStream();
                blob.write(("blob " + gguf.length + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                blob.write(gguf);
                String etag;
                try {
                    etag = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(blob.toByteArray()));
                } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
                byte[] body = info ? ("{\"sha\":\"" + commit + "\",\"siblings\":[{\"rfilename\":\"" + name + "\",\"size\":"
                        + gguf.length + "}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8) : gguf;
                x.getResponseHeaders().set("X-Repo-Commit", commit);
                x.getResponseHeaders().set("ETag", "\"" + etag + "\"");
                if (x.getRequestMethod().equals("HEAD")) {
                    x.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
                    x.sendResponseHeaders(200, -1);
                } else {
                    x.sendResponseHeaders(200, body.length);
                    x.getResponseBody().write(body);
                }
            }
        });
        api.start();
        return api;
    }

    /** The reranker's and the stems model's GGUFs, by reference: headers that say what each is. */
    private static Map<String, byte[]> rankAndStems() {
        return Map.of(
                RANK_REF, org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L),
                STEMS_REF, org.fornax4j.hub.GgufHeaderTest.gguf(
                        "general.architecture", "htdemucs", "stems.model", "htdemucs", "stems.samplerate", 44100));
    }

    /** Downloads the model through the route, and waits until it is on disk: not_loaded, no longer downloading. */
    private void download(String ref) throws Exception {
        var r = post("/v1/models/" + ref + "/download");
        assertTrue(r.statusCode() == 202 || r.statusCode() == 200, r.body());
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!"not_loaded".equals(get(listed(ref), "state", "status"))) {
            assertTrue(System.nanoTime() < until, "still " + get(listed(ref), "state"));
            Thread.sleep(20);
        }
        assertNull(get(listed(ref), "state", "error"), "downloaded");
    }

    /**
     * Downloads the reranker and the stems model through the route of a server on a Hub of the test's own, then stops
     * that Hub: the servers after it are offline, so whatever they serve comes from the disk.
     */
    private void downloadRankAndStems() throws Exception {
        var api = hub(rankAndStems());
        try {
            hubEndpoint = URI.create("http://127.0.0.1:" + api.getAddress().getPort());
            start(LocalRuntime.Loading.ON_REQUEST, List.of(), false);
            download(RANK_REF);
            download(STEMS_REF);
        } finally {
            server.close();
            TestHttpServers.stop(api);
            hubEndpoint = null;
        }
    }

    private List<String> savedRequested() throws Exception { return SavedRequested.read(data.resolve(SavedRequested.FILE)); }

    private HttpResponse<String> rerank(String model) throws Exception {
        return post("/v1/rerank", "{\"model\": " + org.fornax4j.Json.quote(model)
                + ", \"query\": \"a kiln\", \"documents\": [\"a furnace\", \"a tax return\"]}");
    }

    /** Whether /v1/models lists the model. */
    private boolean isListed(String id) throws Exception {
        return ((List<?>) get(json(send("GET", "/v1/models")), "data")).stream().anyMatch(m -> id.equals(get(m, "id")));
    }

    /**
     * A reranker and a stems model downloaded by reference through the route are saved once on disk, and a new server
     * on the same data directory, offline, without --allow-downloads and loading only when told to, lists both as not
     * loaded, loads them through the routes, and serves them: for their own uses, read from their headers (#552).
     */
    @Test void modelsDownloadedByReferenceSurviveARestart() throws Exception {
        downloadRankAndStems();
        assertEquals(List.of(RANK_REF, STEMS_REF), savedRequested());

        logged.clear();
        explicit();
        for (String ref : List.of(RANK_REF, STEMS_REF)) {
            assertTrue(isListed(ref), ref + " listed");
            assertEquals("not_loaded", get(listed(ref), "state", "status"));
        }
        assertEquals("rerank", get(listed(RANK_REF), "kind"));
        assertEquals("stems", get(listed(STEMS_REF), "kind"));
        assertEquals(409, rerank(RANK_REF).statusCode(), "not loaded: --load explicit refuses it");

        assertEquals(200, post("/v1/models/" + RANK_REF + "/load").statusCode());
        assertEquals(200, post("/v1/models/" + STEMS_REF + "/load").statusCode());
        assertEquals(List.of("RERANK:" + RANK_REF, "STEMS:" + STEMS_REF), fake.loaded);
        var ranked = rerank(RANK_REF);
        assertEquals(200, ranked.statusCode(), ranked.body());
        var split = stems(STEMS_REF);
        assertEquals(200, split.statusCode(), split.body());
        assertEquals(List.of("RERANK:" + RANK_REF, "STEMS:" + STEMS_REF), fake.loaded, "served by the loaded ones");

        // an unload removes nothing: still on disk, still served, after the next restart too
        assertEquals(200, post("/v1/models/" + RANK_REF + "/unload").statusCode());
        assertTrue(isListed(RANK_REF), "listed once unloaded");
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(List.of(RANK_REF, STEMS_REF), savedRequested());
        assertEquals(200, rerank(RANK_REF).statusCode(), "loaded by its request");
    }

    /**
     * A saved pin of a model downloaded by reference is honoured at the next start, without --allow-downloads: the
     * model is served again before the pins are restored.
     */
    @Test void aPinOfAModelDownloadedByReferenceSurvivesARestart() throws Exception {
        downloadRankAndStems();
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertEquals(200, post("/v1/models/" + RANK_REF + "/pin").statusCode());
        assertEquals(List.of(RANK_REF), saved());

        restart(LocalRuntime.Loading.EXPLICIT);
        assertEquals(List.of("RERANK:" + RANK_REF), fake.loaded, "pinned again at start");
        assertEquals(true, get(listed(RANK_REF), "pinned"));
        assertEquals(200, rerank(RANK_REF).statusCode());
    }

    /**
     * A model named by reference that a model route loads is saved once loaded, and served after a restart without
     * --allow-downloads; one the server was started with isn't saved by its load, as -m serves it whenever it is given.
     * A refused load saves nothing.
     */
    @Test void aModelLoadedByReferenceIsSavedOnceLoaded() throws Exception {
        Path keep = data;
        data = null;   // downloaded without saving anything
        downloadRankAndStems();
        data = keep;

        start(LocalRuntime.Loading.ON_REQUEST, List.of(STEMS_REF), true);
        assertFalse(Files.exists(data.resolve(SavedRequested.FILE)), "nothing saved by a download not through this one");
        assertEquals(400, post("/v1/chat/completions", "{\"model\": \"" + RANK_REF
                + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}").statusCode());
        made = f -> f.loadFailure = new IllegalStateException("no room in the engine");
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), true);
        assertNotEquals(200, post("/v1/models/" + RANK_REF + "/load").statusCode());
        assertFalse(Files.exists(data.resolve(SavedRequested.FILE)), "a load that failed saves nothing");

        made = f -> {};
        start(LocalRuntime.Loading.ON_REQUEST, List.of(STEMS_REF), true);
        assertEquals(200, post("/v1/models/" + RANK_REF + "/load").statusCode());
        assertEquals(200, post("/v1/models/" + STEMS_REF + "/load").statusCode());
        assertEquals(List.of(RANK_REF), savedRequested(), "the -m model isn't saved");

        restart(LocalRuntime.Loading.EXPLICIT);
        assertTrue(isListed(RANK_REF));
        assertEquals(200, post("/v1/models/" + RANK_REF + "/load").statusCode());
        assertEquals(200, rerank(RANK_REF).statusCode());
        // not saved, but in the cache: served and listed by its file's reference without -m all the same (#747)
        assertTrue(isListed(STEMS_REF));
        assertEquals(200, post("/v1/models/" + STEMS_REF + "/load").statusCode());
    }

    /** An unload doesn't remove a model from the file: its files are on disk and it is still served. */
    @Test void anUnloadOfASavedModelKeepsItSaved() throws Exception {
        downloadRankAndStems();
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), false);
        assertEquals(200, post("/v1/models/" + RANK_REF + "/load").statusCode());
        assertEquals(200, post("/v1/models/" + RANK_REF + "/unload").statusCode());
        assertEquals(List.of(RANK_REF, STEMS_REF), savedRequested());
        assertTrue(isListed(RANK_REF));
    }

    /** A file of a repo in the server's Hugging Face cache, as {@code fornax pull} leaves it. */
    private void pulled(String repo, String file, byte[] bytes) throws Exception {
        Path folder = dir.resolve("hf/models--" + repo.replace("/", "--"));
        String commit = "c".repeat(40);
        Files.createDirectories(folder.resolve("snapshots/" + commit));
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs/main"), commit);
        Files.write(folder.resolve("snapshots/" + commit + "/" + file), bytes);
    }

    /**
     * A model pulled into the server's cache with fornax pull (or any Hugging Face tool) is listed by its reference with
     * its kind from its header, though the server wasn't started with it, downloads aren't allowed and it is running
     * already; it loads, serves and unloads as any model does, and stays listed once unloaded (#747). Its projector, an
     * encoder for another model and a file that isn't a GGUF aren't listed.
     */
    @Test void aModelPulledIntoTheCacheIsListedServedAndStaysListedOnceUnloaded() throws Exception {
        String ref = "someone/pulled-GGUF:pulled-Q4_K_M.gguf";
        assertFalse(isListed(ref));
        pulled("someone/pulled-GGUF", "pulled-Q4_K_M.gguf", ProviderEnginesTest.header(1024));
        pulled("someone/pulled-GGUF", "mmproj-F16.gguf", org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "clip"));
        pulled("someone/umt5-GGUF", "umt5-Q8_0.gguf", org.fornax4j.hub.GgufHeaderTest.gguf(
                "general.architecture", "t5encoder", "tokenizer.ggml.model", "t5"));
        pulled("someone/broken-GGUF", "broken-Q8_0.gguf", "not a gguf".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        var ids = ((List<?>) get(json(send("GET", "/v1/models")), "data")).stream().map(m -> (String) get(m, "id"))
                .filter(id -> id.startsWith("someone/")).toList();
        assertEquals(List.of(ref), ids, "listed on the next poll, without a restart");
        assertEquals("chat", get(listed(ref), "kind"));
        assertEquals("not_loaded", get(listed(ref), "state", "status"));

        assertEquals(200, post("/v1/models/" + ref + "/load").statusCode());
        assertEquals(List.of("CHAT:" + ref), fake.loaded);
        var answer = chat(ref, false);
        assertEquals(200, answer.statusCode(), answer.body());
        assertEquals(200, post("/v1/models/" + ref + "/unload").statusCode());
        assertTrue(isListed(ref), "listed once unloaded");
        assertEquals("not_loaded", get(listed(ref), "state", "status"));

        pulled("someone/pulled-GGUF", "pulled-Q8_0.gguf", ProviderEnginesTest.header(1024));
        assertTrue(isListed("someone/pulled-GGUF:pulled-Q8_0.gguf"));
        assertEquals(200, post("/v1/models/someone/pulled-GGUF:Q8_0/load").statusCode(), "by its quant, the same file");
        assertTrue(isListed("someone/pulled-GGUF:Q8_0"));
        assertFalse(isListed("someone/pulled-GGUF:pulled-Q8_0.gguf"), "once, by the name it is loaded and saved by");
    }

    /**
     * A saved model whose files are gone from the cache when the server starts isn't listed or served, as a catalogue
     * set not on disk isn't: it is dropped from the file, and the start says so. A download adds it again.
     */
    @Test void aSavedModelWhoseFilesAreGoneIsDropped() throws Exception {
        downloadRankAndStems();
        try (var files = Files.walk(dir.resolve("hf/models--someone--tiny-reranker-GGUF"))) {
            for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
        }
        restart(LocalRuntime.Loading.ON_REQUEST);
        assertFalse(isListed(RANK_REF));
        assertTrue(isListed(STEMS_REF));
        assertEquals(404, post("/v1/models/" + RANK_REF + "/load").statusCode());
        assertEquals(404, rerank(RANK_REF).statusCode(), "not downloaded for a request either");
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("not serving " + RANK_REF + " again, as saved in "
                + data.resolve(SavedRequested.FILE) + ": its files aren't in the model cache now")), logged.toString());
        assertEquals(List.of(STEMS_REF), savedRequested(), "dropped");
    }

    /**
     * A file of these that can't be read, or isn't one, is logged, and the server starts serving none of them by the
     * names saved (the models are in the cache, so served by their files' references all the same, #747); it is left
     * alone until the next model added replaces it.
     */
    @Test void aCorruptFileOfModelsDownloadedByReferenceIsLoggedAndTheServerStarts() throws Exception {
        downloadRankAndStems();
        Path file = data.resolve(SavedRequested.FILE);
        for (String content : List.of("not json", "{\"requested\": \"" + RANK_REF + "\"}", "{\"requested\": [1]}", "[]")) {
            Files.writeString(file, content);
            restart(LocalRuntime.Loading.ON_REQUEST);
            assertEquals(200, send("GET", "/health").statusCode(), content);
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("can't read the models downloaded by reference in " + file)),
                    content + ": " + logged);
            // the models in the cache are listed by their files' references all the same (#747)
            assertTrue(isListed(RANK_REF), content);
            assertTrue(isListed(STEMS_REF), content);
            assertEquals(content, Files.readString(file), "left alone");
        }
        download(RANK_REF);   // on disk: served at once, and saved
        assertEquals(List.of(RANK_REF), savedRequested(), "replaced by the next save");
        assertEquals("{\"requested\":[\"" + RANK_REF + "\"]}\n", Files.readString(file));
    }

    /**
     * A download through the route of a model the server was started with (-m) saves nothing, as its load doesn't: -m
     * serves it whenever it is given, and only then.
     */
    @Test void aDownloadOfAModelTheServerStartedWithIsntSaved() throws Exception {
        Path keep = data;
        data = null;   // downloaded without saving anything
        downloadRankAndStems();
        data = keep;

        start(LocalRuntime.Loading.ON_REQUEST, List.of(STEMS_REF), false);
        assertEquals(200, post("/v1/models/" + STEMS_REF + "/download").statusCode(), "on disk already");
        download(RANK_REF);
        assertEquals(List.of(RANK_REF), savedRequested(), "the -m model isn't saved");
    }

    /**
     * A saved entry that isn't a model named by reference (a path, a URL) is dropped at start and
     * not served, the start saying so; one saved twice is served and saved again once.
     */
    @Test void aSavedEntryThatIsntAReferenceIsDroppedAndADuplicateSavedOnce() throws Exception {
        downloadRankAndStems();
        Path file = data.resolve(SavedRequested.FILE);
        String path = dir.resolve("hf").toString();
        Files.writeString(file, "{\"requested\": [" + org.fornax4j.Json.quote(RANK_REF) + ", "
                + org.fornax4j.Json.quote(path) + ", \"https://huggingface.co/a/b\", "
                + org.fornax4j.Json.quote(RANK_REF) + "]}");
        restart(LocalRuntime.Loading.ON_REQUEST);
        for (String bad : List.of(path, "https://huggingface.co/a/b"))
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("not serving " + bad + " again, as saved in " + file
                    + ": it isn't a model named by org/name:TAG reference")), bad + ": " + logged);
        assertTrue(isListed(RANK_REF));
        assertTrue(isListed(STEMS_REF), "not saved now, but in the cache (#747)");
        assertEquals(List.of(RANK_REF), savedRequested(), "dropped, and the duplicate saved once");
    }

    /** A save that fails is logged, and the model is served all the same; the next one added saves the whole set. */
    @Test void aSaveOfModelsDownloadedByReferenceThatFailsIsLogged() throws Exception {
        downloadRankAndStems();
        data = dir.resolve("other-data");
        Files.writeString(data, "a file where the data directory should be");
        restart(LocalRuntime.Loading.ON_REQUEST);
        download(RANK_REF);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("warning: couldn't save the models downloaded by reference in "
                + data.resolve(SavedRequested.FILE))), logged.toString());
        assertTrue(isListed(RANK_REF), "served all the same");

        Files.delete(data);
        download(RANK_REF);   // nothing new: saved again all the same, as the last save failed
        assertEquals(List.of(RANK_REF), savedRequested(), "the retry");
        download(STEMS_REF);
        assertEquals(List.of(RANK_REF, STEMS_REF), savedRequested(), "the whole set");
    }

    // ---- Qwen3-ASR (#553) ----

    static final String ASR = "qwen3-asr-0.6b";

    /**
     * A transcription request with these fields: a tenth of a second of stereo at 16 kHz, its channels apart (as
     * {@link FornaxServerTest#song}), so the route's mix down to mono shows.
     */
    private HttpResponse<String> transcribe(List<FornaxServerTest.FormPart> fields) throws Exception {
        List<FornaxServerTest.FormPart> parts = new java.util.ArrayList<>(fields);
        parts.add(new FornaxServerTest.FormPart("file", "a.wav", "audio/wav", FornaxServerTest.song(16000, 1600)));
        var r = FornaxServerTest.multipartRequest("http://127.0.0.1:" + server.port() + "/v1/audio/transcriptions", parts);
        return http.send(HttpRequest.newBuilder(r, (name, value) -> true).header("Authorization", "Bearer " + KEY).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** {@link #transcribe(List)} with the model and response_format, if not null, and nothing else. */
    private HttpResponse<String> transcribe(String model, String format) throws Exception {
        List<FornaxServerTest.FormPart> fields = new java.util.ArrayList<>(List.of(FornaxServerTest.FormPart.field("model", model)));
        if (format != null) fields.add(FornaxServerTest.FormPart.field("response_format", format));
        return transcribe(fields);
    }

    /**
     * Qwen3-ASR transcribes over HTTP through the seam every route's request goes through: found and leased as a
     * transcription model (its own pool key), its provider's {@code Transcriber} given the audio mixed down to mono,
     * listed with {@code kind: transcription} and {@code capabilities: [transcription]}. It gives text alone: json and
     * text as Whisper's, verbose_json OpenAI's shape without its segments and words, and with no language.
     */
    @Test void qwen3AsrTranscribesAsTextAlone() throws Exception {
        onDisk(ASR);
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), false);
        Object before = listed(ASR);
        assertEquals("transcription", get(before, "kind"));
        assertEquals(List.of("transcription"), get(before, "capabilities"));

        var r = transcribe(ASR, null);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(Map.of("text", "Hi."), json(r), "json, the default");
        assertEquals(List.of(ASR + "|1600|16000|null"), fake.heard, "mono, at its own rate, with no language");
        assertEquals(List.of("TRANSCRIPTION:" + ASR), fake.loaded);
        assertTrue(logged.contains("loading " + ASR + " for transcription"), logged.toString());
        assertEquals(true, get(listed(ASR), "loaded"));

        var text = transcribe(ASR, "text");
        assertEquals(200, text.statusCode(), text.body());
        assertEquals("Hi.\n", text.body());
        assertTrue(text.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"), text.headers().toString());

        var verbose = transcribe(ASR, "verbose_json");
        assertEquals(200, verbose.statusCode(), verbose.body());
        var v = (Map<?, ?>) json(verbose);
        assertEquals(Set.of("task", "language", "duration", "text"), v.keySet(), "no segments or words: " + verbose.body());
        assertEquals("transcribe", v.get("task"));
        assertNull(v.get("language"), "Qwen3-ASR doesn't say the language");
        assertEquals(0.1, ((Number) v.get("duration")).doubleValue(), 1e-9);
        assertEquals("Hi.", v.get("text"));

        // Whisper's verbose_json keeps its segments and words, beside it
        var whisper = transcribe(TRANSCRIPTION, "verbose_json");
        assertEquals(200, whisper.statusCode(), whisper.body());
        assertTrue(((Map<?, ?>) json(whisper)).keySet().containsAll(Set.of("segments", "words")), whisper.body());
        assertEquals(1, fake.loaded.stream().filter(k -> k.equals("TRANSCRIPTION:" + ASR)).count(), "loaded once");
    }

    /**
     * What Qwen3-ASR can't give or take is a 400 naming why, on the field, before the audio is decoded or the model
     * found with its files, loaded or called: subtitles and timestamp_granularities need times, it detects the
     * language itself, and it takes no prompt. Whisper takes them all.
     */
    @Test void whatNeedsTimesOrAWhisperOptionIsRefusedForQwen3Asr() throws Exception {
        onDisk(ASR);
        onDisk("lfm3-audio-asr");
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), false);
        Map<String, List<FornaxServerTest.FormPart>> refused = new java.util.LinkedHashMap<>();
        refused.put("response_format", List.of(FornaxServerTest.FormPart.field("response_format", "srt")));
        refused.put("response_format ", List.of(FornaxServerTest.FormPart.field("response_format", "vtt")));
        refused.put("timestamp_granularities", List.of(FornaxServerTest.FormPart.field("response_format", "verbose_json"),
                FornaxServerTest.FormPart.field("timestamp_granularities[]", "word")));
        refused.put("timestamp_granularities ", List.of(FornaxServerTest.FormPart.field("timestamp_granularities", "segment")));
        refused.put("language", List.of(FornaxServerTest.FormPart.field("language", "en")));
        refused.put("prompt", List.of(FornaxServerTest.FormPart.field("prompt", "Fornax, ggml")));
        String whisper = "a Whisper model (whisper-large-v3-turbo, whisper-base.en)";
        Map<String, String> why = Map.of(
                "response_format", ASR + " gives text alone, with no times: response_format srt needs " + whisper,
                "response_format ", ASR + " gives text alone, with no times: response_format vtt needs " + whisper,
                "timestamp_granularities", ASR + " gives text alone, with no times: timestamp_granularities needs " + whisper,
                "timestamp_granularities ", ASR + " gives text alone, with no times: timestamp_granularities needs " + whisper,
                "language", ASR + " detects the language itself and takes none: language is for "
                        + "whisper-large-v3-turbo, whisper-base.en, lfm3-audio-asr",
                "prompt", ASR + " takes no prompt: prompt is for " + whisper);
        for (var q : refused.entrySet()) {
            List<FornaxServerTest.FormPart> fields = new java.util.ArrayList<>(List.of(FornaxServerTest.FormPart.field("model", ASR)));
            fields.addAll(q.getValue());
            var r = transcribe(fields);
            assertEquals(400, r.statusCode(), q.getKey() + ": " + r.body());
            assertEquals(q.getKey().strip(), get(json(r), "error", "param"), r.body());
            assertTrue(((String) get(json(r), "error", "message")).startsWith(why.get(q.getKey())), r.body());
        }
        // LFM3-Audio's prompt takes a language (#608), but only one it knows: another is refused before anything loads
        var unknown = transcribe(List.of(FornaxServerTest.FormPart.field("model", "lfm3-audio-asr"),
                FornaxServerTest.FormPart.field("language", "xx")));
        assertEquals(400, unknown.statusCode(), unknown.body());
        assertEquals("language", get(json(unknown), "error", "param"), unknown.body());
        assertTrue(((String) get(json(unknown), "error", "message")).startsWith("lfm3-audio-asr doesn't know the language xx: it knows "),
                unknown.body());
        assertEquals(List.of(), fake.heard, "nothing transcribed");
        assertEquals(List.of(), fake.loaded, "nothing loaded");

        // Whisper takes each of them
        for (String format : List.of("srt", "vtt")) assertEquals(200, transcribe(TRANSCRIPTION, format).statusCode(), format);
        var w = transcribe(List.of(FornaxServerTest.FormPart.field("model", TRANSCRIPTION),
                FornaxServerTest.FormPart.field("language", "en"), FornaxServerTest.FormPart.field("prompt", "Fornax"),
                FornaxServerTest.FormPart.field("timestamp_granularities[]", "word")));
        assertEquals(200, w.statusCode(), w.body());
    }

    /**
     * LFM3-Audio's prompt names the language spoken (#608): the route passes a {@code language} through to it, a code or
     * a name, and "auto" as none, as in-process and {@code fornax transcribe --language} do; Qwen3-ASR's is still refused
     * (above).
     */
    @Test void lfm3AudioTakesALanguage() throws Exception {
        onDisk("lfm3-audio-asr");
        start(LocalRuntime.Loading.ON_REQUEST, List.of(), false);
        for (String language : List.of("de", "German", "auto")) {
            var r = transcribe(List.of(FornaxServerTest.FormPart.field("model", "lfm3-audio-asr"),
                    FornaxServerTest.FormPart.field("language", language)));
            assertEquals(200, r.statusCode(), language + ": " + r.body());
            assertEquals("Hi.", get(json(r), "text"), r.body());
        }
        assertEquals(3, fake.heard.size(), fake.heard.toString());
        assertTrue(fake.heard.get(0).startsWith("lfm3-audio-asr|") && fake.heard.get(0).endsWith("|de"), fake.heard.toString());
        assertTrue(fake.heard.get(1).endsWith("|German"), fake.heard.toString());
        // a blank one is none, as for Whisper; verbose_json's language is null, as the model doesn't say what it heard
        var blank = transcribe(List.of(FornaxServerTest.FormPart.field("model", "lfm3-audio-asr"),
                FornaxServerTest.FormPart.field("language", " "), FornaxServerTest.FormPart.field("response_format", "verbose_json")));
        assertEquals(200, blank.statusCode(), blank.body());
        assertTrue(((Map<?, ?>) json(blank)).containsKey("language"), blank.body());
        assertNull(get(json(blank), "language"), blank.body());
        assertTrue(fake.heard.get(3).endsWith("|null"), fake.heard.toString());
        // a NUL never reaches the prompt: a 400 on language, nothing heard
        var nul = transcribe(List.of(FornaxServerTest.FormPart.field("model", "lfm3-audio-asr"),
                FornaxServerTest.FormPart.field("language", "de\u0000")));
        assertEquals(400, nul.statusCode(), nul.body());
        assertEquals("language", get(json(nul), "error", "param"), nul.body());
        assertEquals(4, fake.heard.size(), fake.heard.toString());
    }

    /**
     * With models loaded only when told to, a transcription with Qwen3-ASR not loaded is the 409 every request gets,
     * saying its size as the listing does, and loads nothing; once /load has loaded it, the request is served.
     */
    @Test void explicitRefusesQwen3AsrNotLoadedAndNeverLoadsIt() throws Exception {
        onDisk(ASR);
        explicit();
        var r = transcribe(ASR, "json");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("model_not_loaded", get(json(r), "error", "code"));
        assertEquals(ASR, get(json(r), "id"));
        long size = ((Number) get(json(r), "size_bytes")).longValue();
        assertEquals(size, ((Number) get(listed(ASR), "size_bytes")).longValue(), "the listing says the same");
        assertEquals(List.of(), fake.loaded, "nothing loaded");
        assertEquals(List.of(), fake.heard);

        assertEquals(200, post("/v1/models/" + ASR + "/load").statusCode());
        var served = transcribe(ASR, "json");
        assertEquals(200, served.statusCode(), served.body());
        assertEquals(List.of("TRANSCRIPTION:" + ASR), fake.loaded);
    }
}
