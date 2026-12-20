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
}
