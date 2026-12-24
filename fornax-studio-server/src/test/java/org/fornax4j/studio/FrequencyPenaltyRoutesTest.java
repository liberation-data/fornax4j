package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.fornax4j.llama.LlamaModel;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Studio works out a chat's frequency penalty once, at the route that starts it, and sends it as an explicit number
 * (#835): an engine here and a Fornax4j Server are asked with the same value, so they answer alike by construction.
 * Each route that starts a chat, with the page sending no value, 0 or 0.5, with or without what constrains the reply:
 * the page's value wins, 0 included; with none, free text gets the model's own default (MedGemma's) and a constrained
 * chat (a schema, tools it may call) 0, as does a model without a default.
 */
class FrequencyPenaltyRoutesTest {
    @TempDir Path dir;
    private StubFornaxServer remote;
    private Studio here, there;
    /** The frequency penalty each stub chat in {@link #here} and {@link #there} was asked with, in order. */
    private final List<Double> herePenalties = java.util.Collections.synchronizedList(new ArrayList<>()),
            therePenalties = java.util.Collections.synchronizedList(new ArrayList<>());
    private StudioServer local, served;
    private final HttpClient client = HttpClient.newHttpClient();

    static final String QWEN = "chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf";
    static final String MEDGEMMA = "vision:medgemma-4b";
    static final String OCR = "vision:paddleocr-vl";

    @BeforeEach void start() throws Exception {
        remote = new StubFornaxServer();
        remote.served = Map.of("qwen3-0.6b", List.of("chat"), "medgemma-4b", List.of("chat", "vision"),
                "paddleocr-vl", List.of("chat", "vision"), "qwen3-vl-4b", List.of("chat", "vision"));
        here = studio("here", herePenalties);
        there = studio("there", therePenalties);
        local = new StudioServer(here, 0);
        local.start();
        served = new StudioServer(there, 0, null, Pulls.standard(there.catalog()), null, new Placement(remote.url(), null, true, true));
        served.start(() -> null);
    }

    /** A studio with every engine stubbed, and the chat and vision models the routes ask for on its disk. */
    private Studio studio(String name, List<Double> penalties) throws Exception {
        Path cache = dir.resolve(name).resolve("hub");
        ModelFiles.put(cache, "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        for (var w : List.of(LlamaModel.Weights.QWEN3_VL_4B, LlamaModel.Weights.PADDLEOCR_VL, LlamaModel.Weights.MEDGEMMA_4B)) {
            ModelFiles.put(cache, w.repo, w.modelFile, new byte[100]);
            ModelFiles.put(cache, w.repo, w.mmprojFile, new byte[100]);
        }
        return new Studio(new Catalog(cache), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve(name).resolve("outputs"),
                LlamaModel::kvCacheBytes, gguf -> java.util.Set.of(), Engines.stubUpsampler(), penalties::add);
    }

    @AfterEach void stop() {
        local.stop();
        served.stop();
        here.close();
        there.close();
        remote.close();
    }

    /** What starts a chat: the routes, and Inspect's two shapes (a vision model's look; an OCR model's read, then a fill). */
    enum Route { CHAT, TOOLS, INSPECT, INSPECT_OCR }

    /**
     * Each route with no value, 0 and 0.5, with and without a constraint where the route can have either: /api/chat
     * takes no schema, and /api/chat/tools always offers tools it may call.
     */
    static Stream<Arguments> cases() {
        List<Arguments> out = new ArrayList<>();
        for (String penalty : new String[] {null, "0", "0.5"}) {
            out.add(Arguments.of(Route.CHAT, penalty, false));
            out.add(Arguments.of(Route.TOOLS, penalty, true));
            for (boolean schema : new boolean[] {false, true}) {
                out.add(Arguments.of(Route.INSPECT, penalty, schema));
                out.add(Arguments.of(Route.INSPECT_OCR, penalty, schema));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}, frequencyPenalty {1}, constrained {2}")
    @MethodSource("cases")
    void theEngineHereAndTheServerAreAskedWithTheSameExplicitPenalty(Route route, String penalty, boolean constrained) throws Exception {
        Double asked = penalty == null ? null : Double.valueOf(penalty);
        // the page's, 0 included; else MedGemma's for free text; else 0
        double first = asked != null ? asked : route == Route.INSPECT && !constrained ? Catalog.MEDGEMMA_FREQUENCY_PENALTY : 0.0;
        // an OCR read with a schema is two chats: the read, free text, and the fill, constrained
        List<Double> expected = route == Route.INSPECT_OCR && constrained ? List.of(first, asked != null ? asked : 0.0) : List.of(first);
        String path = switch (route) {
            case CHAT -> "/api/chat";
            case TOOLS -> "/api/chat/tools";
            case INSPECT, INSPECT_OCR -> "/api/inspect";
        };
        String body = body(route, penalty, constrained);

        String hereSaid = call(local, path, body);
        assertTrue(hereSaid.contains("event: done"), hereSaid);
        assertEquals(expected, List.copyOf(herePenalties), "the engine here: " + hereSaid);

        String thereSaid = call(served, path, body);
        assertTrue(thereSaid.contains("event: done"), thereSaid);
        List<Double> sent = new ArrayList<>();
        for (var chat : remote.chats)
            sent.add(chat.get("frequency_penalty") instanceof Number n ? n.doubleValue() : null);
        assertEquals(expected, sent, "the server: " + remote.chats);
        assertTrue(therePenalties.isEmpty(), "nothing ran here with a server");
    }

    /** A chat by its catalogue name on a server (MedGemma's, as the server serves it) is free text: its default. */
    @Test void aChatWithACatalogueModelOnAServerIsAskedWithItsDefault() throws Exception {
        String said = call(served, "/api/chat", "{\"model\": \"chat:medgemma-4b\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertTrue(said.contains("event: done"), said);
        assertEquals(Catalog.MEDGEMMA_FREQUENCY_PENALTY, ((Number) remote.chats.getFirst().get("frequency_penalty")).doubleValue());
    }

    private static String body(Route route, String penalty, boolean constrained) throws Exception {
        String p = penalty == null ? "" : "\"frequencyPenalty\": " + penalty + ", ";
        return switch (route) {
            case CHAT, TOOLS -> "{\"model\": \"" + QWEN + "\", " + p + "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
            case INSPECT, INSPECT_OCR -> "{\"model\": \"" + (route == Route.INSPECT ? MEDGEMMA : OCR) + "\", "
                    + "\"prompt\": \"Read the invoice.\", " + p
                    + (constrained ? "\"schema\": {\"type\": \"object\", \"properties\": {\"total\": {\"type\": \"number\"}}}, " : "")
                    + "\"image\": \"" + png() + "\"}";
        };
    }

    private static String png() throws Exception {
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "png", png);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
    }

    private String call(StudioServer server, String path, String body) throws Exception {
        var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), path + ": " + r.body());
        return r.body();
    }
}
