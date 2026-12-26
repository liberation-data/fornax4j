package org.fornax4j.studio;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * POST /api/transcribe with the real engines, on the first of the tests' speech clips (testdata/speech/1.mp3, 14 s of
 * synthesized speech, decoded with ffmpeg): Whisper large-v3-turbo with word times, and Qwen3-ASR 0.6B with text alone,
 * each within a word error rate of the clip's script. Each is skipped unless its model is in the Hugging Face cache;
 * all of them without ffmpeg or the native libraries.
 */
class TranscribeIT {
    static Studio studio;
    static StudioServer server;
    static String clip;
    static String script;
    final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws Exception {
        Path narration = Stream.of("testdata/speech", "../testdata/speech").map(Path::of)
                .filter(d -> Files.isRegularFile(d.resolve("1.mp3"))).findFirst().orElse(null);
        assumeTrue(narration != null, "the speech clips (testdata/speech) aren't in this checkout");
        Path wav = Files.createTempFile("narration-1", ".wav");
        try {
            Process p;
            try {
                p = new ProcessBuilder("ffmpeg", "-v", "error", "-i", narration.resolve("1.mp3").toString(), "-y", wav.toString())
                        .redirectErrorStream(true).start();
            } catch (java.io.IOException e) {
                assumeTrue(false, "no ffmpeg to decode the MP3");
                throw e;
            }
            String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, p.waitFor(), log);
            clip = Base64.getEncoder().encodeToString(Files.readAllBytes(wav));
        } finally {
            Files.deleteIfExists(wav);
        }
        // the script, without its [pause] marks
        List<String> lines = Files.readAllLines(narration.resolve("1.txt"));
        script = String.join(" ", lines).replaceAll("\\[pause[^]]*]", " ");
        studio = new Studio(new Catalog(), 8L << 30, null, EnumSet.noneOf(Catalog.Kind.class), Files.createTempDirectory("studio-it"));
        server = new StudioServer(studio, 0);
        server.start();
    }

    @AfterAll
    static void stop() {
        if (server != null) server.stop();
        if (studio != null) studio.close();
    }

    Map<String, Object> transcribe(String model, String more) throws Exception {
        assumeTrue(studio.catalog().find(model).orElseThrow().available(), model + " isn't downloaded");
        var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/transcribe"))
                .timeout(Duration.ofMinutes(5))
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"" + model + "\", \"audio\": \"" + clip + "\"" + more + "}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        Map<String, Object> done = null;
        for (String block : r.body().split("\n\n")) {
            assertFalse(block.startsWith("event: error"), block);
            if (block.startsWith("event: done\n")) done = Json.object(block.substring(block.indexOf("data: ") + 6));
        }
        assertNotNull(done, r.body());
        System.out.printf(java.util.Locale.ROOT, "%s: %.2f s (%.1fx real time), %s%n", model, Json.dbl(done, "seconds", 0),
                Json.dbl(done, "realtime", 0), done.get("text"));
        return done;
    }

    @Test
    @Models("whisper-large-v3-turbo")
    void whisperGivesTheTextAndEachWordsTimes() throws Exception {
        var done = transcribe("transcription:whisper-large-v3-turbo", ", \"words\": true");
        assertWer((String) done.get("text"));
        assertEquals("en", done.get("language"));
        List<Object> words = Json.list(done, "words");
        assertTrue(words.size() > 15, words.toString());
        @SuppressWarnings("unchecked") var last = (Map<String, Object>) words.getLast();
        assertTrue(Json.dbl(last, "end", 0) > 10 && Json.dbl(last, "end", 0) <= 14.5, last.toString());
        assertEquals(false, done.get("cutShort"));
        assertEquals(false, done.get("stub"));
    }

    @Test
    @Models("qwen3-asr-0.6b")
    void qwen3AsrGivesTheTextAlone() throws Exception {
        var done = transcribe("transcription:qwen3-asr-0.6b", "");
        assertWer((String) done.get("text"));
        assertNull(done.get("words"));
        assertNull(done.get("language"));
        assertEquals(false, done.get("cutShort"));
        assertEquals(false, done.get("stub"));
    }

    /** The clip is one piece: a caller that throws stops it while it is being heard, not once it has been. */
    @Test
    @Models("qwen3-asr-0.6b")
    void qwen3AsrStopsPartWayThroughAPiece() throws Exception {
        var m = studio.catalog().find("transcription:qwen3-asr-0.6b").orElseThrow();
        assumeTrue(m.available(), m.id() + " isn't downloaded");
        var audio = org.fornax4j.Audio.readWav(Base64.getDecoder().decode(clip));
        try (var lease = studio.lease(m, Engines.Scribe.class)) {
            var said = new java.util.ArrayList<Integer>();
            assertThrows(java.util.concurrent.CancellationException.class, () -> lease.model().transcribe(audio, null, percent -> {
                said.add(percent);
                throw new java.util.concurrent.CancellationException("the page has gone");
            }));
            assertEquals(List.of(0), said);
            assertWer(lease.model().transcribe(audio, null, percent -> {}).text());   // and the model is fit to use again
        }
    }

    static void assertWer(String text) {
        List<String> r = words(script), h = words(text);
        int[] prev = new int[h.size() + 1], cur = new int[h.size() + 1];
        for (int j = 0; j <= h.size(); j++) prev[j] = j;
        for (int i = 1; i <= r.size(); i++) {
            cur[0] = i;
            for (int j = 1; j <= h.size(); j++)
                cur[j] = Math.min(Math.min(cur[j - 1], prev[j]) + 1, prev[j - 1] + (r.get(i - 1).equals(h.get(j - 1)) ? 0 : 1));
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        double wer = prev[h.size()] / (double) r.size();
        // the clip's 28 words: Qwen3-ASR gets them all right (SpeechRecognitionIT)
        assertTrue(wer <= 0.25, "WER " + wer + ": " + text);
    }

    /** Lower case, punctuation as spaces, apostrophes dropped, as scripts/AsrEval.java scores them. */
    static List<String> words(String s) {
        String n = s.toLowerCase().replaceAll("['’]", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return n.isEmpty() ? List.of() : List.of(n.split(" "));
    }
}
