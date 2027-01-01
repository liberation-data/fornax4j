package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ModelFailedException;
import org.fornax4j.api.Speech;
import org.fornax4j.api.SpeechChunk;
import org.fornax4j.api.internal.Resampling;
import org.fornax4j.api.internal.Wav;
import org.fornax4j.hub.ModelFacts;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.fornax4j.Json.get;

/** {@code /v1/audio/speech}'s {@code stream_format} (#680), with stand-in engines, and fornax-api's client over it. */
class SpeechStreamTest {
    /** The stub engines, with a speech model listed, as the client asks the server what a model is before it speaks. */
    private final StubEngines engines = new StubEngines() {
        @Override public List<Listed> models() {
            List<Listed> all = new ArrayList<>(super.models());
            all.add(new Listed("kokoro", "speech", State.LOADED, ModelFacts.NONE, List.of("speech"), 0, -1, -1, false));
            return all;
        }
    };
    private final List<String> logged = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private FornaxServer server;

    static final String THREE = "Hello there. How are you? Fine!";

    @BeforeEach void start() throws Exception {
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).maxBodyBytes(1 << 20).build().start();
        float[] tone = new float[2400];
        for (int i = 0; i < tone.length; i++) tone[i] = (float) (0.5 * Math.sin(2 * Math.PI * 440 * i / 24000.0));
        engines.speech = Wav.speech(Wav.write(24000, tone));   // on the 16-bit grid, as the engines' speech is
    }

    @AfterEach void stop() { server.close(); }

    private HttpResponse<byte[]> post(String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/speech"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    /** The events of a speech stream, parsed: comments skipped, and no [DONE], as OpenAI's speech stream has none. */
    static List<Object> events(byte[] body) {
        List<Object> out = new ArrayList<>();
        for (String block : new String(body, StandardCharsets.UTF_8).split("\n\n")) {
            if (block.isBlank() || block.startsWith(":")) continue;
            assertTrue(block.startsWith("data: "), block);
            assertNotEquals("data: [DONE]", block);
            out.add(org.fornax4j.Json.parse(block.substring(6)));
        }
        return out;
    }

    static float[] pcm(Object event) { return Wav.pcm16le(Base64.getDecoder().decode((String) get(event, "audio"))); }

    @Test void sseSendsEachSentenceAsItIsSpokenThenDone() throws Exception {
        var r = post("{\"input\": \"" + THREE + "\", \"voice\": \"alloy\", \"stream_format\": \"sse\"}");
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
        assertEquals("24000", r.headers().firstValue("X-Sample-Rate").orElseThrow());
        List<Object> events = events(r.body());
        assertEquals(4, events.size(), events.toString());
        assertEquals(List.of("Hello there.", "How are you?", "Fine!"), events.subList(0, 3).stream().map(e -> get(e, "text")).toList());
        assertEquals(List.of("1/3", "2/3", "3/3"), events.subList(0, 3).stream().map(e -> get(e, "piece") + "/" + get(e, "pieces")).toList(),
                "which piece each is, of how many");
        for (Object e : events.subList(0, 3)) {
            assertEquals("speech.audio.delta", get(e, "type"));
            assertArrayEquals(engines.speech.samples(), pcm(e), "the engine's samples, exactly");
        }
        assertEquals(Map.of("type", "speech.audio.done"), events.get(3));
        assertEquals(List.of("Hello there.|alloy|0.0", "How are you?|alloy|0.0", "Fine!|alloy|0.0"), engines.requests,
                "each piece spoken as a request's speech is");
        assertEquals(200, post("{\"input\": \"Hi\", \"stream_format\": \"sse\", \"response_format\": \"pcm\"}").statusCode());
    }

    @Test void aStreamAtARateIsResampledAndSaysSo() throws Exception {
        var r = post("{\"input\": \"One. Two.\", \"sample_rate\": 16000, \"stream_format\": \"sse\"}");
        assertEquals("16000", r.headers().firstValue("X-Sample-Rate").orElseThrow());
        for (Object e : events(r.body()).subList(0, 2))
            assertArrayEquals(Resampling.speech(engines.speech, 16000).samples(), pcm(e), "as an in-process Speaker resamples it");
        var raw = post("{\"input\": \"One. Two.\", \"sample_rate\": 8000, \"stream_format\": \"audio\", \"response_format\": \"pcm\"}");
        assertEquals("8000", raw.headers().firstValue("X-Sample-Rate").orElseThrow());
        assertEquals(2 * 2 * Resampling.speech(engines.speech, 8000).samples().length, raw.body().length);
    }

    @Test void audioSendsRawPcm() throws Exception {
        var r = post("{\"input\": \"" + THREE + "\", \"stream_format\": \"audio\", \"response_format\": \"pcm\"}");
        assertEquals(200, r.statusCode());
        assertEquals("audio/pcm", r.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("no", r.headers().firstValue("X-Accel-Buffering").orElse(null), "a proxy mustn't hold it back, as an SSE stream");
        assertEquals("no-store, no-transform", r.headers().firstValue("Cache-Control").orElse(null));
        assertEquals("24000", r.headers().firstValue("X-Sample-Rate").orElseThrow());
        byte[] one = Wav.pcm16le(engines.speech.samples());
        assertEquals(3 * one.length, r.body().length);
        for (int i = 0; i < 3; i++) assertArrayEquals(one, Arrays.copyOfRange(r.body(), i * one.length, (i + 1) * one.length));
    }

    /** A WAV streams too: the whole WAV's bytes, but for the two sizes it can't know at its start. */
    @Test void audioSendsAWavOfNoLengthByDefault() throws Exception {
        var r = post("{\"input\": \"One. Two.\", \"stream_format\": \"audio\"}");
        assertEquals(200, r.statusCode());
        assertEquals("audio/wav", r.headers().firstValue("Content-Type").orElseThrow());
        Speech twice = new Speech(concat(engines.speech.samples(), engines.speech.samples()), 24000);
        byte[] whole = Wav.stereo16(twice);
        assertArrayEquals(Wav.streamedHeader(24000, 2), Arrays.copyOf(r.body(), 44));
        assertArrayEquals(Arrays.copyOfRange(whole, 44, whole.length), Arrays.copyOfRange(r.body(), 44, r.body().length));
        assertEquals(200, post("{\"input\": \"Hi\", \"stream_format\": \"audio\", \"response_format\": \"wav\"}").statusCode());
    }

    @Test void whatCantStreamIsRefusedBeforeAnythingIsSpoken() throws Exception {
        for (String[] bad : new String[][] {
                {"\"stream_format\": \"chunks\"", "stream_format", "stream_format must be sse or audio"},
                {"\"stream_format\": true", "stream_format", "stream_format must be sse or audio"},
                {"\"stream_format\": \"sse\", \"response_format\": \"wav\"", "response_format",
                        "response_format must be pcm with stream_format sse, or left out: its events carry 16-bit PCM"},
                {"\"stream_format\": \"audio\", \"response_format\": \"mp3\"", "response_format",
                        "response_format must be wav or pcm with stream_format audio"},
                {"\"response_format\": \"pcm\"", "response_format", "response_format must be wav"},
                {"\"stream_format\": \"sse\", \"sample_rate\": 7999", "sample_rate", "sample_rate must be from 8000 to 48000"},
                {"\"stream_format\": \"sse\", \"voice\": \"@clip.wav\"", "voice", "voice must be the name of a voice, not a file"},
                {"\"stream_format\": \"audio\", \"voice\": 5", "voice", "voice must be a string"},
                {"\"stream_format\": \"audio\", \"response_format\": \"pcm\", \"speed\": 5", "speed", "speed must be from 0.25 to 4"},
                {"\"stream_format\": \"sse\", \"speed\": \"fast\"", "speed", "speed must be from 0.25 to 4"}}) {
            var r = post("{\"input\": \"Hi\", " + bad[0] + "}");
            assertEquals(400, r.statusCode(), bad[0]);
            Object e = org.fornax4j.Json.parse(new String(r.body(), StandardCharsets.UTF_8));
            assertEquals(bad[1], get(e, "error", "param"), bad[0]);
            assertEquals(bad[2], get(e, "error", "message"), bad[0]);
        }
        assertEquals(List.of(), engines.requests);
    }

    /** Before the first piece is spoken nothing has gone out: a failure then is an error status, as unstreamed. */
    @Test void aFailureBeforeTheFirstPieceIsAnErrorStatus() throws Exception {
        engines.speakFailure = new ModelFailedException(ModelFailedException.FAILED);
        for (String format : List.of("sse", "audio")) {
            var r = post("{\"input\": \"" + THREE + "\", \"stream_format\": \"" + format + "\"}");
            assertEquals(503, r.statusCode(), format);
            assertTrue(r.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"), format);
            assertEquals("model_failed", get(org.fornax4j.Json.parse(new String(r.body(), StandardCharsets.UTF_8)),
                    "error", "code"), format);
        }
    }

    /** After it, an SSE stream ends in OpenAI's error event; a raw one is cut off, so no client takes it for whole. */
    @Test void aFailureMidStreamIsAnErrorEventOrACutReply() throws Exception {
        engines.speakFailure = new IllegalStateException("the GPU fell over");
        engines.speakFailAfter = 1;
        var r = post("{\"input\": \"" + THREE + "\", \"stream_format\": \"sse\"}");
        assertEquals(200, r.statusCode());
        List<Object> events = events(r.body());
        assertEquals("speech.audio.delta", get(events.get(0), "type"));
        assertEquals("server_error", get(events.getLast(), "error", "type"));
        assertEquals(2, events.size(), events.toString());

        var failing = new StubEngines();
        failing.speakFailure = new IllegalStateException("the GPU fell over");
        failing.speakFailAfter = 1;
        List<String> otherLog = new CopyOnWriteArrayList<>();
        try (var other = FornaxServer.builder().port(0).engines(failing).log(otherLog::add).build().start()) {
            var cut = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + other.port() + "/v1/audio/speech"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"" + THREE + "\", \"stream_format\": \"audio\"}")).build();
            assertThrows(IOException.class, () -> http.send(cut, HttpResponse.BodyHandlers.ofByteArray()),
                    "a chunked reply that never ends");
        }
        assertEquals(1, otherLog.stream().filter(l -> l.contains("the GPU fell over")).count(), "logged once: " + otherLog);
    }

    /** An Error mid-stream (a native library gone, memory out) cuts a raw stream off too: its close would end it whole. */
    @Test void anErrorMidStreamCutsARawReply() throws Exception {
        for (String format : List.of("pcm", "wav")) {
            var failing = new StubEngines();   // its own, so that each format's first piece is spoken
            failing.speakFailure = new LinkageError("the native library went away");
            failing.speakFailAfter = 1;
            try (var other = FornaxServer.builder().port(0).engines(failing).log(s -> {}).build().start()) {
                var cut = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + other.port() + "/v1/audio/speech"))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"" + THREE + "\", \"stream_format\": \"audio\", "
                                + "\"response_format\": \"" + format + "\"}")).build();
                assertThrows(IOException.class, () -> http.send(cut, HttpResponse.BodyHandlers.ofByteArray()),
                        format + ": a chunked reply that never ends, not one that looks whole");
            }
        }
    }

    /**
     * An Error mid SSE stream ends it with no error event, as a chat stream's does, and never with
     * {@code speech.audio.done}: a client doesn't take it for whole.
     */
    @Test void anErrorMidStreamEndsAnSseStreamWithoutDone() throws Exception {
        engines.speakFailure = new LinkageError("the native library went away");
        engines.speakFailAfter = 1;
        var r = post("{\"input\": \"" + THREE + "\", \"stream_format\": \"sse\"}");
        assertEquals(200, r.statusCode());
        List<Object> events = events(r.body());
        assertEquals(1, events.size(), events.toString());
        assertEquals("speech.audio.delta", get(events.getFirst(), "type"));
        assertTrue(logged.stream().anyMatch(l -> l.contains("the native library went away")), logged.toString());
    }

    /** A client that hangs up is noticed at the next piece's write: no piece is started after that. */
    @Test void aClientThatGoesAwayStopsTheSpeech() throws Exception {
        for (String format : List.of("sse", "audio")) {
            engines.requests.clear();
            engines.speakMillis = 100;
            String input = String.join(" ", java.util.stream.IntStream.range(0, 30).mapToObj(i -> "Line " + i + ".").toList());
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                byte[] body = ("{\"input\": \"" + input + "\", \"stream_format\": \"" + format + "\"}").getBytes(StandardCharsets.UTF_8);
                OutputStream out = s.getOutputStream();
                out.write(("POST /v1/audio/speech HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                InputStream in = s.getInputStream();
                assertTrue(in.read(new byte[200]) > 0, "the stream started");
            }   // and the client hangs up, 3 seconds before the speech would end
            int settled = settled();
            assertTrue(settled < 10, format + ": " + settled + " pieces spoken of 30");
        }
    }

    /** A page from an allowed origin can read the rate: CORS hides a response header the reply doesn't expose. */
    @Test void aPageFromAnAllowedOriginCanReadTheRate() throws Exception {
        try (var cors = FornaxServer.builder().port(0).engines(engines).corsOrigin("https://app.example").log(s -> {}).build().start()) {
            for (String format : List.of("sse", "audio")) {
                var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + cors.port() + "/v1/audio/speech"))
                        .header("Origin", "https://app.example").header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"Hi.\", \"stream_format\": \"" + format + "\"}")).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, r.statusCode(), format);
                assertEquals("https://app.example", r.headers().firstValue("Access-Control-Allow-Origin").orElse(null), format);
                assertEquals("X-Sample-Rate, X-Fornax-Speed-Method", r.headers().firstValue("Access-Control-Expose-Headers").orElse(null), format);
            }
            engines.speech = engines.speech.withSpeedMethod(org.fornax4j.api.SpeedMethod.NATIVE);   // and a whole reply's method
            var whole = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + cors.port() + "/v1/audio/speech"))
                    .header("Origin", "https://app.example").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"Hi.\", \"speed\": 1.2}")).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, whole.statusCode());
            assertEquals("native", whole.headers().firstValue("X-Fornax-Speed-Method").orElse(null));
            assertEquals("X-Fornax-Speed-Method", whole.headers().firstValue("Access-Control-Expose-Headers").orElse(null));
        }
    }

    /**
     * A client that cancels before the first chunk, while the server is still speaking the first piece and has sent no
     * headers, hangs up as well: the server stops once that piece is sent.
     */
    @Test void cancellingTheClientsStreamBeforeTheFirstChunkStopsTheServer() throws Exception {
        engines.speakMillis = 300;
        String input = String.join(" ", java.util.stream.IntStream.range(0, 30).mapToObj(i -> "Line " + i + ".").toList());
        try (Fornax fornax = client()) {
            List<SpeechChunk> got = new CopyOnWriteArrayList<>();
            var f = fornax.speaker("kokoro").speakAsync(input, null, 0, 0, got::add);
            for (int i = 0; i < 200 && engines.requests.isEmpty(); i++) Thread.sleep(10);
            assertFalse(engines.requests.isEmpty(), "the first piece is being spoken");
            assertTrue(f.cancel(true));
            assertThrows(CancellationException.class, () -> f.get(5, TimeUnit.SECONDS));
            int spoken = settled();
            assertEquals(List.of(), got, "no chunk once cancel has returned");
            assertTrue(spoken < 10, spoken + " pieces spoken of 30");
        }
    }

    /** A server that closes stops a stream under way: no piece is started after that. */
    @Test void closingTheServerStopsTheSpeech() throws Exception {
        engines.speakMillis = 200;
        String input = String.join(" ", java.util.stream.IntStream.range(0, 30).mapToObj(i -> "Line " + i + ".").toList());
        var streaming = http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/speech"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"" + input + "\", \"stream_format\": \"sse\"}")).build(),
                HttpResponse.BodyHandlers.ofInputStream()).get(5, TimeUnit.SECONDS);
        try (InputStream in = streaming.body()) {
            assertTrue(in.read(new byte[200]) > 0, "the stream started");
            server.close();   // 6 seconds before the speech would end
            int settled = settled();
            assertTrue(settled < 15, settled + " pieces spoken of 30");
        }
    }

    /** How many pieces the engines spoke, once they have stopped speaking (none more in 500 ms). */
    private int settled() throws InterruptedException {
        int last = -1;
        for (int i = 0; i < 20 && engines.requests.size() != last; i++) {
            last = engines.requests.size();
            Thread.sleep(500);
        }
        return last;
    }

    /**
     * How the speed was made (#993): the speech's own {@code speedMethod}, in the header of a whole reply and of either
     * stream, and on each SSE delta; none of it where the engines don't say, as a server's engines from before didn't.
     */
    @Test void theSpeedMethodIsInTheHeaderAndOnEachDelta() throws Exception {
        engines.speech = engines.speech.withSpeedMethod(org.fornax4j.api.SpeedMethod.STRETCH);
        var whole = post("{\"input\": \"Hi.\", \"speed\": 1.2}");
        assertEquals(200, whole.statusCode());
        assertEquals("stretch", whole.headers().firstValue("X-Fornax-Speed-Method").orElse(null));
        for (String format : List.of("sse", "audio")) {
            var r = post("{\"input\": \"" + THREE + "\", \"speed\": 1.2, \"stream_format\": \"" + format + "\"}");
            assertEquals("stretch", r.headers().firstValue("X-Fornax-Speed-Method").orElse(null), format);
            if (format.equals("sse")) {
                List<Object> deltas = events(r.body()).stream().filter(e -> "speech.audio.delta".equals(get(e, "type"))).toList();
                assertEquals(3, deltas.size());
                for (Object d : deltas) assertEquals("stretch", get(d, "speed_method"));
            }
        }
        engines.speech = new Speech(engines.speech.samples(), engines.speech.sampleRate());   // says none
        assertTrue(post("{\"input\": \"Hi.\"}").headers().firstValue("X-Fornax-Speed-Method").isEmpty());
        var none = post("{\"input\": \"Hi.\", \"stream_format\": \"sse\"}");
        assertTrue(none.headers().firstValue("X-Fornax-Speed-Method").isEmpty());
        for (Object e : events(none.body())) assertNull(get(e, "speed_method"));
    }

    // ---- fornax-api's client ----

    /** The client reads the method from a whole reply's header and from each streamed delta; null where none is said. */
    @Test void theClientReadsTheSpeedMethod() throws Exception {
        try (Fornax fornax = client()) {
            engines.speech = engines.speech.withSpeedMethod(org.fornax4j.api.SpeedMethod.NATIVE);
            assertEquals(org.fornax4j.api.SpeedMethod.NATIVE, fornax.speaker("kokoro").speak("Hi.", null, 1.2f).speedMethod());
            List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
            fornax.speaker("kokoro").speakAsync(THREE, null, 1.2f, 0, chunks::add).get(5, TimeUnit.SECONDS);
            assertEquals(3, chunks.size());
            for (SpeechChunk c : chunks) assertEquals(org.fornax4j.api.SpeedMethod.NATIVE, c.speedMethod());
            List<SpeechChunk> at16k = new CopyOnWriteArrayList<>();
            fornax.speaker("kokoro").speakAsync("Hi.", null, 1.2f, 16000, at16k::add).get(5, TimeUnit.SECONDS);
            assertEquals(org.fornax4j.api.SpeedMethod.NATIVE, at16k.getFirst().speedMethod(), "kept through the resampling");
            assertEquals(org.fornax4j.api.SpeedMethod.NATIVE, fornax.speaker("kokoro").speak("Hi.", null, 1.2f, 16000).speedMethod());
            engines.speech = new Speech(engines.speech.samples(), engines.speech.sampleRate());
            assertNull(fornax.speaker("kokoro").speak("Hi.", null, 0).speedMethod());
        }
    }

    private Fornax client() {
        return Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + server.port()), null).build());
    }

    @Test void theClientStreamsThroughTheServer() throws Exception {
        try (Fornax fornax = client()) {
            List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
            fornax.speaker("kokoro").speakAsync(THREE, "af_heart", 1.5f, 16000, chunks::add).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("Hello there.", "How are you?", "Fine!"), chunks.stream().map(SpeechChunk::text).toList());
            assertEquals(List.of("Part 1 of 3", "Part 2 of 3", "Part 3 of 3"), chunks.stream().map(c -> c.progress().message()).toList(),
                    "the server's pieces, as in-process");
            for (SpeechChunk c : chunks) {
                assertEquals(16000, c.sampleRate());
                assertArrayEquals(Resampling.speech(engines.speech, 16000).samples(), c.samples(), "the server's samples, exactly");
            }
            assertEquals("How are you?|af_heart|1.5", engines.requests.get(1));
        }
    }

    @Test void theClientsStreamFailsAsTheServersDoes() throws Exception {
        engines.speakFailure = new ModelFailedException(ModelFailedException.FAILED);
        engines.speakFailAfter = 1;
        try (Fornax fornax = client()) {
            List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
            var e = assertThrows(ExecutionException.class,
                    () -> fornax.speaker("kokoro").speakAsync(THREE, null, 0, 0, chunks::add).get(5, TimeUnit.SECONDS));
            assertEquals(ModelFailedException.FAILED, assertInstanceOf(ModelFailedException.class, e.getCause()).getMessage(),
                    "its error event, as the exception in-process");
            assertEquals(1, chunks.size(), "the chunk before it");
        }
    }

    /** Cancelling hangs up: the server stops at its next piece, and no chunk comes once cancel has returned. */
    @Test void cancellingTheClientsStreamStopsTheServer() throws Exception {
        engines.speakMillis = 100;
        String input = String.join(" ", java.util.stream.IntStream.range(0, 30).mapToObj(i -> "Line " + i + ".").toList());
        try (Fornax fornax = client()) {
            List<String> got = new CopyOnWriteArrayList<>();
            var self = new CompletableFuture<CompletableFuture<Void>>();
            var f = fornax.speaker("kokoro").speakAsync(input, null, 0, 0, c -> {
                got.add(c.text());
                if (got.size() == 2) self.join().cancel(true);
            });
            self.complete(f);
            assertThrows(CancellationException.class, () -> f.get(5, TimeUnit.SECONDS));
            int spoken = settled();
            assertEquals(List.of("Line 0.", "Line 1."), got);
            assertTrue(spoken < 10, spoken + " pieces spoken of 30");
        }
    }

    private static float[] concat(float[] a, float[] b) {
        float[] c = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }
}
