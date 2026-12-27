package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.llama.LlamaModel;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The routes with a Fornax4j Server: chat, tools and inspect run a model it serves there, saying so, and refuse one it
 * doesn't serve (fornax4j#417: with a server nothing runs here, whatever FORNAX_LOCAL says); a server that fails is
 * the request's error and never a run here; and the placement's own routes.
 */
class PlacementRoutesTest {
    @TempDir Path dir;
    private StubFornaxServer remote;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    static final String QWEN = "chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf";
    static final String OTHER = "chat:someone/Other-GGUF/other-Q8_0.gguf";
    static final String VISION = "vision:qwen3-vl-4b";
    static final String OCR = "vision:paddleocr-vl";

    @BeforeEach void start() throws Exception {
        remote = new StubFornaxServer();
        Path cache = dir.resolve("hub");
        ModelFiles.put(cache, "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        ModelFiles.put(cache, "someone/Other-GGUF", "other-Q8_0.gguf", ModelFiles.chat());
        put(cache, "black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors");
        put(cache, "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors");
        put(cache, "Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors");
        studio = new Studio(new Catalog(cache), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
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

    /** A file whose content isn't read: a preset's, which Studio finds by its name. */
    private static void put(Path cache, String repo, String file) throws Exception { ModelFiles.put(cache, repo, file, new byte[100]); }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** {@code path} refused as a feature not supported with a server, in exactly the page's words. */
    private void assertNotSupported(String method, String path, String body, String feature) throws Exception {
        var r = call(method, path, body);
        assertEquals(409, r.statusCode(), path + ": " + r.body());
        assertEquals(Json.obj("error", Features.NOT_SUPPORTED, "code", Features.NOT_SUPPORTED_CODE, "feature", feature),
                Json.object(r.body()), path);
    }

    /**
     * With a server, what has no remote path yet is refused at its route, before its body is read, in the words the page
     * shows, and nothing runs here instead (fornax4j#417); what only reads stays open.
     */
    @Test void withAServerWhatHasNoRemotePathIsRefusedBeforeItsBodyIsRead() throws Exception {
        String[][] refused = {{"/api/video", "video"}, {"/api/hub/token", "hubToken"}};
        for (String[] r : refused) assertNotSupported("POST", r[0], "not json", r[1]);
        assertNotSupported("POST", "/api/hub/token", "{\"token\": \"hf_x\"}", "hubToken");
        assertEquals(Json.obj("tokenSet", false), Json.object(call("GET", "/api/hub", null).body()), "no token was set");
        assertEquals(200, call("GET", "/api/models", null).statusCode());
        assertEquals(PlacementTest.SERVER_FEATURES, Json.object(call("GET", "/api/placement", null).body()).get("features"));
        assertEquals(405, call("GET", "/api/video", null).statusCode(), "a wrong method is still that");
        var page = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/video"))
                .header("Origin", "https://evil.example").POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        assertEquals(403, client.send(page, HttpResponse.BodyHandlers.ofString()).statusCode(), "a caller refused is still that");
        // the server was asked whether it downloads (for the placement) and, for GET /api/models, its models: nothing else
        assertEquals(List.of("/health", "/v1/models"), remote.paths.stream().distinct().sorted().toList(), remote.paths.toString());
        assertEquals(1, remote.paths.stream().filter("/v1/models"::equals).count(), "its models, once, for the list alone");
    }

    private String chat(String model) throws Exception {
        return call("POST", "/api/chat", "{\"model\": \"" + model + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}").body();
    }

    /** Every event of that name in a stream, in order. */
    private static List<Map<String, Object>> events(String stream, String name) {
        List<Map<String, Object>> found = new ArrayList<>();
        for (String block : stream.split("\n\n"))
            if (block.startsWith("event: " + name + "\n")) found.add(Json.object(block.substring(block.indexOf("data: ") + 6)));
        return found;
    }

    private static Map<String, Object> event(String stream, String name) {
        var all = events(stream, name);
        assertFalse(all.isEmpty(), "no " + name + " event in:\n" + stream);
        return all.getLast();
    }

    // ---- chat ----

    @SuppressWarnings("unchecked")
    @Test void aModelTheServerServesRunsThereAndSaysSo() throws Exception {
        String s = chat(QWEN);
        var done = event(s, "done");
        assertEquals("Hello!", done.get("text"));
        assertEquals(remote.url(), done.get("ranOn"));
        assertEquals(3L, done.get("generatedTokens"));
        assertEquals("qwen3-0.6b", remote.chats.getFirst().get("model"));
        assertEquals("Hi", Json.str((Map<String, Object>) Json.list(remote.chats.getFirst(), "messages").getFirst(), "content", ""));
        assertFalse(studio.isLoaded(QWEN), "nothing loaded here");
    }

    /**
     * {@code path} with {@code body} refused as a model the server doesn't serve: a 409 with its code, naming the model
     * and the server, before any stream, and nothing ran here instead.
     */
    private void assertNotServed(String path, String body, String model) throws Exception {
        var r = call("POST", path, body);
        assertEquals(409, r.statusCode(), path + ": " + r.body());
        assertEquals(Json.obj("error", model + " is not served by " + remote.url() + "; nothing ran on this computer instead",
                "code", Placement.MODEL_NOT_SERVED), Json.object(r.body()), path);
    }

    /** A model the server doesn't serve, downloaded here and with models here on, is refused: never run here (#417). */
    @Test void aModelTheServerDoesntServeIsRefusedAndNothingRunsHere() throws Exception {
        String hi = "{\"model\": \"" + OTHER + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
        assertNotServed("/api/chat", hi, "other-Q8_0");
        assertNotServed("/api/chat/tools", hi, "other-Q8_0");
        assertTrue(remote.chats.isEmpty(), "nor asked of the server");
        assertFalse(studio.isLoaded(OTHER), "nothing loaded here");
    }

    /** The server's load is the stream's loading and loaded status, as a load here is, and done is timed without it. */
    @Test void theServersLoadIsTheSameStatusAsALoadHere() throws Exception {
        remote.coldLoad = Duration.ofMillis(1500);
        String s = chat(QWEN);
        var status = events(s, "status");
        assertEquals(List.of("loading", "loaded"), status.stream().map(e -> e.get("state")).toList(), s);
        assertEquals(Json.obj("state", "loading", "model", QWEN, "ranOn", remote.url()), status.getFirst());
        assertEquals(1.5, (double) status.get(1).get("loadSeconds"), 1e-9, "the server's own load time");
        assertEquals(remote.url(), status.get(1).get("ranOn"));
        assertTrue(s.indexOf("event: status") < s.indexOf("event: token"), "before the first piece");
        var done = event(s, "done");
        assertTrue((double) done.get("seconds") >= (double) done.get("firstTokenSeconds"), done.toString());

        serve(Placement.here());   // a load here, with no server: the same two states, saying where
        var local = events(chat(OTHER), "status");
        assertEquals(List.of("loading", "loaded"), local.stream().map(e -> e.get("state")).toList());
        assertEquals("this computer", local.getFirst().get("ranOn"));
        assertEquals(1, remote.chats.size(), "the server wasn't asked for the load here");
    }

    @Test void anUnreachableServerIsAnErrorNamingItAndNothingRunsHere() throws Exception {
        String gone;
        try (var s = new ServerSocket(0)) { gone = "http://127.0.0.1:" + s.getLocalPort(); }
        serve(new Placement(gone, null, true, true));
        var r = call("POST", "/api/chat", "{\"model\": \"" + OTHER + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(502, r.statusCode());
        assertEquals("can't reach the server (" + gone + "); nothing ran on this computer instead", Json.object(r.body()).get("error"));
        assertFalse(studio.isLoaded(OTHER), "not even a model the server wouldn't have served");
    }

    /** A key refused mid-session (the list answered, the chat didn't) is the stream's error, in fixed words, asked once. */
    @Test void aKeyRefusedMidSessionIsSaidSoAndNotTriedAgain() throws Exception {
        remote.refuseChats = true;
        String s = chat(QWEN);
        assertEquals("the server refused the key (" + remote.url() + ")", event(s, "error").get("message"));
        assertFalse(s.contains("SERVER-SAID"), s);
        assertEquals(3, remote.requests.get(), "the list, the model, the chat: once each");
        assertFalse(studio.isLoaded(QWEN));
    }

    /** A server that fails is the request's error, naming it, as fornax-api's client says it; nothing runs here. */
    @Test void aServerThatFailsIsAnErrorNamingIt() throws Exception {
        remote.failChats = true;
        String error = event(chat(QWEN), "error").get("message").toString();
        assertTrue(error.contains(remote.url()) && error.contains(StubFornaxServer.FAILURE), error);
        remote.failList = true;
        var r = call("POST", "/api/chat", "{\"model\": \"" + OTHER + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(502, r.statusCode());
        assertTrue(Json.object(r.body()).get("error").toString().contains(remote.url()), r.body());
        assertFalse(studio.isLoaded(QWEN) || studio.isLoaded(OTHER));
    }

    /**
     * A server's 409, a model it has no room for or one it hasn't loaded (fornax-api's {@code NoRoomException} and
     * {@code NotLoadedException}), is the server's failure as any other is, naming it: the stream's error, or a 502
     * before the stream; never this computer's 409, and nothing runs here.
     */
    @Test void aServersConflictIsAnErrorNamingIt() throws Exception {
        String noRoom = "{\"error\": {\"message\": \"qwen3-0.6b needs 2 GB, 1 GB is free SERVER-SAID\", \"code\": \"insufficient_memory\"},"
                + " \"id\": \"qwen3-0.6b\", \"pinned\": false, \"needed_bytes\": 2000, \"available_bytes\": 1000, \"holders\": []}";
        String notLoaded = "{\"error\": {\"message\": \"qwen3-0.6b isn't loaded SERVER-SAID\", \"code\": \"model_not_loaded\"},"
                + " \"id\": \"qwen3-0.6b\", \"pinned\": false, \"size_bytes\": 1000}";
        for (String body : List.of(noRoom, notLoaded)) {
            remote.chatStatus = 409;
            remote.chatBody = body;
            String error = event(chat(QWEN), "error").get("message").toString();
            assertTrue(error.contains(remote.url()) && error.contains("SERVER-SAID"), error);
            remote.chatStatus = 0;
            remote.listStatus = 409;
            remote.listBody = body;
            var r = call("POST", "/api/chat", "{\"model\": \"" + QWEN + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
            assertEquals(502, r.statusCode(), r.body());
            String before = Json.object(r.body()).get("error").toString();
            assertTrue(before.contains(remote.url()) && before.contains("SERVER-SAID"), before);
            remote.listStatus = 200;
            remote.listBody = null;
        }
        assertFalse(studio.isLoaded(QWEN));
    }

    @Test void aKeyRefusedBeforeTheStreamIsA502InFixedWords() throws Exception {
        remote.key = "fxk_right";
        var r = call("POST", "/api/chat", "{\"model\": \"" + QWEN + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(502, r.statusCode());
        assertEquals("the server refused the key (" + remote.url() + ")", Json.object(r.body()).get("error"));
    }

    /** Models here off changes nothing with a server: what it serves runs there, and another is the same 409. */
    @Test void withLocalOffAModelTheServerDoesntServeIsRefusedNamingIt() throws Exception {
        serve(new Placement(remote.url(), null, true, false));
        assertEquals(remote.url(), event(chat(QWEN), "done").get("ranOn"), "what it serves still runs");
        assertNotServed("/api/chat", "{\"model\": \"" + OTHER + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}",
                "other-Q8_0");
        // a load goes to the server, which doesn't serve it, so nothing loads; nor does an image it doesn't serve
        var load = call("POST", "/api/models/load", "{\"id\": \"" + OTHER + "\"}");
        assertEquals(409, load.statusCode(), load.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(load.body()).get("code"));
        var image = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"steps\": 1}");
        assertEquals(409, image.statusCode(), image.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(image.body()).get("code"));
        assertFalse(studio.isLoaded("image:flux2-klein"));
        assertFalse(studio.isLoaded(OTHER));
    }

    /** With a server, the files view lists nothing of this computer's cache, and deletes nothing in it (#749). */
    @Test void withAServerTheFilesViewIsTheServersAndDeletesNothingHere() throws Exception {
        serve(new Placement(remote.url(), null, true, true));
        var files = Json.object(call("GET", "/api/models/files", null).body());
        assertEquals(true, files.get("onServer"));
        assertTrue(Json.list(files, "files").isEmpty());
        assertTrue(Json.list(files, "partials").isEmpty());
        var r = call("POST", "/api/models/files/delete", "{\"repo\": \"o/x\", \"file\": \"x.gguf\"}");
        assertEquals(400, r.statusCode(), r.body());
        // the same where the server doesn't download (its host manages its models): this computer's files aren't its
        remote.health = "{\"status\": \"ok\", \"downloads\": false}";
        var off = call("POST", "/api/models/files/delete", "{\"repo\": \"o/x\", \"file\": \"x.gguf\"}");
        assertEquals(400, off.statusCode(), off.body());
    }

    /**
     * With no server, splitting a track into stems is refused, in words that say what runs it (fornax4j#1031): Studio's
     * own pool has no stems engine yet.
     */
    @Test void withNoServerStemsAreRefusedSayingWhatRunsThem() throws Exception {
        serve(Placement.here());
        var r = call("POST", "/api/stems", "{\"model\": \"stems:htdemucs\", \"audio\": \"\"}");
        assertEquals(409, r.statusCode(), r.body());
        var refusal = Json.object(r.body());
        assertEquals(Features.NEEDS_SERVER_CODE, refusal.get("code"));
        assertEquals("stems", refusal.get("feature"));
        assertTrue(String.valueOf(refusal.get("error")).contains("Settings → Other apps"), r.body());
        assertEquals(0, remote.requests.get(), "no server was asked");
    }

    /** With no server, models here off refuse every model, a 400 rather than a feature not supported. */
    @Test void withNoServerAndLocalOffEveryModelIsRefused() throws Exception {
        serve(new Placement(null, null, false, false));
        var r = call("POST", "/api/chat", "{\"model\": \"" + OTHER + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("other-Q8_0 would run on this computer, and models here are off (FORNAX_LOCAL=off) with no server set",
                Json.object(r.body()).get("error"));
        assertEquals(400, call("POST", "/api/models/load", "{\"id\": \"" + OTHER + "\"}").statusCode());
        String image = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"steps\": 1}").body();
        assertTrue(event(image, "error").get("message").toString().contains("FORNAX_LOCAL=off"), image);
        // with upsample it is refused before the stream, and ahead of the upsampler's files (flux2-klein has none)
        var upsampled = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"upsample\": true}");
        assertEquals(400, upsampled.statusCode(), upsampled.body());
        assertTrue(String.valueOf(Json.object(upsampled.body()).get("error")).contains("FORNAX_LOCAL=off"), upsampled.body());
        assertFalse(studio.isLoaded(OTHER));
        assertEquals(0, remote.requests.get(), "no server was asked");
    }

    /** A model the server serves needn't be downloaded here: Qwen3-VL isn't, and it runs there. */
    @Test void inspectRunsAVisionModelTheServerServesWithTheImage() throws Exception {
        remote.served = Map.of("qwen3-vl-4b", List.of("chat", "vision"));
        remote.pieces = List.of("A ", "square.");
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "png", png);
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        String s = call("POST", "/api/inspect", "{\"model\": \"" + VISION + "\", \"prompt\": \"What is it?\", \"image\": \"" + url + "\"}").body();
        var done = event(s, "done");
        assertEquals("A square.", done.get("text"));
        assertEquals(remote.url(), done.get("ranOn"));
        assertEquals(remote.url(), event(s, "status").get("ranOn"));
        @SuppressWarnings("unchecked")
        var content = (List<Object>) ((Map<String, Object>) Json.list(remote.chats.getFirst(), "messages").getFirst()).get("content");
        assertTrue(Json.write(content).contains("image_url") && Json.write(content).contains("What is it?"), Json.write(content));
        assertFalse(studio.isLoaded(VISION));
    }

    /** MedGemma's frequency penalty (fornax4j#832) reaches the server's chat request, as it does a model here. */
    @Test void inspectAsksTheServerWithTheModelsFrequencyPenalty() throws Exception {
        remote.served = Map.of("medgemma-4b", List.of("chat", "vision"));
        remote.pieces = List.of("Normal.");
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "png", png);
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        String s = call("POST", "/api/inspect", "{\"model\": \"vision:medgemma-4b\", \"prompt\": \"Describe it.\","
                + "\"image\": \"" + url + "\"}").body();
        assertEquals("Normal.", event(s, "done").get("text"), s);
        assertEquals(Catalog.MEDGEMMA_FREQUENCY_PENALTY, remote.chats.getFirst().get("frequency_penalty"));
    }

    /** With a schema the JSON is constrained, and a count-based penalty would shift its repeated digits: 0 is sent. */
    @Test void inspectWithASchemaSendsAFrequencyPenaltyOfZero() throws Exception {
        remote.served = Map.of("medgemma-4b", List.of("chat", "vision"));
        remote.pieces = List.of("{\"total\": 1}");
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "png", png);
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        call("POST", "/api/inspect", "{\"model\": \"vision:medgemma-4b\", \"prompt\": \"Read it.\","
                + "\"schema\": {\"type\": \"object\", \"properties\": {\"total\": {\"type\": \"number\"}}},\"image\": \"" + url + "\"}");
        assertNotNull(remote.chats.getFirst().get("response_format"));
        assertEquals(0.0, ((Number) remote.chats.getFirst().get("frequency_penalty")).doubleValue());
    }

    /** An OCR read and a schema filled from it, both on the server, each step saying where it ran. */
    @Test void inspectReadsAndFillsOnTheServerSayingWhereEachRan() throws Exception {
        downloadOcrAndFiller();
        remote.served = Map.of("paddleocr-vl", List.of("chat", "vision"), "qwen3-vl-4b", List.of("chat", "vision"));
        remote.pieces = List.of("{\"total\": ", "1}");
        String s = call("POST", "/api/inspect", readTheInvoice()).body();
        var structuring = events(s, "status").stream().filter(e -> "structuring".equals(e.get("state"))).findFirst().orElseThrow();
        assertEquals(remote.url(), structuring.get("ranOn"), s);
        assertEquals(remote.url(), structuring.get("readRanOn"));
        var done = event(s, "done");
        assertEquals(List.of(VISION, remote.url(), remote.url(), 1L), List.of(done.get("filledBy"), done.get("ranOn"),
                done.get("readRanOn"), ((Map<?, ?>) done.get("json")).get("total")), s);
        assertEquals(2, remote.chats.size(), "the read, then the fill");
        assertNotNull(remote.chats.get(1).get("response_format"), "the schema went to the server");
        assertFalse(studio.isLoaded(VISION) || studio.isLoaded(OCR), "nothing loaded here");
    }

    /**
     * With a server, the filler is one the server serves, not one downloaded here: Qwen3-VL, served there and not
     * downloaded here, fills the schema there, the server's models asked for once, and nothing is downloaded or loaded
     * here (fornax4j#417).
     */
    @Test void inspectFillsWithAModelTheServerServesThoughNotDownloadedHere() throws Exception {
        remote.served = Map.of("paddleocr-vl", List.of("chat", "vision"), "qwen3-vl-4b", List.of("chat", "vision"));
        remote.pieces = List.of("{\"total\": ", "1}");
        String s = call("POST", "/api/inspect", readTheInvoice()).body();
        var done = event(s, "done");
        assertEquals(List.of(VISION, remote.url(), remote.url(), 1L), List.of(done.get("filledBy"), done.get("ranOn"),
                done.get("readRanOn"), ((Map<?, ?>) done.get("json")).get("total")), s);
        assertEquals(2, remote.chats.size(), "the read, then the fill");
        assertEquals(1, remote.paths.stream().filter("/v1/models"::equals).count(), "its models asked for once");
        assertFalse(studio.catalog().find(VISION).orElseThrow().available(), "nothing downloaded here");
        assertFalse(studio.isLoaded(VISION) || studio.isLoaded(OCR), "nothing loaded here");
    }

    /**
     * With a server, an inspect's reader and filler are each placed, and each must be served there: an OCR model it
     * doesn't serve is refused, though downloaded here and its filler served, and neither step runs (fornax4j#417).
     */
    @Test void inspectWithAnOcrModelTheServerDoesntServeIsRefusedThoughItsFillerIsServed() throws Exception {
        downloadOcrAndFiller();
        remote.served = Map.of("qwen3-vl-4b", List.of("chat", "vision"));
        assertNotServed("/api/inspect", readTheInvoice(), studio.catalog().find(OCR).orElseThrow().name());
        assertTrue(remote.chats.isEmpty(), "neither step ran there");
        assertFalse(studio.isLoaded(VISION) || studio.isLoaded(OCR), "nor here");
    }

    /**
     * A server that serves no model to fill the schema with is a 409 naming it, though a filler is downloaded here:
     * nothing is asked of the server, and nothing runs here instead (fornax4j#417).
     */
    @Test void inspectWithNoFillerTheServerServesIsRefusedNamingIt() throws Exception {
        downloadOcrAndFiller();
        remote.served = Map.of("paddleocr-vl", List.of("chat", "vision"));
        var r = call("POST", "/api/inspect", readTheInvoice());
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Json.obj("error", remote.url() + " serves no vision model to fill the schema with; nothing ran on this"
                + " computer instead", "code", Placement.MODEL_NOT_SERVED), Json.object(r.body()));
        assertTrue(remote.chats.isEmpty(), "nothing asked of the server");
        assertFalse(studio.isLoaded(VISION) || studio.isLoaded(OCR), "nor run here");
    }

    /** With neither the reader nor a filler served, the refusal names the request's own model, not the filler. */
    @Test void inspectWithNeitherTheReaderNorAFillerServedNamesTheReader() throws Exception {
        downloadOcrAndFiller();
        remote.served = Map.of();
        assertNotServed("/api/inspect", readTheInvoice(), studio.catalog().find(OCR).orElseThrow().name());
        assertTrue(remote.chats.isEmpty(), "neither step ran there");
        assertFalse(studio.isLoaded(VISION) || studio.isLoaded(OCR), "nor here");
    }

    private void downloadOcrAndFiller() throws Exception {
        Path cache = dir.resolve("hub");
        for (var w : List.of(LlamaModel.Weights.PADDLEOCR_VL, LlamaModel.Weights.QWEN3_VL_4B)) {
            put(cache, w.repo, w.modelFile);
            put(cache, w.repo, w.mmprojFile);
        }
    }

    /** An OCR inspect with a schema, so that a filler fills it from what was read. */
    private static String readTheInvoice() throws Exception {
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "png", png);
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        return "{\"model\": \"" + OCR + "\", \"prompt\": \"Read the invoice.\","
                + "\"schema\": {\"type\": \"object\", \"properties\": {\"total\": {\"type\": \"number\"}}},"
                + "\"image\": \"" + url + "\"}";
    }

    /** A vision model the server doesn't serve is refused before its files here are looked for: none are needed. */
    @Test void inspectWithAVisionModelTheServerDoesntServeIsRefusedNotLookedForHere() throws Exception {
        remote.served = Map.of();
        var r = call("POST", "/api/inspect", "{\"model\": \"" + VISION + "\", \"prompt\": \"x\", \"image\": \"\"}");
        assertEquals(400, r.statusCode(), "no image is still the request's fault");
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", png);
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        assertNotServed("/api/inspect", "{\"model\": \"" + VISION + "\", \"prompt\": \"x\", \"image\": \"" + url + "\"}",
                studio.catalog().find(VISION).orElseThrow().name());
        assertFalse(studio.isLoaded(VISION));
    }

    /** The tool-calling demo on the server: its tool call is run here and answered, then the model answers in words. */
    @SuppressWarnings("unchecked")
    @Test void theToolDemoRunsOnTheServer() throws Exception {
        remote.toolCalls = "[{\"index\": 0, \"id\": \"call_0\", \"type\": \"function\", \"function\": {\"name\": \"calculate\","
                + " \"arguments\": \"{\\\"expression\\\": \\\"6 * 7\\\"}\"}}]";
        remote.pieces = List.of("It is ", "42.");
        String s = call("POST", "/api/chat/tools", "{\"model\": \"" + QWEN + "\", \"messages\": [{\"role\": \"user\", \"content\": \"6 * 7?\"}]}").body();
        assertEquals("42", event(s, "tool").get("result"));
        assertEquals("It is 42.", ((Map<?, ?>) event(s, "assistant").get("message")).get("content"));
        assertEquals(remote.url(), event(s, "done").get("ranOn"));
        assertEquals(2, remote.chats.size());
        // the call's answer goes back under the id fornax-api gave the call, with the tools offered again
        List<Object> sent = Json.list(remote.chats.get(1), "messages");
        var call = (Map<?, ?>) Json.list((Map<String, Object>) sent.get(1), "tool_calls").getFirst();
        assertEquals(Json.obj("role", "tool", "content", "42", "tool_call_id", call.get("id")), sent.get(2));
        assertEquals(2, Json.list(remote.chats.get(1), "tools").size());
    }

    // ---- the placement's routes ----

    @Test void theStatusSaysWhereModelsRunAndNeverTheKey() throws Exception {
        serve(new Placement(remote.url(), "fxk_secret-key", true, false));
        var r = call("GET", "/api/placement", null);
        assertEquals(200, r.statusCode());
        assertEquals(Json.obj("placement", "server", "server", remote.url(), "provided", true, "valid", true, "problem", null,
                "local", "off", "features", PlacementTest.SERVER_FEATURES, "devices", List.of()), Json.object(r.body()));
        assertFalse(r.body().contains("fxk_"), r.body());
    }

    /**
     * A server set in Settings that can't be used: the backend runs, its status says why, and chat, tools and inspect
     * are a 409 naming the problem, never a run here, and so are an explicit load, an image, a song and a transcription,
     * which go to the server (fornax4j#417, fornax-studio#143).
     */
    @Test void withAnInvalidSettingsServerTheStatusSaysWhyAndNothingRunsHere() throws Exception {
        serve(Placement.of(Map.of("FORNAX_SERVER", "http://gpu-box:8080/", Placement.MARKER, "settings",
                "FORNAX_API_KEY", "fxk_secret-key")::get));
        var status = call("GET", "/api/placement", null);
        assertEquals(200, status.statusCode());
        assertEquals(Json.obj("placement", "server", "server", "http://gpu-box:8080", "provided", false, "valid", false,
                "problem", Placement.KEY_IN_CLEAR, "local", "on", "features", PlacementTest.SERVER_FEATURES, "devices", List.of()), Json.object(status.body()));
        assertEachPlacedRequestIsRefusedWith(Placement.KEY_IN_CLEAR);

        var load = call("POST", "/api/models/load", "{\"id\": \"" + OTHER + "\"}");
        assertEquals(409, load.statusCode(), load.body());
        assertEquals(Placement.SERVER_UNUSABLE, Json.object(load.body()).get("code"), "a load goes to the server, which can't be used");
        assertFalse(((String) Json.object(load.body()).get("error")).contains("fxk_"), "never the key");
        var image = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"steps\": 1}");
        assertEquals(409, image.statusCode(), image.body());
        assertEquals(Placement.SERVER_UNUSABLE, Json.object(image.body()).get("code"), "an image goes to the server, which can't be used");
        var song = call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"caption\": \"folk\", \"duration\": 1}");
        assertEquals(409, song.statusCode(), song.body());
        assertEquals(Placement.SERVER_UNUSABLE, Json.object(song.body()).get("code"), "so does a song");
        var heard = call("POST", "/api/transcribe", Json.write(Json.obj("model", "transcription:whisper-base.en",
                "audio", ServerRunsTest.wav(1))));
        assertEquals(409, heard.statusCode(), heard.body());
        assertEquals(Placement.SERVER_UNUSABLE, Json.object(heard.body()).get("code"), "and a transcription");
        assertFalse(studio.isLoaded(OTHER));
        assertEquals(0, remote.requests.get());
    }

    /**
     * Chat, tools and inspect are each a 409 with {@code problem} and the code {@link Placement#SERVER_UNUSABLE}, never
     * the key, and nothing runs here instead.
     */
    private void assertEachPlacedRequestIsRefusedWith(String problem) throws Exception {
        String expected = problem + "; nothing ran on this computer instead (change the server in Settings)";
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", png);
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        for (var r : List.of(
                call("POST", "/api/chat", "{\"model\": \"" + OTHER + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"),
                call("POST", "/api/chat/tools", "{\"model\": \"" + QWEN + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"),
                call("POST", "/api/inspect", "{\"model\": \"" + VISION + "\", \"prompt\": \"x\", \"image\": \"" + url + "\"}"),
                call("POST", "/api/inspect", readTheInvoice()))) {   // its filler too, though none is downloaded here
            assertEquals(409, r.statusCode(), r.body());
            assertEquals(Json.obj("error", expected, "code", Placement.SERVER_UNUSABLE), Json.object(r.body()));
            assertFalse(r.body().contains("fxk_"), r.body());
        }
        assertFalse(studio.isLoaded(OTHER) || studio.isLoaded(QWEN), "nothing ran here instead");
    }

    /**
     * A server saved in Settings with user info, a query or a fragment, which the check refuses, starts the backend
     * invalid as any unusable server does: its status says why, without them, and what would ask it is a 409.
     */
    @Test void aSettingsServerWithAUserAQueryOrAFragmentIsInvalidAsTheCheckSays() throws Exception {
        serve(Placement.of(Map.of("FORNAX_SERVER", remote.url().replace("http://", "http://me:pw@") + "/?k=fxk_secret-key",
                Placement.MARKER, "settings")::get));
        var status = call("GET", "/api/placement", null);
        assertEquals(Json.obj("placement", "server", "server", remote.url(), "provided", false, "valid", false,
                "problem", Placement.CHECK_URL_PARTS, "local", "on", "features", PlacementTest.SERVER_FEATURES, "devices", List.of()), Json.object(status.body()));
        assertFalse(status.body().contains("pw") || status.body().contains("fxk_"), status.body());
        assertEachPlacedRequestIsRefusedWith(Placement.CHECK_URL_PARTS);
        assertEquals(0, remote.requests.get(), "never asked");
    }

    /** A backend whose server is Settings' to choose, none chosen yet: the check's only use. */
    private void serveSettings() throws Exception {
        serve(Placement.of(Map.of(Placement.MARKER, "settings")::get));
    }

    @Test void theCheckRouteNeverEchoesTheKeyOrTheServersWords() throws Exception {
        serveSettings();
        remote.key = "fxk_right";
        var r = call("POST", "/api/placement/check", "{\"url\": \"" + remote.url() + "\", \"key\": \"fxk_wrong-one\"}");
        assertEquals(200, r.statusCode());
        assertEquals("key-refused", Json.object(r.body()).get("status"));
        assertFalse(r.body().contains("fxk_wrong-one") || r.body().contains("SERVER-SAID"), r.body());
        var ok = Json.object(call("POST", "/api/placement/check",
                "{\"url\": \"" + remote.url() + "/\", \"key\": \"fxk_right\"}").body());
        assertEquals(List.of("ok", 1L), List.of(ok.get("status"), ok.get("models")), "trailing slash");
        var plain = Json.object(call("POST", "/api/placement/check", "{\"url\": \"http://unreachable.invalid:9\"}").body());
        assertNotNull(plain.get("warning"), plain.toString());
        assertEquals(400, call("POST", "/api/placement/check", "{\"url\": 7}").statusCode());
        assertEquals(400, call("POST", "/api/placement/check", "{\"url\": \"ftp://x\", \"key\": \"fxk_k\"}").statusCode());
    }

    /**
     * The check asks a server on this machine directly, the JVM's proxy selector never asked about it, as fornax-api's
     * client never asks it of such a server; a server elsewhere it asks through the selector as it is at each check,
     * as Settings may name either to the one client. The first selector is set before the route's client is made, as
     * that client would otherwise take it as its own.
     */
    @Test void theCheckRouteAsksAServerOnThisMachineDirectlyAndOneElsewhereThroughTheProxySelector() throws Exception {
        Duration before = Placement.checkTimeout;
        Placement.checkTimeout = Duration.ofMillis(300);   // the route's client connects within it: made by serve
        try {
            var said = new String[1];
            var here = RecordingProxySelector.during(() -> {
                serveSettings();
                return said[0] = call("POST", "/api/placement/check", "{\"url\": \"" + remote.url() + "\"}").body();
            });
            assertEquals("ok", Json.object(said[0]).get("status"), said[0]);
            assertFalse(here.askedAbout(URI.create(remote.url()).getPort()), here.asked.toString());
            var elsewhere = RecordingProxySelector.during(() -> call("POST", "/api/placement/check",
                    "{\"url\": \"http://192.0.2.1:9\"}"));   // TEST-NET: nothing answers
            assertTrue(elsewhere.askedAbout(9), elsewhere.asked.toString());
        } finally {
            Placement.checkTimeout = before;
        }
    }

    /** Of a server's answer that isn't a list of models, only its status is said: never its body, error or not. */
    @Test void theCheckRouteNeverEchoesTheServersAnswer() throws Exception {
        serveSettings();
        String said = "STUB-BODY-Zq81-SHOWN";
        for (int status : new int[] {500, 404, 200}) {
            remote.listStatus = status;
            remote.listBody = "{\"error\": {\"message\": \"" + said + "\"}, \"detail\": \"" + said + "\"}";
            var r = call("POST", "/api/placement/check", "{\"url\": \"" + remote.url() + "\"}");
            assertEquals(200, r.statusCode(), r.body());
            assertEquals("failed", Json.object(r.body()).get("status"));
            String expected = status == 200 ? "the server answered, but not with a list of models"
                    : "the server answered with HTTP " + status;
            assertEquals(expected, Json.object(r.body()).get("message"));
            assertFalse(r.body().contains(said), r.body());
        }
    }

    /** A server that redirects is a failure, and where it pointed is never asked, so the key goes nowhere else. */
    @Test void theCheckRouteDoesntFollowARedirectSoTheKeyReachesOnlyTheServerChecked() throws Exception {
        serveSettings();
        try (var elsewhere = new StubFornaxServer()) {
            remote.listStatus = 302;
            remote.listLocation = elsewhere.url() + "/v1/models";
            var r = call("POST", "/api/placement/check",
                    "{\"url\": \"" + remote.url() + "\", \"key\": \"fxk_secret-key\"}");
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(Json.obj("status", "failed", "reachable", true, "ok", false, "models", null,
                    "message", "the server answered with HTTP 302", "warning", null), Json.object(r.body()));
            assertFalse(r.body().contains(elsewhere.url()) || r.body().contains("fxk_"), r.body());
            assertEquals(1, remote.requests.get());
            assertEquals(0, elsewhere.requests.get(), "the redirect's target was never asked, with the key or without");
        }
    }

    /** Only the server's own URL is checked: one with user info, a query or a fragment is refused, and nothing asked. */
    @Test void theCheckRouteRefusesAUrlWithAUserAQueryOrAFragment() throws Exception {
        serveSettings();
        String host = remote.url().substring("http://".length());
        for (String url : List.of("http://someone:pw@" + host, "http://someone@" + host,
                remote.url() + "/?next=elsewhere", remote.url() + "/v1?x=1", remote.url() + "#models")) {
            var r = call("POST", "/api/placement/check", "{\"url\": \"" + url + "\"}");
            assertEquals(400, r.statusCode(), url);
            assertEquals(Placement.CHECK_URL_PARTS, Json.object(r.body()).get("error"), url);
        }
        assertEquals(0, remote.requests.get());
    }

    /** A provided server isn't Settings' to change, so there is nothing to check: refused, and no server is asked. */
    @Test void theCheckRouteIsRefusedWhenTheServerIsProvided() throws Exception {
        try (var other = new StubFornaxServer()) {
            for (var placement : List.of(new Placement(remote.url(), null, true, true),
                    Placement.of(Map.of(Placement.MARKER, "provided")::get))) {
                serve(placement);
                for (String url : List.of(remote.url(), other.url())) {
                    var r = call("POST", "/api/placement/check",
                            "{\"url\": \"" + url + "\", \"key\": \"fxk_secret-key\"}");
                    assertEquals(409, r.statusCode(), r.body());
                    assertEquals(Json.obj("error", Placement.CHECK_PROVIDED, "code", Placement.SERVER_PROVIDED),
                            Json.object(r.body()));
                }
                for (String unread : List.of("{\"url\": 7}", "not json")) {   // a 409 before the body is read: never a 400
                    var r = call("POST", "/api/placement/check", unread);
                    assertEquals(409, r.statusCode(), unread + ": " + r.body());
                    assertEquals(Json.obj("error", Placement.CHECK_PROVIDED, "code", Placement.SERVER_PROVIDED),
                            Json.object(r.body()), unread);
                }
            }
            assertEquals(0, remote.requests.get() + other.requests.get());
        }
    }

    @Test void thePlacementRoutesNeedTheStudiosSecret() throws Exception {
        server.stop();
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), "s3cret", new Placement(remote.url(), null, true, true));
        server.start(() -> null);
        assertEquals(403, call("GET", "/api/placement", null).statusCode());
        assertEquals(403, call("POST", "/api/placement/check", "{\"url\": \"" + remote.url() + "\"}").statusCode());
        assertEquals(0, remote.requests.get());
    }
}
