package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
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
        Path p = dir.resolve("hub").resolve("models--Qwen--Qwen3-0.6B-GGUF").resolve("snapshots")
                .resolve(CatalogTest.pinned("Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf", "abc")).resolve("Qwen3-0.6B-Q8_0.gguf");
        Files.createDirectories(p.getParent());
        Files.write(p, new byte[100]);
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
