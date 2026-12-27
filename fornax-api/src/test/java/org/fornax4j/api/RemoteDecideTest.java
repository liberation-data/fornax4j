package org.fornax4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.internal.Decisions;
import org.fornax4j.api.internal.Json;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** {@link Decider} on a stand-in Fornax4j Server: its {@code POST /v1/decide}, a server without it, and a bad reply. */
class RemoteDecideTest {

    HttpServer http;
    URI url;
    RemoteServer server;
    /** Each /v1/decide body, parsed. */
    final List<Map<String, Object>> bodies = new CopyOnWriteArrayList<>();
    /** The reply's status and body, or null to answer as Fornax4j Server does. */
    final AtomicReference<String[]> reply = new AtomicReference<>();

    @BeforeEach
    void start() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        http.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        http.createContext("/", this::handle);
        http.start();
        url = URI.create("http://127.0.0.1:" + http.getAddress().getPort());
        server = new RemoteServer(url, null);
    }

    @AfterEach
    void stop() {
        server.close();
        http.stop(0);
        ((ExecutorService) http.getExecutor()).shutdownNow();
    }

    /**
     * As Fornax4j Server answers: each input's labels at logprobs -0.5, -2, -4, ... in order, its prompt tokens its
     * index plus 10, and the best label the first.
     */
    private void handle(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equals("GET")) {   // a model as a server from before deciding lists it
            send(ex, 200, "{\"id\":\"qwen3-4b\",\"kind\":\"chat\",\"capabilities\":[\"chat\",\"tools\"]}");
            return;
        }
        Map<String, Object> body = Json.map(Json.parse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        bodies.add(body);
        String[] fixed = reply.get();
        if (fixed != null) { send(ex, Integer.parseInt(fixed[0]), fixed[1]); return; }
        List<Object> labels = Json.list(body.get("labels"));
        List<Object> data = new ArrayList<>();
        for (int i = 0; i < Json.list(body.get("inputs")).size(); i++) {
            List<Object> scores = new ArrayList<>();
            for (int l = 0; l < labels.size(); l++)
                scores.add(Json.obj("label", labels.get(l), "logprob", l == 0 ? -0.5 : -2.0 * l, "probability", 0.0));
            data.add(Json.obj("index", i, "label", labels.getFirst(), "labels", scores, "coverage", 0.0, "prompt_tokens", 10 + i));
        }
        send(ex, 200, Json.write(Json.obj("object", "list", "data", data, "usage", Json.obj("prompt_tokens", 1, "total_tokens", 2))));
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }

    private RemoteServer.RemoteModel model(Capability... traits) {
        return server.new RemoteModel("qwen3-4b", traits.length == 0 ? EnumSet.of(Capability.CHAT, Capability.DECIDE)
                : EnumSet.of(traits[0], traits));
    }

    private static final List<String> LABELS = List.of("bug", "feature", "question");

    @Test
    void eachRunOfOneQuestionIsOnePostAndTheDecisionsComeBackInOrder() {
        DecideRequest crash = DecideRequest.of("Classify the issue.", "The app crashes.", LABELS).withSystem("You triage.");
        DecideRequest dark = DecideRequest.of("Classify the issue.", "Add dark mode.", LABELS).withSystem("You triage.");
        DecideRequest urgent = DecideRequest.of("Is it urgent?", "The app crashes.", List.of("yes", "no"));
        List<Decision> ds = model().decide(List.of(crash, dark, urgent));
        assertEquals(2, bodies.size(), "one POST for each run");
        assertEquals(Map.of("model", "qwen3-4b", "instruction", "Classify the issue.", "labels", LABELS, "system", "You triage.",
                "inputs", List.of("The app crashes.", "Add dark mode.")), bodies.get(0));
        assertEquals(Map.of("model", "qwen3-4b", "instruction", "Is it urgent?", "labels", List.of("yes", "no"),
                "inputs", List.of("The app crashes.")), bodies.get(1), "no system when there is none");
        assertEquals(List.of(10, 11, 10), ds.stream().map(Decision::promptTokens).toList());
        assertEquals(List.of("bug", "bug", "yes"), ds.stream().map(d -> d.best().label()).toList());
        // the probabilities worked out here from the logprobs, as in-process: not the server's (0 above)
        assertEquals(Decisions.decision(LABELS, new double[] {-0.5, -2, -4}, 10), ds.getFirst());
        assertEquals(1, ds.getFirst().labels().stream().mapToDouble(LabelScore::probability).sum(), 1e-12);

        assertEquals(ds.get(2), model().decide(urgent), "one request alone, as in a list");
    }

    @Test
    void anInputsImagesGoAsDataUrisBesideItsText() {
        Image image = Image.of(FornaxTest.png(4, 2));
        DecideRequest r = DecideRequest.of("What is shown?", "Look.", List.of("cat", "dog")).withImage(image);
        model(Capability.CHAT, Capability.VISION, Capability.DECIDE).decide(List.of(r, DecideRequest.of(r.instruction(), "Plain.", r.labels())));
        assertEquals(List.of(Map.of("text", "Look.", "images", List.of(Decisions.dataUrl(image))), "Plain."),
                bodies.getFirst().get("inputs"));
    }

    @Test
    void whatIsRefusedInProcessIsRefusedBeforeAnythingIsSent() {
        DecideRequest ok = DecideRequest.of("i", "x", LABELS);
        assertEquals(Capability.DECIDE, assertThrows(UnsupportedCapabilityException.class,
                () -> model(Capability.CHAT).decide(ok)).asked());
        assertEquals(Capability.VISION, assertThrows(UnsupportedCapabilityException.class,
                () -> model().decide(ok.withImage(Image.of(FornaxTest.png(2, 2))))).asked());
        assertThrows(IllegalArgumentException.class, () -> model().decide(DecideRequest.of("i", "x", List.of("one"))));
        assertThrows(IllegalArgumentException.class, () -> model().decide(List.of()));
        assertEquals(List.of(), bodies);
    }

    /**
     * A server from before the route answers it as any path it doesn't know, a 404 that isn't model_not_found: the
     * feature it lacks, not a bad argument. A model it hasn't is still {@link UnknownModelException}.
     */
    @Test
    void aServerWithoutTheRouteIsUnsupportedByServer() {
        DecideRequest ok = DecideRequest.of("i", "x", LABELS);
        for (String body : List.of("{\"error\":{\"message\":\"no such endpoint: POST /v1/decide\",\"type\":\"invalid_request_error\","
                + "\"param\":null,\"code\":\"not_found\"}}", "<html>Not Found</html>")) {
            reply.set(new String[] {"404", body});
            var e = assertThrows(UnsupportedByServerException.class, () -> model().decide(ok), body);
            assertEquals(RemoteServer.DECIDE, e.feature());
            assertEquals(url + "/v1", e.server());
        }
        reply.set(new String[] {"404", "{\"error\":{\"message\":\"no model qwen3-4b here\",\"code\":\"model_not_found\"}}"});
        assertThrows(UnknownModelException.class, () -> model().decide(ok));
        reply.set(new String[] {"400", "{\"error\":{\"message\":\"qwen3-4b can't decide here\",\"param\":\"model\"}}"});
        assertThrows(ModelRefusedException.class, () -> model().decide(ok));
    }

    /**
     * A server from before deciding lists no {@code decide} for its models, so its model hasn't the trait: refused as
     * any missing trait is, before anything is sent, not as a server without the route.
     */
    @Test
    void aModelOfAServerFromBeforeDecidingHasNoDecideTrait() {
        Model old = server.open("qwen3-4b");
        assertFalse(old.capabilities().contains(Capability.DECIDE));
        assertEquals(Capability.DECIDE, assertThrows(UnsupportedCapabilityException.class, () -> old.as(Decider.class)).asked());
        assertEquals(Capability.DECIDE, assertThrows(UnsupportedCapabilityException.class,
                () -> ((Decider) old).decide(DecideRequest.of("i", "x", LABELS))).asked());
        assertEquals(List.of(), bodies, "nothing sent");
    }

    @Test
    void aReplyOfTheWrongShapeIsUnexpectedReply() {
        DecideRequest ok = DecideRequest.of("i", "x", List.of("a", "b"));
        String a = "{\"label\":\"a\",\"logprob\":-1}", b = "{\"label\":\"b\",\"logprob\":-2}";
        for (String body : List.of("{}", "[]", "{\"data\":5}", "{\"data\":[]}", "{\"data\":[5]}",
                "{\"data\":[{\"index\":0}]}",
                "{\"data\":[{\"index\":0,\"labels\":[" + a + "]}]}",                       // a label missing
                "{\"data\":[{\"index\":0,\"labels\":[" + b + "," + a + "]}]}",             // not in the labels' order
                "{\"data\":[{\"index\":0,\"labels\":[" + a + ",{\"label\":\"b\"}]}]}",     // no logprob
                "{\"data\":[{\"index\":0,\"labels\":[" + a + ",{\"label\":\"b\",\"logprob\":3}]}]}",   // no probability's
                "{\"data\":[{\"index\":1,\"labels\":[" + a + "," + b + "]}]}",             // out of range
                "{\"data\":[{\"index\":0,\"labels\":[" + a + "," + b + "]},{\"index\":0,\"labels\":[" + a + "," + b + "]}]}")) {
            reply.set(new String[] {"200", body});
            var e = assertThrows(UnexpectedReplyException.class, () -> model().decide(ok), body);
            assertEquals(url + "/v1 answered with something that isn't a decision for each input", e.getMessage(), body);
        }
    }
}
