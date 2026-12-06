package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.ModelPool;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.PullListener;
import org.liberationdata.fornax.tts.TtsModel;
import org.liberationdata.fornax.whisper.WhisperModel;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.liberationdata.fornax.Json.get;

/**
 * The server's speech, transcription and image routes on the in-process providers, with real models: Kokoro, whisper
 * base.en and FLUX.2 klein, each skipped unless it is in the Hugging Face cache. The contract suite's Remote*IT check
 * the routes against the in-process side; these check what only the server does: warm through the runtime, the WAV it
 * sends, the whole transcript, and close() stopping what is under way.
 */
class ProviderEnginesIT {
    static final HttpClient HTTP = HttpClient.newHttpClient();

    static void assumeSpeechAndWhisper() {
        assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "not downloaded: " + TtsModel.Weights.KOKORO.downloadCommand());
        assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "not downloaded: " + WhisperModel.Weights.BASE_EN.downloadCommand());
    }

    /** Engines as a server makes them, over the standard hub, with no downloads and these models to start with. */
    static ProviderEngines engines(String... models) {
        return new ProviderEngines(new org.liberationdata.fornax.LocalRuntime.Settings(FornaxHub.standard(), 32L << 30, null,
                8192, 1, List.of(models), false, org.liberationdata.fornax.LocalRuntime.EMBEDDINGS,
                org.liberationdata.fornax.LocalRuntime.EMBEDDING_SHA256, ProviderEngines.WORDING,
                PullListener.NONE, s -> {}), FornaxServer.LanguageEngine.LLAMA_CPP);
    }

    /**
     * Started with Kokoro and whisper, which warm loads through the runtime: the speech is a stereo 16-bit WAV with the
     * same samples on both sides, and transcribed (verbose_json) it has its words with their times.
     */
    @Test void speechAndItsTranscriptOverHttp() throws Exception {
        assumeSpeechAndWhisper();
        List<String> logged = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var server = FornaxServer.builder().port(0).model("kokoro").model("whisper-base.en").log(logged::add).build().start()) {
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("loaded kokoro in ")), logged.toString());
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("loaded whisper-base.en in ")), logged.toString());
            String base = "http://127.0.0.1:" + server.port() + "/v1";
            var speech = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/audio/speech")).POST(HttpRequest.BodyPublishers
                    .ofString("{\"model\": \"kokoro\", \"voice\": \"alloy\", \"input\": \"A brick kiln fires pottery.\"}")).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, speech.statusCode());
            byte[] wav = speech.body();
            var b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(2, b.getShort(22), "stereo");
            assertEquals(24000, b.getInt(24));
            assertEquals(16, b.getShort(34));
            int frames = b.getInt(40) / 4;
            assertTrue(frames > 24000, "over a second of speech: " + frames);
            for (int i = 0; i < frames; i++) assertEquals(b.getShort(44 + 4 * i), b.getShort(46 + 4 * i), "both sides alike");

            var r = HTTP.send(multipart(base + "/audio/transcriptions", wav), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            Object j = org.liberationdata.fornax.Json.parse(r.body());
            assertTrue(((String) get(j, "text")).toLowerCase(java.util.Locale.ROOT).contains("kiln"), r.body());
            assertEquals("english", get(j, "language"));
            assertFalse(((List<?>) get(j, "words")).isEmpty(), r.body());
            assertFalse(((List<?>) get(j, "segments")).isEmpty(), r.body());
        }
    }

    static HttpRequest multipart(String url, byte[] wav) {
        String boundary = "fornax-it";
        var body = new ByteArrayOutputStream();
        body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-base.en\r\n"
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"response_format\"\r\n\r\nverbose_json\r\n"
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.writeBytes(wav);
        body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
    }

    /** Waits until the model is loaded and in use: the call is under way in the engine. */
    static void underWay(ProviderEngines e, String key) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        while (e.runtime().pool().entries().stream().noneMatch(x -> x.key().equals(key) && x.loaded() && x.inUse())) {
            assertTrue(System.nanoTime() < end, key + " never got under way");
            Thread.sleep(50);
        }
        Thread.sleep(1000);   // into the engine's run
    }

    /** A long transcription under way is stopped by close(), which doesn't wait for its end, and the call fails. */
    @Test void closeStopsATranscriptionUnderWay() throws Exception {
        assumeSpeechAndWhisper();
        Audio said;
        try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) { said = tts.speak("A brick kiln fires pottery all day long.", "af_heart"); }
        float[] one = said.mono();
        float[] long_ = new float[one.length * 120];   // some ten minutes
        for (int i = 0; i < 120; i++) System.arraycopy(one, 0, long_, i * one.length, one.length);
        var e = engines();
        var running = CompletableFuture.supplyAsync(() -> e.transcribe("whisper-base.en", Audio.ofMono(long_, said.sampleRate()), "en", null));
        underWay(e, "TRANSCRIPTION:whisper-base.en");
        assertFalse(running.isDone(), "still transcribing");
        long t0 = System.nanoTime();
        e.close();
        double seconds = (System.nanoTime() - t0) / 1e9;
        assertTrue(seconds < 20, "close waited " + seconds + " s");
        var x = assertThrows(ExecutionException.class, () -> running.get(20, TimeUnit.SECONDS));
        assertEquals("this Fornax is closed", x.getCause().getMessage(), x.getCause().toString());
    }

    /** An image under way is stopped by close() at its next step, and the call fails. */
    @Test void closeStopsAnImageUnderWay() throws Exception {
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("flux2-klein")).available(), "not downloaded: fornax pull flux2-klein");
        var e = engines();
        var running = CompletableFuture.supplyAsync(() -> e.images("flux2-klein",
                new Engines.ImageJob("a brick kiln at dusk", 512, 512, 50, null, 7, 1)));
        underWay(e, "IMAGE:flux2-klein");
        assertFalse(running.isDone(), "still drawing");
        long t0 = System.nanoTime();
        e.close();
        double seconds = (System.nanoTime() - t0) / 1e9;
        assertTrue(seconds < 90, "close waited " + seconds + " s");
        var x = assertThrows(ExecutionException.class, () -> running.get(20, TimeUnit.SECONDS));
        assertEquals("this Fornax is closed", x.getCause().getMessage(), x.getCause().toString());
        assertTrue(e.runtime().pool().entries().stream().noneMatch(ModelPool.Entry::loaded), "unloaded");
    }
}
