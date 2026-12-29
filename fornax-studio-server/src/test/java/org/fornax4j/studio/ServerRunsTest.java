package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The image, song, video and transcribe routes with a Fornax4j Server (fornax-studio#143, fornax4j#1206): each runs on the model the server
 * serves, through fornax-api's typed calls, its result written to the outputs as a run here writes it; what the server
 * refuses is the stream's error in the server's words. Against {@link StubFornaxServer}, which answers as fornax-server's
 * handlers do: no network, no engine, no real model.
 */
class ServerRunsTest {
    @TempDir Path dir;
    private StubFornaxServer remote;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        remote = new StubFornaxServer();
        Map<String, List<String>> served = new LinkedHashMap<>();
        served.put("qwen-image", List.of("image"));
        served.put("qwen-image-edit", List.of("image_edit"));
        served.put("flux2-klein", List.of("image", "image_edit"));
        served.put("acme/painter", List.of("image_edit"));   // no preset of this computer's: its traits say what it takes
        served.put("ace-step-turbo", List.of("song"));
        served.put("whisper-base.en", List.of("transcription", "word_times", "language"));
        served.put("qwen3-asr-0.6b", List.of("transcription"));
        served.put("lfm3-audio-asr", List.of("transcription", "language"));
        served.put("htdemucs", List.of("stems"));
        served.put("ltx-2.5-distilled", List.of("video"));
        remote.served = served;
        // every kind stubbed here, so that a run on this computer would answer rather than fail: none must
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null, new Placement(remote.url(), null, true, true));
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

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        return call("POST", path, Json.write(body));
    }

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

    /** A WAV of {@code seconds} of silence at 16 kHz, as a data: URL. */
    static String wav(double seconds) {
        return "data:audio/wav;base64," + Base64.getEncoder().encodeToString(Audio.ofMono(new float[(int) (seconds * 16000)], 16000).wav());
    }

    private static String png(int width, int height) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }

    /** What {@code /api/outputs} serves of a done event's url, which must be there. */
    private byte[] output(Map<String, Object> done) throws Exception {
        var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + done.get("url"))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode(), String.valueOf(done.get("url")));
        assertArrayEquals(Files.readAllBytes(Path.of((String) done.get("file"))), r.body());
        return r.body();
    }

    @Test void thePlacementSaysImagesSongsVideoAndTranscriptionRunOnTheServer() throws Exception {
        var features = (Map<?, ?>) Json.object(call("GET", "/api/placement", null).body()).get("features");
        assertEquals(PlacementTest.SERVER_FEATURES, features);
        for (String f : List.of("image", "song", "video", "transcription")) assertEquals("server", features.get(f), f);
    }

    // ---- images ----

    @Test void anImageIsDrawnOnTheServerAndWrittenToTheOutputs() throws Exception {
        String s = post("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "a fox", "width", 512, "height", 256,
                "steps", 3, "seed", 7)).body();
        assertEquals(Json.obj("path", "/v1/images/generations", "model", "qwen-image", "prompt", "a fox", "n", 1L,
                "size", "512x256", "response_format", "b64_json", "steps", 3L, "cfg_scale", 2.5, "seed", 7L, "stream", true),
                remote.work.getFirst(), "the preset's guidance, the request's steps and seed; streamed, as fornax-api's async draws are");
        var done = event(s, "done");
        assertEquals(512L, done.get("width"));
        assertEquals(256L, done.get("height"));
        assertEquals(3L, done.get("steps"));
        assertEquals(2.5, done.get("cfg"));
        assertEquals(7L, done.get("seed"));
        assertEquals(0L, done.get("refImages"));
        assertEquals(false, done.get("stub"));
        assertEquals(remote.url(), done.get("ranOn"));
        assertTrue(String.valueOf(done.get("url")).matches("/api/outputs/image-.*\\.png"), done.toString());
        assertTrue(done.get("seconds") instanceof Number && done.get("secondsPerStep") instanceof Number, done.toString());
        var img = ImageIO.read(new ByteArrayInputStream(output(done)));
        assertEquals(512, img.getWidth());
        assertEquals(remote.url(), event(s, "status").get("ranOn"));
        assertTrue(events(s, "progress").isEmpty(), "the server's reply isn't streamed: no progress");
        assertFalse(studio.isLoaded("image:qwen-image-2512"), "nothing loaded here");
    }

    /** A server's model with no preset here: its own steps and guidance, which done doesn't invent. */
    @Test void aServerModelsOwnSettingsAreLeftToItAndNull() throws Exception {
        remote.served = Map.of("acme/drawer", List.of("image"));
        var done = event(post("/api/image", Json.obj("model", "image:acme/drawer", "prompt", "a fox", "seed", 1)).body(), "done");
        var sent = remote.work.getFirst();
        assertFalse(sent.containsKey("steps") || sent.containsKey("cfg_scale"), sent.toString());
        assertEquals("768x768", sent.get("size"), "Studio's own size, which it sends");
        assertNull(done.get("steps"));
        assertNull(done.get("cfg"));
        assertNull(done.get("secondsPerStep"));
        assertEquals(768L, done.get("width"));
    }

    @Test void anEditGoesToTheServerWithItsReferenceImages() throws Exception {
        String s = post("/api/image", Json.obj("model", "image:flux2-klein", "prompt", "make it night", "steps", 2, "seed", 5,
                "image", List.of(png(320, 272), png(64, 64)))).body();
        var sent = remote.work.getFirst();
        assertEquals("/v1/images/edits", sent.get("path"));
        assertEquals("flux2-klein", sent.get("model"));
        assertEquals("make it night", sent.get("prompt"));
        assertEquals("320x272", sent.get("size"), "the first reference's size, as here");
        assertEquals(List.of("320x272", "64x64"), sent.get("images"));
        assertEquals(5L, sent.get("seed"));
        var done = event(s, "done");
        assertEquals(2L, done.get("refImages"));
        assertEquals(320L, done.get("width"));
        assertEquals(272L, done.get("height"));
        output(done);
    }

    /**
     * Another text encoder goes to the server as its {@code text_encoder}, on a draw and on an edit, for the server to
     * find in its own cache and check (#813): nothing is looked up here, and done says which encoder drew.
     */
    @Test void aTextEncoderGoesToTheServer() throws Exception {
        var done = event(post("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "a fox", "seed", 7,
                "textEncoder", "someone/enc-GGUF:Q8_0")).body(), "done");
        assertEquals("someone/enc-GGUF:Q8_0", remote.work.getFirst().get("text_encoder"), "not in this computer's cache: the server's to find");
        assertEquals("someone/enc-GGUF:Q8_0", done.get("textEncoder"));
        var edited = event(post("/api/image", Json.obj("model", "image:flux2-klein", "prompt", "make it night", "seed", 5,
                "image", List.of(png(64, 64)), "textEncoder", "qwen3-vl-4b")).body(), "done");
        assertEquals("/v1/images/edits", remote.work.get(1).get("path"));
        assertEquals("qwen3-vl-4b", remote.work.get(1).get("text_encoder"), "an edit carries it too");
        assertEquals("qwen3-vl-4b", edited.get("textEncoder"));
        var plain = event(post("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "a fox")).body(), "done");
        assertFalse(remote.work.get(2).containsKey("text_encoder"), "none named: the model's own");
        assertNull(plain.get("textEncoder"));
        var blank = post("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "a fox", "textEncoder", ""));
        assertEquals(400, blank.statusCode(), blank.body());
        assertTrue(blank.body().contains("textEncoder must not be blank"), blank.body());
        assertEquals(3, remote.work.size(), "a blank one isn't sent");
    }

    /**
     * {@code upsample} goes to the server as fornax-api's {@code withUpsample}, on a draw and on an edit, for the server
     * to find its upsampler on its own disk (fornax-studio#226): nothing is looked up here, and done's revisedPrompt is
     * the server's caption, as it gave it; without it nothing is sent and revisedPrompt is null.
     */
    @Test void upsampleGoesToTheServerAndItsCaptionComesBack() throws Exception {
        var done = event(post("/api/image", Json.obj("model", "image:flux2-klein", "prompt", "a fox", "seed", 7,
                "upsample", true)).body(), "done");
        assertEquals(true, remote.work.getFirst().get("upsample"), remote.work.getFirst().toString());
        assertEquals(StubFornaxServer.REVISED + "a fox", done.get("revisedPrompt"));
        var edited = event(post("/api/image", Json.obj("model", "image:flux2-klein", "prompt", "make it night", "seed", 5,
                "image", List.of(png(64, 64)), "upsample", true)).body(), "done");
        assertEquals("/v1/images/edits", remote.work.get(1).get("path"));
        assertEquals("true", remote.work.get(1).get("upsample"), "an edit's form carries it too");
        assertEquals(StubFornaxServer.REVISED + "make it night", edited.get("revisedPrompt"));
        var plain = event(post("/api/image", Json.obj("model", "image:flux2-klein", "prompt", "a fox", "upsample", false)).body(), "done");
        assertFalse(remote.work.get(2).containsKey("upsample"), "false: not sent");
        assertTrue(plain.containsKey("revisedPrompt") && plain.get("revisedPrompt") == null, plain.toString());
        var bad = post("/api/image", Json.obj("model", "image:flux2-klein", "prompt", "a fox", "upsample", "yes"));
        assertEquals(400, bad.statusCode(), bad.body());
        assertTrue(bad.body().contains("upsample is a boolean: true or false"), bad.body());
        assertEquals(3, remote.work.size(), "one that isn't a boolean isn't sent");
    }

    /** The server's refusal of an upsample (its upsampler isn't on its disk) is the stream's error, in its words. */
    @Test void aServersRefusalToUpsampleIsTheStreamsError() throws Exception {
        remote.workStatus = 404;
        remote.workBody = Json.write(Json.obj("error", Json.obj("message", "flux3-klein's prompt upsampler is not downloaded SERVER-WORDS",
                "code", "model_not_found", "param", "upsample")));
        var error = event(post("/api/image", Json.obj("model", "image:flux2-klein", "prompt", "a fox", "upsample", true)).body(), "error");
        assertTrue(String.valueOf(error.get("message")).contains("SERVER-WORDS"), error.toString());
        assertEquals(List.of(), Files.list(studio.outputs()).toList(), "nothing written");
    }

    /**
     * With a server, an image preset whose set has an upsampler says so in its defaults, but not whether the server has
     * it on its disk, which Studio can't read: onDisk and sizeBytes are null, and pull too, as a server's download
     * route takes no optional group; command is what to run there. A pull with {@code with} is a 400 saying so.
     */
    @Test void withAServerTheUpsamplerDefaultClaimsNothingOfItsDisk() throws Exception {
        remote.served = Map.of("flux3-klein", List.of("image", "image_edit"), "flux2-klein", List.of("image", "image_edit"));
        var models = Json.list(Json.object(call("GET", "/api/models", null).body()), "models");
        Map<?, ?> klein3 = null, klein2 = null;
        for (Object o : models) {
            var m = (Map<?, ?>) o;
            if (m.get("id").equals("image:flux3-klein")) klein3 = m;
            if (m.get("id").equals("image:flux2-klein")) klein2 = m;
        }
        assertNotNull(klein3, models.toString());
        assertNotNull(klein2, models.toString());
        var upsampler = (Map<?, ?>) ((Map<?, ?>) klein3.get("defaults")).get("upsampler");
        assertNotNull(upsampler, klein3.toString());
        assertTrue(upsampler.containsKey("onDisk") && upsampler.get("onDisk") == null, upsampler.toString());
        assertNull(upsampler.get("sizeBytes"));
        assertTrue(upsampler.containsKey("pull") && upsampler.get("pull") == null, upsampler.toString());
        assertEquals("fornax pull flux3-klein --with pup", upsampler.get("command"));
        assertEquals("FLUX 3 Image Klein prompt upsampler", upsampler.get("title"));
        assertTrue(String.valueOf(upsampler.get("license")).startsWith("Apache-2.0"), "the group's own licence, said before it downloads");
        assertFalse(((Map<?, ?>) klein2.get("defaults")).containsKey("upsampler"), klein2.toString());

        var pull = post("/api/models/pull", Json.obj("id", "flux3-klein", "with", List.of("pup")));
        assertEquals(400, pull.statusCode(), pull.body());
        assertTrue(pull.body().contains("run fornax pull flux3-klein --with pup on the server"), pull.body());
        assertTrue(remote.downloads.isEmpty(), "nothing asked of the server: " + remote.downloads);
        // a group the set hasn't isn't sent to the server's shell either: the refusal is the set's own
        var unknown = post("/api/models/pull", Json.obj("id", "flux3-klein", "with", List.of("nope")));
        assertEquals(400, unknown.statusCode(), unknown.body());
        assertTrue(unknown.body().contains("flux3-klein has no optional nope; it has pup"), unknown.body());
        var plan = post("/api/models/plan", Json.obj("id", "flux3-klein", "with", List.of("pup")));
        assertEquals(400, plan.statusCode(), plan.body());
        assertTrue(plan.body().contains("run fornax pull flux3-klein --with pup on the server"), plan.body());
    }

    @Test void whatAModelTakesOfReferenceImagesIsCheckedBeforeTheServerIsAskedToDraw() throws Exception {
        var none = post("/api/image", Json.obj("model", "image:qwen-image-edit", "prompt", "night"));
        assertEquals(400, none.statusCode(), none.body());
        assertTrue(none.body().contains("edits an image: add a reference image"), none.body());
        // more than the set takes, which the server would refuse too
        var many = post("/api/image", Json.obj("model", "image:qwen-image-edit", "prompt", "night",
                "image", Collections.nCopies(4, png(32, 32))));
        assertEquals(400, many.statusCode(), many.body());
        assertTrue(many.body().contains("takes at most 3 reference images, not 4"), many.body());
        // no preset here: its traits on the server say it needs one
        var painter = post("/api/image", Json.obj("model", "image:acme/painter", "prompt", "night"));
        assertEquals(400, painter.statusCode(), painter.body());
        assertTrue(painter.body().contains("edits an image"), painter.body());
        var unwanted = post("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "night", "image", png(64, 64)));
        assertEquals(400, unwanted.statusCode(), unwanted.body());
        var steps = post("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "night", "steps", 500));
        assertEquals(400, steps.statusCode(), "checked as the server checks it: " + steps.body());
        assertTrue(remote.work.isEmpty(), "nothing asked to draw");
    }

    /**
     * A server's model with no preset here takes reference images as its traits there say: one that draws and edits
     * may have them or not, one that only draws refuses them, and one the server doesn't list is left to the placement.
     */
    @Test void aServerModelsTraitsSayWhatItTakesOfReferenceImages() throws Exception {
        remote.served = Map.of("acme/both", List.of("image", "image_edit"), "acme/drawer", List.of("image"));
        var drawn = post("/api/image", Json.obj("model", "image:acme/both", "prompt", "a fox", "width", 256, "height", 256));
        assertEquals("/v1/images/generations", remote.work.getLast().get("path"), drawn.body());
        var edited = post("/api/image", Json.obj("model", "image:acme/both", "prompt", "night", "image", png(256, 256)));
        assertEquals("/v1/images/edits", remote.work.getLast().get("path"), edited.body());
        assertEquals(2, remote.work.size());
        var unwanted = post("/api/image", Json.obj("model", "image:acme/drawer", "prompt", "night", "image", png(64, 64)));
        assertEquals(400, unwanted.statusCode(), unwanted.body());
        assertTrue(unwanted.body().contains("takes no reference image"), unwanted.body());
        // with no preset to say how many, at most MAX_REF_IMAGES, and the server holds it to its own
        var many = post("/api/image", Json.obj("model", "image:acme/both", "prompt", "night",
                "image", Collections.nCopies(StudioServer.MAX_REF_IMAGES + 1, png(32, 32))));
        assertEquals(400, many.statusCode(), many.body());
        assertTrue(many.body().contains("takes at most 4 reference images, not 5"), many.body());
        var unlisted = post("/api/image", Json.obj("model", "image:acme/ghost", "prompt", "night", "image", png(64, 64)));
        assertEquals(409, unlisted.statusCode(), unlisted.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(unlisted.body()).get("code"));
        assertEquals(2, remote.work.size(), "nothing more asked to draw");
    }

    @Test void aModelTheServerDoesntServeIsRefusedNamingIt() throws Exception {
        var r = post("/api/image", Json.obj("model", "image:z-image-turbo", "prompt", "a fox"));
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
        assertTrue(Json.str(Json.object(r.body()), "error", "").contains(remote.url()), r.body());
        assertTrue(remote.work.isEmpty());
    }

    // ---- songs ----

    @Test void aSongIsMadeOnTheServerFromWhatItTakes() throws Exception {
        String s = post("/api/song", Json.obj("model", "song:acestep-turbo", "caption", "folk", "lyrics", "la la", "duration", 2,
                "seed", 9, "bpm", 120, "keyscale", "D minor", "cfg", 2.0)).body();
        assertEquals(Json.obj("path", "/v1/audio/songs", "model", "ace-step-turbo", "prompt", "folk", "lyrics", "la la",
                "duration", 2L, "seed", 9L, "steps", 8L, "response_format", "wav"), remote.work.getFirst(),
                "the preset's steps; no bpm, key or cfg, which the server doesn't take");
        var done = event(s, "done");
        assertEquals(2.0, done.get("audioSeconds"));
        assertEquals(9L, done.get("seed"));
        assertNull(done.get("request"));
        assertNull(done.get("score"));
        assertEquals(false, done.get("stub"));
        assertEquals(remote.url(), done.get("ranOn"));
        assertTrue(String.valueOf(done.get("url")).matches("/api/outputs/song-.*\\.wav"), done.toString());
        assertEquals(2.0, Audio.readWav(output(done)).seconds(), 1e-9);
        assertEquals("generating", event(s, "status").get("state"));
    }

    @Test void aSongsEngineRequestIsRefusedOnAServer() throws Exception {
        var r = post("/api/song", Json.obj("model", "song:acestep-turbo", "request", Json.obj("caption", "folk")));
        assertEquals(400, r.statusCode(), r.body());
        var seed = post("/api/song", Json.obj("model", "song:acestep-turbo", "caption", "folk", "seed", 1L << 33));
        assertEquals(400, seed.statusCode(), "checked as the server checks it: " + seed.body());
        var longer = post("/api/song", Json.obj("model", "song:acestep-turbo", "caption", "folk", "duration", 601));
        assertEquals(400, longer.statusCode(), longer.body());
        assertTrue(longer.body().contains("at most 600 seconds"), "as here: " + longer.body());
        var mute = post("/api/song", Json.obj("model", "song:acestep-turbo", "caption", " ", "duration", 1));
        assertEquals(400, mute.statusCode(), mute.body());
        assertTrue(remote.work.isEmpty());
    }

    /** The server's refusal mid-request is the stream's error, in its words under its name, as a chat's is. */
    @Test void aRefusalOfTheServersIsTheStreamsErrorInItsWords() throws Exception {
        remote.workStatus = 409;
        remote.workBody = Json.write(Json.obj("error", Json.obj("message", "no room for ace-step-turbo SERVER-WORDS",
                "code", "insufficient_memory"), "needed_bytes", 9L << 30, "available_bytes", 1L << 30));
        var song = event(post("/api/song", Json.obj("model", "song:acestep-turbo", "caption", "folk", "duration", 1)).body(), "error");
        assertEquals("the server (" + remote.url() + "): no room for ace-step-turbo SERVER-WORDS", song.get("message"));

        remote.workBody = Json.write(Json.obj("error", Json.obj("message", "whisper-base.en isn't loaded SERVER-WORDS",
                "code", "model_not_loaded"), "id", "whisper-base.en"));
        var heard = event(post("/api/transcribe", Json.obj("model", "transcription:whisper-base.en", "audio", wav(1))).body(), "error");
        assertEquals("the server (" + remote.url() + "): whisper-base.en isn't loaded SERVER-WORDS", heard.get("message"));

        remote.workStatus = 500;
        remote.workBody = Json.write(Json.obj("error", Json.obj("message", "the GPU fell over SERVER-WORDS", "type", "server_error")));
        var image = event(post("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "a fox")).body(), "error");
        assertEquals("the server (" + remote.url() + "): the GPU fell over SERVER-WORDS", image.get("message"));
        assertEquals(List.of(), Files.list(studio.outputs()).toList(), "nothing written");
    }

    /** A server lost mid-run is the stream's error naming it, for fornax-api's async call (a song) and its blocking one. */
    @Test void aServerLostMidRunIsTheStreamsErrorNamingIt() throws Exception {
        remote.dropWork = true;
        String lost = "can't reach the server (" + remote.url() + ")" + Placement.NOTHING_RAN_HERE;
        var song = event(post("/api/song", Json.obj("model", "song:acestep-turbo", "caption", "folk", "duration", 1)).body(), "error");
        assertEquals(lost, song.get("message"));
        var heard = event(post("/api/transcribe", Json.obj("model", "transcription:whisper-base.en", "audio", wav(1))).body(), "error");
        assertEquals(lost, heard.get("message"));
        assertEquals(2, remote.work.size(), "each was sent");
        assertEquals(List.of(), Files.list(studio.outputs()).toList(), "nothing written");
    }

    /** A page that leaves hangs up on fornax-api's async call (an image), which aborts the exchange. */
    @Test void aPageThatLeavesAnImageHangsUpOnTheServer() throws Exception {
        assertLeavingHangsUp("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "a fox"));
    }

    /** And on its blocking one (a transcription), whose thread is interrupted. */
    @Test void aPageThatLeavesATranscriptionHangsUpOnTheServer() throws Exception {
        assertLeavingHangsUp("/api/transcribe", Json.obj("model", "transcription:whisper-base.en", "audio", wav(1)));
    }

    /** Sends {@code body} to {@code path}, leaves once the server has the work, and checks the server is hung up on. */
    private void assertLeavingHangsUp(String path, Map<String, Object> body) throws Exception {
        long was = Sse.keepAliveMillis;
        Sse.keepAliveMillis = 100;   // so that the page's leaving is noticed soon
        remote.trickleWork = true;
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build(), HttpResponse.BodyHandlers.ofInputStream());
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (remote.work.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);
            assertFalse(remote.work.isEmpty(), "the server was asked");
            r.body().close();   // the page leaves
            assertTrue(remote.hungUpOn.await(10, TimeUnit.SECONDS), "the server was hung up on");
            assertEquals(List.of(), Files.list(studio.outputs()).toList(), "nothing written");
        } finally {
            Sse.keepAliveMillis = was;
        }
    }

    // ---- video (fornax4j#1206) ----

    /** The page's request for a clip of the distilled set, as its Video window makes it, with {@code more} besides. */
    private static Map<String, Object> clip(Object... more) {
        var req = Json.obj("model", "video:ltx-2.5-distilled", "prompt", "a fox at dusk", "width", 672, "height", 448,
                "frames", 9, "fps", 24, "cfg", 1, "seed", 7, "twoStage", true, "audio", true);
        for (int i = 0; i < more.length; i += 2) req.put((String) more[i], more[i + 1]);
        return req;
    }

    /**
     * A clip is made on the server as a job: posted by the server's name for the model with what the page asked, its
     * progress told as a clip made here tells it (loading, loaded, generating, each step of each stage, encoding), and
     * once it is done, its mp4 fetched into the outputs, where the page plays it from, and the job deleted there.
     */
    @Test void aClipIsMadeOnTheServerItsProgressToldAsHere() throws Exception {
        remote.videoPolls.addAll(List.of(
                "\"status\":\"queued\",\"queue_position\":1",
                "\"status\":\"in_progress\",\"phase\":\"loading\",\"progress\":0,\"step\":0,\"steps\":0,\"stage\":1",
                "\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":4,\"steps\":8,\"stage\":1,\"remaining_seconds\":42.5",
                "\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":80,\"step\":2,\"steps\":3,\"stage\":2",
                "\"status\":\"in_progress\",\"phase\":\"encoding\",\"progress\":99,\"step\":3,\"steps\":3,\"stage\":2",
                "\"status\":\"completed\",\"progress\":100"));
        String s = post("/api/video", clip()).body();

        assertEquals(Json.obj("path", "/v1/videos", "model", "ltx-2.5-distilled", "prompt", "a fox at dusk", "size", "672x448",
                "frames", 9L, "fps", 24L, "cfg_scale", 1.0, "seed", 7L, "audio", true), remote.work.getFirst(),
                "by the server's name; no steps, which the two-stage recipe fixes; no frames sent");
        assertEquals(List.of("queued", "queued", "loading", "loaded", "generating", "encoding"),
                events(s, "status").stream().map(e -> e.get("state")).toList(), s);
        for (var status : events(s, "status")) assertEquals(remote.url(), status.get("ranOn"), status.toString());
        assertEquals(List.of(2L, 1L), events(s, "status").stream().filter(e -> e.get("state").equals("queued"))
                .map(e -> e.get("queuePosition")).toList(), "its place in the server's line");
        var loading = events(s, "status").get(2);
        assertEquals("video:ltx-2.5-distilled", loading.get("model"));
        assertTrue(events(s, "status").get(3).get("loadSeconds") instanceof Number, s);
        var progress = events(s, "progress");
        assertEquals(List.of(List.of(4L, 8L, 1L, 2L), List.of(2L, 3L, 2L, 2L)), progress.stream()
                .map(p -> List.of(p.get("step"), p.get("steps"), p.get("stage"), p.get("stages"))).toList(), s);
        assertEquals(42.5, progress.getFirst().get("remainingSeconds"));
        assertNull(progress.getLast().get("remainingSeconds"));

        var done = event(s, "done");
        assertEquals(List.of(1344L, 896L, 9L, 24L, 0.375, true, 7L, true, false), List.of(done.get("width"), done.get("height"),
                done.get("frames"), done.get("fps"), done.get("videoSeconds"), done.get("audio"), done.get("seed"),
                done.get("twoStage"), done.get("stub")), "the clip as the server made it: " + done);
        assertNull(done.get("steps"), "the server's own");
        assertEquals(1.0, done.get("cfg"));
        assertEquals(remote.url(), done.get("ranOn"));
        assertTrue(String.valueOf(done.get("url")).matches("/api/outputs/video-.*\\.mp4"), done.toString());
        assertArrayEquals(StubFornaxServer.MP4, output(done));
        String job = "/v1/videos/" + StubFornaxServer.VIDEO_ID;
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!remote.videoAsks.contains("DELETE " + job) && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(remote.videoAsks.indexOf("GET " + job + "/content") < remote.videoAsks.indexOf("DELETE " + job),
                "fetched, then let go of: " + remote.videoAsks);
        assertFalse(studio.isLoaded("video:ltx-2.5-distilled"), "nothing loaded on this computer");
    }

    /**
     * A step's pace is timed between the steps seen: the server polls alike while it loads, and that load isn't a
     * step's time. A stage's first step seen has no pace to tell.
     */
    @Test void aStepsPaceLeavesTheServersLoadOut() throws Exception {
        String loading = "\"status\":\"in_progress\",\"phase\":\"loading\",\"progress\":0,\"step\":0,\"steps\":0,\"stage\":1";
        String step = "\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":10,\"steps\":8,\"stage\":1,\"step\":";
        remote.videoPolls.addAll(List.of(loading, loading, loading, step + 1, step + 2,
                "\"status\":\"completed\",\"progress\":100"));
        var progress = events(post("/api/video", clip()).body(), "progress");
        assertEquals(2, progress.size(), progress.toString());
        assertNull(progress.get(0).get("secondsPerStep"), progress.toString());
        double pace = ((Number) progress.get(1).get("secondsPerStep")).doubleValue();
        assertTrue(pace > 0.5 && pace < 2.5, "a poll apart, about a second: " + progress);
    }

    /**
     * A step told again, only its time left changed, keeps the pace it had: the polls since aren't steps. A second
     * stage's first step has no pace to tell, the first stage's steps not being its own.
     */
    @Test void aStepToldAgainKeepsItsPaceAndAStagesFirstHasNone() throws Exception {
        String step = "\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":10,\"steps\":8,";
        remote.videoPolls.addAll(List.of(step + "\"stage\":1,\"step\":1", step + "\"stage\":1,\"step\":2",
                step + "\"stage\":1,\"step\":2,\"remaining_seconds\":30", step + "\"stage\":1,\"step\":2,\"remaining_seconds\":29",
                step + "\"stage\":2,\"step\":1", "\"status\":\"completed\",\"progress\":100"));
        var progress = events(post("/api/video", clip()).body(), "progress");
        assertEquals(5, progress.size(), progress.toString());
        var paces = progress.subList(1, 4).stream().map(p -> p.get("secondsPerStep")).toList();
        assertEquals(List.of(paces.getFirst(), paces.getFirst(), paces.getFirst()), paces, "step 2's: " + progress);
        assertNull(progress.get(4).get("secondsPerStep"), progress.toString());
    }

    /**
     * A first and an end frame go to the server as PNGs, a JPEG too, as they were: the server crops and scales them. One
     * pass, dev's recipe, sends its steps; a recipe other than the model's own, or a strength, is a 400 before anything
     * is sent, as is anything the server would refuse.
     */
    @Test void framesAndARecipeGoToTheServerAsItTakesThem() throws Exception {
        remote.served = Map.of("ltx-2.5-distilled", List.of("video"), "ltx-2.5-dev", List.of("video"));
        remote.videoPolls.add("\"status\":\"completed\",\"progress\":100");
        var jpeg = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB), "jpg", jpeg);
        String s = post("/api/video", clip("image", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg.toByteArray()),
                "endImage", png(300, 200))).body();
        event(s, "done");
        var sent = remote.work.getFirst();
        var first = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode((String) sent.get("input_reference"))));
        assertEquals(List.of(320, 200), List.of(first.getWidth(), first.getHeight()), "as it was, now a PNG");
        var end = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode((String) sent.get("end_image"))));
        assertEquals(List.of(300, 200), List.of(end.getWidth(), end.getHeight()));

        remote.work.clear();
        event(post("/api/video", clip("model", "video:ltx-2.5-dev", "twoStage", false, "steps", 12, "cfg", 3.0)).body(), "done");
        assertEquals(12L, remote.work.getFirst().get("steps"), "one pass: its steps");
        assertEquals("ltx-2.5-dev", remote.work.getFirst().get("model"));
        assertEquals(3.0, remote.work.getFirst().get("cfg_scale"));

        remote.work.clear();
        for (var bad : List.of(clip("twoStage", false), clip("model", "video:ltx-2.5-dev", "twoStage", true),
                clip("strength", 0.2), clip("cfg", 3.0), clip("frames", 10), clip("width", 100), clip("prompt", " "),
                clip("image", "bm90IGFuIGltYWdl"))) {
            var r = post("/api/video", bad);
            assertEquals(400, r.statusCode(), bad + ": " + r.body());
        }
        var recipe = post("/api/video", clip("twoStage", false));
        assertTrue(recipe.body().contains("by its own recipe, two-stage"), recipe.body());
        assertEquals(List.of(), remote.work, "nothing sent");
    }

    /**
     * A video model the server has that this computer has no preset for (a fine-tune of dev pulled there alone) has no
     * recipe Studio knows: a one-pass clip of it goes to the server with its steps, which checks it by its own set,
     * rather than being refused here as if it were two-stage.
     */
    @Test void aServerVideoModelWithNoPresetHereIsLeftToTheServersRecipe() throws Exception {
        String tune = "ltx-2.5-dev+someone/ltx-tune-1206:q8_0";
        remote.served = Map.of(tune, List.of("video"));
        remote.videoPolls.add("\"status\":\"completed\",\"progress\":100");
        var r = post("/api/video", clip("model", "video:" + tune, "twoStage", false, "steps", 12, "cfg", 3.0));
        assertEquals(200, r.statusCode(), r.body());
        event(r.body(), "done");
        assertEquals(tune, remote.work.getFirst().get("model"));
        assertEquals(12L, remote.work.getFirst().get("steps"), "one pass: its steps");
    }

    /** A video model the server doesn't serve is refused naming it, before the stream, and nothing is made here. */
    @Test void aVideoModelTheServerDoesntServeIsRefusedNamingIt() throws Exception {
        var r = post("/api/video", clip("model", "video:ltx-2.5-dev", "twoStage", false));
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(Placement.MODEL_NOT_SERVED, Json.object(r.body()).get("code"));
        assertTrue(Json.str(Json.object(r.body()), "error", "").contains(remote.url()), r.body());
        assertEquals(List.of(), remote.work);
    }

    /**
     * The server's refusal of the job (a model not loaded where it loads them only when told to, a full line) and a job
     * that fails there are the stream's error, in its words under its name; nothing is written.
     */
    @Test void aJobTheServerRefusesOrFailsIsTheStreamsError() throws Exception {
        remote.videoStatus = 409;
        remote.videoBody = Json.write(Json.obj("error", Json.obj("message", "ltx-2.5-distilled isn't loaded SERVER-WORDS",
                "code", "model_not_loaded"), "id", "ltx-2.5-distilled"));
        var notLoaded = event(post("/api/video", clip()).body(), "error");
        assertEquals("the server (" + remote.url() + "): ltx-2.5-distilled isn't loaded SERVER-WORDS", notLoaded.get("message"));

        remote.videoStatus = 429;
        remote.videoRetryAfter = "60";
        remote.videoBody = Json.write(Json.obj("error", Json.obj("message", "4 videos are waiting SERVER-WORDS",
                "code", "video_queue_full")));
        var busy = event(post("/api/video", clip()).body(), "error");
        assertEquals("the server (" + remote.url() + "): 4 videos are waiting SERVER-WORDS", busy.get("message"));

        remote.videoStatus = 0;
        remote.videoPolls.add("\"status\":\"failed\",\"error\":{\"code\":\"model_failed\",\"message\":\"the GPU fell over\"}");
        var failed = event(post("/api/video", clip()).body(), "error");
        assertEquals("the GPU fell over", failed.get("message"), failed.toString());
        assertEquals(List.of(), Files.list(studio.outputs()).toList(), "nothing written");
    }

    /**
     * A server whose health says it makes no videos ({@code "video": false}: it has no ffmpeg) has video off in the
     * placement, the rest still its own; a clip, and a load, pin or estimate of a video model, is refused in plain
     * words before anything is sent, while letting go of one still goes through. One that says it does, or doesn't
     * say (older than the field), is sent the clip.
     */
    @Test void aServerWithNoFfmpegHasVideoOffAndIsSentNoClip() throws Exception {
        remote.health = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true, \"video\": false}";
        var features = (Map<?, ?>) Json.object(call("GET", "/api/placement", null).body()).get("features");
        assertEquals("off", features.get("video"));
        for (String f : List.of("image", "song", "transcription", "load", "pull"))
            assertEquals("server", features.get(f), f);

        var refusal = Json.obj("error", Features.VIDEO_OFF, "code", Features.OFF_CODE, "feature", "video");
        var r = post("/api/video", clip());
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(refusal, Json.object(r.body()));
        assertEquals("This server can't make videos: it has no ffmpeg", Features.VIDEO_OFF);
        for (String route : List.of("/api/models/load", "/api/models/pin")) {
            var load = post(route, Json.obj("id", "video:ltx-2.5-distilled"));
            assertEquals(409, load.statusCode(), route + ": " + load.body());
            assertEquals(refusal, Json.object(load.body()), route);
        }
        var estimate = post("/api/models/estimate",
                Json.obj("id", "video:ltx-2.5-distilled", "contextLengths", List.of(4096)));
        assertEquals(refusal, Json.object(estimate.body()));
        assertEquals(List.of(), remote.work, "no clip sent");
        assertEquals(List.of(), remote.manages, "no load or pin sent");
        assertEquals(List.of(), remote.videoAsks);

        assertEquals(200, post("/api/models/unload", Json.obj("id", "video:ltx-2.5-distilled")).statusCode(),
                "let go of");
        assertEquals(200, post("/api/models/unpin", Json.obj("id", "video:ltx-2.5-distilled")).statusCode());
        assertEquals(200, post("/api/models/load", Json.obj("id", "image:qwen-image")).statusCode(), "other kinds load");

        String says = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true";
        for (String health : List.of(says + ", \"video\": true}", says + "}")) {
            remote.health = health;
            assertEquals("server", ((Map<?, ?>) Json.object(call("GET", "/api/placement", null).body()).get("features"))
                    .get("video"), health);
            remote.work.clear();
            remote.videoPolls.add("\"status\":\"completed\",\"progress\":100");
            event(post("/api/video", clip()).body(), "done");
            assertEquals("ltx-2.5-distilled", remote.work.getFirst().get("model"), health);
        }
    }

    /** A page that leaves a clip deletes its job on the server, which stops the server's work there. */
    @Test void aPageThatLeavesAClipDeletesItsJob() throws Exception {
        long was = Sse.keepAliveMillis;
        Sse.keepAliveMillis = 100;   // so that the page's leaving is noticed soon
        try {
            remote.videoPolls.add("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":10,\"step\":1,\"steps\":8,\"stage\":1");
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/video"))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(clip()))).build(), HttpResponse.BodyHandlers.ofInputStream());
            String job = "/v1/videos/" + StubFornaxServer.VIDEO_ID;
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (!remote.videoAsks.contains("GET " + job) && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(remote.videoAsks.contains("GET " + job), "followed: " + remote.videoAsks);
            r.body().close();   // the page leaves
            deadline = System.nanoTime() + 10_000_000_000L;
            while (!remote.videoAsks.contains("DELETE " + job) && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(remote.videoAsks.contains("DELETE " + job), "the job deleted: " + remote.videoAsks);
            assertFalse(remote.videoAsks.contains("GET " + job + "/content"), "never fetched");
            assertEquals(List.of(), Files.list(studio.outputs()).toList(), "nothing written");
        } finally {
            Sse.keepAliveMillis = was;
        }
    }

    // ---- stems (fornax4j#1031) ----

    @Test void aTrackIsSplitIntoItsStemsOnTheServer() throws Exception {
        String s = post("/api/stems", Json.obj("model", "stems:htdemucs", "audio", wav(2))).body();
        var sent = remote.work.getFirst();
        assertEquals("/v1/audio/stems", sent.get("path"));
        assertEquals("htdemucs", sent.get("model"));
        assertEquals("wav", sent.get("response_format"));
        assertEquals(Json.obj("sampleRate", 16000L, "frames", 32000L), sent.get("file"), "the track, at its own rate");
        assertEquals("generating", event(s, "status").get("state"));
        var done = event(s, "done");
        assertEquals(Set.of("stems", "seconds", "audioSeconds", "realtime", "license", "stub", "ranOn"), done.keySet(), "done's shape");
        assertEquals(2.0, done.get("audioSeconds"));
        assertEquals(false, done.get("stub"));
        assertEquals(remote.url(), done.get("ranOn"));
        @SuppressWarnings("unchecked") var stems = (List<Map<String, Object>>) done.get("stems");
        assertEquals(List.of("drums", "bass", "other", "vocals"), stems.stream().map(m -> m.get("name")).toList(),
                "in the model's order");
        for (var stem : stems) {
            assertTrue(String.valueOf(stem.get("url")).matches("/api/outputs/stems-.*-" + stem.get("name") + "\\.wav"), stem.toString());
            assertEquals(2.0, Audio.readWav(Files.readAllBytes(Path.of(String.valueOf(stem.get("file"))))).seconds(), 1e-9);
            var served = call("GET", String.valueOf(stem.get("url")), null);   // what the page plays it from
            assertEquals(200, served.statusCode(), stem.toString());
            assertEquals("audio/wav", served.headers().firstValue("Content-Type").orElse(null));
        }
    }

    @Test void aTrackTheServerWouldRefuseIsA400BeforeItIsSent() throws Exception {
        byte[] wide = Base64.getDecoder().decode(wavAt(8000, 1));
        wide[34] = 24;   // the fmt chunk's bits a sample: a 24-bit WAV, which a track isn't read from
        var refusals = new LinkedHashMap<String, String>();
        refusals.put(null, "no audio");
        refusals.put("not base64!", "the audio is not base64");
        refusals.put(Base64.getEncoder().encodeToString("plain text".getBytes()), "the audio is not a WAV (");
        refusals.put(Base64.getEncoder().encodeToString(wide), "not a 16-bit PCM WAV");
        refusals.put(wavAt(4000, 1), "from 8000 to 384000 Hz, not 4000");
        refusals.forEach((audio, words) -> {
            try {
                var body = Json.obj("model", "stems:htdemucs");
                if (audio != null) body.put("audio", audio);
                var r = post("/api/stems", body);
                assertEquals(400, r.statusCode(), r.body());
                assertTrue(r.body().contains(words), words + " in " + r.body());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertTrue(remote.work.isEmpty());
    }

    @Test void stemsFromAModelTheServerDoesntServeAreRefusedNamingIt() throws Exception {
        var r = post("/api/stems", Json.obj("model", "stems:acme/splitter", "audio", wav(1)));
        assertEquals(409, r.statusCode(), r.body());
        assertTrue(remote.work.isEmpty());
    }

    /**
     * A stem's name is the server's: in a file's it keeps to what one can hold (no path, not too long), and two made one
     * there are numbered, not written over.
     */
    @Test void aStemsNameFromTheServerIsMadeSafeForAFile() throws Exception {
        String longName = "x".repeat(300);
        remote.stemNames = List.of("../../up", "a/b", "a_b", longName, "");
        var done = event(post("/api/stems", Json.obj("model", "stems:htdemucs", "audio", wav(1))).body(), "done");
        @SuppressWarnings("unchecked") var stems = (List<Map<String, Object>>) done.get("stems");
        assertEquals(remote.stemNames, stems.stream().map(m -> m.get("name")).toList(), "named as the server names them");
        var files = stems.stream().map(m -> Path.of(String.valueOf(m.get("file")))).toList();
        assertEquals(5, Set.copyOf(files).size(), "none written over another: " + files);
        for (Path f : files) {
            assertEquals(studio.outputs().toAbsolutePath().normalize(), f.toAbsolutePath().normalize().getParent(), f.toString());
            assertTrue(Files.isRegularFile(f), f.toString());
        }
        assertTrue(files.get(2).getFileName().toString().endsWith("-a_b-2.wav"), files.toString());
        assertEquals(StudioServer.MAX_STEM_NAME, StudioServer.safeName(longName).length());
        assertEquals("stem", StudioServer.safeName(""));
        assertEquals("______up", StudioServer.safeName("../../up"));
    }

    /** The server's refusal mid-split, or its loss, is the stream's error, and no stem is written. */
    @Test void aSplitTheServerRefusesOrLosesIsTheStreamsError() throws Exception {
        remote.workStatus = 409;
        remote.workBody = Json.write(Json.obj("error", Json.obj("message", "no room for htdemucs SERVER-WORDS",
                "code", "insufficient_memory"), "needed_bytes", 9L << 30, "available_bytes", 1L << 30));
        var refused = event(post("/api/stems", Json.obj("model", "stems:htdemucs", "audio", wav(1))).body(), "error");
        assertEquals("the server (" + remote.url() + "): no room for htdemucs SERVER-WORDS", refused.get("message"));
        remote.workStatus = 0;
        remote.dropWork = true;
        var lost = event(post("/api/stems", Json.obj("model", "stems:htdemucs", "audio", wav(1))).body(), "error");
        assertEquals("can't reach the server (" + remote.url() + ")" + Placement.NOTHING_RAN_HERE, lost.get("message"));
        assertEquals(List.of(), Files.list(studio.outputs()).toList(), "nothing written");
    }

    /** A page that leaves mid-split hangs up on the server: fornax-api's call is blocking, so its thread is interrupted. */
    @Test void aPageThatLeavesASplitHangsUpOnTheServer() throws Exception {
        assertLeavingHangsUp("/api/stems", Json.obj("model", "stems:htdemucs", "audio", wav(1)));
    }

    /** A split's request is bounded as a transcription's is: over it, a 413, and nothing sent. */
    @Test void aStemsRequestOverItsLimitIsA413() throws Exception {
        String body = Json.write(Json.obj("model", "stems:htdemucs", "audio", wav(1)));
        server.maxTranscribeBytes = body.length() - 1;
        var r = call("POST", "/api/stems", body);
        assertEquals(413, r.statusCode(), r.body());
        assertTrue(remote.work.isEmpty());
        server.maxTranscribeBytes = body.length();   // at the limit, taken
        event(call("POST", "/api/stems", body).body(), "done");
    }

    /** A track longer than the server takes is a 400 before it is sent, naming the limit. */
    @Test void aTrackLongerThanTheServerTakesIsA400() throws Exception {
        var r = post("/api/stems", Json.obj("model", "stems:htdemucs", "audio", wavAt(8000, 15 * 60 + 1)));
        assertEquals(400, r.statusCode(), r.body());
        assertTrue(r.body().contains("at most 15 minutes"), r.body());
        assertTrue(remote.work.isEmpty());
    }

    /** A silent mono WAV of {@code seconds} at {@code rate}, in base64. */
    private static String wavAt(int rate, double seconds) {
        float[] silence = new float[(int) (rate * seconds)];
        return java.util.Base64.getEncoder().encodeToString(new org.fornax4j.api.Track(silence, silence, rate).wav());
    }

    // ---- transcription ----

    @Test void speechIsTranscribedOnTheServer() throws Exception {
        String s = post("/api/transcribe", Json.obj("model", "transcription:whisper-base.en", "audio", wav(2), "language", "en",
                "words", true)).body();
        var sent = remote.work.getFirst();
        assertEquals("/v1/audio/transcriptions", sent.get("path"));
        assertEquals("whisper-base.en", sent.get("model"));
        assertEquals("verbose_json", sent.get("response_format"));
        assertEquals("en", sent.get("language"));
        assertEquals(Json.obj("sampleRate", 16000L, "frames", 32000L), sent.get("file"), "mono, at its own rate");
        var done = event(s, "done");
        assertEquals("Hello there.", done.get("text"));
        assertEquals("en", done.get("language"));
        var word = new HashMap<String, Object>();
        word.put("start", 0.0); word.put("end", 0.5); word.put("text", "Hello"); word.put("probability", null);
        assertEquals(List.of(word), done.get("words"), "the server's word times, with no probability: it gives none");
        assertNull(done.get("cutShort"));
        assertEquals(2.0, done.get("audioSeconds"));
        assertEquals(false, done.get("stub"));
        assertEquals(remote.url(), done.get("ranOn"));
        assertTrue(events(s, "progress").isEmpty());
    }

    @Test void aServerTranscriptionGivesNoWordTimesUnlessAsked() throws Exception {
        var done = event(post("/api/transcribe", Json.obj("model", "transcription:whisper-base.en", "audio", wav(2))).body(), "done");
        assertEquals("Hello there.", done.get("text"));
        assertNull(done.get("words"));
    }

    /**
     * A model the server serves under a name of its own has no preset here to say it gives text alone, so words are asked
     * for; the server, timing none, gives none, and the words are null rather than an empty list.
     */
    @Test void wordsFromAServerThatTimesNoneAreNull() throws Exception {
        remote.served = Map.of("acme/hearer", List.of("transcription"));
        remote.timesWords = false;
        var done = event(post("/api/transcribe", Json.obj("model", "transcription:acme/hearer", "audio", wav(2), "words", true))
                .body(), "done");
        assertEquals("Hello there.", done.get("text"));
        assertTrue(done.containsKey("words"), done.toString());
        assertNull(done.get("words"));
    }

    /** Qwen3-ASR's preset still says what it takes, and audio too short to hear is the empty text, the server unasked. */
    @Test void aTextOnlyModelIsCheckedAsHereAndSilenceAsksNothing() throws Exception {
        var words = post("/api/transcribe", Json.obj("model", "transcription:qwen3-asr-0.6b", "audio", wav(1), "words", true));
        assertEquals(400, words.statusCode(), words.body());
        var done = event(post("/api/transcribe", Json.obj("model", "transcription:qwen3-asr-0.6b", "audio", wav(0.05))).body(), "done");
        assertEquals("", done.get("text"));
        assertEquals(remote.url(), done.get("ranOn"));
        assertTrue(remote.work.isEmpty(), "nothing asked of the server");
    }

    /**
     * The server takes a language for LFM3-Audio (fornax4j#608), so Studio sends it, by the name its prompt is given; one
     * it doesn't know is refused here, the server unasked (#660).
     */
    @Test void lfm3AudiosLanguageIsSentToTheServer() throws Exception {
        var unknown = post("/api/transcribe", Json.obj("model", "transcription:lfm3-audio-asr", "audio", wav(1), "language", "xx"));
        assertEquals(400, unknown.statusCode(), unknown.body());
        assertTrue(unknown.body().contains("doesn't know the language xx"), unknown.body());
        assertTrue(remote.work.isEmpty(), "nothing asked of the server");
        var german = event(post("/api/transcribe", Json.obj("model", "transcription:lfm3-audio-asr", "audio", wav(1),
                "language", "de")).body(), "done");
        assertEquals(remote.url(), german.get("ranOn"));
        assertEquals("German", remote.work.getFirst().get("language"));
        var detected = event(post("/api/transcribe", Json.obj("model", "transcription:lfm3-audio-asr", "audio", wav(1),
                "language", "auto")).body(), "done");
        assertEquals(remote.url(), detected.get("ranOn"));
        assertNull(remote.work.getLast().get("language"));
    }

    // ---- save locations (fornax-studio#321) ----

    /**
     * Each output made on the server, image, song, video and every stem, goes to the place saveTo names, as one made
     * here does, nothing of it in the outputs, and is served from there.
     */
    @Test void whatTheServerMakesGoesToThePlaceSaveToNames() throws Exception {
        server.folders = new SaveFolders(dir.resolve("state").resolve(MemorySetting.FILE), studio.outputs(), false, Map.of());
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        var added = call("POST", "/api/settings/files", Json.write(Json.obj("add", chosen.toString())));
        assertEquals(200, added.statusCode(), added.body());
        String place = (String) Json.object(added.body()).get("added");
        remote.videoPolls.add("\"status\":\"completed\",\"progress\":100");
        List<Map<String, Object>> made = new ArrayList<>();
        made.add(event(post("/api/image", Json.obj("model", "image:qwen-image-2512", "prompt", "a fox", "saveTo", place)).body(), "done"));
        made.add(event(post("/api/song", Json.obj("model", "song:acestep-turbo", "caption", "folk", "duration", 1, "saveTo", place)).body(), "done"));
        made.add(event(post("/api/video", clip("saveTo", place)).body(), "done"));
        @SuppressWarnings("unchecked") var stems = (List<Map<String, Object>>) event(post("/api/stems",
                Json.obj("model", "stems:htdemucs", "audio", wav(1), "saveTo", place)).body(), "done").get("stems");
        made.addAll(stems);
        assertEquals(7, made.size());
        for (var done : made) {
            assertEquals(chosen.toRealPath(), Path.of((String) done.get("file")).getParent(), done.toString());
            output(done);
        }
        assertEquals(List.of(), Files.list(studio.outputs()).toList(), "nothing in the outputs");
    }
}
