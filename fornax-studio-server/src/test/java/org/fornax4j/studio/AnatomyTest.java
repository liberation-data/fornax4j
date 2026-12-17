package org.fornax4j.studio;

import org.fornax4j.MemoryCheck;
import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.RepoIndex;
import org.fornax4j.hub.FineTuneRef;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;
import org.fornax4j.sd.FineTuneMemory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.fornax4j.hub.WeightFiles.gguf;
import static org.fornax4j.hub.WeightFiles.safetensors;
import static org.fornax4j.hub.WeightFiles.shape;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code GET /api/models/anatomy}, {@code POST /api/models/finetune/plan} (#899) and {@code GET /api/models/finetune/browse}
 * (#931) over HTTP: LTX-2.5 on disk as small
 * files with real headers, a fine-tune of it on a fake Hub on localhost, a chat GGUF in the cache. No network, no GPU,
 * no real weights; the engines are stubs.
 */
class AnatomyTest {
    static final String LTX = "Lightricks/LTX-2.5", TUNE = "acme/Tune", BAD = "acme/Bad", CHAT = "acme/Chat-GGUF";

    @TempDir Path dir;
    FakeHub fake;
    Studio studio;
    StudioServer server;
    Path cache;
    final HttpClient client = HttpClient.newHttpClient();

    static final byte[] DIFFUSION = safetensors(
            "model.diffusion_model.blocks.0.w.weight", "BF16", shape(8, 4),
            "model.diffusion_model.blocks.0.w.bias", "BF16", shape(8));
    static final byte[] ENCODER = safetensors(
            "model.embed_tokens.weight", "I8", shape(32, 16),
            "model.layers.0.mlp.weight", "I8", shape(16, 16),
            "model.layers.1.mlp.weight", "I8", shape(16, 16));
    static final byte[] VIDEO_VAE = safetensors("decoder.conv.weight", "BF16", shape(4, 4, 3, 3, 3), "decoder.conv.bias", "BF16", shape(4));
    static final byte[] AUDIO_VAE = safetensors("audio.conv.weight", "BF16", shape(2, 2, 3));
    static final byte[] UPSCALER = safetensors("up.weight", "BF16", shape(4, 4));

    @BeforeEach void start() throws Exception {
        cache = dir.resolve("hub");
        ModelSet ltx = ModelCatalog.require("ltx-2.5-distilled");
        Map<String, byte[]> headers = Map.of("diffusion_model", DIFFUSION, "llm", ENCODER, "vae", VIDEO_VAE,
                "audio_vae", AUDIO_VAE, "upscaler", UPSCALER);
        for (var p : ltx.parts()) ModelFiles.put(cache, LTX, p.primary().file(), headers.get(p.role()));
        ModelFiles.put(cache, CHAT, "chat-Q4_K_M.gguf", GgufHeaderTest.gguf(List.of("token_embd.weight", "output.weight"),
                "general.architecture", "qwen3", "general.name", "Acme Chat", "qwen3.block_count", 28L,
                "qwen3.embedding_length", 1024L, "qwen3.context_length", 40960L, "general.file_type", 15L,
                "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b", "c"}));

        fake = new FakeHub();
        byte[] tuned = gguf(Map.of("general.architecture", "ltxv", "general.file_type", 7), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        fake.add(TUNE, "split/diffusion_models/tune-Q4_K_M.gguf", java.util.Arrays.copyOf(tuned, tuned.length + 2), true);
        fake.add(TUNE, "split/diffusion_models/tune-Q8_0.gguf", tuned, true);
        fake.add(TUNE, "split/text_encoders/tune-encoder-fp8.safetensors", safetensors(
                "model.embed_tokens.weight", "F8_E4M3", shape(32, 16),
                "model.layers.0.mlp.weight", "F8_E4M3", shape(16, 16),
                "model.layers.1.mlp.weight", "F8_E4M3", shape(16, 16)), true);
        fake.add(TUNE, "split/vae/tune-video-vae.safetensors", VIDEO_VAE, true);
        fake.add(BAD, "split/diffusion_models/bad-Q8_0.gguf", gguf(Map.of(), "blocks.0.w.weight", shape(8, 5), "blocks.0.w.bias", shape(8)), true);

        URI endpoint = fake.endpoint();
        Path home = dir.resolve("home");
        Pulls pulls = new Pulls(ModelCatalog.all(), token -> FornaxHub.builder().cacheRoot(cache).home(home)
                .modelFolders(ModelFolders.none()).endpoint(endpoint).token(token).offline(false).reserveBytes(0)
                .retryDelay(Duration.ofMillis(10)).catalogue(ModelCatalog.all()).build(), endpoint);
        studio = new Studio(new Catalog(cache), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        server = new StudioServer(studio, 0, null, pulls, null, Placement.here());
        server.start();
    }

    @AfterEach void stop() {
        server.stop();
        studio.close();
        fake.close();
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> anatomy(String id) throws Exception {
        return call("GET", "/api/models/anatomy?id=" + URLEncoder.encode(id, StandardCharsets.UTF_8), null);
    }

    private Map<String, Object> ok(String id) throws Exception {
        var r = anatomy(id);
        assertEquals(200, r.statusCode(), r.body());
        return Json.object(r.body());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> part(Map<String, Object> doc, String id) {
        return ((List<Map<String, Object>>) doc.get("parts")).stream().filter(p -> p.get("id").equals(id)).findFirst().orElseThrow();
    }

    @Test void anLtxSetsPartsPipelineAndHeaders() throws Exception {
        var doc = ok("ltx-2.5-distilled");
        assertEquals("ltx-2.5-distilled", doc.get("id"));
        assertEquals("LTX-2.5 22B (recommended)", doc.get("name"));
        assertEquals("video", doc.get("kind"));
        assertEquals("set", doc.get("form"));
        assertEquals("stable-diffusion.cpp", doc.get("engine"));
        assertNull(doc.get("base"));
        assertFalse(doc.containsKey("refusal"));
        assertEquals(List.of(Map.of("id", "prompt", "label", "Prompt")), doc.get("inputs"));
        assertEquals(List.of(Map.of("id", "frames", "label", "Frames"), Map.of("id", "soundtrack", "label", "Soundtrack")), doc.get("outputs"));
        assertTrue(((List<?>) doc.get("edges")).contains(Json.obj("from", "prompt", "to", "llm", "label", "text")));
        assertEquals(List.of("diffusion_model", "llm", "vae", "audio_vae", "upscaler"),
                ((List<?>) doc.get("parts")).stream().map(p -> ((Map<?, ?>) p).get("id")).toList());
        var llm = part(doc, "llm");
        assertEquals("text-encoder", llm.get("role"));
        assertEquals("Text encoder", llm.get("label"));
        assertEquals("Turns your prompt into what the diffusion model reads", llm.get("about"));
        assertEquals("text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors", llm.get("file"));
        assertEquals(LTX, llm.get("repo"));
        assertEquals(ModelCatalog.require("ltx-2.5-distilled").part("llm").orElseThrow().primary().revision(), llm.get("revision"));
        assertNull(llm.get("from"));
        assertEquals("yes", llm.get("onDisk"));
        assertEquals("int8", llm.get("precision"));
        assertEquals((long) ENCODER.length, ((Number) llm.get("sizeBytes")).longValue());
        assertNull(llm.get("memoryBytes"));
        assertEquals(Map.of("parameters", 1024L, "layers", 2L, "width", 16L), llm.get("facts"));
        assertEquals("video-vae", part(doc, "vae").get("role"));
        assertEquals("audio-vae", part(doc, "audio_vae").get("role"));
        assertEquals("upscaler", part(doc, "upscaler").get("role"));
        assertEquals("diffusion", part(doc, "diffusion_model").get("role"));
        assertEquals(Map.of("state", "unloaded"), withoutNulls(doc.get("loaded")));
    }

    /** Studio's own ids, which carry the kind, as it sends them to /api/models/about, name the same model. */
    @Test void studiosPrefixedIdsNameTheSameModel() throws Exception {
        var byStudio = ok("video:ltx-2.5-distilled");
        assertEquals("video:ltx-2.5-distilled", byStudio.get("id"));
        var plain = ok("ltx-2.5-distilled");
        assertEquals(plain.get("parts"), byStudio.get("parts"));
        assertEquals(plain.get("edges"), byStudio.get("edges"));
        // a chat model in the cache, by the id Studio lists it by
        var chat = ok("chat:" + CHAT + "/chat-Q4_K_M.gguf");
        assertEquals("single", chat.get("form"));
        assertEquals(part(ok(CHAT + ":Q4_K_M"), "gguf"), part(chat, "gguf"));
    }

    @Test void aLoadedModelSaysSoWithItsMemory() throws Exception {
        assertEquals(200, call("POST", "/api/models/load", "{\"id\": \"video:ltx-2.5-distilled\"}").statusCode());
        // the listing gives what the pool holds of it (a stub's is what the pool sized it at), as a server's gives its own
        @SuppressWarnings("unchecked") var models = (List<Map<String, Object>>) Json.object(call("GET", "/api/models", null).body()).get("models");
        var entry = models.stream().filter(m -> m.get("id").equals("video:ltx-2.5-distilled")).findFirst().orElseThrow();
        assertEquals(true, entry.get("loaded"));
        // what the pool holds of it (a stub holds none of the budget), and only it: the one model loaded holds all the pool does
        long resident = ((Number) entry.get("residentBytes")).longValue();
        assertEquals(((Number) Json.object(call("GET", "/api/models", null).body()).get("loadedBytes")).longValue(), resident);
        assertTrue(models.stream().filter(m -> !m.get("id").equals("video:ltx-2.5-distilled"))
                .allMatch(m -> ((Number) m.get("residentBytes")).longValue() == 0), "another model holds memory");
        for (String id : List.of("video:ltx-2.5-distilled", "ltx-2.5-distilled")) {
            @SuppressWarnings("unchecked") var loaded = (Map<String, Object>) ok(id).get("loaded");
            assertEquals("loaded", loaded.get("state"), id);
            assertEquals(((Number) entry.get("residentBytes")).longValue(), ((Number) loaded.get("memoryBytes")).longValue(), id);
            assertTrue(loaded.containsKey("device"));
        }
        @SuppressWarnings("unchecked") var other = (Map<String, Object>) ok("ltx-2.5-dev").get("loaded");
        assertEquals("unloaded", other.get("state"));
    }

    /** A model listed twice (chat and vision, as a server lists one that sees) holds its memory once. */
    @Test void aModelsMemoryIsWhatItsEntriesHoldCountedOnce() {
        FornaxHub hub = FornaxHub.builder().cacheRoot(cache).home(dir.resolve("home")).modelFolders(ModelFolders.none())
                .offline(true).catalogue(ModelCatalog.all()).build();
        var a = new Anatomy(() -> hub, () -> Json.obj("models", List.of(
                Json.obj("id", "vision:qwen3-vl-4b", "loaded", true, "loading", false, "residentBytes", 5_000L),
                Json.obj("id", "chat:qwen3-vl-4b", "loaded", true, "loading", false, "residentBytes", 5_000L),
                Json.obj("id", "chat:other", "loaded", true, "loading", false, "residentBytes", 9_999L))));
        assertEquals(Json.obj("state", "loaded", "memoryBytes", 5_000L, "device", null), a.of("qwen3-vl-4b").get("loaded"));
        var loading = new Anatomy(() -> hub, () -> Json.obj("models", List.of(
                Json.obj("id", "vision:qwen3-vl-4b", "loaded", false, "loading", true, "residentBytes", 1_000L))));
        assertEquals(Json.obj("state", "loading", "memoryBytes", 1_000L, "device", null), loading.of("vision:qwen3-vl-4b").get("loaded"));
    }

    /**
     * A set is never another's by its first file, which sets share (ACE-Step turbo and XL turbo, their text encoder); a
     * model of one file found by reference is the entry whose first file is its, as Studio lists a GGUF in the cache.
     */
    @Test void aSetIsNotLoadedByAnotherSetThatSharesItsFirstFile() {
        FornaxHub hub = FornaxHub.builder().cacheRoot(cache).home(dir.resolve("home")).modelFolders(ModelFolders.none())
                .offline(true).catalogue(ModelCatalog.all()).build();
        var turbo = ModelCatalog.require("ace-step-turbo").parts().get(0).primary();
        assertEquals(turbo, ModelCatalog.require("ace-step-xl-turbo").parts().get(0).primary());
        var a = new Anatomy(() -> hub, () -> Json.obj("models", List.of(
                Json.obj("id", "song:ace-step-turbo", "loaded", true, "loading", false, "residentBytes", 7_000L,
                        "parts", List.of(Json.obj("role", "text_encoder", "repo", turbo.repo(), "file", turbo.file()))),
                Json.obj("id", "chat:" + CHAT + "/chat-Q4_K_M.gguf", "loaded", true, "loading", false, "residentBytes", 3_000L,
                        "parts", List.of(Json.obj("role", "gguf", "repo", CHAT, "file", "chat-Q4_K_M.gguf"))))));
        assertEquals("unloaded", ((Map<?, ?>) a.of("ace-step-xl-turbo").get("loaded")).get("state"));
        assertEquals(7_000L, ((Map<?, ?>) a.of("ace-step-turbo").get("loaded")).get("memoryBytes"));
        assertEquals(3_000L, ((Map<?, ?>) a.of(CHAT + ":Q4_K_M").get("loaded")).get("memoryBytes"));
    }

    @Test void aPartNotOnDiskHasItsNamesPrecisionAlone() throws Exception {
        var dev = ok("ltx-2.5-dev");   // its transformer isn't here; the other parts are distilled's
        var d = part(dev, "diffusion_model");
        assertEquals("no", d.get("onDisk"));
        assertEquals("int8", d.get("precision"));
        assertNull(d.get("sizeBytes"));
        assertEquals(Map.of(), d.get("facts"));
        assertEquals("yes", part(dev, "vae").get("onDisk"));
    }

    @Test void aSingleGgufByReferenceHasItsHeadersFacts() throws Exception {
        var doc = ok(CHAT + ":Q4_K_M");
        assertEquals("single", doc.get("form"));
        assertEquals("chat", doc.get("kind"));
        assertEquals("llama.cpp", doc.get("engine"));
        assertEquals("Acme Chat", doc.get("name"));
        assertEquals(List.of(Map.of("id", "prompt", "label", "Prompt")), doc.get("inputs"));
        assertEquals(List.of(Map.of("id", "text", "label", "Reply")), doc.get("outputs"));
        var g = part(doc, "gguf");
        assertEquals("model", g.get("role"));
        assertEquals("chat-Q4_K_M.gguf", g.get("file"));
        assertEquals("Q4_K_M", g.get("precision"));
        assertEquals(Map.of("architecture", "qwen3", "parameters", 2L, "layers", 28L, "width", 1024L, "contextLength", 40960L,
                "vocabSize", 3L, "quantization", "Q4_K_M", "tokenizer", "gpt2"), g.get("facts"));
        assertEquals(List.of(Json.obj("from", "prompt", "to", "gguf", "label", null), Json.obj("from", "gguf", "to", "text", "label", null)),
                doc.get("edges"));
    }

    /** A video GGUF by reference is named by its header though its names are past llama.cpp's limit: stable-diffusion.cpp's (#930). */
    @Test void aVideoGgufByReferenceWithLongNamesHasItsOwnName() throws Exception {
        String name = "video_embeddings_connector.transformer_1d_blocks.0.attn1.to_gate_logits.weight";   // 78 bytes
        ModelFiles.put(cache, "acme/Video-GGUF", "video-Q8_0.gguf", GgufHeaderTest.gguf(List.of(name),
                "general.architecture", "ltxv", "general.name", "Acme Video"));
        var doc = ok("acme/Video-GGUF:Q8_0");
        assertEquals("stable-diffusion.cpp", doc.get("engine"));
        assertEquals("Acme Video", doc.get("name"));
    }

    /** A split GGUF's header counts only its own file's tensors: the model's parameters are every file's, given once. */
    @Test void aSplitGgufsParametersAreTheWholeModelsOnItsFirstFile() throws Exception {
        String split = "acme/Split-GGUF";
        ModelFiles.put(cache, split, "split-Q4_K_M-00001-of-00002.gguf", GgufHeaderTest.gguf(List.of("token_embd.weight", "blk.0.w"),
                "general.architecture", "qwen3", "split.count", 2, "general.file_type", 15L));
        ModelFiles.put(cache, split, "split-Q4_K_M-00002-of-00002.gguf", GgufHeaderTest.gguf(List.of("blk.1.w", "blk.2.w", "output.weight"),
                "split.count", 2));
        var doc = ok(split + ":Q4_K_M");
        @SuppressWarnings("unchecked") var parts = (List<Map<String, Object>>) doc.get("parts");
        assertEquals(2, parts.size());
        assertEquals(5L, ((Map<?, ?>) parts.get(0).get("facts")).get("parameters"));
        assertEquals("data", parts.get(1).get("role"));
        assertFalse(((Map<?, ?>) parts.get(1).get("facts")).containsKey("parameters"));
    }

    @Test void aPulledFineTunesPartsSayWhereEachCameFrom() throws Exception {
        String ref = "ltx-2.5-distilled+" + TUNE + ":q8_0";
        assertEquals(404, anatomy(ref).statusCode());   // not pulled: a GET never asks the Hub
        FornaxHub hub = FornaxHub.builder().cacheRoot(cache).home(dir.resolve("home")).modelFolders(ModelFolders.none())
                .endpoint(fake.endpoint()).token((String) null).reserveBytes(0).retryDelay(Duration.ofMillis(10))
                .catalogue(ModelCatalog.all()).build();
        hub.pull(hub.fineTune(FineTuneRef.parse(ref), List.of()), PullListener.NONE);
        int asked = fake.requests();
        for (String id : List.of(ref, "video:" + ref)) {
            var doc = ok(id);
            assertEquals(id, doc.get("id"));
            assertEquals("LTX-2.5 22B distilled, acme/Tune Q8_0 (fine-tune)", doc.get("name"));
            assertEquals(Map.of("set", "ltx-2.5-distilled", "repo", LTX), doc.get("base"));
            assertEquals("set", doc.get("form"));
            var d = part(doc, "diffusion_model");
            assertEquals("fine-tune", d.get("from"));
            assertEquals(TUNE, d.get("repo"));
            assertEquals("split/diffusion_models/tune-Q8_0.gguf", d.get("file"));
            assertEquals(FakeHub.commit(TUNE), d.get("revision"));
            assertEquals("Q8_0", d.get("precision"));
            assertEquals(Map.of("architecture", "ltxv", "parameters", 40L, "quantization", "Q8_0"), d.get("facts"));
            assertEquals("fine-tune", part(doc, "llm").get("from"));
            assertEquals("fp8", part(doc, "llm").get("precision"));
            assertEquals("base", part(doc, "upscaler").get("from"));
            assertEquals("base", part(doc, "audio_vae").get("from"));   // the repo's VAE folder has the video VAE alone
            assertEquals(LTX, part(doc, "upscaler").get("repo"));
        }
        assertEquals(asked, fake.requests(), "a pulled fine-tune's anatomy asked the Hub");
    }

    @Test void aFineTunesPullSaysTheShortNameItGaveItAndACatalogueSetsNone() throws Exception {
        String stream = call("POST", "/api/models/pull", "{\"id\": \"ltx-2.5-distilled+" + TUNE + ":q8_0\"}").body();
        String done = java.util.Arrays.stream(stream.split("\n\n")).filter(b -> b.startsWith("event: done\n")).findFirst()
                .orElseThrow(() -> new AssertionError("no done event in:\n" + stream));
        assertEquals("tune", Json.object(done.substring(done.indexOf("data: ") + 6)).get("name"), "derived from acme/Tune, as fornax pull names it");
        String set = call("POST", "/api/models/pull", "{\"id\": \"ltx-2.5-distilled\"}").body();
        assertTrue(set.contains("event: done") && !set.contains("\"name\""), set);
    }

    @Test void anUnknownIdIs404AndOneThatIsNoReferenceIs400() throws Exception {
        for (String id : List.of("nonesuch", "video:nonesuch", "acme/Nothing:Q4_K_M", "chat:acme/Nothing/x.gguf",
                "nonesuch+acme/Tune:q8_0", "video:ltx-2.5-distilled+acme/Other:q8_0")) {
            var r = anatomy(id);
            assertEquals(404, r.statusCode(), id + ": " + r.body());
            var body = Json.object(r.body());
            assertEquals("model_not_found", body.get("code"), id);
            assertEquals("id", body.get("field"), id);
            assertNotNull(body.get("error"), id);
        }
        for (String id : List.of("a/b/c:d", "../..:x", "ltx-2.5-distilled+not a repo")) {
            var r = anatomy(id);
            assertEquals(400, r.statusCode(), id + ": " + r.body());
            assertNotNull(Json.object(r.body()).get("error"), id);
        }
        assertEquals(400, call("GET", "/api/models/anatomy", null).statusCode());
    }

    @Test void browsingASetListsWhatTheHubFindsForTheWordsSearchedAndReadsNoRepo() throws Exception {
        fake.searchAnswer = "[{\"id\":\"acme/Tune\",\"downloads\":12,\"likes\":3,\"gated\":\"manual\",\"cardData\":{\"license\":\"mit\"}},"
                + "{\"id\":\"acme/lora\",\"tags\":[\"base_model:adapter:" + LTX + "\"]}]";
        var r = call("GET", "/api/models/finetune/browse?base=" + URLEncoder.encode("video:ltx-2.5-distilled", StandardCharsets.UTF_8) + "&q=tune%20v2", null);
        assertEquals(200, r.statusCode(), r.body());
        var doc = Json.object(r.body());
        assertEquals("video:ltx-2.5-distilled", doc.get("base"));
        Map<String, Object> tune = new java.util.LinkedHashMap<>();
        tune.put("repo", "acme/Tune"); tune.put("downloads", 12L); tune.put("likes", 3L); tune.put("gated", true); tune.put("license", "mit");
        assertEquals(List.of(tune), doc.get("repos"));
        assertTrue(fake.searches.get(0).contains("filter=base_model:" + LTX), fake.searches.get(0));
        assertTrue(fake.searches.get(0).contains("search=tune v2"), fake.searches.get(0));
        assertTrue(fake.searches.get(0).contains("limit=" + RepoIndex.MAX_DERIVED), fake.searches.get(0));
        assertEquals(1, fake.requests(), "the search alone: no repo listed or read");
    }

    @Test void browsingAsksForASetThatTakesAFineTunesParts() throws Exception {
        assertEquals(400, call("GET", "/api/models/finetune/browse", null).statusCode());
        assertEquals(404, call("GET", "/api/models/finetune/browse?base=no-such-set", null).statusCode());
        assertEquals(400, call("GET", "/api/models/finetune/browse?base=qwen3-4b", null).statusCode());
        fake.searchStatus = 429;
        assertEquals(502, call("GET", "/api/models/finetune/browse?base=ltx-2.5-distilled", null).statusCode());
        fake.searchStatus = 403;
        assertEquals(403, call("GET", "/api/models/finetune/browse?base=ltx-2.5-distilled", null).statusCode());
    }

    /** Under HF_HUB_OFFLINE a browse is a 503 (reason OFFLINE), the Hub not asked: no gateway failed. */
    @Test void browsingOfflineIs503AndAsksTheHubNothing() throws Exception {
        URI endpoint = fake.endpoint();
        var offline = new StudioServer(studio, 0, null, new Pulls(ModelCatalog.all(), token -> FornaxHub.builder().cacheRoot(cache)
                .home(dir.resolve("home")).modelFolders(ModelFolders.none()).endpoint(endpoint).token(token).offline(true)
                .catalogue(ModelCatalog.all()).build(), endpoint), null, Placement.here());
        offline.start();
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + offline.port()
                    + "/api/models/finetune/browse?base=ltx-2.5-distilled")).timeout(Duration.ofSeconds(20)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, r.statusCode(), r.body());
            assertEquals("OFFLINE", Json.object(r.body()).get("reason"), r.body());
            assertTrue(fake.searches.isEmpty());
        } finally {
            offline.stop();
        }
    }

    @Test void aPlanListsTheRepoFilesForEachPartAndRefusesSeveralVariantsWithNothingDownloaded() throws Exception {
        var r = call("POST", "/api/models/finetune/plan", "{\"base\": \"video:ltx-2.5-distilled\", \"repo\": \"acme/Tune\"}");
        assertEquals(200, r.statusCode(), r.body());
        var doc = Json.object(r.body());
        assertEquals("ltx-2.5-distilled+acme/Tune", doc.get("id"));
        assertEquals(Map.of("set", "ltx-2.5-distilled", "repo", LTX), doc.get("base"));
        @SuppressWarnings("unchecked") var refusal = (Map<String, Object>) doc.get("refusal");
        assertEquals("SEVERAL_VARIANTS", refusal.get("reason"));
        assertTrue(((String) refusal.get("message")).contains("Nothing was downloaded"));
        var d = part(doc, "diffusion_model");
        assertNull(d.get("chosen"));
        assertNull(d.get("file"));
        assertEquals("fine-tune", d.get("from"));
        @SuppressWarnings("unchecked") var choices = (List<Map<String, Object>>) d.get("choices");
        assertEquals(List.of("Q4_K_M", "Q8_0"), choices.stream().map(c -> c.get("precision")).toList());
        for (var c : choices) {
            assertEquals(true, c.get("fits"), c.toString());
            assertNull(c.get("why"));
            assertEquals(TUNE, c.get("repo"));
            assertTrue(((Number) c.get("sizeBytes")).longValue() > 0);
        }
        var llm = part(doc, "llm");
        assertEquals("split/text_encoders/tune-encoder-fp8.safetensors", llm.get("chosen"));
        assertEquals(llm.get("chosen"), llm.get("file"));
        assertEquals("no", llm.get("onDisk"));
        assertNotNull(llm.get("sizeBytes"));   // from the Hub's list the plan read
        var up = part(doc, "upscaler");
        assertEquals("base", up.get("from"));
        assertEquals(List.of(), up.get("choices"));
        assertNull(up.get("chosen"));
        assertEquals("yes", up.get("onDisk"));
        assertTrue(fake.onlyHeadersRead(), "every request for a file's bytes was a header's");
        assertTrue(fake.contentRequests() > 0);
        assertEquals(List.of(), blobs());
    }

    @Test void aPlanWithAVariantChoosesEachPartAndKeepTakesTheBases() throws Exception {
        var doc = Json.object(call("POST", "/api/models/finetune/plan",
                "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"variant\": \"Q8_0\", \"keep\": [\"llm\"]}").body());
        assertNull(doc.get("refusal"));
        assertEquals("ltx-2.5-distilled+acme/Tune:q8_0", doc.get("id"));
        assertEquals("LTX-2.5 22B distilled, acme/Tune Q8_0 (fine-tune)", doc.get("name"));
        var d = part(doc, "diffusion_model");
        assertEquals("split/diffusion_models/tune-Q8_0.gguf", d.get("chosen"));
        assertEquals("fine-tune", d.get("from"));
        var llm = part(doc, "llm");
        assertEquals("base", llm.get("from"));
        assertNull(llm.get("chosen"));
        assertEquals(1, ((List<?>) llm.get("choices")).size());
        assertEquals("text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors", llm.get("file"));
        assertEquals(Map.of("state", "unloaded"), withoutNulls(doc.get("loaded")));
        assertTrue(fake.onlyHeadersRead());
        assertEquals(List.of(), blobs());
    }

    @Test void aPlanOfAMisfitRefusesItWithWhyAndRequestErrorsAreTheRoutesShape() throws Exception {
        var doc = Json.object(call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Bad\"}").body());
        @SuppressWarnings("unchecked") var refusal = (Map<String, Object>) doc.get("refusal");
        assertEquals("MISFIT", refusal.get("reason"));
        @SuppressWarnings("unchecked") var c = ((List<Map<String, Object>>) part(doc, "diffusion_model").get("choices")).get(0);
        assertEquals(false, c.get("fits"));
        assertEquals("blocks.0.w.weight is [8, 5] in it, and [8, 4] in the base", c.get("why"));
        assertTrue(fake.onlyHeadersRead());

        var unknown = call("POST", "/api/models/finetune/plan", "{\"base\": \"nonesuch\", \"repo\": \"acme/Tune\"}");
        assertEquals(404, unknown.statusCode());
        assertEquals("base", Json.object(unknown.body()).get("field"));
        for (String body : List.of("{\"base\": \"ltx-2.5-distilled\"}", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"../x\"}",
                "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"keep\": [\"clip\"]}",
                "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"keep\": \"llm\"}",
                "{\"base\": \"qwen3-4b\", \"repo\": \"acme/Tune\"}",
                "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"keep\": [\"llm\", 3]}",
                // an id a pull couldn't send back
                "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"variant\": \"q8 0\"}",
                "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"variant\": \"q8:0\"}",
                "{\"base\": \"ltx-2.5-distilled\", \"repo\": 7}")) {
            var r = call("POST", "/api/models/finetune/plan", body);
            assertEquals(400, r.statusCode(), body + ": " + r.body());
            assertNotNull(Json.object(r.body()).get("error"));
        }
        var noRepo = call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Missing\"}");
        assertEquals(404, noRepo.statusCode(), noRepo.body());
        assertEquals(List.of(), blobs());
    }

    @Test void aGatedRepoIsTheHubsRefusal() throws Exception {
        fake.gate(TUNE);
        int asked = fake.requests();
        var r = call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\"}");
        assertEquals(403, r.statusCode(), r.body());
        assertEquals("ACCESS_DENIED", Json.object(r.body()).get("reason"), r.body());
        assertTrue(fake.requests() > asked);
        assertEquals(List.of(), blobs());
    }

    /**
     * A GET reads this computer's disk alone: for every form of id (a set, a set partly here, Studio's ids, a
     * reference in the cache and one not, a fine-tune not pulled, of a base here and of one partly here, ids that are
     * no model or try to reach outside the cache), the Hub, which has the fine-tune's repo, is never asked.
     */
    @Test void aGetNeverAsksTheHub() throws Exception {
        ModelFiles.put(cache, "acme/Broken-GGUF", "broken-Q4_K_M.gguf", java.util.Arrays.copyOf(GgufHeaderTest.gguf(
                List.of("token_embd.weight"), "general.architecture", "qwen3"), 20));
        for (String id : List.of("ltx-2.5-distilled", "video:ltx-2.5-distilled", "ltx-2.5-dev", "image:flux2-klein",
                CHAT, CHAT + ":Q4_K_M", "chat:" + CHAT + "/chat-Q4_K_M.gguf", CHAT + "@main:Q4_K_M",
                "acme/Broken-GGUF:Q4_K_M", TUNE, TUNE + ":Q8_0", "acme/Nothing:Q4_K_M", "chat:acme/Nothing/x.gguf",
                "ltx-2.5-distilled+" + TUNE + ":q8_0", "ltx-2.5-dev+" + TUNE + ":q8_0", "video:ltx-2.5-distilled+" + TUNE,
                "../..:x", "/etc/passwd", "chat:/etc/passwd", "chat:" + CHAT + "/../../../../etc/passwd",
                CHAT + ":../../../../etc/passwd", "C:\\Windows\\x.gguf", "foo:bar", "foo:" + TUNE, "a\u0001b/c\nd",
                CHAT + ":\u0007", "x".repeat(4000), TUNE + "/" + "y/".repeat(1000) + "z.gguf")) {
            var r = anatomy(id);
            assertTrue(List.of(200, 400, 404).contains(r.statusCode()), id + ": " + r.statusCode() + " " + r.body());
            if (r.statusCode() != 200) assertNotNull(Json.object(r.body()).get("error"), id);
        }
        assertEquals(0, fake.requests(), "a GET asked the Hub");
        // a file in the cache cut short is shown by its name alone
        var broken = part(ok("acme/Broken-GGUF:Q4_K_M"), "gguf");
        assertEquals("Q4_K_M", broken.get("precision"));
        assertEquals(Map.of(), broken.get("facts"));
    }

    /** What a file's header says goes out as written, however odd: the file is anyone's. */
    @Test void aHeadersWordsAreWrittenAsJsonWhateverTheyAre() throws Exception {
        String odd = "qw\"en\\3\n\u0001</script>";
        ModelFiles.put(cache, "acme/Odd-GGUF", "odd-Q8_0.gguf", GgufHeaderTest.gguf(List.of("token_embd.weight"),
                "general.architecture", odd, "general.name", "Odd \"one\""));
        var g = part(ok("acme/Odd-GGUF:Q8_0"), "gguf");
        assertEquals(odd, ((Map<?, ?>) g.get("facts")).get("architecture"));
    }

    /**
     * A fine-tune pulled through the route with keep takes the kept role from its base, and anatomies asked while it
     * downloads are answered (a 404 for it until it is kept, never a failure).
     */
    @Test void aPullWithKeepTakesTheBasesPartAndAnatomiesMeanwhileAreAnswered() throws Exception {
        String ref = "ltx-2.5-distilled+" + TUNE + ":q8_0";
        var pull = client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull"))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.obj("id", ref, "keep", List.of("llm"))))).build(),
                HttpResponse.BodyHandlers.ofString());
        while (!pull.isDone())
            for (String id : List.of(ref, "ltx-2.5-distilled")) {
                var r = anatomy(id);
                assertTrue(r.statusCode() == 200 || r.statusCode() == 404 && id.equals(ref), id + ": " + r.body());
            }
        assertTrue(pull.get().body().contains("event: done"), pull.get().body());
        var doc = ok(ref);
        assertEquals("base", part(doc, "llm").get("from"));
        assertEquals(LTX, part(doc, "llm").get("repo"));
        assertEquals("fine-tune", part(doc, "diffusion_model").get("from"));
    }

    /**
     * A plan's reference and keep, sent to the pull route as they are, pull exactly what the plan chose: the reference
     * is pinned to the commit the plan read, and spells itself.
     */
    @Test void aPlansReferenceAndKeepPullWhatItChose() throws Exception {
        var plan = Json.object(call("POST", "/api/models/finetune/plan",
                "{\"base\": \"video:ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"variant\": \"Q8_0\", \"keep\": [\"llm\"]}").body());
        assertNull(plan.get("refusal"));
        String ref = (String) plan.get("reference");
        assertEquals("ltx-2.5-distilled+acme/Tune@" + FakeHub.commit(TUNE) + ":q8_0", ref);
        assertEquals(ref, FineTuneRef.parse(ref).toString());
        assertEquals(List.of("llm"), plan.get("keep"));
        var pull = call("POST", "/api/models/pull", Json.write(Json.obj("id", ref, "keep", plan.get("keep"))));
        assertTrue(pull.body().contains("event: done"), pull.body());
        var pulled = ok(ref);
        @SuppressWarnings("unchecked") var planned = (List<Map<String, Object>>) plan.get("parts");
        @SuppressWarnings("unchecked") var anatomyParts = (List<Map<String, Object>>) pulled.get("parts");
        // the plan's parts are the pulled anatomy's: the same ids, in the same order, drawn the same way
        assertEquals(planned.stream().map(p -> List.of(p.get("id"), p.get("role"), p.get("label"), p.get("about"))).toList(),
                anatomyParts.stream().map(p -> List.of(p.get("id"), p.get("role"), p.get("label"), p.get("about"))).toList());
        assertEquals(List.of(plan.get("base"), plan.get("edges")), List.of(pulled.get("base"), pulled.get("edges")));
        for (var p : planned) {
            var got = part(pulled, (String) p.get("id"));
            String chosen = (String) p.get("chosen");
            if (chosen != null) {
                assertEquals(List.of(TUNE, chosen, "fine-tune"), List.of(got.get("repo"), got.get("file"), got.get("from")), p.get("id").toString());
            } else {
                assertEquals("base", got.get("from"), p.get("id").toString());
                assertEquals(p.get("file"), got.get("file"), p.get("id").toString());
            }
            assertEquals("yes", got.get("onDisk"), p.get("id").toString());
        }
        // from the repo, the chosen files and nothing else
        Path snapshot = cache.resolve("models--acme--Tune/snapshots/" + FakeHub.commit(TUNE));
        try (Stream<Path> w = Files.walk(snapshot)) {
            assertEquals(planned.stream().map(p -> (String) p.get("chosen")).filter(java.util.Objects::nonNull).sorted().toList(),
                    w.filter(f -> !Files.isDirectory(f)).map(f -> snapshot.relativize(f).toString().replace('\\', '/')).sorted().toList());
        }
        // planned again once pulled, its variant says it is downloaded (#976)
        server.fineTuneFit = (kind, bytes) -> MemoryCheck.Fit.FITS;
        var again = Json.object(call("POST", "/api/models/finetune/plan",
                "{\"base\": \"video:ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"variant\": \"Q8_0\", \"keep\": [\"llm\"]}").body());
        var q8 = choices(again, "diffusion_model").stream().filter(c -> "q8_0".equals(c.get("variant"))).findFirst().orElseThrow();
        assertEquals(true, q8.get("downloaded"), q8.toString());
        assertEquals("fits", q8.get("room"));
    }

    /** A refused plan has nothing to pull: no reference, no keep. Each choice's variant plans it chosen. */
    @Test void aRefusedPlanHasNoReferenceAndEachChoicesVariantChoosesIt() throws Exception {
        var plan = Json.object(call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\"}").body());
        assertEquals("SEVERAL_VARIANTS", ((Map<?, ?>) plan.get("refusal")).get("reason"));
        assertTrue(plan.containsKey("reference") && plan.get("reference") == null);
        assertTrue(plan.containsKey("keep") && plan.get("keep") == null);
        @SuppressWarnings("unchecked") var parts = (List<Map<String, Object>>) plan.get("parts");
        int checked = 0;
        for (var p : parts) {
            @SuppressWarnings("unchecked") var choices = (List<Map<String, Object>>) p.get("choices");
            for (var c : choices) {
                var body = Json.obj("base", "ltx-2.5-distilled", "repo", TUNE);
                if (c.get("variant") != null) body.put("variant", c.get("variant"));
                var again = Json.object(call("POST", "/api/models/finetune/plan", Json.write(body)).body());
                assertEquals(c.get("file"), part(again, (String) p.get("id")).get("chosen"), p.get("id") + " " + c);
                checked++;
            }
        }
        assertEquals(4, checked);   // two of the diffusion model, the text encoder, the video VAE
        assertEquals("q4_k_m", ((List<?>) part(plan, "diffusion_model").get("choices")).stream()
                .map(c -> ((Map<?, ?>) c).get("variant")).findFirst().orElseThrow());
    }

    /** The repo's licence as its card states it, and whether the Hub says it is gated. */
    @Test void aPlanSaysTheReposLicenceAndWhetherItIsGated() throws Exception {
        String body = "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"variant\": \"q8_0\"";
        var none = Json.object(call("POST", "/api/models/finetune/plan", body + "}").body());
        assertTrue(none.containsKey("license") && none.get("license") == null, none.toString());
        assertEquals(false, none.get("gated"));
        fake.cardData(TUNE, "{\"license\": \"other\", \"license_name\": \"ltx-2-community-license\"}");
        var named = Json.object(call("POST", "/api/models/finetune/plan", body + "}").body());
        assertEquals("ltx-2-community-license", named.get("license"));
        // a card's words go out as written, escaped as JSON, and only its strings are a licence
        String odd = "qu\"ote\\ \u0001\n\u2028</script>";
        fake.cardData(TUNE, "{\"license\": [" + org.fornax4j.Json.quote(odd) + ", {\"x\": [1]}, null, \"mit\"]}");
        assertEquals(odd + ", mit", Json.object(call("POST", "/api/models/finetune/plan", body + "}").body()).get("license"));
        fake.cardData(TUNE, "{\"license\": \"ltx-2-community-license\"}");
        fake.gate(TUNE);
        var gated = Json.object(call("POST", "/api/models/finetune/plan", body + ", \"token\": \"" + fake.token + "\"}").body());
        assertNull(gated.get("refusal"), gated.toString());
        assertEquals(true, gated.get("gated"));
        assertEquals("ltx-2-community-license", gated.get("license"));
        assertEquals(List.of(), blobs());
    }

    /** A supporting file (an .onnx_data file, a tokenizer) names the part it belongs to, and no edge reaches it. */
    @Test void aSupportingFileNamesItsPart() throws Exception {
        var sam = ok("sam2.1-tiny");
        var data = part(sam, "encoder data");
        assertEquals("data", data.get("role"));
        assertEquals("encoder", data.get("of"));
        assertTrue(part(sam, "encoder").containsKey("of"));
        assertNull(part(sam, "encoder").get("of"));
        assertTrue(((List<?>) sam.get("edges")).stream().map(e -> (Map<?, ?>) e)
                .noneMatch(e -> e.get("from").equals("encoder data") || e.get("to").equals("encoder data")));
        var dino = ok("grounding-dino-tiny");
        assertEquals("config", part(dino, "tokenizer").get("role"));
        assertEquals("model", part(dino, "tokenizer").get("of"));
    }

    @Test void keepIsRefusedForAnIdThatIsNoFineTune() throws Exception {
        var r = call("POST", "/api/models/pull", "{\"id\": \"ltx-2.5-distilled\", \"keep\": [\"llm\"]}");
        assertEquals(400, r.statusCode(), r.body());
    }

    /** The blobs in the cache: none, where nothing was downloaded (the test's files are plain files in snapshots). */
    private List<Path> blobs() throws Exception {
        try (Stream<Path> w = Files.walk(cache)) {
            return w.filter(p -> p.getParent() != null && p.getParent().getFileName().toString().equals("blobs")).toList();
        }
    }

    private static Map<?, ?> withoutNulls(Object m) {
        var out = new java.util.LinkedHashMap<>((Map<?, ?>) m);
        out.values().removeIf(java.util.Objects::isNull);
        return out;
    }
    /**
     * A plan offers the diffusion model's variants as {@code fornax pull} does (#976): each marked by whether its set
     * fits this machine, as {@link FineTuneMemory} judges it for the base's kind, the largest that fits recommended;
     * and the licence and risk notes beside the parts.
     */
    @Test void aPlanMarksEachVariantByWhetherItFitsAndGivesTheNotes() throws Exception {
        List<ModelSet.Kind> kinds = new java.util.ArrayList<>();
        server.fineTuneFit = (kind, bytes) -> { kinds.add(kind); return MemoryCheck.Fit.LITTLE_ROOM; };
        var tight = Json.object(call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\"}").body());
        assertEquals(List.of(ModelSet.Kind.VIDEO, ModelSet.Kind.VIDEO), kinds);
        var choices = choices(tight, "diffusion_model");
        for (var c : choices) {
            assertEquals("tight", c.get("room"), c.toString());
            assertEquals("fits, little room left", c.get("roomWhy"));
            assertEquals(false, c.get("downloaded"));
            assertTrue(((Number) c.get("setBytes")).longValue() > ((Number) c.get("sizeBytes")).longValue(), "the whole set");
        }
        // the fixture's Q4_K_M is two bytes the larger: with nothing that fits roomily, the largest that fits at all
        assertEquals("q4_k_m", tight.get("recommended"));
        assertEquals(List.of(true, false), choices.stream().map(c -> c.get("recommended")).toList());
        for (var c : choices(tight, "llm")) assertFalse(c.containsKey("room"), "only the diffusion model's choices are variants");

        @SuppressWarnings("unchecked") var notes = (List<String>) tight.get("notes");
        assertEquals(2, notes.size());
        assertTrue(notes.get(0).startsWith("Check the licence: a fine-tune can carry different terms from its base"), notes.get(0));
        assertTrue(notes.get(0).contains(TUNE + ": "), notes.get(0));
        assertEquals("Community fine-tunes can make content the original wouldn't.", notes.get(1));
        // the catalogue names no licence for it, and the fake Hub has no card for the base's repo
        assertEquals(org.fornax4j.hub.FineTuneOffer.UNREAD, tight.get("baseLicense"));
        assertTrue(notes.get(0).endsWith(LTX + " (its base): " + org.fornax4j.hub.FineTuneOffer.UNREAD + "."), notes.get(0));

        long q8 = ((Number) choices.get(1).get("setBytes")).longValue();
        server.fineTuneFit = (kind, bytes) -> bytes > q8 ? MemoryCheck.Fit.NOT_NOW : MemoryCheck.Fit.FITS;
        var some = Json.object(call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\"}").body());
        choices = choices(some, "diffusion_model");
        assertEquals(List.of("no", "fits"), choices.stream().map(c -> c.get("room")).toList());
        assertEquals("more than is free now", choices.get(0).get("roomWhy"));
        assertNull(choices.get(1).get("roomWhy"));
        assertEquals("q8_0", some.get("recommended"));

        server.fineTuneFit = (kind, bytes) -> MemoryCheck.Fit.TOO_LARGE;
        var none = Json.object(call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\"}").body());
        assertNull(none.get("recommended"));
        assertEquals(List.of("no", "no"), choices(none, "diffusion_model").stream().map(c -> c.get("room")).toList());
        assertTrue(fake.onlyHeadersRead());
        assertEquals(List.of(), blobs());
    }

    /** A variant named is the offer's one option, marked; a repo refused as a misfit has no option, so no choice is marked. */
    @Test void aNamedVariantIsMarkedAndAMisfitIsNo() throws Exception {
        server.fineTuneFit = (kind, bytes) -> MemoryCheck.Fit.FITS;
        var named = Json.object(call("POST", "/api/models/finetune/plan",
                "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\", \"variant\": \"Q8_0\"}").body());
        var choices = choices(named, "diffusion_model");
        assertFalse(choices.get(0).containsKey("room"), "Q4_K_M isn't offered once Q8_0 is named");
        assertEquals("fits", choices.get(1).get("room"));
        assertEquals(true, choices.get(1).get("recommended"));
        assertEquals("q8_0", named.get("recommended"));

        var bad = Json.object(call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Bad\"}").body());
        assertNull(bad.get("recommended"));
        assertEquals(2, ((List<?>) bad.get("notes")).size(), "the notes, refused or not");
        for (var c : choices(bad, "diffusion_model")) assertFalse(c.containsKey("room"), "a misfit refuses the offer, no option to mark");
    }

    /**
     * Of several variants, one whose own diffusion model doesn't load is marked no with the reason and no set size, and
     * is never recommended; the one that loads is, by its fit.
     */
    @Test void aVariantThatDoesntLoadIsNoBesideOneThatFits() throws Exception {
        byte[] tuned = gguf(Map.of("general.architecture", "ltxv"), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        fake.add("acme/Mixed", "split/diffusion_models/mixed-Q4_K_M.gguf", tuned, true);
        fake.add("acme/Mixed", "split/diffusion_models/mixed-BF16.gguf", gguf(Map.of(), "blocks.0.w.weight", shape(8, 5), "blocks.0.w.bias", shape(8)), true);
        server.fineTuneFit = (kind, bytes) -> MemoryCheck.Fit.FITS;
        var doc = Json.object(call("POST", "/api/models/finetune/plan", "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Mixed\"}").body());
        var byVariant = new java.util.HashMap<Object, Map<String, Object>>();
        for (var c : choices(doc, "diffusion_model")) byVariant.put(c.get("variant"), c);
        var bf16 = byVariant.get("bf16");
        assertEquals("no", bf16.get("room"), bf16.toString());
        assertEquals("its diffusion model doesn't fit this model", bf16.get("roomWhy"));
        assertTrue(bf16.containsKey("setBytes"));
        assertNull(bf16.get("setBytes"), "a refused variant's set isn't planned");
        assertEquals(false, bf16.get("recommended"));
        var q4 = byVariant.get("q4_k_m");
        assertEquals("fits", q4.get("room"));
        assertEquals(true, q4.get("recommended"));
        assertEquals("q4_k_m", doc.get("recommended"));
        assertEquals(List.of(), blobs());
    }

    /** With a server, its memory isn't known here: the variants are offered, none marked, and this machine isn't asked. */
    @Test void withAServerNoVariantIsMarked() throws Exception {
        URI endpoint = fake.endpoint();
        var remote = new StudioServer(studio, 0, null, new Pulls(ModelCatalog.all(), token -> FornaxHub.builder().cacheRoot(cache)
                .home(dir.resolve("home")).modelFolders(ModelFolders.none()).endpoint(endpoint).token(token).offline(false)
                .reserveBytes(0).retryDelay(Duration.ofMillis(10)).catalogue(ModelCatalog.all()).build(), endpoint),
                null, Placement.of(Map.of("FORNAX_SERVER", "http://gpu-box:8080/")::get));
        remote.fineTuneFit = (kind, bytes) -> { throw new AssertionError("this machine's memory asked for a server's plan"); };
        remote.start();
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + remote.port() + "/api/models/finetune/plan"))
                    .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString(
                            "{\"base\": \"ltx-2.5-distilled\", \"repo\": \"acme/Tune\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            var doc = Json.object(r.body());
            for (var c : choices(doc, "diffusion_model")) {
                assertTrue(c.containsKey("room"));
                assertNull(c.get("room"), c.toString());
                assertEquals("free memory not known here", c.get("roomWhy"));
            }
            assertEquals("q4_k_m", doc.get("recommended"), "the largest, as pull takes it when free memory isn't known");
        } finally {
            remote.stop();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> choices(Map<String, Object> doc, String role) {
        return (List<Map<String, Object>>) part(doc, role).get("choices");
    }
}
