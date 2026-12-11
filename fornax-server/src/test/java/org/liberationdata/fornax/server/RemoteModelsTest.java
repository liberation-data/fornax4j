package org.liberationdata.fornax.server;

import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.MemoryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.NotLoadedException;
import org.liberationdata.fornax.api.SongRequest;
import org.liberationdata.fornax.api.Track;
import org.liberationdata.fornax.api.VideoRequest;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.net.URI;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ModelsContract} on a Fornax4j Server in this process, over its own engines and pool, through fornax-api's
 * client with the server's key: its model routes, and its errors as fornax-api's exceptions. The server has no data
 * directory, so it saves no pins and its {@code pinned} is the pool's alone, as in-process; a saved pin, pinned while
 * not loaded, is a server's own ({@code ModelRoutesTest}).
 */
class RemoteModelsTest extends ModelsContract {
    static final String KEY = "the-key";
    private FornaxServer server;

    @Override Fornax open(LocalRuntime.Settings settings, MemoryReader machine) throws Exception {
        LocalProvider.Factory factory = (config, shared) -> {
            var f = new ProviderEnginesTest.Fake(shared);
            made(f);
            return f;
        };
        var engines = new ProviderEngines(settings, FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory), machine);
        engines.ffmpeg(() -> "ffmpeg");   // the stand-in engine writes no mp4: an ffmpeg to say there is one
        server = FornaxServer.builder().port(0).engines(engines).apiKey(KEY).log(s -> {}).build().start();
        // the server loads the models it starts with, as fornax-api in-process doesn't: unloaded again, so that both
        // sides start alike, each such model served and not loaded, and nothing counted as loaded
        for (String m : settings.models()) engines.manage(m, LocalProvider.Action.UNLOAD);
        fake.loaded.clear();
        return Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + server.port()), KEY).build());
    }

    @Override LocalModels.Wording wording() { return ProviderEngines.WORDING; }

    /**
     * The server's listing says a speech model's voices as {@code "voices": [{"id", "language", "gender"}]}, leaving out
     * a language or gender the model doesn't say rather than giving it as null; and leaves out {@code voices} for a
     * model of none known.
     */
    @Test void theListingsVoicesLeaveOutWhatTheModelDoesntSay() throws Exception {
        fake.voices = f -> f.use() == org.liberationdata.fornax.api.Capability.SPEECH ? PACK : List.of();
        var http = java.net.http.HttpClient.newHttpClient();
        var reply = http.send(java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models"))
                .header("Authorization", "Bearer " + KEY).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode(), reply.body());
        java.util.Map<String, java.util.Map<String, Object>> byId = new java.util.HashMap<>();
        for (Object m : Json.list(Json.object(reply.body()).get("data"))) byId.put((String) Json.map(m).get("id"), Json.map(m));
        assertEquals(List.of(java.util.Map.of("id", "af_heart", "language", "en-US", "gender", "female"),
                java.util.Map.of("id", "bm_george", "language", "en-GB", "gender", "male"),
                java.util.Map.of("id", "Savannah"), java.util.Map.of("id", "x_only_language", "language", "en-US")),
                byId.get(SPEECH).get("voices"));
        assertFalse(byId.get(CHAT).containsKey("voices"), "none known: left out");
    }

    /**
     * On a server that loads models only when told to ({@code --load explicit}), a call of each kind on a model not
     * loaded is its 409 {@code model_not_loaded}: {@link NotLoadedException}, naming the model and what loading it takes
     * as the listing says it, and nothing is loaded for it. Chat, embeddings, transcription, images (drawn and awaited
     * alike), speech, and the kinds the server's own routes run: reranking, image edits, songs, stems, video (a video's
     * before its job is queued) and detection. (In-process, fornax-api loads a model on its first call.)
     */
    @Test void eachKindIsRefusedForAModelNotLoadedWhereModelsLoadOnlyWhenTold() throws Exception {
        onDisk(VIDEO);
        onDisk(DETECTION);
        reopen(LocalRuntime.Loading.EXPLICIT);
        String reranker = reranker().toString(), separator = separator().toString(), embedder = embedder().toString();
        Image picture = Image.of(FornaxServerTest.picture("png", 64, 48));
        record Call(String model, Executable call) {}
        var calls = List.of(
                new Call(CHAT, () -> fornax.chat(CHAT).chat(List.of(Message.user("Hi")))),
                new Call(embedder, () -> fornax.embedder(embedder).embed(List.of("Hi"))),
                new Call(TRANSCRIPTION, () -> fornax.transcriber(TRANSCRIPTION).transcribe(new float[1600], 16000)),
                new Call(IMAGE, () -> fornax.imageMaker(IMAGE).generate("a kiln")),
                new Call(IMAGE, () -> {
                    try { fornax.imageMaker(IMAGE).generateAsync(ImageRequest.of("a kiln")).get(10, TimeUnit.SECONDS); }
                    catch (ExecutionException e) { throw e.getCause(); }
                }),
                new Call(SPEECH, () -> fornax.speaker(SPEECH).speak("Hi")),
                new Call(reranker, () -> fornax.reranker(reranker).rerank("q", List.of("a"))),
                new Call(EDIT, () -> fornax.imageEditor(EDIT).edit("make it blue", picture)),
                new Call(SONG, () -> fornax.songMaker(SONG).song(SongRequest.of("lo-fi").withSeconds(1))),
                new Call(separator, () -> fornax.stemSeparator(separator).separate(new Track(new float[1], new float[1], 44100))),
                new Call(ASR, () -> fornax.transcriber(ASR).transcribe(new float[16000], 16000)),
                new Call(VIDEO, () -> fornax.videoMaker(VIDEO).video(VideoRequest.of("a kiln"))),
                new Call(DETECTION, () -> fornax.detector(DETECTION).detect(picture.png(), List.of("kiln"))));
        var listed = listed();
        for (Call c : calls) {
            var e = assertThrows(NotLoadedException.class, c.call(), c.model());
            assertEquals(c.model(), e.model(), e.getMessage());
            assertEquals(listed.get(c.model()).sizeBytes(), e.sizeBytes(), c.model() + ": the listing said the same");
            assertTrue(e.sizeBytes() > 0, c.model());
        }
        assertEquals(List.of(), fake == null ? List.of() : fake.loaded, "nothing loaded");
    }

    /**
     * A language for Qwen3-ASR is the route's 400 on {@code language}, which says why: it detects the language itself, as
     * its in-process handle refuses one (#553). Nothing is sent to the model.
     */
    @Test void aLanguageForQwen3AsrIsRefusedSayingWhy() {
        var e = assertThrows(IllegalArgumentException.class, () -> fornax.transcriber(ASR).transcribe(new float[16000], 16000, "de"));
        assertTrue(e.getMessage().contains(ASR + " detects the language itself and takes none: language is for "
                + "whisper-large-v3-turbo, whisper-base.en, lfm3-audio-asr"), e.getMessage());
        assertEquals(List.of(), fake.heard);
    }

    /**
     * A language LFM3-Audio's prompt doesn't know is the route's 400 on {@code language} (#608), naming the model and
     * those it knows, as its in-process handle refuses one. Nothing is sent to the model.
     */
    @Test void aLanguageLfm3AudioDoesNotKnowIsRefusedSayingWhy() throws Exception {
        onDisk("lfm3-audio-asr");
        var e = assertThrows(IllegalArgumentException.class,
                () -> fornax.transcriber("lfm3-audio-asr").transcribe(new float[16000], 16000, "xx"));
        assertTrue(e.getMessage().contains("lfm3-audio-asr doesn't know the language xx: it knows "), e.getMessage());
        assertEquals(List.of(), fake.heard);
    }

    /**
     * The server's own reply to a detection: what fornax-api's client reads ({@code model}, {@code width},
     * {@code height}, {@code detections} of {@code label}, {@code score} and {@code box}), and {@code timings}, where the
     * call's time went as the pool measured it, in milliseconds: a first call loads the model, a second doesn't. An
     * image as a {@code data:} URL is taken as its base64 is, and a field of the wrong type is a 400 on that field: an
     * image that isn't base64, or whose header reads but which doesn't decode, on {@code image}, and a label the model's
     * tokenizer refuses once it is loaded on {@code labels}.
     */
    @Test void aDetectionsReplySaysWhereItsTimeWent() throws Exception {
        onDisk(DETECTION);
        String png = java.util.Base64.getEncoder().encodeToString(FornaxServerTest.picture("png", 64, 48));
        var first = post("/v1/detections", Json.write(Json.obj("model", DETECTION, "image", png, "labels", List.of("cup"))));
        assertEquals(200, first.statusCode(), first.body());
        var reply = Json.object(first.body());
        assertEquals(DETECTION, reply.get("model"));
        assertEquals(64L, reply.get("width"));
        assertEquals(48L, reply.get("height"));
        assertEquals(List.of(java.util.Map.of("label", "cup", "score", (double) 0.9f, "box", List.of(0.0, 0.0, 64.0, 48.0))),
                reply.get("detections"));
        var loaded = Json.map(reply.get("timings"));
        assertEquals(java.util.Set.of("waited_ms", "loaded_ms", "elapsed_ms"), loaded.keySet());
        assertTrue(((Number) loaded.get("elapsed_ms")).doubleValue() >= ((Number) loaded.get("loaded_ms")).doubleValue(), loaded.toString());
        var again = Json.object(post("/v1/detections", Json.write(Json.obj("model", DETECTION,
                "image", "data:image/png;base64," + png, "labels", List.of("cup")))).body());
        assertEquals(0.0, ((Number) Json.map(again.get("timings")).get("loaded_ms")).doubleValue(), "loaded already");
        var upper = post("/v1/detections", Json.write(Json.obj("model", DETECTION,
                "image", "DATA:image/png;BASE64," + png, "labels", List.of("cup"))));   // a URL's scheme is any case
        assertEquals(200, upper.statusCode(), upper.body());
        String header = java.util.Base64.getEncoder().encodeToString(
                java.util.Arrays.copyOf(FornaxServerTest.picture("png", 64, 48), 33));   // its IHDR, and nothing to decode
        for (var bad : List.of(java.util.Map.of("labels", "cup", "param", "labels"),
                java.util.Map.of("labels", List.of("cup"), "threshold", "high", "param", "threshold"),
                java.util.Map.of("labels", List.of("cup"), "max_detections", 2.5, "param", "max_detections"),
                java.util.Map.of("labels", List.of("cup"), "image", "not base64!", "param", "image"),
                java.util.Map.of("labels", List.of("cup"), "image", "data:image/png," + png, "param", "image"),
                java.util.Map.of("labels", List.of("cup"), "image", header, "param", "image"),
                java.util.Map.of("labels", List.of("cup", "a.b"), "param", "labels"))) {
            var body = new java.util.LinkedHashMap<String, Object>(bad);
            Object param = body.remove("param");
            body.put("model", DETECTION);
            body.putIfAbsent("image", png);
            var refused = post("/v1/detections", Json.write(body));
            assertEquals(400, refused.statusCode(), refused.body());
            assertEquals(param, Json.map(Json.object(refused.body()).get("error")).get("param"), refused.body());
        }
        assertEquals(3, fake.looked.size(), "nothing refused was looked at");
    }

    /**
     * The route takes a request with no labels, as an empty array, a null or none at all, for a model that names what
     * it finds itself (Florence-2), and answers with its labels and a {@code score} of null. What a model can't use is a
     * 400 on its field before the model is loaded: labels, a threshold or an overlap for Florence-2, no labels for
     * Grounding DINO, which takes them as before.
     */
    @Test void aDetectionWithNoLabelsGoesToAModelThatTakesNone() throws Exception {
        onDisk(FLORENCE);
        onDisk(DETECTION);
        String png = java.util.Base64.getEncoder().encodeToString(FornaxServerTest.picture("png", 64, 48));
        for (var bad : List.of(java.util.Map.of("model", FLORENCE, "labels", List.of("cup"), "message", "labels aren't taken by Florence-2 base"),
                java.util.Map.of("model", FLORENCE, "threshold", 0.5, "message", "threshold isn't taken by Florence-2 base"),
                java.util.Map.of("model", FLORENCE, "nms_iou", 0.5, "message", "nms_iou isn't taken by Florence-2 base"),
                java.util.Map.of("model", DETECTION, "labels", List.of(), "message", "labels is required by Grounding DINO tiny"),
                java.util.Map.of("model", DETECTION, "message", "labels is required by Grounding DINO tiny"))) {
            var body = new java.util.LinkedHashMap<String, Object>(bad);
            Object message = body.remove("message");
            body.put("image", png);
            var refused = post("/v1/detections", Json.write(body));
            assertEquals(400, refused.statusCode(), refused.body());
            var error = Json.map(Json.object(refused.body()).get("error"));
            assertEquals(message, error.get("message"), refused.body());
            assertEquals(((String) message).substring(0, ((String) message).indexOf(' ')), error.get("param"), refused.body());
        }
        assertEquals(List.of(), fake.loaded, "nothing refused was loaded");
        for (var body : List.of(Json.obj("model", FLORENCE, "image", png, "labels", List.of()), Json.obj("model", FLORENCE, "image", png),
                Json.obj("model", FLORENCE, "image", png, "labels", null))) {
            var found = post("/v1/detections", Json.write(body));
            assertEquals(200, found.statusCode(), found.body());
            var reply = Json.object(found.body());
            assertEquals(FLORENCE, reply.get("model"));
            var detections = Json.list(reply.get("detections"));
            assertEquals(2, detections.size(), found.body());
            for (int i = 0; i < 2; i++) {
                var d = Json.map(detections.get(i));
                assertEquals(ProviderEnginesTest.Fake.NAMED.get(i), d.get("label"));
                assertTrue(d.containsKey("score") && d.get("score") == null, found.body());
                assertEquals(List.of(0.0, 0.0, 64.0, 48.0), d.get("box"));
            }
        }
        var dino = post("/v1/detections", Json.write(Json.obj("model", DETECTION, "image", png, "labels", List.of("cup"))));
        assertEquals(200, dino.statusCode(), dino.body());
        assertEquals((double) 0.9f, Json.map(Json.list(Json.object(dino.body()).get("detections")).getFirst()).get("score"));
    }

    /**
     * Where ONNX Runtime's library isn't here, the server runs on: {@code /health}'s {@code detection} says false, the
     * detection set is listed with no capabilities, so fornax-api's client opens no detector of it, and a detection or a
     * load of it is the 400 {@code onnxruntime_unavailable} that says what to do. Nothing is loaded for it.
     */
    @Test void withoutOnnxRuntimeADetectionIsRefusedAndHealthSaysSo() throws Exception {
        onDisk(DETECTION);
        assertEquals(true, Json.object(get("/health").body()).get("detection"));
        fake.unavailable = "no libonnxruntime.so here";
        assertEquals(false, Json.object(get("/health").body()).get("detection"));
        assertEquals(java.util.Set.of(), listed().get(DETECTION).capabilities());
        String png = java.util.Base64.getEncoder().encodeToString(FornaxServerTest.picture("png", 64, 48));
        var refused = post("/v1/detections", Json.write(Json.obj("model", DETECTION, "image", png, "labels", List.of("cup"))));
        assertEquals(400, refused.statusCode(), refused.body());
        var error = Json.map(Json.object(refused.body()).get("error"));
        assertEquals("onnxruntime_unavailable", error.get("code"));
        assertEquals(ProviderEngines.UNAVAILABLE, error.get("message"));
        assertThrows(org.liberationdata.fornax.api.UnsupportedCapabilityException.class, () -> fornax.detector(DETECTION),
                "listed with no capabilities, as a reranker where nothing reranks is");
        assertThrows(IllegalArgumentException.class, () -> fornax.load(DETECTION));
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * A detection whose model failed (ONNX Runtime failing in its run, as fornax-onnx's provider throws it) is the 503
     * {@code model_failed}, with fornax-api's fixed message and none of the runtime's words, which may name the server's
     * paths; fornax-api's client throws it as {@code ModelFailedException}.
     */
    @Test void aDetectionWhoseModelFailedIsA503WithoutTheRuntimesWords() throws Exception {
        onDisk(FLORENCE);
        String ort = "ONNX Runtime failed: Failed to allocate memory in /home/someone/models/decoder.onnx";
        fake.failure = new org.liberationdata.fornax.ModelFailedException("Florence-2 base failed: " + ort);
        String png = java.util.Base64.getEncoder().encodeToString(FornaxServerTest.picture("png", 64, 48));
        var failed = post("/v1/detections", Json.write(Json.obj("model", FLORENCE, "image", png)));
        assertEquals(503, failed.statusCode(), failed.body());
        var error = Json.map(Json.object(failed.body()).get("error"));
        assertEquals("model_failed", error.get("code"));
        assertEquals(org.liberationdata.fornax.api.ModelFailedException.FAILED, error.get("message"));
        assertFalse(failed.body().contains("ONNX") || failed.body().contains("/home/someone"), failed.body());
        var e = assertThrows(org.liberationdata.fornax.api.ModelFailedException.class,
                () -> fornax.detector(FLORENCE).detect(FornaxServerTest.picture("png", 64, 48)));
        assertEquals(org.liberationdata.fornax.api.ModelFailedException.FAILED, e.getMessage());
    }

    private java.net.http.HttpResponse<String> get(String path) throws Exception {
        return java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.port() + path)).header("Authorization", "Bearer " + KEY).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    private java.net.http.HttpResponse<String> post(String path, String json) throws Exception {
        return java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.port() + path)).header("Authorization", "Bearer " + KEY)
                .header("Content-Type", "application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(json)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    @Override void closeSide() { if (server != null) server.close(); }
}
