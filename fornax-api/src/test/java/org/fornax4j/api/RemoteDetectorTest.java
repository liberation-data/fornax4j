package org.fornax4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.internal.Json;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Detection on a Fornax4j Server, against a stand-in one: the request as {@code POST /v1/detections} takes it, the reply
 * as the detections it stands for, a reply of another shape as the server's fault, and its refusals as the exceptions
 * they stand for. The route itself is #751's.
 */
class RemoteDetectorTest {
    HttpServer server;
    RemoteServer remote;
    RemoteServer.RemoteModel model;
    final List<String> requests = new CopyOnWriteArrayList<>();
    volatile String posted;
    /** The reply: its status and body. */
    volatile String[] reply = {"200", "{\"model\":\"grounding-dino-tiny\",\"width\":64,\"height\":48,\"detections\":["
            + "{\"label\":\"cup\",\"score\":0.81,\"box\":[1.5,2,30,40.25]},"
            + "{\"label\":\"swimming pool\",\"score\":0.42,\"box\":[0,0,64,48]}],"
            + "\"timings\":{\"model_wait_ms\":0,\"load_ms\":0,\"total_ms\":12}}"};

    static final byte[] PNG = FornaxTest.png(64, 48);

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        server.createContext("/", this::handle);
        server.start();
        remote = new RemoteServer(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), Secret.of("k1"));
        model = remote.new RemoteModel("grounding-dino-tiny", EnumSet.of(Capability.DETECTION));
    }

    @AfterEach void stop() {
        remote.close();
        server.stop(0);
        ((ExecutorService) server.getExecutor()).shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        posted = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
        byte[] b = reply[1].getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(Integer.parseInt(reply[0]), b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }

    /**
     * The image goes as base64 in a JSON body, with the labels in their order; what the request leaves to the model is
     * left out, for the server's model to choose, as in-process.
     */
    @Test void postsTheImageAndLabelsAsJson() {
        model.detect(PNG, List.of("cup", "swimming pool"));
        assertEquals(List.of("POST /v1/detections"), requests);
        assertEquals(Map.of("model", "grounding-dino-tiny", "image", Base64.getEncoder().encodeToString(PNG),
                "labels", List.of("cup", "swimming pool")), Json.parse(posted));
        model.detect(DetectRequest.of(PNG, List.of("cup", "swimming pool")).withThreshold(0.25f).withMaxDetections(5).withNmsIou(0.75f));
        Map<String, Object> body = Json.map(Json.parse(posted));
        assertEquals(0.25, body.get("threshold"));
        assertEquals(5L, body.get("max_detections"));
        assertEquals(0.75, body.get("nms_iou"));
    }

    /** The reply's size and detections, in its order (best first), each box's corners as the server gave them. */
    @Test void aReplyIsTheDetectionsItGives() {
        Detections d = model.detect(PNG, List.of("cup", "swimming pool"));
        assertEquals(64, d.width());
        assertEquals(48, d.height());
        assertEquals(List.of(new Detections.Detection("cup", 0.81f, 1.5f, 2, 30, 40.25f),
                new Detections.Detection("swimming pool", 0.42f, 0, 0, 64, 48)), d.detections());
        assertEquals(28.5f, d.detections().getFirst().width());
        assertEquals(38.25f, d.detections().getFirst().height());
        reply = new String[] {"200", "{\"width\":64,\"height\":48,\"detections\":[]}"};
        assertEquals(new Detections(64, 48, List.of()), model.detect(PNG, List.of("cup")), "nothing found, and no timings");
    }

    /**
     * A request with no labels, for a model that names what it finds itself (Florence-2), sends an empty array and
     * takes the model's own labels, and a score that is null, or left out, as none: in the order the server gave them.
     * A score that is null beside labels asked for is taken too, as a server's model may give none.
     */
    @Test void aRequestWithNoLabelsTakesTheModelsOwnAndNoScore() {
        reply = new String[] {"200", "{\"width\":64,\"height\":48,\"detections\":[{\"label\":\"car\",\"score\":null,"
                + "\"box\":[1,2,30,40]},{\"label\":\"person\",\"box\":[0,0,64,48]}]}"};
        Detections d = model.detect(PNG);
        assertEquals(List.of(), Json.map(Json.parse(posted)).get("labels"));
        assertEquals(List.of(new Detections.Detection("car", null, 1, 2, 30, 40), new Detections.Detection("person", null, 0, 0, 64, 48)),
                d.detections());
        reply = new String[] {"200", "{\"width\":64,\"height\":48,\"detections\":[{\"label\":\"cup\",\"score\":null,\"box\":[0,0,1,1]}]}"};
        assertEquals(null, model.detect(PNG, List.of("cup")).detections().getFirst().score());
    }

    /**
     * A reply that isn't the detections asked for is the server's fault, in this client's words: not an object, no
     * size or one that isn't a whole number of pixels, detections that aren't a list, a detection without a label asked
     * for, a score that is neither a number nor null, or a box of four numbers with its corners the right way round.
     */
    @Test void aReplyOfAnotherShapeIsUnexpectedReplyException() {
        String size = "\"width\":64,\"height\":48,";
        for (String body : List.of("[]", "{}", "{\"height\":48,\"detections\":[]}", "{\"width\":\"64\",\"height\":48,\"detections\":[]}",
                "{\"width\":64.5,\"height\":48,\"detections\":[]}", "{\"width\":0,\"height\":48,\"detections\":[]}",
                "{" + size + "\"detections\":5}", "{" + size + "\"detections\":{}}", "{" + size + "\"detections\":[5]}",
                "{" + size + "\"detections\":[{\"score\":1,\"box\":[0,0,1,1]}]}",
                "{" + size + "\"detections\":[{\"label\":\"dog\",\"score\":1,\"box\":[0,0,1,1]}]}",
                "{" + size + "\"detections\":[{\"label\":\"cup\",\"score\":\"1\",\"box\":[0,0,1,1]}]}",
                "{" + size + "\"detections\":[{\"label\":\"cup\",\"score\":1}]}",
                "{" + size + "\"detections\":[{\"label\":\"cup\",\"score\":1,\"box\":[0,0,1]}]}",
                "{" + size + "\"detections\":[{\"label\":\"cup\",\"score\":1,\"box\":[0,0,1,\"1\"]}]}",
                "{" + size + "\"detections\":[{\"label\":\"cup\",\"score\":1,\"box\":[5,0,1,1]}]}",
                "{" + size + "\"detections\":[{\"label\":\"cup\",\"score\":1,\"box\":[0,0,1,1e400]}]}")) {
            reply = new String[] {"200", body};
            var e = assertThrows(UnexpectedReplyException.class, () -> model.detect(PNG, List.of("cup")), body);
            assertEquals("http://127.0.0.1:" + server.getAddress().getPort() + "/v1 answered with something that isn't detections", e.getMessage(), body);
        }
    }

    /**
     * The server's refusals are the exceptions they stand for, as for every other kind: a model not loaded where models
     * load only when told to, one that doesn't fit, a model that failed, and a bad request (an image it can't read).
     */
    @Test void aRefusalIsTheExceptionItStandsFor() {
        reply = new String[] {"409", "{\"error\":{\"message\":\"grounding-dino-tiny isn't loaded\",\"code\":\"model_not_loaded\"}}"};
        assertEquals("grounding-dino-tiny isn't loaded",
                assertThrows(NotLoadedException.class, () -> model.detect(PNG, List.of("cup"))).getMessage());
        reply = new String[] {"409", "{\"error\":{\"message\":\"no room\",\"code\":\"insufficient_memory\"}}"};
        assertThrows(NoRoomException.class, () -> model.detect(PNG, List.of("cup")));
        reply = new String[] {"503", "{\"error\":{\"message\":\"" + ModelFailedException.FAILED + "\",\"code\":\"model_failed\"}}"};
        assertThrows(ModelFailedException.class, () -> model.detect(PNG, List.of("cup")));
        reply = new String[] {"400", "{\"error\":{\"message\":\"image can't be read\",\"type\":\"invalid_request_error\",\"param\":\"image\"}}"};
        var invalid = assertThrows(ServerInvalidRequestException.class, () -> model.detect(PNG, List.of("cup")));
        assertEquals("image can't be read", invalid.getMessage());
        assertEquals("image can't be read", invalid.serverMessage(), "the server's words, by themselves");
        assertEquals(400, invalid.status());
        assertNull(invalid.code());
        assertEquals(remote.base().toString(), invalid.server());
        reply = new String[] {"404", "{\"error\":{\"message\":\"no such route\",\"code\":\"not_found\"}}"};
        invalid = assertThrows(ServerInvalidRequestException.class, () -> model.detect(PNG, List.of("cup")));
        assertEquals(404, invalid.status());
        assertEquals("not_found", invalid.code());
        reply = new String[] {"400", "<html>a proxy's page</html>"};
        invalid = assertThrows(ServerInvalidRequestException.class, () -> model.detect(PNG, List.of("cup")));
        assertEquals("HTTP 400", invalid.getMessage());
        assertNull(invalid.serverMessage(), "it gave no words: the fallback is fornax-api's, not the server's");
    }

    /** What the request checks refuse is refused before anything is sent, as in-process; so is a model without the trait. */
    @Test void aRequestRefusedHereIsNeverSent() {
        assertEquals("labels can't have a blank label: it names nothing to find",
                assertThrows(IllegalArgumentException.class, () -> model.detect(PNG, List.of(" "))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> model.detect(new byte[] {1, 2, 3}, List.of("cup")));
        assertThrows(IllegalArgumentException.class, () -> model.detect(DetectRequest.of(PNG, List.of("cup")).withThreshold(0)));
        var chat = remote.new RemoteModel("qwen3-4b", EnumSet.of(Capability.CHAT));
        assertEquals(Capability.DETECTION, assertThrows(UnsupportedCapabilityException.class,
                () -> chat.detect(PNG, List.of("cup"))).asked());
        assertEquals(List.of(), requests);
    }
}
