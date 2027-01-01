package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.ContextLengthException;
import org.fornax4j.api.UnexpectedReplyException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Loading, unloading and pinning a model with a Fornax4j Server: on the server, through its model routes (fornax-api's
 * {@code Fornax.load}, {@code unload}, {@code pin}, {@code unpin}), by the server's own name for the model; its
 * refusals in its words under its name; and the placement's {@code load} feature as the server's health says it.
 * Against {@link StubFornaxServer}: no network, no engine, no real model.
 */
class ServerLoadTest {
    static final String DOWNLOADING = "acme/downloading-GGUF:Q4_K_M";
    static final String FAILED = "acme/failed-GGUF:Q4_K_M";
    static final String OTHER = "acme/other-GGUF:Q4_K_M";
    static final String EMBEDDER = "qwen3-embedding-0.6b";

    @TempDir Path dir;
    private StubFornaxServer remote;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        remote = new StubFornaxServer();
        // the catalogue's set as a server may spell it, and a reference
        remote.served = Map.of("Qwen3-0.6B", List.of("chat"), OTHER, List.of("chat"), "Qwen3-VL-4B", List.of("chat", "vision"),
                EMBEDDER, List.of("embedding"));
        remote.downloading.put(DOWNLOADING, new long[] {250, 1000});
        remote.downloadErrors.put(FAILED, Json.obj("code", "hub_access_denied", "message", "no access"));
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        serve(new Placement(remote.url(), null, true, false));   // hosted: FORNAX_LOCAL=off, the host's server
    }

    private void serve(Placement placement) throws Exception {
        if (server != null) server.stop();
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null, placement);
        server.start(() -> null);
    }

    private final Duration manageTimeout = Placement.manageTimeout;

    @AfterEach void stop() {
        Placement.manageTimeout = manageTimeout;
        server.stop();
        studio.close();
        remote.close();
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> ok(String path, String id) throws Exception {
        var r = post(path, Json.write(Json.obj("id", id)));
        assertEquals(200, r.statusCode(), path + ": " + r.body());
        return Json.object(r.body());
    }

    private Map<String, Object> get(String path) throws Exception {
        var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return Json.object(r.body());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> listed(String id) throws Exception {
        for (Object o : Json.list(get("/api/models"), "models"))
            if (id.equals(((Map<String, Object>) o).get("id"))) return (Map<String, Object>) o;
        fail("not listed: " + id);
        return null;
    }

    private Object feature() throws Exception {
        @SuppressWarnings("unchecked") var features = (Map<String, Object>) get("/api/placement").get("features");
        return features.get("load");
    }

    @Test void aLoadGoesToTheServerByItsOwnNameAndTheListingSaysLoaded() throws Exception {
        var r = ok("/api/models/load", "chat:qwen3-0.6b");
        assertEquals(Json.obj("id", "chat:qwen3-0.6b", "loaded", true, "loadSeconds", null, "pinned", false, "underway", false,
                "server", remote.url()), r);
        assertEquals(List.of("load Qwen3-0.6B"), remote.manages, "the server's spelling of the catalogue set");
        assertEquals(true, listed("chat:qwen3-0.6b").get("loaded"));
        assertFalse(studio.isLoaded("chat:qwen3-0.6b"), "nothing loaded on this computer");

        var u = ok("/api/models/unload", "chat:qwen3-0.6b");
        assertEquals(true, u.get("unloaded"));
        assertEquals(false, listed("chat:qwen3-0.6b").get("loaded"));
        assertEquals(List.of("load Qwen3-0.6B", "unload Qwen3-0.6B"), remote.manages);
    }

    @Test void aVisionModelAndAReferenceLoadByTheServersNames() throws Exception {
        ok("/api/models/load", "vision:qwen3-vl-4b");
        ok("/api/models/load", "chat:" + OTHER);
        assertEquals(List.of("load Qwen3-VL-4B", "load " + OTHER), remote.manages);
        assertEquals(true, listed("chat:qwen3-vl-4b").get("loaded"), "one model on the server, listed as both kinds");
    }

    /** fornax-studio#102: an embedder is loaded on the server for its other clients, as a chat model is. */
    @Test void anEmbeddingModelLoadsUnloadsAndPinsOnTheServer() throws Exception {
        String id = "embedding:" + EMBEDDER;
        assertEquals("embedding", listed(id).get("kind"));
        var r = ok("/api/models/load", id);
        assertEquals(Json.obj("id", id, "loaded", true, "loadSeconds", null, "pinned", false, "underway", false,
                "server", remote.url()), r);
        assertEquals(true, listed(id).get("loaded"));
        assertEquals(true, ok("/api/models/unload", id).get("unloaded"));
        assertEquals(false, listed(id).get("loaded"));

        var p = ok("/api/models/pin", id);
        assertEquals(true, p.get("pinned"));
        assertEquals(true, p.get("loaded"), "a pin loads it first");
        assertEquals(true, listed(id).get("pinned"));
        assertEquals(false, ok("/api/models/unpin", id).get("pinned"));
        assertEquals(true, listed(id).get("loaded"), "an unpinned embedder stays loaded");
        assertEquals(List.of("load " + EMBEDDER, "unload " + EMBEDDER, "pin " + EMBEDDER, "unpin " + EMBEDDER), remote.manages,
                "by the server's own name");
        assertFalse(studio.isLoaded(id), "nothing loaded on this computer");
    }

    @Test void anEmbedderIsLoadedOnlyAsOneAndOnlyByOneThatEmbeds() throws Exception {
        // a chat model the server has, named as an embedder: the server serves no embedder by that name
        var r = post("/api/models/load", "{\"id\": \"embedding:qwen3-0.6b\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
        // the embedder named as a chat model: the listing gives no chat model of that id
        r = post("/api/models/load", "{\"id\": \"chat:" + EMBEDDER + "\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
        assertEquals(400, post("/api/models/pin", "{\"id\": \"embedding:\"}").statusCode(), "no name");
        assertEquals(List.of(), remote.manages);
    }

    /** A model the server lists, but not as the id's kind, isn't unloaded or unpinned by its name as one not listed is. */
    @Test void anUnloadOrUnpinByTheWrongKindDoesntReachTheModel() throws Exception {
        for (String path : List.of("/api/models/unload", "/api/models/unpin")) {
            for (String id : List.of("chat:" + EMBEDDER, "embedding:qwen3-0.6b")) {
                var r = post(path, Json.write(Json.obj("id", id)));
                assertEquals(409, r.statusCode(), path + " " + id + ": " + r.body());
                assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
            }
        }
        assertEquals(List.of(), remote.manages);
    }

    /** One model the server serves both to chat and to embed: listed as each, and either id reaches it by its name. */
    @Test void aModelThatChatsAndEmbedsIsListedAndLoadedAsEither() throws Exception {
        remote.served = new java.util.HashMap<>(remote.served);
        remote.served.put(OTHER, List.of("chat", "embedding"));
        assertEquals("chat", listed("chat:" + OTHER).get("kind"));
        assertEquals("embedding", listed("embedding:" + OTHER).get("kind"));
        ok("/api/models/load", "chat:" + OTHER);
        ok("/api/models/unload", "embedding:" + OTHER);
        assertEquals(List.of("load " + OTHER, "unload " + OTHER), remote.manages);
    }

    @Test void aPinLoadsAndKeepsItAndAnUnpinLetsItGo() throws Exception {
        var p = ok("/api/models/pin", "chat:qwen3-0.6b");
        assertEquals(true, p.get("pinned"));
        assertEquals(true, p.get("loaded"));
        assertEquals(true, listed("chat:qwen3-0.6b").get("pinned"));
        var u = ok("/api/models/unpin", "chat:qwen3-0.6b");
        assertEquals(false, u.get("pinned"));
        assertEquals(true, u.get("loaded"), "an unpinned model stays loaded");
        assertEquals(List.of("pin Qwen3-0.6B", "unpin Qwen3-0.6B"), remote.manages);
        // an unload unpins, as the server does it
        ok("/api/models/pin", "chat:qwen3-0.6b");
        ok("/api/models/unload", "chat:qwen3-0.6b");
        assertEquals(false, listed("chat:qwen3-0.6b").get("pinned"));
    }

    @Test void unloadingEveryModelLeavesThePinnedOnesUnlessIncludePinned() throws Exception {
        ok("/api/models/pin", "chat:qwen3-0.6b");
        ok("/api/models/load", "chat:" + OTHER);
        remote.manages.clear();
        var r = post("/api/models/unload", "{\"id\": \"*\"}");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of(OTHER), Json.object(r.body()).get("models"));
        assertEquals(Set.of("Qwen3-0.6B"), remote.loaded, "the pinned one stays");
        assertEquals(List.of("unload " + OTHER), remote.manages);

        r = post("/api/models/unload", "{\"id\": \"*\", \"includePinned\": true}");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(true, Json.object(r.body()).get("includePinned"));
        assertEquals(Set.of(), remote.loaded);
        assertEquals(Set.of(), remote.pinned, "unpinned too");
    }

    @Test void aModelDownloadingOrFailedIsRefusedHereWithNothingAskedOfTheServer() throws Exception {
        for (String id : List.of(DOWNLOADING, FAILED)) {
            for (String path : List.of("/api/models/load", "/api/models/pin")) {
                var r = post(path, Json.write(Json.obj("id", "chat:" + id)));
                assertEquals(409, r.statusCode(), r.body());
                var body = Json.object(r.body());
                assertEquals(ServerModels.MODEL_NOT_READY, body.get("code"));
                String error = (String) body.get("error");
                assertTrue(id.equals(DOWNLOADING) ? error.contains("is still downloading on " + remote.url())
                        : error.contains("download on " + remote.url() + " failed"), error);
                assertFalse(error.contains("no access"), "none of the server's words, in Studio's: " + error);
            }
        }
        assertEquals(List.of(), remote.manages);
        var r = post("/api/models/load", "{\"id\": \"chat:acme/nowhere-GGUF:Q4_K_M\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
        // an image model this server doesn't serve: not served, as any kind (#558)
        r = post("/api/models/load", "{\"id\": \"image:flux2-klein\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
        // a video model this server doesn't serve: not served, as any kind (#1206)
        r = post("/api/models/load", "{\"id\": \"video:ltx-2.5-distilled\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
    }

    /** By fornax-api's type, each refusal's code; its words always under the server's name, whatever they say. */
    @Test void theServersRefusalsAreItsWordsUnderItsName() throws Exception {
        String impostor = "Studio: loaded fine";
        Object[][] cases = {
                {409, "{\"error\": {\"message\": \"" + impostor + "\", \"code\": \"insufficient_memory\"}, \"needed_bytes\": 9}",
                        Placement.REFUSED_NO_ROOM},
                {404, "{\"error\": {\"message\": \"" + impostor + "\", \"code\": \"model_not_found\"}}", Placement.REFUSED_NOT_FOUND},
                {400, "{\"error\": {\"message\": \"" + impostor + "\", \"param\": \"model\"}}", Placement.REFUSED_MODEL},
                {400, "{\"error\": {\"message\": \"" + impostor + "\"}}", Placement.REFUSED_REQUEST},
        };
        for (Object[] c : cases) {
            remote.manageStatus = (int) c[0];
            remote.manageBody = (String) c[1];
            for (String path : List.of("/api/models/load", "/api/models/pin", "/api/models/unload", "/api/models/unpin")) {
                var r = post(path, "{\"id\": \"chat:qwen3-0.6b\"}");
                assertEquals(409, r.statusCode(), path + " " + r.body());
                var expected = Json.obj("error", "the server (" + remote.url() + "): " + impostor, "code", c[2], "server", remote.url());
                // no room carries the server's figures: what it needs, and what refused it; what is free, not said,
                // is left out rather than shown as 0
                if (c[2].equals(Placement.REFUSED_NO_ROOM))
                    expected.putAll(Json.obj("neededBytes", 9L, "limit", "budget"));
                assertEquals(expected, Json.object(r.body()), path);
            }
        }
    }

    @Test void aServerThatFailsOrRefusesTheKeyIsA502NamingIt() throws Exception {
        remote.manageStatus = 503;
        remote.manageBody = "{\"error\": {\"message\": \"Studio: all well\", \"code\": \"model_failed\"}}";
        var r = post("/api/models/load", "{\"id\": \"chat:qwen3-0.6b\"}");
        assertEquals(502, r.statusCode(), r.body());
        assertEquals("the server (" + remote.url() + "): Studio: all well", Json.object(r.body()).get("error"),
                "a model that failed to load there: the server's words, under its name");

        remote.manageStatus = 500;
        remote.manageBody = "{\"error\": {\"message\": \"" + StubFornaxServer.FAILURE + "\"}}";
        r = post("/api/models/load", "{\"id\": \"chat:qwen3-0.6b\"}");
        assertEquals(502, r.statusCode(), r.body());
        assertEquals("the server (" + remote.url() + "): " + StubFornaxServer.FAILURE, Json.object(r.body()).get("error"));

        remote.manageStatus = 401;
        remote.manageBody = "{\"error\": {\"message\": \"" + StubFornaxServer.REFUSAL + "\"}}";
        r = post("/api/models/unload", "{\"id\": \"chat:qwen3-0.6b\"}");
        assertEquals(502, r.statusCode(), r.body());
        assertEquals("the server refused the key (" + remote.url() + ")", Json.object(r.body()).get("error"));
    }

    @Test void aLoadTheServerHasntFinishedInTimeIsSaidToBeUnderWay() throws Exception {
        Placement.manageTimeout = Duration.ofMillis(200);
        var gate = new CountDownLatch(1);
        remote.manageGate = gate;
        try {
            var r = ok("/api/models/load", "chat:qwen3-0.6b");
            assertEquals(true, r.get("underway"));
            assertEquals(false, r.get("loaded"));
        } finally {
            gate.countDown();
        }
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!remote.loaded.contains("Qwen3-0.6B") && System.nanoTime() < end) Thread.sleep(20);
        assertEquals(true, listed("chat:qwen3-0.6b").get("loaded"), "the load went on there, not hung up on");
    }

    /** The placement's load feature, as the server's health says: it has the model routes when it names how it loads. */
    @Test void theLoadFeatureIsTheServersWhenItsHealthSaysHowItLoads() throws Exception {
        assertEquals("server", feature());
        remote.health = "{\"status\": \"ok\", \"load\": \"explicit\", \"downloads\": false}";
        assertEquals("server", feature(), "an explicit server loads when told to: from here, among others");

        remote.health = "{\"status\": \"ok\", \"downloads\": true}";
        assertEquals("off", feature(), "a server older than the model routes");
        for (String path : List.of("/api/models/load", "/api/models/unload", "/api/models/pin", "/api/models/unpin")) {
            var r = post(path, "{\"id\": \"chat:qwen3-0.6b\"}");
            assertEquals(409, r.statusCode(), r.body());
            assertEquals(Json.obj("error", remote.url() + " doesn't load models on request: it predates the model routes",
                    "code", Features.OFF_CODE, "feature", "load"), Json.object(r.body()), path);
        }
        remote.health = null;
        assertEquals("off", feature(), "a server without a health route has no model routes either");
        assertEquals(List.of(), remote.manages);
    }

    /** A health that can't be read (not JSON, or refused) says nothing either way: the load is tried, and goes through. */
    @Test void aServerWhoseHealthCantBeReadIsTried() throws Exception {
        remote.health = "not json";
        assertEquals("server", feature());
        assertEquals(200, post("/api/models/load", "{\"id\": \"chat:qwen3-0.6b\"}").statusCode());
    }

    @Test void aHealthRefusedForTheKeyIsTriedAndTheRefusalNamesTheServer() throws Exception {
        serve(new Placement(remote.url(), "fxk_wrong", true, false));
        remote.key = "fxk_right";
        assertEquals("server", feature());
        var r = post("/api/models/load", "{\"id\": \"chat:qwen3-0.6b\"}");
        assertEquals(502, r.statusCode(), r.body());
        assertEquals("the server refused the key (" + remote.url() + ")", Json.object(r.body()).get("error"));
    }

    @Test void thePlacementAsksTheServersHealthOnceForBothFlags() throws Exception {
        remote.paths.clear();
        get("/api/placement");
        assertEquals(List.of("/health"), remote.paths);
    }

    private Placement.Health health(String said, Placement p) {
        remote.health = said;
        return p.health();
    }

    /**
     * The health says whether a load or pin takes a context size ({@code "context_sizes": true}), for the context
     * picker: a server that doesn't say so, or has no health, is older than sizes; one that can't be read can't say.
     */
    @Test void theHealthSaysWhetherTheServerTakesContextSizes() {
        var p = new Placement(remote.url(), null, true, true);
        try {
            remote.health = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true, "
                    + "\"context_sizes\": true}";
            assertEquals(new Placement.Health(true, true, true), p.health());
            remote.health = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true}";
            assertEquals(new Placement.Health(true, true, false), p.health(), "a server from before sizes");
            remote.health = "{\"status\": \"ok\", \"load\": \"explicit\", \"downloads\": false, "
                    + "\"context_sizes\": \"yes\"}";
            assertEquals(new Placement.Health(false, true, false), p.health(), "only true says so");
            remote.health = null;
            assertEquals(new Placement.Health(false, false, false), p.health(), "no health route");
            // whether it makes videos (#1206): said only by a boolean, else not known, so that a clip is tried
            assertEquals(false, health("{\"status\": \"ok\", \"video\": false}", p).video(), "no ffmpeg there");
            assertEquals(true, health("{\"status\": \"ok\", \"video\": true}", p).video());
            for (String not : List.of("{\"status\": \"ok\"}", "{\"status\": \"ok\", \"video\": \"no\"}"))
                assertNull(health(not, p).video(), not);
            remote.health = "not json";
            assertEquals(Placement.Health.UNKNOWN, p.health());
        } finally {
            p.close();
        }
    }

    /**
     * /api/placement says what models run on the server, as its health's {@code devices} says (fornax4j#625): each
     * one's name, backend, type and label, strings only, cut short, at most {@link Placement#MOST_DEVICES}; none for a
     * server that doesn't say, says something else, or has no health.
     */
    @Test void thePlacementSaysTheDevicesModelsRunOnThere() throws Exception {
        String base = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true, \"context_sizes\": true";
        try {
            remote.health = base + ", \"devices\": [{\"name\": \"Vulkan0\", \"description\": \"AMD Radeon 8060S Graphics\","
                    + " \"backend\": \"Vulkan\", \"type\": \"integrated_gpu\", \"driver\": {\"name\": \"radv\", \"info\": \"Mesa\"},"
                    + " \"memory_total\": 75161927680, \"label\": \"AMD Radeon 8060S Graphics (Vulkan, radv Mesa, 70 GB)\"},"
                    + " {\"name\": \"CPU\", \"backend\": \"CPU\", \"type\": \"cpu\", \"label\": \"AMD RYZEN AI MAX+ 395 (CPU, 130 GB)\"},"
                    + " {\"name\": \"x\", \"label\": 7}, \"not a device\", {\"name\": 1, \"label\": \" BLAS \"}]}";
            assertEquals(List.of(
                    Json.obj("name", "Vulkan0", "backend", "Vulkan", "type", "integrated_gpu",
                            "label", "AMD Radeon 8060S Graphics (Vulkan, radv Mesa, 70 GB)"),
                    Json.obj("name", "CPU", "backend", "CPU", "type", "cpu", "label", "AMD RYZEN AI MAX+ 395 (CPU, 130 GB)"),
                    Json.obj("name", null, "backend", null, "type", null, "label", "BLAS")),
                    get("/api/placement").get("devices"), "a device without a label is left out, and nothing but strings taken");
            remote.health = base + ", \"devices\": [{\"label\": \"" + "x".repeat(500) + "\"}]}";
            var label = (String) ((Map<?, ?>) ((List<?>) get("/api/placement").get("devices")).get(0)).get("label");
            assertEquals(Placement.LONGEST_TEXT, label.length());
            assertTrue(label.endsWith("…"), label);
            remote.health = base + ", \"devices\": [{\"label\": \" \\t \"}, {\"label\": \"GPU\\nOK\\u001b[2J\\u0085!\"}]}";
            assertEquals(List.of(Json.obj("name", null, "backend", null, "type", null, "label", "GPU?OK?[2J?!")),
                    get("/api/placement").get("devices"), "a blank label is left out, and a control character can't break the line");
            remote.health = base + ", \"devices\": [" + String.join(", ", java.util.Collections.nCopies(40, "{\"label\": \"GPU\"}")) + "]}";
            assertEquals(Placement.MOST_DEVICES, ((List<?>) get("/api/placement").get("devices")).size());
            for (String unsaid : List.of(base + "}", base + ", \"devices\": \"Vulkan\"}", "not json")) {
                remote.health = unsaid;
                assertEquals(List.of(), get("/api/placement").get("devices"), unsaid);
            }
            remote.health = null;
            assertEquals(List.of(), get("/api/placement").get("devices"), "no health route");
        } finally {
            remote.health = base + "}";
        }
    }

    /**
     * The health's {@code idle_minutes} (fornax4j#542) is how long an unpinned model stays loaded unused there: a number of
     * minutes, a fraction for less than one, or null for a server that never unloads an idle model; /api/placement gives
     * it as {@code idleMinutes}. A server that doesn't say, or says something else, gives none, so nothing is said of it.
     */
    @Test void thePlacementSaysTheServersIdleTimeoutWhereItsHealthSaysIt() throws Exception {
        String base = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true, \"context_sizes\": true";
        try {
            remote.health = base + ", \"idle_minutes\": 15}";
            assertEquals(15.0, ((Number) get("/api/placement").get("idleMinutes")).doubleValue());
            remote.health = base + ", \"idle_minutes\": 0.5}";
            assertEquals(0.5, ((Number) get("/api/placement").get("idleMinutes")).doubleValue());
            remote.health = base + ", \"idle_minutes\": null}";
            var never = get("/api/placement");
            assertTrue(never.containsKey("idleMinutes"), "said, as never");
            assertNull(never.get("idleMinutes"));
            remote.health = base + ", \"idle_minutes\": 1e300}";   // as long as a number holds, still a number of minutes
            assertEquals(1e300, ((Number) get("/api/placement").get("idleMinutes")).doubleValue());
            for (String unsaid : List.of(base + "}", base + ", \"idle_minutes\": \"15\"}", base + ", \"idle_minutes\": -1}",
                    base + ", \"idle_minutes\": 0}", base + ", \"idle_minutes\": true}", base + ", \"idle_minutes\": 1e400}",
                    "not json")) {
                remote.health = unsaid;
                assertFalse(get("/api/placement").containsKey("idleMinutes"), unsaid);
            }
            remote.health = null;
            assertFalse(get("/api/placement").containsKey("idleMinutes"), "no health route");
        } finally {
            remote.health = base + "}";
        }
    }

    /** An unload or unpin isn't held back by a download: it goes to the server, by its name there, or the id's own. */
    @Test void anUnloadOrUnpinOfAModelNotReadyOrNotListedGoesToTheServer() throws Exception {
        remote.served = new java.util.HashMap<>(remote.served);
        remote.served.put(DOWNLOADING, List.of("chat"));   // so the stub answers its unload as the server would
        for (String path : List.of("/api/models/unload", "/api/models/unpin")) {
            assertEquals(200, post(path, Json.write(Json.obj("id", "chat:" + DOWNLOADING))).statusCode(), path);
            var gone = post(path, Json.write(Json.obj("id", "chat:acme/gone-GGUF:Q4_K_M")));
            assertEquals(409, gone.statusCode(), gone.body());
            assertEquals(Placement.REFUSED_NOT_FOUND, Json.object(gone.body()).get("code"), "the server's own 404, by its name");
        }
        assertEquals(List.of("unload " + DOWNLOADING, "unload acme/gone-GGUF:Q4_K_M", "unpin " + DOWNLOADING,
                "unpin acme/gone-GGUF:Q4_K_M"), remote.manages);
    }

    @Test void unloadingEveryModelAsksEachAndSaysTheFirstRefusal() throws Exception {
        ok("/api/models/load", "chat:qwen3-0.6b");
        ok("/api/models/load", "chat:" + OTHER);
        remote.manages.clear();
        remote.manageStatus = 404;
        remote.manageBody = "{\"error\": {\"message\": \"gone\", \"code\": \"model_not_found\"}}";
        var r = post("/api/models/unload", "{\"id\": \"*\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Json.obj("error", "the server (" + remote.url() + "): gone", "code", Placement.REFUSED_NOT_FOUND,
                "server", remote.url()), Json.object(r.body()));
        assertEquals(Set.of("unload Qwen3-0.6B", "unload " + OTHER), Set.copyOf(remote.manages), "each still asked");
    }

    /** A vision model goes to a server model that sees: a chat model of the same name isn't loaded for it. */
    @Test void aVisionLoadNeedsAModelThatSees() throws Exception {
        remote.served = Map.of("Qwen3-VL-4B", List.of("chat"));
        var r = post("/api/models/load", "{\"id\": \"vision:qwen3-vl-4b\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
        assertEquals(List.of(), remote.manages);
    }

    @Test void unloadingEveryModelSaysWhenTheServerHasntFinished() throws Exception {
        ok("/api/models/load", "chat:qwen3-0.6b");
        Placement.manageTimeout = Duration.ofMillis(200);
        var gate = new CountDownLatch(1);
        remote.manageGate = gate;
        try {
            var r = post("/api/models/unload", "{\"id\": \"*\"}");
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(true, Json.object(r.body()).get("underway"));
        } finally {
            gate.countDown();
        }
    }

    @Test void aServerSetInSettingsThatCantBeUsedIsAskedNothing() throws Exception {
        serve(Placement.of(Map.of("FORNAX_SERVER", "http://gpu-box:8080/", Placement.MARKER, "settings",
                "FORNAX_API_KEY", "fxk_secret-key")::get));
        for (String path : List.of("/api/models/load", "/api/models/pin", "/api/models/unpin", "/api/models/unload")) {
            for (String id : List.of("chat:qwen3-0.6b", "*")) {
                var r = post(path, Json.write(Json.obj("id", id)));
                assertEquals(409, r.statusCode(), path + " " + r.body());
                assertEquals(Placement.SERVER_UNUSABLE, Json.object(r.body()).get("code"));
                assertFalse(r.body().contains("fxk_"), "never the key");
            }
        }
        assertEquals(0, remote.requests.get());
    }

    @Test void withNoServerThereIsNoPin() throws Exception {
        serve(new Placement(null, null, false, true));
        assertEquals("local", feature());
        var r = post("/api/models/pin", "{\"id\": \"chat:qwen3-0.6b\"}");
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("Studio pins models on a Fornax4j Server only, not on this computer", Json.object(r.body()).get("error"));
        assertEquals(0, remote.requests.get(), "no server was asked");
    }

    // ---- a context size (fornax-studio#103) ----

    private HttpResponse<String> sized(String path, String id, Object contextLength) throws Exception {
        return post(path, Json.write(Json.obj("id", id, "contextLength", contextLength)));
    }

    @Test void listsEachChatModelsContextAndWindowAndWhetherItTakesASize() throws Exception {
        var chat = listed("chat:qwen3-0.6b");
        assertEquals(true, chat.get("takesContext"));
        assertEquals(8192, ((Number) chat.get("contextLength")).intValue(), "what a load without a size gives it");
        assertEquals(40960, ((Number) chat.get("maxContextLength")).intValue());
        // a vision model's is the caller's too; an embedding model's isn't, nor is it listed with one
        assertEquals(true, listed("vision:qwen3-vl-4b").get("takesContext"));
        var embedder = listed("embedding:" + EMBEDDER);
        assertEquals(false, embedder.get("takesContext"));
        assertNull(embedder.get("contextLength"));
        assertNull(embedder.get("maxContextLength"));
    }

    /**
     * A server from before sizes (its health doesn't say {@code "context_sizes": true}: 0.3.8 and older) refuses a load,
     * pin or estimate with one, so none of its models takes one: Load and Pin offer no size, and load at its default
     * (fornax-studio#177). Its context is still listed, for the row.
     */
    @Test void aServerFromBeforeSizesListsNoModelAsTakingOne() throws Exception {
        String before = remote.health;
        try {
            for (String health : List.of("{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true}",
                    "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true, \"context_sizes\": \"yes\"}",
                    "not json")) {
                remote.health = health;
                var chat = listed("chat:qwen3-0.6b");
                assertEquals(false, chat.get("takesContext"), health);
                assertEquals(false, listed("vision:qwen3-vl-4b").get("takesContext"), health);
                assertEquals(8192, ((Number) chat.get("contextLength")).intValue(), "still listed, for the row: " + health);
            }
            remote.health = null;
            assertEquals(false, listed("chat:qwen3-0.6b").get("takesContext"), "no health route");
            remote.health = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true}";
            var r = post("/api/models/load", Json.write(Json.obj("id", "chat:qwen3-0.6b")));
            assertEquals(200, r.statusCode(), "a load without a size, at the server's default: " + r.body());
        } finally {
            remote.health = before;
        }
        assertEquals(true, listed("chat:qwen3-0.6b").get("takesContext"), "a server that says so");
    }

    @Test void loadsAndPinsWithTheSizeChosenAndListsItLoadedWithIt() throws Exception {
        var r = sized("/api/models/load", "chat:qwen3-0.6b", 32768);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of("load Qwen3-0.6B"), remote.manages);
        assertEquals(List.of(32768), remote.manageContexts);
        assertEquals(32768, ((Number) listed("chat:qwen3-0.6b").get("contextLength")).intValue());

        r = sized("/api/models/pin", "chat:" + OTHER.toLowerCase(), 16384);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(16384, remote.manageContexts.get(1));
        // a load or pin without one sends none, as a server from before sizes takes it
        ok("/api/models/pin", "chat:qwen3-0.6b");
        ok("/api/models/unpin", "chat:qwen3-0.6b");
        assertEquals(List.of(32768, 16384, 0, 0), remote.manageContexts);
    }

    @Test void aSizePastTheWindowIsTheServersFourHundredWithTheWindow() throws Exception {
        var r = sized("/api/models/load", "chat:qwen3-0.6b", 65536);
        assertEquals(400, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals(Placement.REFUSED_CONTEXT_TOO_LARGE, body.get("code"));
        assertEquals(40960, ((Number) body.get("maxContextLength")).intValue());
        assertTrue(((String) body.get("error")).contains("40960"), "the server's words");
        assertEquals(remote.url().replaceAll("/$", ""), ((String) body.get("server")).replaceAll("/$", ""));
    }

    @Test void aSizeForAModelThatTakesNoneIsRefused() throws Exception {
        var r = sized("/api/models/load", "embedding:" + EMBEDDER, 8192);
        assertEquals(400, r.statusCode(), r.body());
        assertEquals(Placement.REFUSED_CONTEXT_UNSUPPORTED, Json.object(r.body()).get("code"));
        assertNull(Json.object(r.body()).get("maxContextLength"));
    }

    /** A server older than context sizes doesn't say it takes them: a size for it is refused here, nothing sent. */
    @Test void aSizeForAServerOlderThanSizesIsRefusedWithNothingSent() throws Exception {
        remote.health = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true}";
        var r = sized("/api/models/load", "chat:qwen3-0.6b", 32768);
        assertEquals(400, r.statusCode(), r.body());
        assertEquals(Placement.REFUSED_CONTEXT_UNSUPPORTED, Json.object(r.body()).get("code"));
        assertTrue(((String) Json.object(r.body()).get("error")).startsWith("fornax-api, with the server (" + remote.url() + "): "),
                "fornax-api's words, nothing having been sent: " + r.body());
        assertFalse(remote.paths.stream().anyMatch(p -> p.endsWith("/load")), remote.paths.toString());
    }

    /** A size past a window the server doesn't give is still too large, by its code, not unsupported for want of the figure. */
    @Test void aSizePastAnUnknownWindowIsTooLargeWithoutTheWindow() {
        try (var p = new Placement(remote.url(), null, true, false)) {
            var r = (Placement.ServerRefusal) p.refusal(
                    new ContextLengthException("trained for less", ContextLengthException.Reason.CONTEXT_TOO_LARGE, -1));
            assertEquals(Placement.REFUSED_CONTEXT_TOO_LARGE, r.code);
            assertEquals(400, r.status);
            assertNull(r.details.get("maxContextLength"));
        }
    }

    /** A reply fornax-api couldn't read, to a model route, is fornax-api's words naming the server, not the server's. */
    @Test void aReplyFornaxApiCouldntReadIsSaidAsFornaxApis() {
        try (var p = new Placement(remote.url(), null, true, false)) {
            var e = p.refusal(new UnexpectedReplyException(remote.url() + "/v1", "answered with something that isn't JSON"));
            assertEquals(Placement.ServerFailure.class, e.getClass());
            assertEquals("fornax-api, with the server (" + remote.url() + "): " + remote.url() + "/v1 answered with something that isn't JSON",
                    e.getMessage());
        }
    }

    /** A prompt longer than the model's context is the chat's error event with its code, for the page to offer a larger one. */
    @Test void aPromptLongerThanTheContextIsAnErrorEventWithItsCode() throws Exception {
        remote.chatStatus = 400;
        remote.chatBody = "{\"error\": {\"message\": \"prompt (17173 tokens) exceeds context 8192\", "
                + "\"type\": \"invalid_request_error\", \"param\": \"messages\", \"code\": \"context_length_exceeded\"}}";
        var error = chatError();
        assertEquals(StudioServer.CONTEXT_FULL, error.get("code"));
        assertTrue(((String) error.get("message")).contains("exceeds context 8192"), error.toString());

        remote.chatBody = "{\"error\": {\"message\": \"no messages\", \"type\": \"invalid_request_error\"}}";
        assertNull(chatError().get("code"), "another refusal has none");
    }

    /** The error event of a chat with the stub's model. */
    private Map<String, Object> chatError() throws Exception {
        var r = post("/api/chat", Json.write(Json.obj("model", "chat:qwen3-0.6b",
                "messages", List.of(Json.obj("role", "user", "content", "Hi")))));
        String[] events = r.body().split("\n\n");
        for (String e : events) {
            if (e.contains("event: error")) return Json.object(e.substring(e.indexOf("data: ") + 6).trim());
        }
        return fail("no error event: " + r.body());
    }

    @Test void anotherSizeThanTheModelHasIsAConflictWithTheSizeItHas() throws Exception {
        assertEquals(200, sized("/api/models/load", "chat:qwen3-0.6b", 16384).statusCode());
        var r = sized("/api/models/load", "chat:qwen3-0.6b", 32768);
        assertEquals(409, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals(Placement.REFUSED_CONTEXT_MISMATCH, body.get("code"));
        assertEquals(16384, ((Number) body.get("contextLength")).intValue());
    }

    @Test void noRoomCarriesTheServersFigures() throws Exception {
        remote.availableBytes = 2L << 30;
        var r = sized("/api/models/load", "chat:qwen3-0.6b", 40960);
        assertEquals(409, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals(Placement.REFUSED_NO_ROOM, body.get("code"));
        assertEquals(StubFornaxServer.memory(40960), ((Number) body.get("neededBytes")).longValue());
        assertEquals(2L << 30, ((Number) body.get("availableBytes")).longValue());
        assertEquals(24L << 30, ((Number) body.get("budgetBytes")).longValue());
        assertEquals(40960, ((Number) body.get("maxContextLength")).intValue());
        assertNull(body.get("pinCapBytes"), "a refusal for the budget, not the pin cap");
        assertEquals("budget", body.get("limit"));
    }

    @Test void aContextLengthThatIsntAWholeNumberOfTokensIsRefusedBeforeTheServerIsAsked() throws Exception {
        for (Object bad : List.of(0, -1, 1.5, "8192", 3e9)) {
            var r = sized("/api/models/load", "chat:qwen3-0.6b", bad);
            assertEquals(400, r.statusCode(), bad + ": " + r.body());
        }
        // null is none: the default
        assertEquals(200, post("/api/models/load", "{\"id\": \"chat:qwen3-0.6b\", \"contextLength\": null}").statusCode());
        assertEquals(List.of(0), remote.manageContexts);
    }

    @SuppressWarnings("unchecked")
    @Test void estimatesEachSizeInTheOrderAsked() throws Exception {
        remote.availableBytes = 3L << 30;   // 32K's 3 GB fits, 40K's 3.5 doesn't
        var r = post("/api/models/estimate", Json.write(Json.obj("id", "chat:qwen3-0.6b", "contextLengths", List.of(32768, 8192, 65536, 40960))));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of(List.of(32768, 8192, 65536, 40960)), remote.estimates, "by the server's own name, each size asked");
        var out = (List<Map<String, Object>>) Json.object(r.body()).get("estimates");
        assertEquals(List.of(32768, 8192, 65536, 40960), out.stream().map(e -> ((Number) e.get("contextLength")).intValue()).toList());
        assertEquals(Json.obj("contextLength", 8192, "memoryBytes", StubFornaxServer.memory(8192), "fits", true,
                "budgetBytes", 24L << 30, "availableBytes", 3L << 30, "reason", null,
                "pinFits", true, "pinReason", null, "pinCapBytes", 12L << 30, "pinnedBytes", 0L), normalised(out.get(1)));
        assertEquals(true, out.get(0).get("fits"));
        assertEquals("context_too_large", out.get(2).get("reason"));
        assertEquals(false, out.get(3).get("fits"));
        assertEquals("insufficient_memory", out.get(3).get("reason"));
    }

    /**
     * An estimate the server gives without its totals (as to a caller its access policy doesn't let observe it) has them
     * left out, not shown as 0 free: what the size takes and whether it fits stay.
     */
    @SuppressWarnings("unchecked")
    @Test void anEstimateWithoutTheServersTotalsLeavesThemOut() throws Exception {
        remote.manageStatus = 200;
        remote.manageBody = "[{\"context_length\": 8192, \"memory_bytes\": 5, \"fits\": true, \"pin_fits\": true}]";
        var r = post("/api/models/estimate", Json.write(Json.obj("id", "chat:qwen3-0.6b", "contextLengths", List.of(8192))));
        assertEquals(200, r.statusCode(), r.body());
        var out = (List<Map<String, Object>>) Json.object(r.body()).get("estimates");
        assertEquals(Json.obj("contextLength", 8192, "memoryBytes", 5L, "fits", true, "reason", null,
                "pinFits", true, "pinReason", null), normalised(out.getFirst()));
    }

    /** A pin is weighed by its own check, the server's pin cap with it: a size a load fits may be over the cap. */
    @Test void anEstimateSaysWhetherAPinFitsThePinCap() throws Exception {
        remote.pinCapBytes = 4L << 30;     // 32K's 3 GB is within it beside nothing, not beside 2 GB pinned
        remote.pinnedBytes = 2L << 30;
        var r = post("/api/models/estimate", Json.write(Json.obj("id", "chat:qwen3-0.6b", "contextLengths", List.of(8192, 32768))));
        assertEquals(200, r.statusCode(), r.body());
        var out = (List<Map<String, Object>>) Json.object(r.body()).get("estimates");
        assertEquals(true, out.get(1).get("fits"), "a load fits");
        assertEquals(false, out.get(1).get("pinFits"));
        assertEquals("pin_cap_exceeded", out.get(1).get("pinReason"));
        assertEquals(4L << 30, ((Number) out.get(1).get("pinCapBytes")).longValue());
        assertEquals(2L << 30, ((Number) out.get(1).get("pinnedBytes")).longValue());
        assertEquals(true, out.get(0).get("pinFits"));
        assertNull(out.get(0).get("pinReason"));
    }

    /** A pin refused for the server's pin cap says the cap, so the page can tell it from a budget it hasn't room in. */
    @Test void aPinRefusedForThePinCapSaysTheCap() throws Exception {
        remote.manageStatus = 409;
        remote.manageBody = "{\"error\": {\"message\": \"pins would be over the cap\", \"code\": \"insufficient_memory\"}, "
                + "\"id\": \"qwen3-0.6b\", \"needed_bytes\": 9, \"available_bytes\": 4, \"pin_cap_bytes\": 12}";
        var r = sized("/api/models/pin", "chat:qwen3-0.6b", 32768);
        assertEquals(409, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals(Placement.REFUSED_NO_ROOM, body.get("code"));
        assertEquals(12L, ((Number) body.get("pinCapBytes")).longValue());
        assertEquals("pin_cap", body.get("limit"), "an older server's, told by its pin_cap_bytes");
    }

    /** A pin-cap refusal told in full, its {@code limit} with it, says the cap and what is free, 0 among it. */
    @Test void aPinCapRefusalInFullSaysItsLimitTheCapAndNothingFree() throws Exception {
        remote.manageStatus = 409;
        remote.manageBody = "{\"error\": {\"message\": \"pins would be over the cap\", \"code\": \"insufficient_memory\"}, "
                + "\"id\": \"qwen3-0.6b\", \"needed_bytes\": 9, \"available_bytes\": 0, \"budget_bytes\": 24, "
                + "\"pin_cap_bytes\": 12, \"holders\": [], \"limit\": \"pin_cap\"}";
        var r = sized("/api/models/pin", "chat:qwen3-0.6b", 32768);
        assertEquals(409, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals("pin_cap", body.get("limit"));
        assertEquals(12L, ((Number) body.get("pinCapBytes")).longValue());
        assertEquals(0L, ((Number) body.get("availableBytes")).longValue(), "said as 0: nothing free, kept");
        assertEquals(24L, ((Number) body.get("budgetBytes")).longValue());
    }

    /**
     * A pin-cap refusal told without the server's totals (as to a caller its access policy doesn't let observe it) is
     * told by its {@code limit}, not by a cap it doesn't give, and has no free figure rather than 0 free.
     */
    @Test void aPinCapRefusalWithoutTheTotalsIsToldByItsLimit() throws Exception {
        remote.manageStatus = 409;
        remote.manageBody = "{\"error\": {\"message\": \"the model can't be pinned\", \"code\": \"insufficient_memory\"}, "
                + "\"id\": \"qwen3-0.6b\", \"needed_bytes\": 9, \"holders\": [], \"limit\": \"pin_cap\", "
                + "\"visible_holders_bytes\": 0}";
        var r = sized("/api/models/pin", "chat:qwen3-0.6b", 32768);
        assertEquals(409, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals(Placement.REFUSED_NO_ROOM, body.get("code"));
        assertEquals("pin_cap", body.get("limit"));
        assertEquals(9L, ((Number) body.get("neededBytes")).longValue());
        assertFalse(body.containsKey("availableBytes"), "not said: " + body);
        assertFalse(body.containsKey("pinCapBytes"), body.toString());
    }

    @Test void anEstimateNeedsOneToSixteenSizesAndAModelThatTakesOne() throws Exception {
        for (Object sizes : List.of(List.of(), java.util.Collections.nCopies(17, 8192), List.of(0), "8192")) {
            var r = post("/api/models/estimate", Json.write(Json.obj("id", "chat:qwen3-0.6b", "contextLengths", sizes)));
            assertEquals(400, r.statusCode(), sizes + ": " + r.body());
        }
        assertTrue(remote.estimates.isEmpty(), "the server wasn't asked");
        var r = post("/api/models/estimate", Json.write(Json.obj("id", "embedding:" + EMBEDDER, "contextLengths", List.of(8192))));
        assertEquals(400, r.statusCode(), r.body());
        assertEquals(Placement.REFUSED_CONTEXT_UNSUPPORTED, Json.object(r.body()).get("code"));
        // one still downloading has nothing to weigh: refused here, as a load of it is
        r = post("/api/models/estimate", Json.write(Json.obj("id", "chat:" + DOWNLOADING, "contextLengths", List.of(8192))));
        assertEquals(409, r.statusCode(), r.body());
    }

    @Test void anEstimateTheServerRefusesIsItsWordsUnderItsNameAndOneItFailsA502() throws Exception {
        String asked = Json.write(Json.obj("id", "chat:qwen3-0.6b", "contextLengths", List.of(8192)));
        remote.manageStatus = 404;
        remote.manageBody = "{\"error\": {\"message\": \"gone\", \"code\": \"model_not_found\"}}";
        var r = post("/api/models/estimate", asked);
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Json.obj("error", "the server (" + remote.url() + "): gone", "code", Placement.REFUSED_NOT_FOUND,
                "server", remote.url()), Json.object(r.body()));

        remote.manageStatus = 500;
        remote.manageBody = "{\"error\": {\"message\": \"" + StubFornaxServer.FAILURE + "\"}}";
        r = post("/api/models/estimate", asked);
        assertEquals(502, r.statusCode(), r.body());
        assertEquals("the server (" + remote.url() + "): " + StubFornaxServer.FAILURE, Json.object(r.body()).get("error"));
    }

    /** An estimate with its numbers as longs, to compare with one made here. */
    private static Map<String, Object> normalised(Map<String, Object> e) {
        var out = new java.util.LinkedHashMap<String, Object>();
        e.forEach((k, v) -> out.put(k, v instanceof Number n && !k.equals("contextLength") ? (Object) n.longValue()
                : v instanceof Number n ? (Object) n.intValue() : v));
        return out;
    }
}
