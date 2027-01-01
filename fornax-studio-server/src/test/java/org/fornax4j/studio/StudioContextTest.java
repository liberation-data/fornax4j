package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.fornax4j.ContextFullException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.hub.GgufHeaderTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.ToLongBiFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A model's context size on this computer (fornax-studio#103): what the listing says of it, a load with a size, the
 * refusals a server makes alike, and an estimate. The chat model is a stub, so nothing real loads, but its GGUF's header
 * is real, for its window, and the KV cache is sized by a stand-in for the engine's.
 */
class StudioContextTest {
    static final String QWEN = "chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf";
    static final int WINDOW = 40960;

    @TempDir Path dir;
    private final HttpClient client = HttpClient.newHttpClient();
    /** The sizes the KV cache was asked for, as the engine would be: GGUF and tokens. */
    private final List<String> kvAsked = new CopyOnWriteArrayList<>();
    private Studio studio;
    private StudioServer server;

    @BeforeEach void start() throws Exception {
        Path cache = dir.resolve("hub");
        Path gguf = cache.resolve("models--Qwen--Qwen3-0.6B-GGUF").resolve("snapshots")
                .resolve(CatalogTest.pinned("Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf", "abc")).resolve("Qwen3-0.6B-Q8_0.gguf");
        Files.createDirectories(gguf.getParent());
        Files.write(gguf, GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.context_length", (long) WINDOW, "tokenizer.ggml.model", "gpt2"));
        start(EnumSet.allOf(Catalog.Kind.class), 1L << 30);
    }

    private void start(Set<Catalog.Kind> stubs, long budget) throws Exception {
        start(stubs, budget, (gguf, tokens) -> {
            kvAsked.add(tokens + "");
            return 1024L * tokens;   // 1 KB a token
        });
    }

    private void start(Set<Catalog.Kind> stubs, long budget, ToLongBiFunction<String, Integer> kvCache) throws Exception {
        stop();
        studio = new Studio(new Catalog(dir.resolve("hub")), budget, null, stubs, dir.resolve("outputs"), kvCache);
        server = new StudioServer(studio, 0);
        server.start();
    }

    @AfterEach void stop() {
        if (server != null) server.stop();
        if (studio != null) studio.close();
        server = null;
        studio = null;
    }

    private HttpResponse<String> post(String path, Object body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> listed(String id) throws Exception {
        var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return Json.list(Json.object(r.body()), "models").stream().map(m -> (Map<String, Object>) m)
                .filter(m -> id.equals(m.get("id"))).findFirst().orElseThrow();
    }

    private static int n(Object number) { return ((Number) number).intValue(); }

    @Test void listsTheDefaultAndTheWindowItsHeaderSays() throws Exception {
        var m = listed(QWEN);
        assertEquals(true, m.get("takesContext"));
        assertEquals(8192, n(m.get("contextLength")), "the catalogue's default, under its window");
        assertEquals(WINDOW, n(m.get("maxContextLength")));
    }

    @Test void loadsWithTheSizeChosenAndListsItLoadedWithIt() throws Exception {
        var r = post("/api/models/load", Json.obj("id", QWEN, "contextLength", 32768));
        assertEquals(200, r.statusCode(), r.body());
        var m = listed(QWEN);
        assertEquals(true, m.get("loaded"));
        assertEquals(32768, n(m.get("contextLength")));
        assertEquals("gpu", m.get("runsOn"), "where it runs while loaded, for the CPU badge (#1436)");
        // a load without a size keeps the size it has
        assertEquals(200, post("/api/models/load", Json.obj("id", QWEN)).statusCode());
        assertEquals(32768, n(listed(QWEN).get("contextLength")));
        // unloaded, it is listed with what a load without a size gives it again
        assertEquals(200, post("/api/models/unload", Json.obj("id", QWEN)).statusCode());
        assertEquals(8192, n(listed(QWEN).get("contextLength")));
        assertNull(listed(QWEN).get("runsOn"), "not loaded: runs nowhere");
    }

    @Test void anotherSizeThanItHasIsAConflictWithTheSizeItHas() throws Exception {
        assertEquals(200, post("/api/models/load", Json.obj("id", QWEN, "contextLength", 16384)).statusCode());
        var r = post("/api/models/load", Json.obj("id", QWEN, "contextLength", 32768));
        assertEquals(409, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals(Placement.REFUSED_CONTEXT_MISMATCH, body.get("code"));
        assertEquals(16384, n(body.get("contextLength")));
        assertEquals(16384, n(listed(QWEN).get("contextLength")), "it keeps it");
    }

    @Test void aSizePastTheWindowIsRefusedWithTheWindow() throws Exception {
        var r = post("/api/models/load", Json.obj("id", QWEN, "contextLength", 65536));
        assertEquals(400, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals(Placement.REFUSED_CONTEXT_TOO_LARGE, body.get("code"));
        assertEquals(WINDOW, n(body.get("maxContextLength")));
        assertEquals(false, listed(QWEN).get("loaded"), "nothing loaded");
    }

    @SuppressWarnings("unchecked")
    @Test void estimatesTheWeightsAndTheKvCacheAgainstThePool() throws Exception {
        // not a stub, so it holds memory; nothing is loaded to weigh it
        start(EnumSet.complementOf(EnumSet.of(Catalog.Kind.chat)), 64L << 20);
        long weights = ((Number) listed(QWEN).get("sizeBytes")).longValue();
        var r = post("/api/models/estimate", Json.obj("id", QWEN, "contextLengths", List.of(8192, 40000, 65536)));
        assertEquals(200, r.statusCode(), r.body());
        var out = (List<Map<String, Object>>) Json.object(r.body()).get("estimates");
        assertEquals(List.of(8192, 40000, 65536), out.stream().map(e -> n(e.get("contextLength"))).toList());
        // the KV cache at each size rounded up to 256, as llama.cpp loads it
        assertEquals(weights + 1024L * 8192, ((Number) out.get(0).get("memoryBytes")).longValue());
        assertEquals(weights + 1024L * 40192, ((Number) out.get(1).get("memoryBytes")).longValue());
        assertEquals(true, out.get(0).get("fits"));
        assertEquals(64L << 20, ((Number) out.get(0).get("budgetBytes")).longValue());
        assertEquals(64L << 20, ((Number) out.get(0).get("availableBytes")).longValue(), "nothing else is loaded");
        assertEquals(false, out.get(2).get("fits"));
        assertEquals(Placement.REFUSED_CONTEXT_TOO_LARGE, out.get(2).get("reason"));
        assertFalse(listed(QWEN).get("loaded") == Boolean.TRUE, "nothing loaded");
    }

    /**
     * A transcription's own memory (#670) is held against the budget while it runs, as a server holds it (#460), so an
     * estimate meanwhile finds it taken, and finds it back once given back. Whether one past the budget is let in hangs
     * on the machine's free memory (the pool's floor), as a load's does, which ModelPoolTest covers with its own machine.
     */
    @SuppressWarnings("try")
    @Test void aRequestsOwnMemoryIsTakenFromTheBudgetWhileItRuns() throws Exception {
        start(EnumSet.complementOf(EnumSet.of(Catalog.Kind.chat)), 64L << 20);
        assertEquals(64L << 20, available());
        try (var held = studio.hold("whisper transcribing 60 s of audio", 10L << 20)) {
            assertEquals(54L << 20, available(), "the budget left while it runs");
        }
        assertEquals(64L << 20, available(), "given back");
        try (var none = studio.hold("nothing", 0)) {   // a model whose memory isn't counted holds nothing
            assertEquals(64L << 20, available());
        }
    }

    /** The budget an estimate finds free now. */
    @SuppressWarnings("unchecked")
    private long available() throws Exception {
        var r = post("/api/models/estimate", Json.obj("id", QWEN, "contextLengths", List.of(8192)));
        assertEquals(200, r.statusCode(), r.body());
        return ((Number) ((List<Map<String, Object>>) Json.object(r.body()).get("estimates")).get(0).get("availableBytes")).longValue();
    }

    @SuppressWarnings("unchecked")
    @Test void aSizeThatWontFitIsSaidSo() throws Exception {
        // a GB a token: past the budget and past any machine's memory, so going over the budget can't let it in either
        start(EnumSet.complementOf(EnumSet.of(Catalog.Kind.chat)), 16L << 20, (gguf, tokens) -> (1L << 30) * tokens);
        var r = post("/api/models/estimate", Json.obj("id", QWEN, "contextLengths", List.of(32768)));
        var e = ((List<Map<String, Object>>) Json.object(r.body()).get("estimates")).getFirst();
        assertEquals(false, e.get("fits"));
        assertEquals(Placement.REFUSED_NO_ROOM, e.get("reason"));
    }

    @SuppressWarnings("unchecked")
    @Test void aStubHoldsNothingAtAnySize() throws Exception {
        // the chat model is a stub, as start() makes it: it loads nothing, so no KV cache is weighed for it
        var r = post("/api/models/estimate", Json.obj("id", QWEN, "contextLengths", List.of(32768)));
        assertEquals(200, r.statusCode(), r.body());
        var e = ((List<Map<String, Object>>) Json.object(r.body()).get("estimates")).getFirst();
        assertEquals(0L, ((Number) e.get("memoryBytes")).longValue());
        assertEquals(true, e.get("fits"));
        assertTrue(kvAsked.isEmpty(), "no KV cache weighed for a stub");
    }

    @Test void aChatIsLentTheModelWithTheSizeItHasAndLoadsOneWithTheDefault() throws Exception {
        var m = studio.catalog().find(QWEN).orElseThrow();
        assertEquals(200, post("/api/models/load", Json.obj("id", QWEN, "contextLength", 32768)).statusCode());
        // a chat asks for no size: it is lent the model as it is, not refused, and the model keeps its size
        try (var lease = studio.lease(m, AutoCloseable.class)) { assertNotNull(lease.model()); }
        assertEquals(32768, n(listed(QWEN).get("contextLength")));
        // a chat that loads it loads it with the default, which a load asking for another then finds
        assertEquals(200, post("/api/models/unload", Json.obj("id", QWEN)).statusCode());
        try (var lease = studio.lease(m, AutoCloseable.class)) { assertNotNull(lease.model()); }
        var r = post("/api/models/load", Json.obj("id", QWEN, "contextLength", 32768));
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(8192, n(Json.object(r.body()).get("contextLength")));
        assertEquals(200, post("/api/models/load", Json.obj("id", QWEN, "contextLength", 8192)).statusCode(), "the size it has");
    }

    @Test void aLoadThatFailsLeavesNoSizeBehind() throws Exception {
        // not a stub: its GGUF is only a header, so the engine can't load it
        start(EnumSet.complementOf(EnumSet.of(Catalog.Kind.chat)), 1L << 30);
        var r = post("/api/models/load", Json.obj("id", QWEN, "contextLength", 16384));
        assertNotEquals(200, r.statusCode(), r.body());
        var m = listed(QWEN);
        assertEquals(false, m.get("loaded"));
        assertEquals(8192, n(m.get("contextLength")), "listed with the default again");
        r = post("/api/models/load", Json.obj("id", QWEN, "contextLength", 32768));
        assertNotEquals(Placement.REFUSED_CONTEXT_MISMATCH, Json.object(r.body()).get("code"), r.body());
    }

    @Test void aSizeForAModelThatTakesNoneIsRefused() throws Exception {
        // an image model, its files here
        String image = "image:z-image-turbo";
        for (String[] part : List.of(new String[]{"Comfy-Org/z_image_turbo", "split_files/diffusion_models/z_image_turbo_bf16.safetensors"},
                new String[]{"Comfy-Org/z_image_turbo", "split_files/vae/ae.safetensors"},
                new String[]{"Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors"})) {
            Path p = dir.resolve("hub").resolve("models--" + part[0].replace("/", "--")).resolve("snapshots")
                    .resolve(CatalogTest.pinned(part[0], part[1], "abc")).resolve(part[1]);
            Files.createDirectories(p.getParent());
            Files.write(p, new byte[16]);
        }
        var m = listed(image);
        assertEquals(true, m.get("available"), "its files are here");
        assertEquals(false, m.get("takesContext"));
        assertNull(m.get("contextLength"));
        assertNull(m.get("maxContextLength"));
        for (var r : List.of(post("/api/models/load", Json.obj("id", image, "contextLength", 8192)),
                post("/api/models/estimate", Json.obj("id", image, "contextLengths", List.of(8192))))) {
            assertEquals(400, r.statusCode(), r.body());
            assertEquals(Placement.REFUSED_CONTEXT_UNSUPPORTED, Json.object(r.body()).get("code"));
        }
        assertEquals(false, listed(image).get("loaded"), "nothing loaded");
        // nor does this computer pin, with a size or without
        assertEquals(400, post("/api/models/pin", Json.obj("id", QWEN, "contextLength", 8192)).statusCode());
    }

    @SuppressWarnings("unchecked")
    @Test void aKvCacheThatCantBeToldIsSaidSoAndTheWeightsWeighed() throws Exception {
        start(EnumSet.complementOf(EnumSet.of(Catalog.Kind.chat)), 64L << 20, (gguf, tokens) -> {
            throw new IllegalStateException("no header");
        });
        var r = post("/api/models/estimate", Json.obj("id", QWEN, "contextLengths", List.of(8192)));
        assertEquals(200, r.statusCode(), r.body());
        var e = ((List<Map<String, Object>>) Json.object(r.body()).get("estimates")).getFirst();
        assertEquals(-1L, ((Number) e.get("memoryBytes")).longValue());
        assertEquals(true, e.get("fits"), "its weights fit");
    }

    /** An in-process request longer than the context, as the engine throws it (fornax-core's), wrapped or not, has the code. */
    @Test void aContextFullFailureHasItsCodeWrappedOrNot() {
        var full = new ContextFullException("prompt (9000 tokens) exceeds context 8192");
        assertEquals(StudioServer.CONTEXT_FULL, StudioServer.failed(full).get("code"));
        assertEquals("prompt (9000 tokens) exceeds context 8192", StudioServer.failed(full).get("message"));
        assertEquals(StudioServer.CONTEXT_FULL, StudioServer.failed(new IllegalStateException("chat failed", full)).get("code"));
        assertNull(StudioServer.failed(new IllegalArgumentException("no messages")).get("code"));
    }
}
