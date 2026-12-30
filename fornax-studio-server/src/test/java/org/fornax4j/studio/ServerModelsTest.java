package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.hub.ModelCatalog;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The models Studio lists and runs with a Fornax4j Server (fornax-studio#90): the server's, as its {@code /v1/models}
 * lists them, with their state (downloading, with its progress; failed, with the server's words; ready), not this
 * computer's cache; and a model only the server has is chatted with there. Against {@link StubFornaxServer}: no
 * network, no engine, no real model.
 */
class ServerModelsTest {
    static final String SERVER_ONLY = "acme/server-only-GGUF:Q4_K_M";
    static final String DOWNLOADING = "acme/downloading-GGUF:Q4_K_M";
    static final String FAILED = "acme/failed-GGUF:Q4_K_M";

    @TempDir Path dir;
    private StubFornaxServer remote;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        remote = new StubFornaxServer();
        // the catalogue's sets as a server may spell them: by their names, case aside
        remote.served = Map.of("Qwen3-0.6B", List.of("chat"), SERVER_ONLY, List.of("chat"), "Qwen3-VL-4B", List.of("chat", "vision"),
                "some-embedder", List.of("embedding"));
        remote.downloading.put(DOWNLOADING, new long[] {250, 1000});
        remote.downloadErrors.put(FAILED, Json.obj("code", "hub_access_denied", "message", "the server's token can't read acme/failed-GGUF"));
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        serve(new Placement(remote.url(), null, true, true));
    }

    private void serve(Placement placement) throws Exception {
        if (server != null) server.stop();
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null, placement);
        server.start(() -> null);
    }

    @AfterEach void stop() {
        server.stop();
        studio.close();
        remote.close();
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> status() throws Exception {
        var r = call("GET", "/api/models", null);
        assertEquals(200, r.statusCode(), r.body());
        return Json.object(r.body());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> listed(String id) throws Exception {
        for (Object o : Json.list(status(), "models")) if (id.equals(((Map<String, Object>) o).get("id"))) return (Map<String, Object>) o;
        return null;
    }

    private String chat(String model) throws Exception {
        return call("POST", "/api/chat", Json.write(Json.obj("model", model, "messages", List.of(Json.obj("role", "user", "content", "Hi"))))).body();
    }

    private static void await(BooleanSupplier done, String what) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) fail("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    @SuppressWarnings("unchecked")
    @Test void theListIsTheServersModelsNotThisComputersCache() throws Exception {
        var s = status();
        assertEquals(remote.url(), s.get("server"));
        assertNull(s.get("cacheRoot"), "nothing is listed from this computer's cache");
        assertEquals(List.of(), s.get("unreadable"), "nor its files that aren't models");
        assertTrue(s.containsKey("budgetBytes") && s.containsKey("gpu"), "this computer's memory, as Memory shows it: " + s);
        List<Object> ids = Json.list(s, "models").stream().map(o -> ((Map<String, Object>) o).get("id")).toList();
        assertEquals(List.of("chat:" + DOWNLOADING, "chat:" + FAILED, "chat:" + SERVER_ONLY, "chat:qwen3-0.6b",
                "chat:qwen3-vl-4b", "embedding:some-embedder", "vision:qwen3-vl-4b"), ids.stream().map(String::valueOf).sorted().toList(),
                "a model the server serves for chat, and one that also sees, as a vision model too; its embedder, as an"
                        + " embedding model; a catalogue set by its own id, whatever the server's spelling, as the page's"
                        + " presets name it");

        var qwen = listed("chat:qwen3-0.6b");
        assertEquals("chat", qwen.get("kind"));
        assertEquals("Qwen3 0.6B", qwen.get("name"), "a catalogue set by its title");
        assertEquals(true, qwen.get("available"));
        assertEquals(List.of(), qwen.get("parts"), "its files are the server's");
        assertNull(qwen.get("download"));
        assertEquals(0.7, ((Number) ((Map<String, Object>) qwen.get("defaults")).get("temperature")).doubleValue());
        assertEquals(SERVER_ONLY, listed("chat:" + SERVER_ONLY).get("name"), "a reference by its name");
        var embedder = listed("embedding:some-embedder");
        assertEquals("embedding", embedder.get("kind"), "the server's embedder, to load there for its other clients");
        assertEquals("some-embedder", embedder.get("name"));
        assertEquals(true, embedder.get("available"));
        assertEquals(Map.of(), embedder.get("defaults"), "nothing here generates with it");
        var vision = listed("vision:qwen3-vl-4b");
        assertEquals("Qwen3-VL 4B", vision.get("name"), "a vision preset's name and settings");
        assertEquals(0.0, ((Number) ((Map<String, Object>) vision.get("defaults")).get("temperature")).doubleValue());
    }

    /**
     * A served model's defaults carry its own frequency penalty where its catalogue set has one (MedGemma's, #835),
     * which /api/chat and /api/inspect ask it with, as a chat and as a vision model; a model without one has none.
     */
    @SuppressWarnings("unchecked")
    @Test void aServedModelsDefaultsCarryItsOwnFrequencyPenalty() throws Exception {
        remote.served = Map.of("medgemma-4b", List.of("chat", "vision"), "Qwen3-0.6B", List.of("chat"));
        for (String id : List.of("chat:medgemma-4b", "vision:medgemma-4b"))
            assertEquals(ModelCatalog.MEDGEMMA_FREQUENCY_PENALTY, ((Map<String, Object>) listed(id).get("defaults")).get("frequencyPenalty"), id);
        assertNull(((Map<String, Object>) listed("chat:qwen3-0.6b").get("defaults")).get("frequencyPenalty"));
        assertEquals(ModelCatalog.MEDGEMMA_FREQUENCY_PENALTY, Catalog.chatDefaults(ModelCatalog.require("medgemma-4b")).get("frequencyPenalty"));
        assertNull(Catalog.chatDefaults(ModelCatalog.require("qwen3-4b")).get("frequencyPenalty"));
        assertNull(Catalog.chatDefaults(null).get("frequencyPenalty"), "a GGUF outside the catalogue");
        assertNull(Catalog.chatDefaults().get("frequencyPenalty"));
    }

    @Test void anEmbedderOutsideTheCatalogueIsListedByATitleMadeOfItsId() throws Exception {
        String bge = "ggml-org/bge-m3-Q8_0-GGUF@9eba04c5d75ba5a1595e45de734d36bef4e5cb98:bge-m3-q8_0.gguf";
        remote.served = Map.of(bge, List.of("embedding"), "Qwen3-0.6B", List.of("chat"), SERVER_ONLY, List.of("chat"));
        var embedder = listed("embedding:" + bge);
        assertEquals("bge-m3-q8_0", embedder.get("name"), "its file's stem, not the server's id (fornax-studio#107)");
        assertEquals("Qwen3 0.6B", listed("chat:qwen3-0.6b").get("name"), "a catalogue set still by its title");
        assertEquals(SERVER_ONLY, listed("chat:" + SERVER_ONLY).get("name"), "a chat reference still by its name");
    }

    @Test void aLoadedModelIsListedWithWhatItHoldsOfTheServersMemory() throws Exception {
        remote.resident.put("Qwen3-0.6B", 1_580_000_000L);
        assertEquals(0L, ((Number) listed("chat:qwen3-0.6b").get("residentBytes")).longValue(), "nothing held until it is loaded");
        remote.loaded.add("Qwen3-0.6B");
        assertEquals(1_580_000_000L, ((Number) listed("chat:qwen3-0.6b").get("residentBytes")).longValue(),
                "the server's figure, KV cache included, not the file's size");
        remote.loaded.add(SERVER_ONLY);
        assertEquals(0L, ((Number) listed("chat:" + SERVER_ONLY).get("residentBytes")).longValue(),
                "0 from a server that doesn't say, as fornax-api reads it: the page falls back to the file's size");
    }

    /** Where a loaded model runs, as the server lists it, for the page's CPU badge (#1436): null where it doesn't say. */
    @Test void aLoadedModelIsListedWithWhereItRuns() throws Exception {
        String bge = "ggml-org/bge-m3-Q8_0-GGUF@9eba04c5d75ba5a1595e45de734d36bef4e5cb98:bge-m3-q8_0.gguf";
        remote.served = Map.of(bge, List.of("embedding"), "Qwen3-0.6B", List.of("chat"));
        remote.runsOn.put(bge, "cpu");
        remote.runsOn.put("Qwen3-0.6B", "gpu");
        assertNull(listed("embedding:" + bge).get("runsOn"), "not loaded: not known");
        remote.loaded.add(bge);
        remote.loaded.add("Qwen3-0.6B");
        assertEquals("cpu", listed("embedding:" + bge).get("runsOn"));
        assertEquals("gpu", listed("chat:qwen3-0.6b").get("runsOn"));
        remote.runsOn.clear();
        assertNull(listed("chat:qwen3-0.6b").get("runsOn"), "a server from before it was listed");
    }

    @SuppressWarnings("unchecked")
    @Test void aDownloadUnderWayOrFailedIsListedButNotAvailable() throws Exception {
        var downloading = listed("chat:" + DOWNLOADING);
        assertEquals(false, downloading.get("available"));
        var d = (Map<String, Object>) downloading.get("download");
        assertEquals("downloading", d.get("state"));
        assertNull(d.get("progress"), "the studio doesn't follow a download another client started until it is watched");
        assertEquals(-1L, ((Number) downloading.get("sizeBytes")).longValue(), "its size isn't known until it is all there");

        var failed = listed("chat:" + FAILED);
        assertEquals(false, failed.get("available"));
        var f = (Map<String, Object>) failed.get("download");
        assertEquals("failed", f.get("state"));
        assertEquals("hub_access_denied", f.get("code"));
        assertEquals("the server's token can't read acme/failed-GGUF", f.get("message"));
        // and as a download's error event says it, for Added by you: the code's reason, the words naming the server
        var event = (Map<String, Object>) f.get("failure");
        assertEquals(ServerDownloads.SERVER_ACCESS, event.get("reason"));
        assertEquals(FAILED, event.get("id"));
        assertEquals(remote.url(), event.get("server"));
        assertTrue(((String) event.get("message")).contains("the server's token can't read acme/failed-GGUF"), event.toString());
    }

    @SuppressWarnings("unchecked")
    @Test void aDownloadThisStudioFollowsIsListedWithItsProgress() throws Exception {
        var pull = CompletableFuture.supplyAsync(() -> {
            try { return call("POST", "/api/models/pull", Json.write(Json.obj("id", DOWNLOADING))).body(); }
            catch (Exception e) { throw new IllegalStateException(e); }
        });
        await(() -> {
            try {
                var d = (Map<String, Object>) listed("chat:" + DOWNLOADING).get("download");
                return d.get("progress") != null;
            } catch (Exception e) { throw new IllegalStateException(e); }
        }, "the listing's progress");
        var progress = (Map<String, Object>) ((Map<String, Object>) listed("chat:" + DOWNLOADING).get("download")).get("progress");
        assertEquals(0.25, ((Number) progress.get("fraction")).doubleValue(), 1e-9);
        assertEquals(1000L, ((Number) progress.get("bytesTotal")).longValue());

        remote.finish(DOWNLOADING, null, null);
        assertTrue(pull.get(15, TimeUnit.SECONDS).contains("event: done"));
        var done = listed("chat:" + DOWNLOADING);
        assertEquals(true, done.get("available"), "listed ready once the server has it");
        assertNull(done.get("download"));
    }

    @Test void aModelOnlyTheServerHasIsChattedWithThere() throws Exception {
        String s = chat("chat:" + SERVER_ONLY);
        assertTrue(s.contains("event: done"), s);
        assertTrue(s.contains("\"ranOn\":\"" + remote.url() + "\""), s);
        assertEquals(SERVER_ONLY, remote.chats.getLast().get("model"), "the server's own name");
        assertTrue(chat("chat:qwen3-0.6b").contains("event: done"));
        assertEquals("Qwen3-0.6B", remote.chats.getLast().get("model"), "a catalogue set by the server's spelling of it");
    }

    /** A model of this computer's catalogue, by its id, runs on the server by the server's name for it, as before #90. */
    @Test void aModelOfThisComputersCatalogueStillRunsOnTheServer() throws Exception {
        ModelFiles.put(dir.resolve("hub"), "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        assertTrue(chat("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf").contains("event: done"));
        assertEquals("Qwen3-0.6B", remote.chats.getLast().get("model"));
    }

    /** Inspect runs a vision model the server lists, by the id the list gives it, on the server. */
    @Test void inspectRunsAListedVisionModelThere() throws Exception {
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", png);
        String url = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(png.toByteArray());
        String s = call("POST", "/api/inspect", Json.write(Json.obj("model", "vision:qwen3-vl-4b", "prompt", "What is it?", "image", url))).body();
        assertTrue(s.contains("event: done") && s.contains("\"ranOn\":\"" + remote.url() + "\""), s);
        assertEquals("Qwen3-VL-4B", remote.chats.getLast().get("model"));
    }

    /** The list waits only briefly for a server slow to answer: the page polls it, and says why it is empty. */
    @Test void aServerSlowToListIsGivenUpOnQuickly() throws Exception {
        Duration was = Placement.checkTimeout;
        Placement.checkTimeout = Duration.ofMillis(500);
        try {
            remote.hangList = true;
            long t0 = System.nanoTime();
            var s = status();
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "answered in " + (System.nanoTime() - t0) / 1e9 + " s");
            assertEquals(List.of(), s.get("models"));
            String problem = String.valueOf(s.get("problem"));
            assertTrue(problem.contains("didn't answer") && problem.contains(remote.url()), problem);
            assertFalse(problem.contains("nothing ran"), "a list isn't a run: " + problem);
        } finally {
            Placement.checkTimeout = was;
        }
    }

    @Test void aModelDownloadingOrFailedOnTheServerIsRefusedAndNothingRuns() throws Exception {
        for (String id : List.of(DOWNLOADING, FAILED)) {
            var r = call("POST", "/api/chat", Json.write(Json.obj("model", "chat:" + id, "messages", List.of(Json.obj("role", "user", "content", "Hi")))));
            assertEquals(409, r.statusCode(), r.body());
            String error = Json.object(r.body()).get("error").toString();
            assertTrue(error.contains(remote.url()) && error.contains("nothing ran on this computer instead"), error);
            assertTrue(id.equals(DOWNLOADING) ? error.contains("still downloading") : error.contains("can't read acme/failed-GGUF"), error);
        }
        assertTrue(remote.chats.isEmpty(), "nothing asked of the server");
    }

    /** A reference whose download failed, whoever started it, is listed with why: its code's reason, as Added by you shows it. */
    @Test void aReferenceListedFailedSaysWhyByItsReason() throws Exception {
        remote.downloadErrors.put("acme/disk-GGUF:Q4_K_M", Json.obj("code", "insufficient_disk", "message", "no room on the server"));
        remote.downloadErrors.put("acme/odd-GGUF:Q4_K_M", Json.obj("code", "hub_rate_limited", "message", "slow down"));
        assertEquals("DISK_SPACE", failureOf("chat:acme/disk-GGUF:Q4_K_M").get("reason"));
        assertEquals("SERVER", failureOf("chat:acme/odd-GGUF:Q4_K_M").get("reason"), "a code with no type of its own");
        // the server's words are said as its, even when they name it themselves
        remote.downloadErrors.put("acme/named-GGUF:Q4_K_M", Json.obj("code", "hub_error", "message", "see " + remote.url() + " for help"));
        assertEquals("The server (" + remote.url() + "): see " + remote.url() + " for help (hub_error)",
                failureOf("chat:acme/named-GGUF:Q4_K_M").get("message"));
    }

    /** One id listed failed and downloading is the downloading one: the failure was of the download before. */
    @Test void anIdListedFailedAndDownloadingIsDownloading() throws Exception {
        remote.listBody = Json.write(Json.obj("object", "list", "data", List.of(
                Json.obj("id", "acme/x-GGUF:Q4_K_M", "object", "model", "capabilities", List.of("chat"),
                        "state", Json.obj("status", "not_loaded", "error", Json.obj("code", "hub_error", "message", "x"))),
                Json.obj("id", "acme/x-GGUF:Q4_K_M", "object", "model", "capabilities", List.of("chat"),
                        "state", Json.obj("status", "downloading", "progress", 0.5, "downloaded_bytes", 5, "total_bytes", 10)))));
        assertEquals("downloading", ((Map<?, ?>) listed("chat:acme/x-GGUF:Q4_K_M").get("download")).get("state"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> failureOf(String id) throws Exception {
        return (Map<String, Object>) ((Map<String, Object>) listed(id).get("download")).get("failure");
    }

    /** One model the server lists by two names is one row, the ready copy's, as a request runs that copy. */
    @Test void aModelListedTwiceIsTheReadyCopysRow() throws Exception {
        remote.listBody = Json.write(Json.obj("object", "list", "data", List.of(
                Json.obj("id", "qwen3-0.6b", "object", "model", "capabilities", List.of("chat"),
                        "state", Json.obj("status", "not_loaded", "error", Json.obj("code", "hub_error", "message", "x"))),
                Json.obj("id", "Qwen3-0.6B", "object", "model", "capabilities", List.of("chat"), "state", Json.obj("status", "not_loaded")))));
        var rows = Json.list(status(), "models");
        assertEquals(1, rows.size(), rows.toString());
        assertEquals(true, listed("chat:qwen3-0.6b").get("available"));
        assertNull(listed("chat:qwen3-0.6b").get("download"));
        assertTrue(chat("chat:qwen3-0.6b").contains("event: done"));
        assertEquals("Qwen3-0.6B", remote.chats.getLast().get("model"));
    }

    /**
     * Each model lists the server's traits for it, as its {@code /v1/models} names them (fornax4j#540): {@code tools} for
     * a chat model that calls them, so Studio's Tools segment can hold it; one the server doesn't say calls them doesn't.
     */
    @Test void eachModelListsWhatTheServerSaysItCanDoToolsAmongIt() throws Exception {
        remote.listBody = Json.write(Json.obj("object", "list", "data", List.of(
                Json.obj("id", "Qwen3-0.6B", "object", "model", "capabilities", List.of("chat", "tools", "thinking"),
                        "state", Json.obj("status", "not_loaded")),
                Json.obj("id", "Qwen3-VL-4B", "object", "model", "capabilities", List.of("chat", "vision", "tools"),
                        "state", Json.obj("status", "not_loaded")),
                Json.obj("id", SERVER_ONLY, "object", "model", "capabilities", List.of("chat", "a_trait_from_a_newer_server"),
                        "state", Json.obj("status", "not_loaded")),
                Json.obj("id", "some-embedder", "object", "model", "capabilities", List.of("embedding"),
                        "state", Json.obj("status", "not_loaded")))));
        assertEquals(List.of("chat", "tools", "thinking"), listed("chat:qwen3-0.6b").get("capabilities"));
        assertEquals(List.of("chat", "vision", "tools"), listed("chat:qwen3-vl-4b").get("capabilities"));
        assertEquals(List.of("chat", "vision", "tools"), listed("vision:qwen3-vl-4b").get("capabilities"), "the same model's");
        assertEquals(List.of("chat"), listed("chat:" + SERVER_ONLY).get("capabilities"),
                "no tools, and a trait this version doesn't know left out, as fornax-api reads it");
        assertEquals(List.of("embedding"), listed("embedding:some-embedder").get("capabilities"));
    }

    /**
     * A transcription model lists the server's {@code word_times} where the server says it times its words (#582), so
     * Studio's Word times option knows before a run: Whisper's, not Qwen3-ASR's; and a server from before the trait,
     * which lists it for none, gives none, which a client takes for "no, or not known".
     */
    @Test void aTranscriptionModelListsWhetherTheServerSaysItTimesItsWords() throws Exception {
        remote.listBody = Json.write(Json.obj("object", "list", "data", List.of(
                Json.obj("id", "whisper-base.en", "object", "model", "capabilities", List.of("transcription", "word_times"),
                        "state", Json.obj("status", "not_loaded")),
                Json.obj("id", "qwen3-asr-0.6b", "object", "model", "capabilities", List.of("transcription"),
                        "state", Json.obj("status", "not_loaded")))));
        assertEquals(List.of("transcription", "word_times"), listed("transcription:whisper-base.en").get("capabilities"));
        assertEquals(List.of("transcription"), listed("transcription:qwen3-asr-0.6b").get("capabilities"));
        remote.listBody = Json.write(Json.obj("object", "list", "data", List.of(
                Json.obj("id", "whisper-base.en", "object", "model", "capabilities", List.of("transcription"),
                        "state", Json.obj("status", "not_loaded")))));
        assertEquals(List.of("transcription"), listed("transcription:whisper-base.en").get("capabilities"),
                "an older server's: what it lists, nothing added");
    }

    /** A server set in Settings that can't be used lists nothing, saying why and where to change it, and isn't asked. */
    @Test void aSettingsServerThatCantBeUsedListsNothingWithWhy() throws Exception {
        Map<String, String> env = Map.of("FORNAX_SERVER", remote.url() + "/?k=fxk_secret", Placement.MARKER, "settings");
        serve(Placement.of(env::get));
        var s = status();
        assertEquals(List.of(), s.get("models"));
        assertNull(s.get("cacheRoot"));
        assertEquals(Placement.CHECK_URL_PARTS + " (change the server in Settings)", s.get("problem"));
        assertFalse(remote.paths.contains("/v1/models"), remote.paths.toString());
    }

    /** The tool-calling demo runs a model only the server has, by the id the list gives it. */
    @Test void theToolsDemoRunsAListedModelThere() throws Exception {
        String s = call("POST", "/api/chat/tools", Json.write(Json.obj("model", "chat:" + SERVER_ONLY,
                "messages", List.of(Json.obj("role", "user", "content", "Hi"))))).body();
        assertTrue(s.contains("event: done"), s);
        assertEquals(SERVER_ONLY, remote.chats.getLast().get("model"));
    }

    @Test void aModelNotListedOrOfAnotherKindIsRefused() throws Exception {
        // listed by no name the server has: not served, naming the server
        var r = call("POST", "/api/chat", Json.write(Json.obj("model", "chat:nobody/nothing-GGUF:Q4_K_M", "messages", List.of(Json.obj("role", "user", "content", "Hi")))));
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
        // not an id the list gives a chat model (an embedder is listed to load, not to chat with): the request's fault
        for (String model : List.of("vision:" + SERVER_ONLY, "qwen3-0.6b", "chat:", "embedding:some-embedder")) {
            r = call("POST", "/api/chat", Json.write(Json.obj("model", model, "messages", List.of(Json.obj("role", "user", "content", "Hi")))));
            assertEquals(400, r.statusCode(), model + ": " + r.body());
        }
        assertTrue(remote.chats.isEmpty());
    }

    // ---- every kind the server serves (#558) ----

    static final String STEMS = "thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf";
    static final String RERANKER = "acme/reranker-GGUF:Q8_0";

    /** One model of each kind a server serves, by its name, with its traits and kind as a real one lists them. */
    private void serveEveryKind() {
        Map<String, List<String>> served = new java.util.LinkedHashMap<>();
        Map<String, String> kinds = new java.util.LinkedHashMap<>();
        Object[][] models = {
                {"Qwen3-0.6B", "chat", List.of("chat")},
                {"qwen-image", "image", List.of("image")},
                {"qwen-image-edit", "image", List.of("image_edit")},
                {"flux2-klein", "image", List.of("image", "image_edit")},
                {"ace-step-turbo", "song", List.of("song")},
                {"kokoro", "speech", List.of("speech")},
                {"whisper-base.en", "transcription", List.of("transcription", "word_times", "language")},
                {STEMS, "stems", List.of("stems")},
                {RERANKER, "rerank", List.of("rerank")},
                {"ltx-2.5-distilled", "video", List.of("video")},
        };
        for (Object[] m : models) {
            @SuppressWarnings("unchecked") var caps = (List<String>) m[2];
            served.put((String) m[0], caps);
            kinds.put((String) m[0], (String) m[1]);
        }
        remote.served = served;
        remote.kinds = kinds;
        remote.downloading.clear();
        remote.downloadErrors.clear();
    }

    /** Each listed id, and the server's name it reaches. */
    static final Map<String, String> EVERY_KIND = new java.util.LinkedHashMap<>();
    static {
        EVERY_KIND.put("image:qwen-image-2512", "qwen-image");
        EVERY_KIND.put("image:qwen-image-edit", "qwen-image-edit");
        EVERY_KIND.put("image:flux2-klein", "flux2-klein");
        EVERY_KIND.put("song:acestep-turbo", "ace-step-turbo");
        EVERY_KIND.put("speech:kokoro", "kokoro");
        EVERY_KIND.put("transcription:whisper-base.en", "whisper-base.en");
        EVERY_KIND.put("stems:" + STEMS, STEMS);
        EVERY_KIND.put("video:ltx-2.5-distilled", "ltx-2.5-distilled");
        EVERY_KIND.put("rerank:" + RERANKER, RERANKER);
    }

    @SuppressWarnings("unchecked")
    @Test void everyKindTheServerServesIsListedWithItsKindCapabilitiesAndState() throws Exception {
        serveEveryKind();
        List<Object> ids = Json.list(status(), "models").stream().map(o -> ((Map<String, Object>) o).get("id")).toList();
        var expected = new java.util.ArrayList<>(EVERY_KIND.keySet());
        expected.add("chat:qwen3-0.6b");
        assertEquals(expected.stream().sorted().toList(), ids.stream().map(String::valueOf).sorted().toList(),
                "each by its preset's id where it is one of this computer's, else the set's or the server's name;"
                        + " a video model too (#1206)");

        // kind, capabilities in the server's spelling, and the preset's name, engine and settings
        Object[][] rows = {
                {"image:qwen-image-2512", "image", List.of("image"), "Qwen-Image 2512", "stable-diffusion.cpp"},
                {"image:qwen-image-edit", "image", List.of("image_edit"), "Qwen-Image-Edit 2511", "stable-diffusion.cpp"},
                {"image:flux2-klein", "image", List.of("image", "image_edit"), "FLUX.2 [klein] base 4B", "stable-diffusion.cpp"},
                {"song:acestep-turbo", "song", List.of("song"), "ACE-Step 1.5 turbo", "acestep.cpp"},
                {"speech:kokoro", "speech", List.of("speech"), "Kokoro 82M", "llama.cpp"},
                {"transcription:whisper-base.en", "transcription", List.of("transcription", "word_times", "language"),
                        "Whisper base.en", "whisper.cpp"},
                {"stems:" + STEMS, "stems", List.of("stems"), STEMS, "stems.cpp"},
                {"rerank:" + RERANKER, "rerank", List.of("rerank"), RERANKER, "llama.cpp"},
                {"video:ltx-2.5-distilled", "video", List.of("video"), "LTX-2.5 22B (recommended)", "stable-diffusion.cpp"},
        };
        for (Object[] row : rows) {
            var m = listed((String) row[0]);
            assertEquals(row[1], m.get("kind"), m.toString());
            assertEquals(row[2], m.get("capabilities"), m.toString());
            assertEquals(row[3], m.get("name"), m.toString());
            assertEquals(row[4], m.get("engine"), m.toString());
            assertEquals(true, m.get("available"), m.toString());
            assertEquals(false, m.get("loaded"), m.toString());
            assertEquals(false, m.get("pinned"), m.toString());
            assertEquals(List.of(), m.get("parts"), "its files are the server's");
            assertEquals(false, m.get("takesContext"), "only a chat or vision model takes a context size: " + m);
            assertNull(m.get("contextLength"), m.toString());
            assertNull(m.get("download"), m.toString());
        }
        assertEquals(List.of("chat"), listed("chat:qwen3-0.6b").get("capabilities"));
        assertEquals(true, listed("chat:qwen3-0.6b").get("takesContext"));
        // the preset's settings, as the Image and Transcribe windows read them: whether it takes reference images
        assertEquals("required", ((Map<String, Object>) listed("image:qwen-image-edit").get("defaults")).get("refImages"));
        assertEquals("optional", ((Map<String, Object>) listed("image:flux2-klein").get("defaults")).get("refImages"));
        assertNull(((Map<String, Object>) listed("image:qwen-image-2512").get("defaults")).get("refImages"));
        // and how many, as the server holds each set to
        assertEquals(3L, ((Map<String, Object>) listed("image:qwen-image-edit").get("defaults")).get("maxRefImages"));
        assertEquals(4L, ((Map<String, Object>) listed("image:flux2-klein").get("defaults")).get("maxRefImages"));
        assertNull(((Map<String, Object>) listed("image:qwen-image-2512").get("defaults")).get("maxRefImages"));
        // a video preset's size and recipe, as the Video window reads them (#1206)
        var video = (Map<String, Object>) listed("video:ltx-2.5-distilled").get("defaults");
        assertEquals(List.of(true, true), List.of(video.get("twoStage"), video.get("cfgFixed")), video.toString());
        assertEquals(true, ((Map<String, Object>) listed("transcription:whisper-base.en").get("defaults")).get("words"));
        assertEquals(Map.of(), listed("speech:kokoro").get("defaults"));

        // its state, as the server's
        remote.loaded.add("kokoro");
        remote.resident.put("kokoro", 330_000_000L);
        remote.pinned.add("qwen-image");
        assertEquals(true, listed("speech:kokoro").get("loaded"));
        assertEquals(330_000_000L, ((Number) listed("speech:kokoro").get("residentBytes")).longValue());
        assertEquals(true, listed("image:qwen-image-2512").get("pinned"));
        remote.downloading.put("ace-step-turbo", new long[] {100, 1000});
        var song = listed("song:acestep-turbo");
        assertEquals(false, song.get("available"));
        assertEquals("downloading", ((Map<String, Object>) song.get("download")).get("state"));
    }

    @Test void everyKindLoadsUnloadsAndPinsOnTheServerByItsName() throws Exception {
        serveEveryKind();
        for (var e : EVERY_KIND.entrySet()) {
            remote.manages.clear();
            String id = e.getKey(), name = e.getValue();
            var load = call("POST", "/api/models/load", Json.write(Json.obj("id", id)));
            assertEquals(200, load.statusCode(), id + ": " + load.body());
            assertEquals(Json.obj("id", id, "loaded", true, "loadSeconds", null, "pinned", false, "underway", false,
                    "server", remote.url()), Json.object(load.body()), id);
            assertEquals(true, listed(id).get("loaded"), id);
            var unload = Json.object(call("POST", "/api/models/unload", Json.write(Json.obj("id", id))).body());
            assertEquals(true, unload.get("unloaded"), id);
            var pin = Json.object(call("POST", "/api/models/pin", Json.write(Json.obj("id", id))).body());
            assertEquals(true, pin.get("pinned"), id + ": " + pin);
            assertEquals(true, listed(id).get("pinned"), id);
            var unpin = Json.object(call("POST", "/api/models/unpin", Json.write(Json.obj("id", id))).body());
            assertEquals(false, unpin.get("pinned"), id + ": " + unpin);
            assertEquals(List.of("load " + name, "unload " + name, "pin " + name, "unpin " + name), remote.manages,
                    id + ": by the server's own name");
            assertFalse(studio.isLoaded(id), "nothing loaded on this computer");
        }
    }

    /** As for a chat model: the server's refusal in its words under its name, with its code (and figures, for no room). */
    @Test void everyKindsRefusalsMapAsAChatModelsDo() throws Exception {
        serveEveryKind();
        Object[][] cases = {
                {409, "{\"error\": {\"message\": \"no room\", \"code\": \"insufficient_memory\"}, \"needed_bytes\": 9,"
                        + " \"available_bytes\": 4}", Placement.REFUSED_NO_ROOM},
                {404, "{\"error\": {\"message\": \"no room\", \"code\": \"model_not_found\"}}", Placement.REFUSED_NOT_FOUND},
        };
        for (Object[] c : cases) {
            remote.manageStatus = (int) c[0];
            remote.manageBody = (String) c[1];
            for (String id : EVERY_KIND.keySet()) {
                for (String path : List.of("/api/models/load", "/api/models/pin", "/api/models/unload", "/api/models/unpin")) {
                    var r = call("POST", path, Json.write(Json.obj("id", id)));
                    assertEquals(409, r.statusCode(), id + " " + path + ": " + r.body());
                    var expected = Json.obj("error", "the server (" + remote.url() + "): no room", "code", c[2], "server", remote.url());
                    if (c[2].equals(Placement.REFUSED_NO_ROOM))
                        expected.putAll(Json.obj("neededBytes", 9L, "availableBytes", 4L, "limit", "budget"));
                    assertEquals(expected, Json.object(r.body()), id + " " + path);
                }
            }
        }
    }

    /**
     * A model the server serves for several kinds is listed once as each, only the chat one taking a context size, and
     * an id of any of them reaches the one server model.
     */
    @Test void aModelOfSeveralKindsIsListedAsEachAndManagedByAnyOfItsIds() throws Exception {
        String dual = "acme/dual-GGUF:Q8_0";
        remote.served = Map.of(dual, List.of("chat", "embedding", "rerank"));
        remote.downloading.clear();
        remote.downloadErrors.clear();
        for (String kind : List.of("chat", "embedding", "rerank")) {
            var m = listed(kind + ":" + dual);
            assertEquals(kind, m.get("kind"), m.toString());
            assertEquals(List.of("chat", "embedding", "rerank"), m.get("capabilities"), m.toString());
            assertEquals(kind.equals("chat"), m.get("takesContext"), "the server lists a context for it: " + m);
        }
        for (String kind : List.of("chat", "embedding", "rerank")) {
            remote.manages.clear();
            String id = kind + ":" + dual;
            assertEquals(200, call("POST", "/api/models/load", Json.write(Json.obj("id", id))).statusCode(), id);
            assertEquals(200, call("POST", "/api/models/unload", Json.write(Json.obj("id", id))).statusCode(), id);
            assertEquals(List.of("load " + dual, "unload " + dual), remote.manages, id);
        }
    }

    /** A model listed as one kind isn't reached by an id of another. */
    @Test void aModelIsManagedOnlyAsTheKindItIsListedAs() throws Exception {
        serveEveryKind();
        for (String id : List.of("chat:kokoro", "image:kokoro", "speech:qwen3-0.6b", "rerank:qwen-image", "image:ace-step-turbo",
                "video:qwen-image", "image:ltx-2.5-distilled")) {
            for (String path : List.of("/api/models/load", "/api/models/unload")) {
                var r = call("POST", path, Json.write(Json.obj("id", id)));
                assertEquals(409, r.statusCode(), id + " " + path + ": " + r.body());
                assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"), id);
            }
        }
        assertEquals(List.of(), remote.manages, "nothing asked of the server");
    }

    /**
     * A listed image, song or transcription model runs on the server by the server's own name for it, as a chat model
     * does (fornax-studio#143), and nothing runs on this computer instead.
     */
    @Test void aListedImageSongOrTranscriptionModelRunsOnTheServerByItsName() throws Exception {
        serveEveryKind();
        // no Hub address, so asking after the models' usage asks nothing of the network
        server.about = new ModelAbout(null, null, false, () -> null, java.time.Clock.systemUTC(), System.err);
        Object[][] routes = {
                {"/api/image", "qwen-image", Json.obj("model", "image:qwen-image-2512", "prompt", "a fox", "width", 256, "height", 256)},
                {"/api/image", "flux2-klein", Json.obj("model", "image:flux2-klein", "prompt", "a fox", "width", 256, "height", 256)},
                {"/api/song", "ace-step-turbo", Json.obj("model", "song:acestep-turbo", "caption", "folk", "lyrics", "la", "duration", 1)},
                {"/api/transcribe", "whisper-base.en", Json.obj("model", "transcription:whisper-base.en", "audio", ServerRunsTest.wav(1))},
        };
        for (Object[] route : routes) {
            remote.work.clear();
            var r = call("POST", (String) route[0], Json.write(route[2]));
            assertEquals(200, r.statusCode(), route[0] + ": " + r.body());
            assertTrue(r.body().contains("event: done"), route[0] + ": " + r.body());
            assertEquals(route[1], remote.work.getFirst().get("model"), (String) route[0]);
            // a use, here as on this computer (fornax4j#678)
            var usage = (Map<?, ?>) server.about.about((String) ((Map<?, ?>) route[2]).get("model")).get("usage");
            assertEquals(1L, usage.get("uses"), route[0] + ": " + usage);
        }
        assertEquals(List.of(), remote.manages, "nothing asked of the server's model routes");
        for (String id : EVERY_KIND.keySet()) assertFalse(studio.isLoaded(id), "nothing loaded on this computer: " + id);
    }

    @Test void aServerThatCantBeAskedListsNothingWithWhy() throws Exception {
        String gone;
        try (var s = new ServerSocket(0)) { gone = "http://127.0.0.1:" + s.getLocalPort(); }
        serve(new Placement(gone, null, true, true));
        var s = status();
        assertEquals(List.of(), s.get("models"));
        assertTrue(String.valueOf(s.get("problem")).contains(gone), s.toString());
    }

    @Test void withNoServerTheListIsThisComputersCacheAsBefore() throws Exception {
        serve(new Placement(null, null, false, true));
        var s = status();
        assertEquals(dir.resolve("hub").toString(), s.get("cacheRoot"));
        assertNull(s.get("server"));
        assertFalse(s.containsKey("problem"));
        assertTrue(Json.list(s, "models").stream().noneMatch(m -> String.valueOf(((Map<?, ?>) m).get("id")).equals("chat:qwen3-0.6b")),
                "nothing of the server's");
        assertTrue(remote.paths.isEmpty(), "the server isn't asked: " + remote.paths);
    }
}
