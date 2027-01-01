package org.fornax4j.server;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code --warm-up} (#1001) with real models, Kokoro and whisper base.en (skipped unless both are in the Hugging Face
 * cache): with it, a client's first request is about as quick as its second, as the server paid the engines' first-run
 * costs before it answered. The times without it are printed beside, for the record, but not compared: a JVM whose
 * engines another test ran first has paid some of those costs already.
 */
@Models({"kokoro", "whisper-base.en"})
class WarmUpIT {
    private static final String SPEAK = "{\"model\": \"kokoro\", \"voice\": \"alloy\", \"input\": \"A brick kiln fires pottery.\"}";

    /** The seconds each of three speech requests, then each of three transcriptions of that speech, took. */
    private static List<Double> times(boolean warmUp, List<String> logged) throws Exception {
        List<Double> out = new ArrayList<>();
        try (var server = FornaxServer.builder().port(0).model("kokoro").model("whisper-base.en").warmUp(warmUp)
                .log(logged::add).build().start()) {
            String base = "http://127.0.0.1:" + server.port() + "/v1";
            byte[] wav = null;
            for (int i = 0; i < 3; i++) {
                long t0 = System.nanoTime();
                var r = ProviderEnginesIT.HTTP.send(HttpRequest.newBuilder(URI.create(base + "/audio/speech"))
                        .POST(HttpRequest.BodyPublishers.ofString(SPEAK)).build(), HttpResponse.BodyHandlers.ofByteArray());
                out.add((System.nanoTime() - t0) / 1e9);
                assertEquals(200, r.statusCode());
                wav = r.body();
            }
            for (int i = 0; i < 3; i++) {
                long t0 = System.nanoTime();
                var r = ProviderEnginesIT.HTTP.send(ProviderEnginesIT.multipart(base + "/audio/transcriptions", wav),
                        HttpResponse.BodyHandlers.ofString());
                out.add((System.nanoTime() - t0) / 1e9);
                assertEquals(200, r.statusCode(), r.body());
                assertTrue(r.body().toLowerCase(Locale.ROOT).contains("kiln"), r.body());
            }
        }
        return out;
    }

    @Test void theFirstRequestIsAboutAsQuickAsTheSecond() throws Exception {
        ProviderEnginesIT.assumeSpeechAndWhisper();
        List<String> logged = new CopyOnWriteArrayList<>();
        List<Double> cold = times(false, new CopyOnWriteArrayList<>());
        List<Double> warm = times(true, logged);
        System.out.printf(Locale.ROOT, "speech, transcription (s): without --warm-up %s; with it %s%n", cold, warm);
        for (String id : List.of("kokoro", "whisper-base.en"))
            assertTrue(logged.stream().anyMatch(l -> l.matches("warmed up " + id.replace(".", "\\.") + " in \\d+\\.\\ds")), logged.toString());
        for (int first : new int[] {0, 3}) {   // speech's, then transcription's
            double after = Math.min(warm.get(first + 1), warm.get(first + 2));
            assertTrue(warm.get(first) <= after * 1.25 + 0.05,
                    "the first request took " + warm.get(first) + " s, the later ones " + warm.subList(first + 1, first + 3));
        }
    }
}
