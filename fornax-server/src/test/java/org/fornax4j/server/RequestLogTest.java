package org.fornax4j.server;

import org.fornax4j.api.Priority;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.internal.CallTally;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Each request's line in the server's log: its class, and its engine calls' parks at the GPU's gate and starved steps,
 * added up, with stand-in engines that report what a turn of the gate would have (#1086).
 */
class RequestLogTest {
    private final StubEngines engines = new StubEngines();
    private final List<String> logged = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private FornaxServer server;

    @BeforeEach void start() throws Exception {
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).build().start();
    }

    @AfterEach void stop() { server.close(); }

    /** A batch call's turn: its parks and the time in them, and its starved steps. */
    static GpuGate.Job parked(long parks, Duration parked, long starved) {
        return new GpuGate.Job("IMAGE:flux2-klein", 20, parks, parked, Duration.ofSeconds(1), 0, starved, parks, parked);
    }

    HttpResponse<String> send(String method, String path, String body, String priority) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json");
        if (priority != null) b.header("X-Fornax-Priority", priority);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * The request's line, once logged (the reply can reach the client first): what follows its time, the request's
     * own line its method, path and status, then the seconds.
     */
    String lineAfterTime(String method, String path, int status) throws InterruptedException {
        var line = Pattern.compile(Pattern.quote(method + " " + path + " " + status) + " \\d+\\.\\d\\ds(.*)");
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            for (String l : logged) {
                var m = line.matcher(l);
                if (m.matches()) return m.group(1);
            }
            Thread.sleep(5);
        }
        throw new AssertionError("no line for " + method + " " + path + " " + status + ": " + logged);
    }

    static final String CHAT = "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
    static final String IMAGE = "{\"model\": \"flux2-klein\", \"prompt\": \"a kiln\", \"size\": \"64x64\"}";

    /** A call that never parked: its class alone, no parked or starved part, a zero left out. */
    @Test void aCallThatNeverParkedLogsItsClassAlone() throws Exception {
        assertEquals(200, send("POST", "/v1/chat/completions", CHAT, null).statusCode());
        assertEquals(" interactive", lineAfterTime("POST", "/v1/chat/completions", 200));
        engines.gpuJobs.add(parked(0, Duration.ZERO, 0));   // a turn that never parked: as none
        assertEquals(200, send("POST", "/v1/images/generations", IMAGE, null).statusCode());
        assertEquals(" batch", lineAfterTime("POST", "/v1/images/generations", 200));
    }

    /** The class is the route's own by default, lowered by the header, never raised; with no engine call, as asked. */
    @Test void theClassIsTheRoutesOwnLoweredByTheHeader() throws Exception {
        assertEquals(200, send("POST", "/v1/images/generations", IMAGE, null).statusCode());
        assertEquals(" batch", lineAfterTime("POST", "/v1/images/generations", 200), "defaulted: an image is batch");
        assertEquals(200, send("POST", "/v1/embeddings", "{\"input\": \"a\"}", "background").statusCode());
        assertEquals(" background", lineAfterTime("POST", "/v1/embeddings", 200), "lowered by the header");
        logged.clear();
        assertEquals(200, send("POST", "/v1/chat/completions", CHAT, "live").statusCode());
        assertEquals(" interactive", lineAfterTime("POST", "/v1/chat/completions", 200), "not raised");

        // no engine call: the class asked for, or nothing
        assertEquals(200, send("GET", "/v1/models", null, "batch").statusCode());
        assertEquals(" batch", lineAfterTime("GET", "/v1/models", 200));
        logged.clear();
        assertEquals(200, send("GET", "/v1/models", null, null).statusCode());
        assertEquals("", lineAfterTime("GET", "/v1/models", 200));
    }

    /** A call parked many times: the time in all, over how many parks, as the issue's example has it. */
    @Test void aCallParkedSeveralTimesLogsTheTotalAndTheCount() throws Exception {
        engines.gpuJobs.add(parked(12, Duration.ofMillis(318_040), 0));
        assertEquals(200, send("POST", "/v1/images/generations", IMAGE, null).statusCode());
        assertEquals(" batch parked 318.0s/12", lineAfterTime("POST", "/v1/images/generations", 200));
    }

    /** A call that ran starved steps says how many. */
    @Test void aStarvedCallLogsItsStarvedSteps() throws Exception {
        engines.gpuJobs.add(parked(12, Duration.ofMillis(318_000), 4));
        assertEquals(200, send("POST", "/v1/images/generations", IMAGE, null).statusCode());
        assertEquals(" batch parked 318.0s/12 starved 4", lineAfterTime("POST", "/v1/images/generations", 200));
    }

    /** A streamed chat's line comes when its stream ends, with its calls' totals: the stream's last turn's too. */
    @Test void aStreamedReplyLogsItsTotalsWhenItEnds() throws Exception {
        engines.pieceDelayMillis = 50;
        engines.gpuJobs.add(parked(3, Duration.ofMillis(1500), 1));
        var r = send("POST", "/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}",
                "background");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("[DONE]"), r.body());
        assertEquals(" background parked 1.5s/3 starved 1", lineAfterTime("POST", "/v1/chat/completions", 200));
        assertTrue(chatLine().matches("chat qwen3-4b background finished .* total \\d+\\.\\d\\ds parked 1\\.5s/3 starved 1"),
                "the chat line ends with them too: " + chatLine());
    }

    /**
     * A request whose engine calls fan out (tool rounds, a chat and then speech) adds them all up, at the lowest class
     * they ran at; a call that took no turn adds its class alone.
     */
    @Test void aRequestsCallsAddUp() {
        var tally = new CallTally();
        assertEquals("", FornaxServer.gpuWords(tally, null), "nothing ran, nothing asked");
        assertEquals(" background", FornaxServer.gpuWords(tally, Priority.BACKGROUND), "nothing ran: as asked");
        tally.add(Priority.INTERACTIVE, null);
        tally.add(Priority.BATCH, parked(2, Duration.ofMillis(1200), 0));
        tally.add(Priority.BATCH, parked(3, Duration.ofMillis(800), 2));
        assertEquals(" batch parked 2.0s/5 starved 2", FornaxServer.gpuWords(tally, Priority.LIVE),
                "the classes its calls ran at, not the one asked for");
        assertEquals(3, tally.calls());
    }

    // ---- the chat line: one per chat request, as it ends ----

    /** The chat line, once logged: the first that starts with {@code chat }. */
    String chatLine() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            for (String l : logged) if (l.startsWith("chat ")) return l;
            Thread.sleep(5);
        }
        throw new AssertionError("no chat line: " + logged);
    }

    static final String TIME = "\\d+\\.\\d\\ds";
    static final String ARRIVED = "arrived \\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d(\\.\\d+)?Z";

    /**
     * A finished chat's line has every part, in order, and never its content, its caller or its key; the request's
     * own line keeps its key. Its read is the engine's, as are the reply's timings, carried on as the engine gave them;
     * its time to first token its end less the engine's generation (#1086).
     */
    @Test void aFinishedChatLogsWhereItsTimeWent() throws Exception {
        server.close();
        server = FornaxServer.builder().port(0).engines(engines).apiKey("the-key").log(logged::add).build().start();
        engines.cachedTokens = 5;
        engines.pieceDelayMillis = 20;
        engines.queuedFor = Duration.ofMillis(1500);
        var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer the-key")
                .POST(HttpRequest.BodyPublishers.ofString("{\"messages\": [{\"role\": \"user\", \"content\": \"a secret\"}]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        String line = chatLine();
        assertTrue(line.matches("chat qwen3-4b interactive finished " + ARRIVED + " queued 1\\.50s prompt 7 kept 5 read "
                + "4\\.21s first " + TIME + " generated 3 total " + TIME), line);
        for (String never : List.of("secret", "Hel", "key", "default", "the-key")) assertFalse(line.contains(never), line);
        assertTrue(lineAfterTime("POST", "/v1/chat/completions", 200).endsWith(" interactive key=default"));

        // the pieces took 60 ms, the engine says its generation took 1.5: its first token came about 58 ms in, or later
        var first = java.util.regex.Pattern.compile(" first (\\d+\\.\\d\\d)s").matcher(line);
        assertTrue(first.find() && Double.parseDouble(first.group(1)) >= 0.05, line);
        assertEquals(org.fornax4j.Json.parse(engines.timings), get(org.fornax4j.Json.parse(r.body()), "timings"),
                "the engine's, as it gave them");
    }

    static Object get(Object doc, Object... path) { return org.fornax4j.Json.get(doc, path); }

    /** The data: lines of a stream, parsed, before [DONE]. */
    static List<Object> events(String body) {
        List<Object> out = new java.util.ArrayList<>();
        for (String l : body.split("\n"))
            if (l.startsWith("data: ") && !l.equals("data: [DONE]")) out.add(org.fornax4j.Json.parse(l.substring(6)));
        return out;
    }

    /**
     * A streamed chat's timings go on its last chunk, the usage's if it asks for one, as llama-server's do; its line
     * comes once the stream has ended, with the class it ran at and its load.
     */
    @Test void aStreamedChatsTimingsGoOnItsLastChunk() throws Exception {
        engines.coldLoad = Duration.ofMillis(100);
        var r = send("POST", "/v1/chat/completions", "{\"stream\": true, \"stream_options\": {\"include_usage\": true}, "
                + "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}", "background");
        var events = events(r.body());
        assertNotNull(get(events.getLast(), "usage"));
        assertEquals(3L, get(events.getLast(), "timings", "predicted_n"), "on the usage chunk");
        for (Object e : events.subList(0, events.size() - 1)) assertNull(get(e, "timings"), e.toString());
        String line = chatLine();
        assertTrue(line.matches("chat qwen3-4b background finished " + ARRIVED + " queued 0\\.00s load 0\\.10s prompt 7 "
                + "read 4\\.21s first " + TIME + " generated 3 total " + TIME), line);

        logged.clear();
        var plain = send("POST", "/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", "
                + "\"content\": \"Hi\"}]}", null);
        var last = events(plain.body()).getLast();
        assertEquals("stop", get(last, "choices", 0, "finish_reason"));
        assertEquals(3L, get(last, "timings", "predicted_n"), "on the finish reason's chunk, with no usage asked for");
    }

    /** An engine that times nothing (jitllm): no timings in the reply, and no read or first in the line, not guessed. */
    @Test void anEngineWithNoTimingsHasNone() throws Exception {
        engines.timings = null;
        var r = send("POST", "/v1/chat/completions", CHAT, null);
        assertEquals(200, r.statusCode());
        assertNull(get(org.fornax4j.Json.parse(r.body()), "timings"));
        assertTrue(chatLine().matches("chat qwen3-4b interactive finished " + ARRIVED + " queued 0\\.00s prompt 7 generated 3 "
                + "total " + TIME), chatLine());
        logged.clear();
        var s = send("POST", "/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", "
                + "\"content\": \"Hi\"}]}", null);
        for (Object e : events(s.body())) assertNull(get(e, "timings"), e.toString());
    }

    /** A refusal and a failure, a streamed one's mid-stream too, though its status went out as 200. */
    @Test void refusedAndFailedChatsSaySo() throws Exception {
        assertEquals(400, send("POST", "/v1/chat/completions", "{\"messages\": 5}", null).statusCode());
        assertTrue(chatLine().matches("chat - interactive refused 400 " + ARRIVED + " total " + TIME), chatLine());

        logged.clear();
        assertEquals(404, send("POST", "/v1/chat/completions", "{\"model\": \"missing\", \"messages\": "
                + "[{\"role\": \"user\", \"content\": \"Hi\"}]}", null).statusCode());
        assertTrue(chatLine().startsWith("chat missing interactive refused 404 "), chatLine());

        logged.clear();
        engines.failure = new IllegalStateException("the engine failed");
        engines.failAfter = 1;
        assertEquals(500, send("POST", "/v1/chat/completions", CHAT, null).statusCode());
        assertTrue(chatLine().matches("chat qwen3-4b interactive failed 500 " + ARRIVED + " queued 0\\.00s total " + TIME),
                chatLine());

        logged.clear();
        var r = send("POST", "/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", "
                + "\"content\": \"Hi\"}]}", null);
        assertEquals(200, r.statusCode());
        assertTrue(chatLine().startsWith("chat qwen3-4b interactive failed 500 "), chatLine());
    }

    /** A model's name from the request goes in the line without its spaces or control characters, and cut short. */
    @Test void theModelsNameIsKeptToOneWord() {
        assertEquals("-", ChatLog.name(null));
        assertEquals("a_b_c", ChatLog.name("a b\nc"));
        assertEquals("a_b_c", ChatLog.name("a\u00a0b\u202fc"), "no-break spaces too");
        assertEquals(200, ChatLog.name("x".repeat(500)).length());
    }

    /** A client gone: where its call was then, queued, reading its prompt, or generating. */
    @Test void aClientGoneSaysWhereItsCallWas() throws Exception {
        Sse.keepAliveMillis = 50;
        try {
            engines.coldLoad = Duration.ofMillis(600);   // gone as its model loads: its work never starts
            hangUp("{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}",
                    in -> assertTrue(in.read(new byte[200]) > 0, "the load's comment"));
            assertTrue(chatLine().matches("chat qwen3-4b interactive gone while queued " + ARRIVED + " total " + TIME),
                    chatLine());

            logged.clear();
            engines.readSlices = 60;   // gone as it reads its prompt
            engines.sliceMillis = 100;
            hangUp(CHAT, in -> {
                try { assertTrue(engines.readStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            });
            assertTrue(chatLine().startsWith("chat qwen3-4b interactive gone while reading "), chatLine());
            engines.readSlices = 0;

            logged.clear();
            engines.pieces = java.util.Collections.nCopies(400, "word ");   // gone as it generates
            engines.pieceDelayMillis = 10;
            hangUp("{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Go on\"}]}", in -> {
                var text = new StringBuilder();
                byte[] b = new byte[512];
                for (int n; !text.toString().contains("word") && (n = in.read(b)) > 0; )
                    text.append(new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8));
            });
            assertTrue(chatLine().matches("chat qwen3-4b interactive gone while generating " + ARRIVED
                    + " queued 0\\.00s total " + TIME), chatLine());
        } finally {
            Sse.keepAliveMillis = 3_000;
        }
    }

    /** What a test does with the reply's bytes before it hangs up. */
    interface Reading { void read(java.io.InputStream in) throws Exception; }

    /** Sends a chat on a socket of its own, reads what {@code until} reads, and hangs up. */
    void hangUp(String json, Reading until) throws Exception {
        try (var s = new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), server.port())) {
            byte[] body = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var out = s.getOutputStream();
            out.write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                    + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
            until.read(s.getInputStream());
        }
    }

    /** Where a call was when its client went: from its request's tally. */
    @Test void whereACallWasComesFromItsTally() {
        var gone = new java.util.concurrent.CancellationException("the client has gone");
        var t = new CallTally();
        assertEquals("gone while queued", ChatLog.ending(gone, t, false));
        t.started(Duration.ofSeconds(2), Duration.ZERO);
        assertEquals("gone while reading", ChatLog.ending(gone, t, false));
        t.firstOutput();
        assertEquals("gone while generating", ChatLog.ending(gone, t, false));
        assertEquals("gone while sending", ChatLog.ending(gone, t, true), "a stream's last chunks, its reply made");
        assertEquals("gone while sending", ChatLog.ending(new java.io.IOException("broken pipe"), t, true));
        assertEquals("finished", ChatLog.ending(null, t, true));
        assertEquals("refused 409", ChatLog.ending(new ApiError(409, "invalid_request_error", "no room", null, null), t, false));
        assertEquals("failed 500", ChatLog.ending(new IllegalStateException("x"), t, false));
        assertEquals(Duration.ofSeconds(2), t.queued());
    }
}
