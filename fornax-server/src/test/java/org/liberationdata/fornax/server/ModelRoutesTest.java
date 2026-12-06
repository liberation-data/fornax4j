package org.liberationdata.fornax.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.MemoryReader;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.PullListener;
import org.liberationdata.fornax.internal.LoadListener;
import org.liberationdata.fornax.internal.Stopper;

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
import static org.liberationdata.fornax.Json.get;

/**
 * {@code POST /v1/models/{id}/load}, {@code /unload}, {@code /pin} and {@code DELETE /v1/models/{id}/pin}, over the
 * server's own engines and pool with a provider that loads nothing ({@link ProviderEnginesTest.Fake}). Four catalogue
 * models are "downloaded" (files of a header), each counted as 300 MB in the 1 GB budget, whose pin cap is half of it:
 * three fit, and one pinned beside another doesn't. The machine is a made-up one ({@link #machine}), a 16 GiB one with
 * 6 GiB free, whose floor is 4 GiB: what the routes do doesn't hang on the memory free where the test runs.
 */
class ModelRoutesTest {
    static final String KEY = "the-key";
    static final long MB = 1L << 20;
    static final String CHAT = "qwen3-0.6b", IMAGE = "flux2-klein", SPEECH = "kokoro", TRANSCRIPTION = "whisper-base.en";

    @TempDir Path dir;
    private ProviderEnginesTest.Fake fake;
    private ProviderEngines engines;
    private FornaxServer server;
    private final List<String> logged = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    /** Writes the made-up machine's /proc/meminfo: 16 GiB, of which {@code availableBytes} is free. */
    private void free(long availableBytes) throws Exception {
        Path meminfo = dir.resolve("machine/proc/meminfo");
        Files.createDirectories(meminfo.getParent());
        Files.writeString(meminfo, "MemTotal: " + (16L << 20) + " kB\nMemAvailable: " + (availableBytes >> 10) + " kB\n");
    }

    @BeforeEach void start() throws Exception {
        free(6L << 30);
        for (String id : List.of(CHAT, IMAGE, SPEECH, TRANSCRIPTION))
            for (var p : ModelCatalog.require(id).parts()) {
                Path f = dir.resolve("models").resolve(p.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, ProviderEnginesTest.header(1024));
            }
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new ModelFolders(List.of(dir.resolve("models")))).offline(true).build();
        LocalProvider.Factory factory = (config, shared) -> fake = new ProviderEnginesTest.Fake(shared);
        engines = new ProviderEngines(ProviderEnginesTest.settings(hub, List.of(), 0, 1, PullListener.NONE, logged::add, false),
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory), MemoryReader.linux(dir.resolve("machine")));
        fake.extra = f -> 300 * MB;
        server = FornaxServer.builder().port(0).engines(engines).apiKey(KEY).log(logged::add).build().start();
    }

    @AfterEach void stop() { server.close(); }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).header("Authorization", "Bearer " + KEY);
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        return http.send(request(path).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path) throws Exception { return send("POST", path); }

    private static Object json(HttpResponse<String> r) { return org.liberationdata.fornax.Json.parse(r.body()); }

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
     * An explicit load unloads nothing to make room: one that doesn't fit is a 409 that says what it needs, what is
     * free and which models hold the rest, and the body says the model and that it isn't pinned.
     */
    @Test void aLoadThatDoesntFitIsA409NamingTheHolders() throws Exception {
        for (String m : List.of(CHAT, IMAGE, SPEECH)) assertEquals(200, post("/v1/models/" + m + "/load").statusCode());
        var r = post("/v1/models/" + TRANSCRIPTION + "/load");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.startsWith(TRANSCRIPTION + " needs 0.3 GB"), message);
        for (String m : List.of(CHAT, IMAGE, SPEECH)) assertTrue(message.contains(m + " (loaded, "), message);
        assertTrue(message.contains("Nothing is unloaded"), message);
        assertFalse(r.body().contains("CHAT:"), "named by id, not pool key: " + r.body());
        assertEquals(TRANSCRIPTION, get(json(r), "id"));
        assertEquals(false, get(json(r), "pinned"));
        assertEquals("false", r.headers().firstValue("x-should-retry").orElseThrow());
        assertEquals(Set.of("CHAT:" + CHAT, "IMAGE:" + IMAGE, "SPEECH:" + SPEECH), loaded(), "nothing unloaded for it");
    }

    /**
     * A load that fits in the budget but would leave the machine less than its free-memory floor (4 GiB on a 16 GiB
     * machine) is a 409 that says so, and nothing is loaded; with more free, it loads.
     */
    @Test void aLoadThatWouldBreakTheFloorIsA409() throws Exception {
        free((4L << 30) + 100 * MB);   // 0.3 GB more would leave under 4 GiB
        var r = post("/v1/models/" + CHAT + "/load");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.contains("under the 4 GB kept for the rest of it"), message);
        assertEquals(false, get(json(r), "pinned"));
        assertEquals(409, post("/v1/models/" + CHAT + "/pin").statusCode(), "a pin is held to it too");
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
        for (var mp : List.of(List.of("POST", "load"), List.of("POST", "unload"), List.of("POST", "pin"), List.of("DELETE", "pin"))) {
            var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models/" + CHAT + "/" + mp.get(1)))
                    .method(mp.get(0), HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, r.statusCode(), mp + ": " + r.body());
            assertEquals("invalid_api_key", get(json(r), "error", "code"));
        }
        assertEquals(List.of(), fake.loaded);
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
        LocalProvider.Factory factory = (config, shared) -> new ProviderEnginesTest.Fake(shared);
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new ModelFolders(List.of(dir.resolve("models")))).offline(true).build();
        try (var e = new ProviderEngines(ProviderEnginesTest.settings(hub, List.of("qwen3-4b"), 0, 1, PullListener.NONE,
                s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory))) {
            for (var action : List.of(Engines.Action.LOAD, Engines.Action.PIN)) {
                var x = assertThrows(ApiError.class, () -> e.manage("qwen3-4b", action));
                assertEquals(404, x.status);
                assertEquals("model_not_found", x.code);
                assertTrue(x.getMessage().startsWith("no model qwen3-4b on disk here: it isn't downloaded"), x.getMessage());
                assertTrue(x.getMessage().contains("fornax pull qwen3-4b"), x.getMessage());
            }
            for (var action : List.of(Engines.Action.UNLOAD, Engines.Action.UNPIN))
                assertEquals(404, assertThrows(ApiError.class, () -> e.manage("qwen3-4b", action)).status);
            assertFalse(e.runtime().models().downloaded("qwen3-4b", org.liberationdata.fornax.api.Capability.CHAT));
            assertTrue(e.runtime().pool().entries().isEmpty(), "nothing loaded");
        }
    }

    /**
     * An image set that edits a picture, which no route here takes (/v1/images/generations refuses it, and it is listed
     * with no capabilities), is a 400 on {@code model} to load or pin, as the request's own refusal says: it would only
     * hold memory. Nothing is loaded.
     */
    @Test void aModelNoRouteHereRunsIsA400ToLoadOrPin() throws Exception {
        String edit = "qwen-image-edit";
        for (var p : ModelCatalog.require(edit).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, ProviderEnginesTest.header(1024));
        }
        for (String action : List.of("load", "pin")) {
            var r = post("/v1/models/" + edit + "/" + action);
            assertEquals(400, r.statusCode(), action + ": " + r.body());
            assertEquals("model", get(json(r), "error", "param"));
            assertTrue(((String) get(json(r), "error", "message")).contains("edits an image"), r.body());
            assertEquals(edit, get(json(r), "id"));
            assertEquals(false, get(json(r), "pinned"));
        }
        assertEquals(List.of(), fake.loaded);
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
            for (String m : List.of(IMAGE, SPEECH)) assertEquals(200, post("/v1/models/" + m + "/load").statusCode());
            var r409 = post("/v1/models/" + TRANSCRIPTION + "/load");   // the 1 GB budget holds three
            assertEquals(409, r409.statusCode(), r409.body());
            assertTrue(((String) get(json(r409), "error", "message")).contains(CHAT + " (in use, 0.3 GB)"), r409.body());
        } finally { gate.countDown(); }
        assertEquals(200, load.get(10, TimeUnit.SECONDS).statusCode());
    }
}
