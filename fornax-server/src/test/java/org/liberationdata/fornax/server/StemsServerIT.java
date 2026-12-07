package org.liberationdata.fornax.server;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.demucs.DemucsModel.Weights;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.liberationdata.fornax.Json.get;

/**
 * {@code POST /v1/audio/stems} with a real stem-separation model, HTDemucs, when it is in the Hugging Face cache; skipped
 * otherwise. The server is started with its file by path, so nothing is downloaded, and lists it as a stems model. The
 * song is three seconds made here, so the separation is quick on the CPU.
 */
class StemsServerIT {
    static final Weights W = Weights.HTDEMUCS;
    static final int RATE = 44100, SECONDS = 3;
    static FornaxServer server;
    static String model;
    static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws Exception {
        assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand());
        model = W.path();
        server = FornaxServer.builder().port(0).model(model).budgetBytes(2L << 30).log(s -> {}).build().start();
    }

    @AfterAll
    static void stop() { if (server != null) server.close(); }

    /** A plucked bass note on each beat with a kick under it, and noise hats between: a little of what HTDemucs splits. */
    static Audio song() {
        int n = RATE * SECONDS, beat = RATE / 2;
        float[] l = new float[n], r = new float[n];
        Random rnd = new Random(7);
        for (int i = 0; i < n; i++) {
            double s = (i % beat) / (double) RATE;
            double bass = 0.25 * Math.exp(-3 * s) * Math.sin(2 * Math.PI * 55 * s);
            double kick = 0.5 * Math.exp(-25 * s) * Math.sin(2 * Math.PI * (50 + 100 * Math.exp(-30 * s)) * s);
            double hat = 0.08 * Math.exp(-200 * ((i + beat / 2) % beat) / (double) RATE) * (rnd.nextDouble() * 2 - 1);
            l[i] = (float) (bass + kick + hat);
            r[i] = (float) (bass + kick + 0.7 * hat);
        }
        return new Audio(l, r, RATE);
    }

    /** Four stems by HTDemucs' names, in its order, each a WAV of the song's rate and length, which sum back to the song. */
    @Test void splitsASongIntoFourWavStems() throws Exception {
        Audio song = song();
        var r = HTTP.send(FornaxServerTest.multipartRequest("http://127.0.0.1:" + server.port() + "/v1/audio/stems",
                Map.of("model", model), song.wav()), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        Object j = org.liberationdata.fornax.Json.parse(r.body());
        assertEquals(model, get(j, "model"));
        assertEquals((long) RATE, get(j, "sample_rate"));
        assertEquals(2L, get(j, "channels"));
        Map<?, ?> stems = (Map<?, ?>) get(j, "stems");
        assertEquals(List.of("drums", "bass", "other", "vocals"), List.copyOf(stems.keySet()));
        float[] sumL = new float[song.left().length];
        for (Object b64 : stems.values()) {
            Audio stem = Audio.readWav(Base64.getDecoder().decode((String) b64));
            assertEquals(RATE, stem.sampleRate());
            assertEquals(song.left().length, stem.left().length, "the song's length");
            for (int i = 0; i < sumL.length; i++) sumL[i] += stem.left()[i];
        }
        // HTDemucs' stems add up to the mix to within its error (and the WAVs' 16 bits)
        double err = 0, sig = 0;
        for (int i = 0; i < sumL.length; i++) {
            double d = sumL[i] - song.left()[i];
            err += d * d;
            sig += song.left()[i] * (double) song.left()[i];
        }
        assertTrue(10 * Math.log10(sig / err) > 10, "the stems sum back to the song: " + 10 * Math.log10(sig / err) + " dB");
    }

    /** Listed as a stems model, loaded at start; the chat route refuses it. */
    @Test void itIsAStemsModel() throws Exception {
        var list = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        Object listed = ((List<?>) get(org.liberationdata.fornax.Json.parse(list.body()), "data")).stream()
                .filter(m -> model.equals(get(m, "id"))).findFirst().orElseThrow();
        assertEquals(List.of("stems"), get(listed, "capabilities"));
        assertEquals("stems", get(listed, "kind"));
        assertEquals(true, get(listed, "loaded"));
        var chat = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/chat/completions"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\": " + org.liberationdata.fornax.Json.quote(model)
                        + ", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, chat.statusCode(), chat.body());
        assertEquals("model", get(org.liberationdata.fornax.Json.parse(chat.body()), "error", "param"));
    }
}
