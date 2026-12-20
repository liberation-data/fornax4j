package org.fornax4j.server.plugintest;

import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.plugin.UsageRecorder;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.server.FornaxServer;
import org.fornax4j.server.TestEngines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link TestEngines} as a plugin's own test uses it, outside the server's package and through public API alone: a
 * server whose {@code /v1} requests are decided on by the plugin's policy and recorded by its recorder, as on a server
 * with models, without native libraries or model files.
 */
class TestEnginesTest {
    static final String CHAT = "qwen3-0.6b", OTHER = "qwen3-4b";

    @TempDir Path dir;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<Action> asked = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Event> records = new LinkedBlockingQueue<>();
    /** What the policy answers: allowed unless a test says. */
    private volatile Function<Action, Decision> decide = a -> Decision.allow();
    private FornaxServer server;

    /** A plugin with rules and records, as a plugin under test supplies them. */
    final class Rules implements ServerPlugin {
        @Override public String name() { return "rules"; }

        @Override public void start(PluginContext context) {}

        @Override public void stop() {}

        @Override public Optional<AccessPolicy> accessPolicy() {
            return Optional.of((caller, action) -> {
                asked.add(action);
                return decide.apply(action);
            });
        }

        @Override public Optional<UsageRecorder> usageRecorder() { return Optional.of(records::add); }
    }

    @AfterEach void stop() { if (server != null) server.close(); }

    private FornaxServer withRules() throws Exception {
        server = TestEngines.builder(dir.resolve("hf"), CHAT, OTHER).port(0).plugin(new Rules(), null, Map.of())
                .decisionFrom("rules").recordFrom("rules").build().start();
        return server;
    }

    private HttpResponse<String> chat(String model) throws Exception {
        var r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"" + model + "\", \"messages\": "
                        + "[{\"role\": \"user\", \"content\": \"Hi\"}]}")).build();
        return http.send(r, HttpResponse.BodyHandlers.ofString());
    }

    /** The catalogue's SHA-256 of a model's main file, as a server that downloaded it knows it. */
    private static String sha256(String model) { return ModelCatalog.require(model).parts().getFirst().primary().sha256(); }

    /** A chat is decided on as its model's run, by the model's catalogue id and SHA-256, and answered. */
    @Test void aChatIsDecidedOnByItsModelsIdAndSha256() throws Exception {
        withRules();
        var r = chat(CHAT);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("Hi."), r.body());
        List<Action> runs = asked.stream().filter(a -> a.kind().equals("run")).toList();
        assertEquals(1, runs.size(), asked.toString());
        assertEquals("chat", runs.getFirst().use());
        assertEquals(CHAT, runs.getFirst().model());
        assertEquals(sha256(CHAT), runs.getFirst().sha256());
    }

    /** The chat is recorded completed, with the id its action was decided with. */
    @Test void aChatIsRecordedCompletedWithItsRequestsId() throws Exception {
        withRules();
        assertEquals(200, chat(CHAT).statusCode());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.COMPLETED, e.outcome());
        assertEquals(200, e.status());
        Action run = asked.stream().filter(a -> a.kind().equals("run")).findFirst().orElseThrow();
        assertEquals(run.request(), e.request());
        assertTrue(e.actions().contains(run), e.actions().toString());
    }

    /** A refusal is a 403 with its reason, recorded refused. */
    @Test void aRefusalIsA403RecordedRefused() throws Exception {
        withRules();
        decide = a -> a.model() != null && a.model().equals(CHAT) ? Decision.refuse("not this one") : Decision.allow();
        var r = chat(CHAT);
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("not this one"), r.body());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.REFUSED, e.outcome());
        assertEquals(403, e.status());
    }

    /** A policy that throws is a 503. */
    @Test void aPolicyThatFailsIsA503() throws Exception {
        withRules();
        decide = a -> { throw new IllegalStateException("the rules can't be read"); };
        var r = chat(CHAT);
        assertEquals(503, r.statusCode(), r.body());
        assertFalse(r.body().contains("can't be read"), r.body());
    }

    /** A second chat on the model, loaded now, is decided on again, with the same SHA-256, and answered. */
    @Test void aSecondChatIsDecidedOnAgain() throws Exception {
        withRules();
        assertEquals(200, chat(CHAT).statusCode());
        var r = chat(CHAT);
        assertEquals(200, r.statusCode(), r.body());
        List<Action> runs = asked.stream().filter(a -> a.kind().equals("run")).toList();
        assertEquals(2, runs.size(), asked.toString());
        assertEquals(sha256(CHAT), runs.get(1).sha256());
    }

    private Object health() throws Exception {
        var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/health")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return org.fornax4j.Json.parse(r.body());
    }

    /**
     * The engines' settings are their own: a builder's loading and budget change neither what they do nor what
     * /health says of them.
     */
    @Test void theBuildersLoadingAndBudgetDontApply() throws Exception {
        server = TestEngines.builder(dir.resolve("hf"), CHAT).port(0).loading(org.fornax4j.LocalRuntime.Loading.EXPLICIT)
                .budgetBytes(10L << 30).build().start();
        var h = (Map<?, ?>) health();
        assertEquals("on-request", h.get("load"), h.toString());
        assertEquals(1L << 30, ((Number) ((Map<?, ?>) h.get("budget")).get("bytes")).longValue(), h.toString());
        assertEquals(200, chat(CHAT).statusCode(), "loaded on request");
    }

    /** A stand-in would never be served beside the engines: refused, not left unused. */
    @Test void aStandInIsRefused() {
        var ears = new org.fornax4j.api.Model() {
            @Override public String id() { return "ears"; }

            @Override public java.util.Set<org.fornax4j.api.Capability> capabilities() {
                return java.util.Set.of(org.fornax4j.api.Capability.TRANSCRIPTION);
            }
        };
        var b = TestEngines.builder(dir.resolve("hf"), CHAT).port(0).standIn(ears);
        var e = assertThrows(IllegalArgumentException.class, b::build);
        assertTrue(e.getMessage().contains("stand-in"), e.getMessage());
    }

    /** An allowed-models file that names a model's SHA-256 runs that model, and no other. */
    @Test void anAllowedModelsFileNamingASha256RunsThatModel() throws Exception {
        Path allowed = Files.writeString(dir.resolve("allowed.txt"), sha256(CHAT) + "\n");
        Files.setPosixFilePermissions(allowed, PosixFilePermissions.fromString("rw-------"));
        server = TestEngines.builder(dir.resolve("hf"), CHAT, OTHER).port(0).allowedModels(allowed).build().start();
        assertEquals(200, chat(CHAT).statusCode());
        assertEquals(403, chat(OTHER).statusCode());
    }

    /** A name that isn't in the catalogue is refused at once, as the Javadoc says. */
    @Test void anUnknownModelIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> TestEngines.builder(dir.resolve("hf"), "no-such-model"));
    }

    /** The server lists each model named, by its catalogue id, and answers an embedding for one that embeds. */
    @Test void modelsAreListedByCatalogueIdAndEmbedAsWell() throws Exception {
        server = TestEngines.builder(dir.resolve("hf"), CHAT, OTHER, "qwen3-embedding-0.6b").port(0)
                .plugin(new Rules(), null, Map.of()).decisionFrom("rules").recordFrom("rules").build().start();
        var list = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, list.statusCode(), list.body());
        assertTrue(list.body().contains("\"" + CHAT + "\""), list.body());
        assertTrue(list.body().contains("\"" + OTHER + "\""), list.body());
        assertTrue(list.body().contains("qwen3-embedding-0.6b"), list.body());
        var embed = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/embeddings"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"qwen3-embedding-0.6b\", \"input\": \"Hi\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, embed.statusCode(), embed.body());
        assertTrue(asked.stream().anyMatch(a -> "run".equals(a.kind()) && "embedding".equals(a.use())), asked.toString());
    }
}
