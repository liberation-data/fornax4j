package org.liberationdata.fornax.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.internal.Decisions;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.liberationdata.fornax.Json.get;

/** {@code POST /v1/decide} with stand-in engines: what goes to the engine, what comes back, and what is refused first. */
class DecideRouteTest {
    private final StubEngines engines = new StubEngines();
    private FornaxServer server;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        server = FornaxServer.builder().port(0).engines(engines).log(s -> {}).maxBodyBytes(1 << 20).build().start();
    }

    @AfterEach void stop() { server.close(); }

    private HttpResponse<String> post(String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/decide"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static Object json(HttpResponse<String> r) { return org.liberationdata.fornax.Json.parse(r.body()); }

    private static String png(int width, int height) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static final String LABELS = "[\"bug\", \"feature\", \"question\"]";

    /**
     * Every input of a request is one engine call against one system message, kept between them; each input's best
     * label, every label's logprob and probability in the labels' order, the probabilities worked out as in-process.
     */
    @Test void eachInputsDecisionFromOneEngineCall() throws Exception {
        var r = post("{\"model\": \"qwen3-4b\", \"instruction\": \"Classify the issue.\", \"system\": \"You triage.\", "
                + "\"labels\": " + LABELS + ", \"inputs\": [\"The app crashes.\", {\"text\": \"Add dark mode.\"}]}");
        assertEquals(200, r.statusCode(), r.body());
        Object j = json(r);
        assertEquals(List.of("object", "data", "usage"), List.copyOf(((Map<?, ?>) j).keySet()));
        assertEquals("list", get(j, "object"));
        assertEquals(List.of("index", "label", "labels", "coverage", "prompt_tokens"), List.copyOf(((Map<?, ?>) get(j, "data", 0)).keySet()));
        assertEquals(1, engines.decided.size(), "one engine call");
        Object sent = org.liberationdata.fornax.Json.parse(engines.decided.getFirst());
        String system = "You triage.\n\nClassify the issue.\n\nAnswer with exactly one of: bug, feature, question.";
        assertEquals(1L, get(sent, "shared_messages"));
        assertEquals(List.of("bug", "feature", "question"), get(sent, "labels"));
        assertEquals(List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", "The app crashes.")),
                get(sent, "requests", 0, "messages"));
        assertEquals(Map.of("role", "user", "content", "Add dark mode."), get(sent, "requests", 1, "messages", 1));

        var expected = Decisions.decision(List.of("bug", "feature", "question"), new double[] {-0.1, -3.1, -6.1}, 0);
        for (int i = 0; i < 2; i++) {
            assertEquals((long) i, get(j, "data", i, "index"));
            assertEquals("bug", get(j, "data", i, "label"));
            for (int l = 0; l < 3; l++) {
                assertEquals(expected.labels().get(l).label(), get(j, "data", i, "labels", l, "label"));
                assertEquals(expected.labels().get(l).logprob(), ((Number) get(j, "data", i, "labels", l, "logprob")).doubleValue(), 1e-12);
                assertEquals(expected.labels().get(l).probability(),
                        ((Number) get(j, "data", i, "labels", l, "probability")).doubleValue(), 1e-12);
            }
            assertEquals(expected.coverage(), ((Number) get(j, "data", i, "coverage")).doubleValue(), 1e-12);
        }
        long first = (Long) get(j, "data", 0, "prompt_tokens"), second = (Long) get(j, "data", 1, "prompt_tokens");
        assertEquals(Map.of("prompt_tokens", first + second, "total_tokens", first + second + 6), get(j, "usage"),
                "the engine's prompts and labels");
    }

    /** One input as a string, its images beside it; a request that names no model gets the default chat model. */
    @Test void oneInputWithItsImages() throws Exception {
        String image = png(4, 2);
        var r = post("{\"model\": \"vision\", \"instruction\": \"What is shown?\", \"labels\": [\"cat\", \"dog\"], "
                + "\"input\": \"Look.\", \"images\": [\"" + image + "\"]}");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(1, ((List<?>) get(json(r), "data")).size());
        Object sent = org.liberationdata.fornax.Json.parse(engines.decided.getLast());
        assertEquals(Decisions.user("Look.", List.of(image)), get(sent, "requests", 0, "messages", 1));
        assertEquals(List.of("vision"), engines.models);
        var images = post("{\"model\": \"vision\", \"instruction\": \"i\", \"labels\": [\"a\", \"b\"], "
                + "\"inputs\": [{\"text\": \"x\", \"images\": [\"" + image + "\"]}, \"y\"]}");
        assertEquals(200, images.statusCode(), images.body());
        assertEquals(200, post("{\"instruction\": \"i\", \"labels\": [\"a\", \"b\"], \"input\": \"x\"}").statusCode());
        assertEquals("qwen3-4b", engines.models.getLast(), "the default chat model");
    }

    /** Each malformed field is a 400 naming it, before any engine runs, as fornax-api refuses it. */
    @Test void eachBadFieldIsRefusedByName() throws Exception {
        String ok = "\"instruction\": \"i\", \"labels\": [\"a\", \"b\"]";
        String image = png(2, 2);
        for (String[] c : new String[][] {
                {"{\"model\": 3, " + ok + ", \"input\": \"x\"}", "model"},
                {"{\"labels\": [\"a\", \"b\"], \"input\": \"x\"}", "instruction"},
                {"{\"instruction\": \" \", \"labels\": [\"a\", \"b\"], \"input\": \"x\"}", "instruction"},
                {"{\"instruction\": [\"i\"], \"labels\": [\"a\", \"b\"], \"input\": \"x\"}", "instruction"},
                {"{\"instruction\": \"" + "a".repeat(32769) + "\", \"labels\": [\"a\", \"b\"], \"input\": \"x\"}", "instruction"},
                {"{" + ok + "}", "input"},
                {"{" + ok + ", \"input\": \"x\", \"inputs\": [\"y\"]}", "inputs"},
                {"{" + ok + ", \"input\": \"\"}", "input"},
                {"{" + ok + ", \"input\": 5}", "input"},
                {"{" + ok + ", \"input\": \"a\\u0000b\"}", "input"},
                {"{" + ok + ", \"inputs\": []}", "inputs"},
                {"{" + ok + ", \"inputs\": \"x\"}", "inputs"},
                {"{" + ok + ", \"inputs\": [5]}", "inputs"},
                {"{" + ok + ", \"inputs\": [\"\"]}", "inputs"},
                {"{" + ok + ", \"inputs\": [{\"images\": []}]}", "inputs"},
                {"{" + ok + ", \"inputs\": [\"x\"], \"images\": [\"" + image + "\"]}", "images"},
                {"{" + ok + ", \"input\": \"x\", \"images\": \"" + image + "\"}", "images"},
                {"{" + ok + ", \"input\": \"x\", \"images\": [\"https://example.com/a.png\"]}", "images"},
                {"{" + ok + ", \"input\": \"x\", \"images\": [\"data:image/png;base64,aGVsbG8=\"]}", "images"},
                {"{" + ok + ", \"inputs\": [{\"text\": \"x\", \"images\": [5]}]}", "inputs"},
                {"{\"instruction\": \"i\", \"input\": \"x\"}", "labels"},
                {"{\"instruction\": \"i\", \"labels\": [\"a\"], \"input\": \"x\"}", "labels"},
                {"{\"instruction\": \"i\", \"labels\": [\"a\", \"a\"], \"input\": \"x\"}", "labels"},
                {"{\"instruction\": \"i\", \"labels\": [\"a\", 5], \"input\": \"x\"}", "labels"},
                {"{\"instruction\": \"i\", \"labels\": \"a, b\", \"input\": \"x\"}", "labels"},
                {"{" + ok + ", \"input\": \"x\", \"system\": 5}", "system"},
                {"{" + ok + ", \"input\": \"x\", \"system\": \"\"}", "system"},
                // images to a model that takes none: the model's refusal, before it loads
                {"{\"model\": \"qwen3-4b\", " + ok + ", \"input\": \"x\", \"images\": [\"" + image + "\"]}", "inputs"},
                // a model that can't decide as it is loaded (several slots)
                {"{\"model\": \"slots\", " + ok + ", \"input\": \"x\"}", "model"}}) {
            var r = post(c[0]);
            assertEquals(400, r.statusCode(), c[0]);
            assertEquals(c[1], get(json(r), "error", "param"), c[0].substring(0, Math.min(200, c[0].length())) + ": " + r.body());
        }
        assertEquals(List.of(), engines.decided, "no engine was asked");
        assertEquals(404, post("{\"model\": \"missing\", " + ok + ", \"input\": \"x\"}").statusCode());
    }

    /** At most MAX_DECIDE_INPUTS inputs, a 400 on inputs past it; a method other than POST is a 405 saying POST. */
    @Test void inputsHaveALimitAndTheRouteTakesOnlyPost() throws Exception {
        String ok = "\"instruction\": \"i\", \"labels\": [\"a\", \"b\"], \"inputs\": ";
        var tooMany = post("{" + ok + "[" + String.join(",", Collections.nCopies(FornaxServer.MAX_DECIDE_INPUTS + 1, "\"x\"")) + "]}");
        assertEquals(400, tooMany.statusCode(), tooMany.body());
        assertEquals("inputs", get(json(tooMany), "error", "param"));
        var most = post("{" + ok + "[" + String.join(",", Collections.nCopies(FornaxServer.MAX_DECIDE_INPUTS, "\"x\"")) + "]}");
        assertEquals(200, most.statusCode(), most.body());
        assertEquals(FornaxServer.MAX_DECIDE_INPUTS, ((List<?>) get(json(most), "data")).size());
        var get = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/decide")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(405, get.statusCode());
        assertEquals("POST", get.headers().firstValue("Allow").orElseThrow());
    }
}
