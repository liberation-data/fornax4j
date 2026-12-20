package org.fornax4j.server;

import org.fornax4j.hub.ModelFacts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.ModelFailedException;
import org.fornax4j.ModelPool;
import org.fornax4j.ModelRefusedException;
import org.fornax4j.UnknownModelException;
import org.fornax4j.api.Capability;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detections;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Model;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.demucs.Stems;
import org.fornax4j.demucs.internal.Separations;
import org.fornax4j.sd.internal.ImageEdits;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Songs;
import org.fornax4j.internal.Stopper;
import org.fornax4j.jitllm.JitLlmProvider;
import org.fornax4j.llama.LlamaProvider;
import org.fornax4j.onnx.internal.ObjectDetections;
import org.fornax4j.sd.VideoGeneration;
import org.fornax4j.whisper.Transcript;
import org.fornax4j.whisper.internal.Transcripts;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Which models a request may name: by default those the server was started with and catalogue models already
 * downloaded; with allowDownloads, any. The hub is offline over an empty cache, so nothing is downloaded or loaded.
 * And the providers the routes run on: one runtime, warm through it, close stopping their calls, and their failures as
 * the server's HTTP errors, with a provider of the test's own ({@link Fake}).
 */
class ProviderEnginesTest {
    static final String REF = "someone/some-model-GGUF:Q4_K_M";
    @TempDir Path dir;

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).build();
    }

    ProviderEngines engines(boolean allowDownloads, String... models) {
        return engines(hub(), List.of(models), 0, 1, PullListener.NONE, s -> {}, allowDownloads);
    }

    /** The server's engines over a runtime with these settings, a 1 GB budget and no idle timeout, on llama.cpp. */
    static ProviderEngines engines(FornaxHub hub, List<String> models, int contextSize, int parallel, PullListener pulls,
                                   java.util.function.Consumer<String> log, boolean allowDownloads) {
        return engines(hub, models, contextSize, parallel, pulls, log, allowDownloads, FornaxServer.LanguageEngine.LLAMA_CPP);
    }

    static ProviderEngines engines(FornaxHub hub, List<String> models, int contextSize, int parallel, PullListener pulls,
                                   java.util.function.Consumer<String> log, boolean allowDownloads,
                                   FornaxServer.LanguageEngine engine) {
        return new ProviderEngines(settings(hub, models, contextSize, parallel, pulls, log, allowDownloads), engine);
    }

    static LocalRuntime.Settings settings(FornaxHub hub, List<String> models, int contextSize, int parallel, PullListener pulls,
                                          java.util.function.Consumer<String> log, boolean allowDownloads) {
        return new LocalRuntime.Settings(hub, 1L << 30, null, contextSize, parallel, models, allowDownloads,
                LocalRuntime.EMBEDDINGS, LocalRuntime.EMBEDDING_SHA256, ProviderEngines.WORDING, pulls, log);
    }

    private Path gguf(String name, Object... header) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf(header));
    }

    /** A GGUF in {@link #hub()}'s cache, as {@code org/name:file} names it, at one commit on main. */
    private Path cachedGguf(String repo, String file, Object... header) throws Exception {
        Path r = Files.createDirectories(dir.resolve("hf/models--" + repo.replace("/", "--")));
        Path snap = Files.createDirectories(r.resolve("snapshots/" + "c".repeat(40)));
        Files.createDirectories(r.resolve("refs"));
        Files.writeString(r.resolve("refs/main"), "c".repeat(40));
        return Files.write(snap.resolve(file), GgufHeaderTest.gguf(header));
    }

    private static String listedKind(ProviderEngines e, String id) {
        return e.models().stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow(() -> new AssertionError(id)).kind();
    }

    /** Listed and picked by default as an embedding model by its header (LocalModelsTest has the rules). */
    @Test void aModelsHeaderSaysWhetherItIsForEmbeddings() throws Exception {
        String bge = gguf("bge-m3-Q8_0.gguf", "general.architecture", "bert", "bert.pooling_type", 2L).toString();
        String reranker = gguf("embed-reranker.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L).toString();
        String chat = gguf("qwen3-0.6b.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2").toString();
        String silent = gguf("old-embed.gguf", "general.architecture", "nomic-bert", "tokenizer.ggml.model", "gpt2").toString();
        try (var e = engines(false, chat, bge, reranker, silent)) {
            assertEquals("embedding", listedKind(e, bge));
            assertEquals(bge, e.defaultModel(Capability.EMBEDDING));
            assertEquals("rerank", listedKind(e, reranker), "a reranker is neither an embedding model, whatever its name, nor chat");
            assertEquals(List.of("rerank"), e.models().stream().filter(m -> m.id().equals(reranker)).findFirst().orElseThrow().capabilities());
            assertEquals("chat", listedKind(e, chat));
            // an encoder with no pooling type pools nothing, so llama.cpp neither embeds nor chats with it: not listed
            // (#748), whatever its name says
            assertTrue(e.models().stream().noneMatch(m -> m.id().equals(silent)), "no pooling type: nothing runs it");
        }
    }

    /**
     * References pulled before #707 and served as requested again (as {@link SavedRequested} restores them): an LTX
     * model's GGUF, a Flux model's and one whose header doesn't say are read again from the cache and not listed by
     * {@code GET /v1/models}, chat or otherwise, and a chat request naming one is a 400 that says what it is, before
     * anything loads. The chat model beside them is listed as chat.
     */
    @Test void aDiffusionFileByReferenceIsNeitherListedNorLoadedAsChat() throws Exception {
        String commit = "c".repeat(40);
        Map<String, Object[]> refs = new java.util.LinkedHashMap<>();
        refs.put("someone/LTX-Video-GGUF:ltx-Q8_0.gguf", new Object[]{"general.architecture", "ltxv"});
        refs.put("someone/Flux-GGUF:flux1-dev-Q8_0.gguf", new Object[]{"general.architecture", "flux"});
        refs.put("someone/Odd-GGUF:odd-Q8_0.gguf", new Object[]{"general.architecture", "qwen3"});
        refs.put("someone/Chat-GGUF:c-Q8_0.gguf", new Object[]{"general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"});
        for (var r : refs.entrySet()) {
            String[] rf = r.getKey().split(":");
            Path repo = dir.resolve("hf/models--" + rf[0].replace("/", "--"));
            Files.createDirectories(repo.resolve("snapshots/" + commit));
            Files.createDirectories(repo.resolve("refs"));
            Files.writeString(repo.resolve("refs/main"), commit);
            Files.write(repo.resolve("snapshots/" + commit + "/" + rf[1]), GgufHeaderTest.gguf(r.getValue()));
        }
        try (var e = engines(false)) {
            for (String ref : refs.keySet()) e.runtime().requested(ref);
            var ids = e.models().stream().map(m -> m.id()).filter(refs::containsKey).toList();
            assertEquals(List.of("someone/Chat-GGUF:c-Q8_0.gguf"), ids);
            assertEquals("chat", listedKind(e, "someone/Chat-GGUF:c-Q8_0.gguf"));
            for (String ref : List.of("someone/LTX-Video-GGUF:ltx-Q8_0.gguf", "someone/Flux-GGUF:flux1-dev-Q8_0.gguf",
                    "someone/Odd-GGUF:odd-Q8_0.gguf")) {
                ApiError x = assertThrows(ApiError.class, () -> e.checkChat(ref, false, false), ref);
                assertEquals(400, x.status, ref);
                assertTrue(x.getMessage().startsWith(ref + " is " + (ref.contains("Odd") ? "a GGUF whose header doesn't say"
                        : "the weights of an image or video model")), x.getMessage());
            }
        }
    }

    /**
     * Started with an image, video or speech model's GGUF by path ({@code -m}): refused at start as a request is, with
     * what it is, not as a use no engine here runs, and not listed by {@code GET /v1/models} (#707).
     */
    @Test void startedWithADiffusionFileItIsRefusedForWhatItIs() throws Exception {
        for (Object[] header : List.<Object[]>of(new Object[]{"general.architecture", "ltxv"},
                new Object[]{"general.architecture", "flux"},
                new Object[]{"general.architecture", "zonos3", "tokenizer.ggml.model", "gpt2"})) {
            String path = gguf(header[1] + "-Q8_0.gguf", header).toString();
            try (var e = engines(false, path)) {
                assertEquals(List.of(), e.models().stream().map(m -> m.id()).filter(path::equals).toList(), path);
                ApiError x = assertThrows(ApiError.class, e::warm, path);
                assertEquals(400, x.status, path);
                assertTrue(x.getMessage().startsWith(path + " is " + (header[1].equals("zonos3") ? "a text-to-speech model"
                        : "the weights of an image or video model")), x.getMessage());
            }
        }
    }

    /** Started with an embedding model known by name, though its name doesn't say so: listed and picked as one. */
    @Test void anEmbeddingKnownByNameIsListedAndPickedAsOne() {
        try (var e = engines(false, "BGE-M3")) {
            assertEquals("embedding", listedKind(e, "bge-m3"), "not downloaded, so no header to read");
            assertEquals("BGE-M3", e.defaultModel(Capability.EMBEDDING));
        }
    }

    /** Listed by a reference's header once it is in the cache; until then by its name, as there's nothing to read. */
    @Test void aReferenceIsReadOnceItIsDownloaded() throws Exception {
        String ref = "someone/bge-m3-GGUF:Q8_0";
        try (var e = engines(false, ref)) {
            assertEquals("chat", listedKind(e, ref), "not downloaded: its name says chat");
        }
        String commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--someone--bge-m3-GGUF");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Files.write(repo.resolve("snapshots/" + commit + "/bge-m3-Q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        try (var e = engines(false, ref)) {
            assertEquals("embedding", listedKind(e, ref));
        }
    }

    /**
     * A reference on a branch, whose file the cache alone can't name: warm reads the header of the file it fetched, and
     * loads it for what that says, not for its name.
     */
    @Test void warmReadsTheHeaderOfTheFileItFetched() throws Exception {
        String ref = "someone/bge-m3-GGUF@main:Q8_0";
        String commit = "c".repeat(40);
        Path snapshot = dir.resolve("hf/models--someone--bge-m3-GGUF/snapshots/" + commit);
        Files.createDirectories(snapshot);
        byte[] header = GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L);
        Files.write(snapshot.resolve("bge-m3-Q8_0.gguf"), header);
        // the Hub names main's commit, whose file is already here
        var api = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/", x -> {
            byte[] body = ("{\"sha\":\"" + commit + "\",\"siblings\":[{\"rfilename\":\"bge-m3-Q8_0.gguf\",\"size\":" + header.length + "}]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            try (x) { x.getResponseBody().write(body); }
        });
        api.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false).token(null)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + api.getAddress().getPort())).build();
        List<String> logged = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var e = engines(hub, List.of(ref), 0, 1, PullListener.NONE, logged::add, false)) {
            assertEquals(Capability.CHAT, e.use(ref), "before: its name says chat");
            try { e.warm(); } catch (RuntimeException | LinkageError notAModel) { /* a header alone doesn't load */ }
            assertTrue(logged.contains("loading " + ref + " for embeddings"), logged.toString());
            assertEquals(Capability.EMBEDDING, e.use(ref));
            assertEquals("embedding", listedKind(e, ref));
        } finally { api.stop(0); }
    }

    /** Neither a token nor where it is kept reaches whoever asks for a model, however the token is malformed. */
    @Test void aRefusedTokenIsNotRepeated() {
        for (String token : List.of("hf_secret\nhf_other", "\ufeffhf_secret")) unsendable(token);
    }

    private void unsendable(String token) {
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(false).endpoint(java.net.URI.create("http://127.0.0.1:9")).token(token, "/home/someone/private/token").build();
        try (var e = engines(hub, List.of(REF, "qwen3-4b"), 0, 1, PullListener.NONE, s -> {}, false)) {
            for (String model : List.of(REF, "qwen3-4b")) {   // a reference, and a catalogue model
                ApiError x = assertThrows(ApiError.class, () -> e.chat(model, "{}", false, false, null, new Stopper(), LoadListener.NONE), model);
                assertEquals(500, x.status, model);
                String sent = x.body().toString();
                assertTrue(sent.contains("can't be sent"), sent);
                assertFalse(sent.contains("hf_secret") || sent.contains("hf_other") || sent.contains("/home/someone"), sent);
            }
        }
    }

    static ApiError notServed(org.junit.jupiter.api.function.Executable call) {
        ApiError e = assertThrows(ApiError.class, call);
        assertEquals(404, e.status, e.getMessage());
        assertEquals("model_not_found", e.code);
        assertTrue(e.getMessage().contains("--allow-downloads"), e.getMessage());
        return e;
    }

    @Test void byDefaultARequestCantNameAModelToDownload() throws Exception {
        Path gguf = Files.write(dir.resolve("model.gguf"), new byte[]{0});
        try (var e = engines(false)) {
            notServed(() -> e.checkChat("qwen3-4b", false, false));
            notServed(() -> e.chat("qwen3-4b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
            notServed(() -> e.checkChat(REF, false, false));
            notServed(() -> e.checkChat(gguf.toString(), false, false));
            notServed(() -> e.embed(e.defaultModel(Capability.EMBEDDING), List.of("a")));
            notServed(() -> e.rerank(e.defaultModel(Capability.RERANK), "q", List.of("a")));
            notServed(() -> e.embed(REF, List.of("a")));
            notServed(() -> e.images("flux2-klein", new Engines.ImageJob("p", 64, 64, 1, null, 0, 1)));
            notServed(() -> e.speak(e.defaultModel(Capability.SPEECH), "Hi", null, 0));
            assertThrows(ApiError.class, () -> e.checkChat("flux2-klein", false, false), "the wrong kind is still a 400");
            assertEquals(400, assertThrows(ApiError.class, () -> e.checkChat("flux2-klein", false, false)).status);
        }
    }

    /** A 400 whatever the model, one that isn't served included: nothing is looked up or loaded for it. */
    @Test void aVoiceThatIsAFileIsRefusedBeforeAnyModelIsLookedUp() {
        try (var e = engines(false)) {
            for (String model : new String[] {e.defaultModel(Capability.SPEECH), "voxcpm2", "no-such-model"})
                for (String voice : new String[] {"@/some/clip.wav", "@clip.wav", "@"}) {
                    ApiError x = assertThrows(ApiError.class, () -> e.speak(model, "Hi", voice, 0), model + " " + voice);
                    assertEquals(400, x.status, x.getMessage());
                    assertEquals("voice", x.param);
                }
        }
    }

    /** The model was asked for with --model, so it is served; it isn't there, so reaching it would be another error. */
    @Test void aPromptThatNamesAFileIsRefusedBeforeItsModelIsLoaded() {
        var set = ModelCatalog.byName("flux2-klein").orElseThrow();
        assertDoesNotThrow(() -> {
            for (var p : set.parts()) {
                Path f = dir.resolve("models").resolve(p.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, new byte[]{0});
            }
        });
        try (var e = engines(false)) {
            for (String prompt : new String[] {"a <image:/some/photo.png>", "<embedding:x>"}) {
                ApiError x = assertThrows(ApiError.class, () -> e.images("flux2-klein", new Engines.ImageJob(prompt, 64, 64, 1, null, 0, 1)));
                assertEquals(400, x.status, x.getMessage());
                assertEquals("prompt", x.param);
            }
        }
    }

    @Test void theModelsItWasStartedWithAndThoseDownloadedAreServed() throws Exception {
        try (var e = engines(false, "qwen3-4b", REF)) {
            e.checkChat("qwen3-4b", false, false);
            e.checkChat("Qwen3-4B", false, false);
            e.checkChat(REF, false, false);
        }
        var set = ModelCatalog.byName("qwen3-0.6b").orElseThrow();
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[]{0});
        }
        try (var e = engines(false)) {
            e.checkChat("qwen3-0.6b", false, false);
            assertTrue(e.models().stream().anyMatch(m -> m.id().equals("qwen3-0.6b")));
            assertTrue(e.models().stream().allMatch(m -> m.facts().equals(ModelFacts.NONE)), "a file that isn't a GGUF says nothing");
            notServed(() -> e.checkChat("qwen3-4b", false, false));
        }
    }

    /** HF_ENDPOINT's user and password, which a Hub's failure named, aren't sent to a caller: a 404, and a 500. */
    @Test void aFailureOfTheHubDoesntSendTheEndpointsPassword() throws Exception {
        var answer = new java.util.concurrent.atomic.AtomicInteger(404);
        var fake = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/", x -> { x.getResponseHeaders().set("X-Error-Code", "RepoNotFound"); x.sendResponseHeaders(answer.get(), -1); x.close(); });
        fake.start();
        String password = "pa55-in-the-endpoint";
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false)
                .endpoint(java.net.URI.create("http://someone:" + password + "@127.0.0.1:" + fake.getAddress().getPort()))
                .retryDelay(java.time.Duration.ofMillis(1)).build();
        try (var e = engines(hub, List.of(), 0, 1, PullListener.NONE, s -> {}, true)) {
            for (int status : new int[]{404, 500}) {
                answer.set(status);
                ApiError a = assertThrows(ApiError.class, () -> e.embed(REF, List.of("a")));
                assertEquals(status, a.status, a.getMessage());
                assertFalse(a.getMessage().contains(password) || a.body().toString().contains(password), a.getMessage());
            }
        } finally {
            fake.stop(0);
        }
    }

    /**
     * A Hub address without a host doesn't stop the engines being made, or serving what is on disk; a request that needs
     * the Hub is refused with words that don't repeat the address.
     */
    @Test void anUnusableEndpointIsRefusedOnlyByARequestThatNeedsTheHub() throws Exception {
        String password = "pa55-in-the-endpoint";
        var set = ModelCatalog.byName("qwen3-0.6b").orElseThrow();
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[]{0});
        }
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(false).endpoint(java.net.URI.create("someone:" + password + "@hub.example")).build();
        try (var e = engines(hub, List.of(), 0, 1, PullListener.NONE, s -> {}, true)) {
            assertTrue(e.models().stream().anyMatch(m -> m.id().equals("qwen3-0.6b")));
            e.checkChat("qwen3-0.6b", false, false);
            ApiError a = assertThrows(ApiError.class, () -> e.embed(REF, List.of("a")));
            assertEquals(400, a.status, a.getMessage());
            assertEquals("a Hub's URL has a host, as https://huggingface.co has", a.getMessage());
            assertFalse(a.body().toString().contains(password), a.body().toString());
        }
    }

    @Test void allowDownloadsLetsARequestNameAnyModel() {
        try (var e = engines(true)) {
            e.checkChat("qwen3-4b", false, false);
            e.checkChat(REF, false, false);
            // and it is downloaded: here the offline hub says it can't be
            ApiError a = assertThrows(ApiError.class, () -> e.chat("qwen3-4b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
            assertEquals(500, a.status);
            assertTrue(a.getMessage().contains("HF_HUB_OFFLINE"), a.getMessage());
            ApiError b = assertThrows(ApiError.class, () -> e.embed(REF, List.of("a")));
            assertTrue(b.getMessage().contains("HF_HUB_OFFLINE"), b.getMessage());
        }
    }

    @Test void aModelThatWontDownloadAtStartClosesTheServer() throws Exception {
        var b = FornaxServer.builder().port(0).hub(hub()).model(REF).log(s -> {});
        var server = b.build();
        int port = server.port();
        var e = assertThrows(IllegalStateException.class, server::start);
        assertTrue(e.getMessage().contains("HF_HUB_OFFLINE"), e.getMessage());
        FornaxServer.builder().port(port).hub(hub()).log(s -> {}).build().close();   // the port is free again
    }

    @Test void aPromptLongerThanTheContextIsOpenAIsContextLengthError() {
        var e = (ApiError) ProviderEngines.engineError(new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192"));
        assertEquals(400, e.status);
        assertEquals("context_length_exceeded", e.code);
        assertEquals("messages", e.param);
        assertEquals("prompt (9000 tokens) exceeds context 8192", e.getMessage());
        var schema = (ApiError) ProviderEngines.engineError(new IllegalStateException("llama chat failed (rc=6): bad schema"));
        assertEquals(400, schema.status);
        assertNull(schema.code);
        assertNull(schema.param);
        assertEquals("bad schema", schema.getMessage());
        var input = (ApiError) ProviderEngines.engineError(new IllegalStateException("llama chat failed (rc=7): bad input"));
        assertEquals(400, input.status);
        assertNull(input.code);
        assertNull(input.param);
        assertEquals("bad input", input.getMessage());
        for (var other : List.of(new IllegalStateException("llama chat failed (rc=3): llama_process failed: 1"),
                new IllegalStateException("llama chat failed (rc=0): ok"), new IllegalStateException("llama chat failed (rc=99): ?"),
                new IllegalStateException("this Fornax is closed"), new IllegalStateException(),
                new ModelFailedException("llama chat failed (rc=-3): the GPU device was lost")))
            assertSame(other, ProviderEngines.engineError(other), String.valueOf(other.getMessage()));
    }

    /**
     * Qwen3-ASR is found for transcription (#553), as text alone; a whisper.cpp set or file times its words, and a name
     * that names nothing is refused as transcribe refuses it, a 404.
     */
    @Test void qwen3AsrIsFoundForTranscriptionAsTextAlone() throws Exception {
        try (var e = engines(true, "qwen3-4b")) {
            assertEquals("qwen3-asr-0.6b", e.find("qwen3-asr-0.6b", Capability.TRANSCRIPTION, false).id());
            assertTrue(e.textOnly("qwen3-asr-0.6b"));
            assertTrue(e.textOnly("Qwen3-ASR-1.7B"));
            assertFalse(e.textOnly("whisper-base.en"));
            assertFalse(e.textOnly(Files.writeString(dir.resolve("ggml-tiny.bin"), "x").toString()), "a whisper.cpp file, by path");
            assertEquals(404, assertThrows(ApiError.class, () -> e.textOnly("no-such-model")).status);
        }
    }

    /**
     * A downloaded detection set is listed, as kind {@code detection}, by fornax-onnx's provider; a segmentation set,
     * which runs from Java alone, isn't. Where ONNX Runtime's library isn't here (the build's default, with no natives
     * jar), the server still starts: the set is listed with no capabilities, and a detection or a load of it is a 400,
     * {@code onnxruntime_unavailable}, that says what to do, before anything loads; the reason goes to the log, once.
     */
    @Test void aDownloadedDetectionSetIsListedAndSaysWhenItCantRun() throws Exception {
        for (String id : List.of("grounding-dino-tiny", "sam2.1-tiny")) {
            var set = ModelCatalog.require(id);
            for (var part : set.parts()) {
                var src = part.primary();
                Path file = dir.resolve("hf/models--" + src.repo().replace("/", "--") + "/snapshots/" + src.revision()).resolve(src.file());
                Files.createDirectories(file.getParent());
                Files.writeString(file, "x");
            }
            assertTrue(hub().status(set).available(), id);
        }
        List<String> log = new CopyOnWriteArrayList<>();
        try (var e = engines(hub(), List.of(), 0, 1, PullListener.NONE, log::add, false)) {
            var listed = e.models().stream().filter(m -> m.id().equals("grounding-dino-tiny")).findFirst().orElseThrow();
            assertEquals("detection", listed.kind());
            assertTrue(e.models().stream().noneMatch(m -> m.id().startsWith("sam2")), e.models().toString());
            assertEquals(e.detects() ? List.of("detection") : List.of(), listed.capabilities());
            org.junit.jupiter.api.Assumptions.assumeFalse(e.detects(), "ONNX Runtime's library is here");
            byte[] png = FornaxServerTest.picture("png", 64, 48);
            List<org.junit.jupiter.api.function.Executable> routes = List.of(
                    () -> e.detect("grounding-dino-tiny", DetectRequest.of(png, List.of("cup"))),
                    () -> e.manage("grounding-dino-tiny", LocalProvider.Action.LOAD));
            for (var route : routes) {
                ApiError refused = assertThrows(ApiError.class, route);
                assertEquals(400, refused.status);
                assertEquals("onnxruntime_unavailable", refused.code);
                assertEquals(ProviderEngines.UNAVAILABLE, refused.getMessage());
            }
            var told = log.stream().filter(l -> l.startsWith("detection can't run: ")).toList();
            assertEquals(1, told.size(), log.toString());
            assertTrue(told.getFirst().contains("onnxruntime"), told.getFirst());
            assertTrue(e.runtime().pool().entries().stream().noneMatch(ModelPool.Entry::loaded), "nothing loaded");
        }
    }

    /** A catalogue alias or the embedding model's name in another case is the same model, not a second one loaded. */
    @Test void aNameInAnotherCaseIsTheSameModel() {
        try (var e = engines(true, "QWEN3-EMBEDDING-0.6B", "Qwen3-4B")) {
            assertEquals("EMBEDDING:qwen3-embedding-0.6b", e.find("QWEN3-EMBEDDING-0.6B", Capability.EMBEDDING, false).key());
            assertEquals("EMBEDDING:qwen3-embedding-0.6b", e.find("qwen3-embedding-0.6b", Capability.EMBEDDING, false).key());
            assertEquals("EMBEDDING:bge-m3", e.find("BGE-M3", Capability.EMBEDDING, false).key());
            assertEquals(Capability.EMBEDDING, e.use("bge-m3"), "for embeddings, though its name doesn't say");
            assertEquals("CHAT:qwen3-4b", e.find("QWEN3-4B", Capability.CHAT, false).key());
            assertEquals("CHAT:" + REF.toUpperCase(java.util.Locale.ROOT), e.find(REF.toUpperCase(java.util.Locale.ROOT), Capability.CHAT, false).key(),
                    "a reference keeps its case");
            assertEquals(List.of("qwen3-embedding-0.6b", "qwen3-4b"), e.models().stream().map(Engines.Listed::id).limit(2).toList(),
                    "listed by their ids");
        }
    }

    /** Which models have slots is fornax-llama's provider's rule (LlamaProviderTest): parallel's own bounds are the server's. */
    @Test void parallelNeedsAContextSizeAndIsFromOneTo256() {
        assertThrows(IllegalArgumentException.class, () -> engines(hub(), List.of(), 0, 4,
                PullListener.NONE, s -> {}, false), "slots need a context size each");
        assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().parallel(0));
        assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().parallel(257));
    }

    @Test void buildRefusesParallelWithoutAContextSizeBeforeStartingThePoolsReaper() {
        // a refused build is not closed by anyone: a model pool made first would leave its reaper thread running
        java.util.function.LongSupplier reapers = () -> Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("fornax-model-pool-reaper")).count();
        long before = reapers.getAsLong();
        var e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).hub(hub()).log(s -> {})
                .parallel(4).contextSize(0).build());
        assertTrue(e.getMessage().contains("contextSize"), e.getMessage());
        assertEquals(before, reapers.getAsLong(), "no model pool left behind");
        // jitllm: --parallel, and a missing TornadoVM SDK, are refused there too
        e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).hub(hub()).log(s -> {})
                .parallel(4).contextSize(2048).languageEngine(FornaxServer.LanguageEngine.JITLLM).build());
        assertTrue(e.getMessage().contains("jitllm"), e.getMessage());
        String sdk = System.getProperty("fornax.tornadovm.home");
        System.setProperty("fornax.tornadovm.home", dir.resolve("no-sdk").toString());
        try {
            var noSdk = assertThrows(IllegalStateException.class, () -> FornaxServer.builder().port(0).hub(hub()).log(s -> {})
                    .languageEngine(FornaxServer.LanguageEngine.JITLLM).build());
            assertTrue(noSdk.getMessage().contains("has no tornado-argfile"), noSdk.getMessage());
        } finally {
            if (sdk == null) System.clearProperty("fornax.tornadovm.home"); else System.setProperty("fornax.tornadovm.home", sdk);
        }
        assertEquals(before, reapers.getAsLong(), "no model pool left behind");
    }

    ProviderEngines jitllm(boolean allowDownloads, String... models) {
        return engines(hub(), List.of(models), 0, 1, PullListener.NONE, s -> {},
                allowDownloads, FornaxServer.LanguageEngine.JITLLM);
    }

    @Test void jitllmRefusesWhatItCantRunBeforeLoadingAnything() {
        try (var e = jitllm(true)) {
            e.checkChat("qwen3-4b", false, false);
            ApiError vision = assertThrows(ApiError.class, () -> e.checkChat("qwen3-vl-4b", false, false));
            assertEquals(400, vision.status);
            assertTrue(vision.getMessage().contains("vision model"), vision.getMessage());
            ApiError images = assertThrows(ApiError.class, () -> e.checkChat("qwen3-4b", true, false));
            assertEquals(400, images.status);
            assertTrue(images.getMessage().contains("jitllm"), images.getMessage());
        }
        try (var e = jitllm(false, "qwen3-vl-4b")) {   // offline: a download would fail differently
            ApiError startup = assertThrows(ApiError.class, e::warm);
            assertTrue(startup.getMessage().contains("vision model"), startup.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> engines(hub(), List.of(),
                2048, 4, PullListener.NONE, s -> {}, false, FornaxServer.LanguageEngine.JITLLM));
    }

    /**
     * A decision refused before anything downloads or loads: on jitllm, which doesn't decide, a 400 on model; images to
     * a model that takes none, a 400 on inputs; a chat model with slots, which can't decide yet, a 400 on model.
     */
    @Test void decideRefusesWhatCantDecideBeforeLoadingAnything() {
        try (var e = jitllm(true)) {
            ApiError none = assertThrows(ApiError.class, () -> e.decide("qwen3-4b", "{}", false));
            assertEquals(400, none.status);
            assertEquals("model", none.param);
            assertTrue(none.getMessage().contains("can't decide here"), none.getMessage());
        }
        try (var e = engines(hub(), List.of(), 2048, 4, PullListener.NONE, s -> {}, true)) {
            ApiError images = assertThrows(ApiError.class, () -> e.decide("qwen3-4b", "{}", true));
            assertEquals(400, images.status);
            assertEquals("inputs", images.param);
            ApiError slots = assertThrows(ApiError.class, () -> e.decide("qwen3-4b", "{}", false));
            assertEquals(400, slots.status);
            assertEquals("model", slots.param);
            assertTrue(slots.getMessage().contains("parallel 1"), slots.getMessage());
        }
    }

    /**
     * Started on jitllm with an embedding model whose GGUF says BERT (bge-m3's architecture, here under another name):
     * warm refuses it as a 400 on model, by its header and not its name, before anything loads: an embedding model
     * started before it, which would fail otherwise as jitllm loads it, is never reached.
     */
    @Test void jitllmRefusesABertEmbeddingModelAtStart() throws Exception {
        String bert = gguf("multi.gguf", "general.architecture", "bert", "bert.pooling_type", 2L).toString();
        String first = gguf("embed.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 3L).toString();
        try (var e = jitllm(false, first, bert)) {
            ApiError startup = assertThrows(ApiError.class, e::warm);
            assertEquals(400, startup.status);
            assertEquals("model", startup.param);
            assertEquals(bert + " is a BERT model, which this server's language engine (jitllm) doesn't run; "
                    + "the llama.cpp engine does", startup.getMessage());
        }
    }

    /**
     * A request on jitllm for an embedding model whose GGUF says BERT is refused when the model would load: a 400 on
     * model, with the engine's refusal, as at start.
     */
    @Test void jitllmRefusesABertEmbeddingModelOnTheRequest() throws Exception {
        String bert = gguf("multi.gguf", "general.architecture", "bert", "bert.pooling_type", 2L).toString();
        try (var e = jitllm(false, bert)) {
            ApiError refused = assertThrows(ApiError.class, () -> e.embed(bert, List.of("x")));
            assertEquals(400, refused.status);
            assertEquals("model", refused.param);
            assertEquals(bert + " is a BERT model, which this server's language engine (jitllm) doesn't run; "
                    + "the llama.cpp engine does", refused.getMessage());
        }
    }

    /**
     * A load or pin of a model on disk the language engine doesn't run is refused as a request for it is, a 400 on
     * model, before anything loads.
     */
    @Test void jitllmRefusesToLoadOrPinABertEmbeddingModel() throws Exception {
        String bert = gguf("multi.gguf", "general.architecture", "bert", "bert.pooling_type", 2L).toString();
        try (var e = jitllm(false, bert)) {
            for (var action : List.of(LocalProvider.Action.LOAD, LocalProvider.Action.PIN)) {
                ApiError refused = assertThrows(ApiError.class, () -> e.manage(bert, action), action.toString());
                assertEquals(400, refused.status);
                assertEquals("model", refused.param);
                assertTrue(refused.getMessage().contains("is a BERT model"), refused.getMessage());
            }
            assertTrue(e.runtime().pool().entries().isEmpty(), "nothing loaded");
        }
    }

    /**
     * The language engine's refusals, before anything is loaded, are the HTTP errors they were when the server ran the
     * engines itself, word for word: a model jitllm doesn't run a 400 on model, images a model can't take on messages.
     */
    @Test void theLanguageEnginesRefusalsAreTheServersErrors() {
        try (var e = jitllm(true)) {
            ApiError vision = assertThrows(ApiError.class, () -> e.checkChat("qwen3-vl-4b", false, false));
            assertEquals("model", vision.param);
            assertEquals("qwen3-vl-4b is a vision model, which this server's language engine (jitllm) doesn't run", vision.getMessage());
            ApiError images = assertThrows(ApiError.class, () -> e.checkChat("qwen3-4b", true, false));
            assertEquals("messages", images.param);
            assertEquals("this server's language engine (jitllm) takes no images", images.getMessage());
        }
        try (var e = engines(true)) {
            e.checkChat("qwen3-vl-4b", true, false);
            ApiError images = assertThrows(ApiError.class, () -> e.checkChat("qwen3-4b", true, false));
            assertEquals(400, images.status);
            assertEquals("messages", images.param);
            assertEquals("qwen3-4b takes no images; use a vision model (" + LocalModels.ids(ModelSet.Kind.VISION) + ")",
                    images.getMessage());
        }
    }

    /** jitllm's provider is made only for a server whose language engine is jitllm, and fornax-llama's otherwise. */
    @Test void theLanguageEnginesProviderIsMadeForItsEngine() {
        var llama = ProviderEngines.providers(FornaxServer.LanguageEngine.LLAMA_CPP);
        assertInstanceOf(LlamaProvider.Factory.class, llama.getFirst());
        assertTrue(llama.stream().noneMatch(f -> f instanceof JitLlmProvider.Factory), llama.toString());
        var jit = ProviderEngines.providers(FornaxServer.LanguageEngine.JITLLM);
        assertInstanceOf(JitLlmProvider.Factory.class, jit.getFirst());
        assertTrue(jit.stream().noneMatch(f -> f instanceof LlamaProvider.Factory), jit.toString());
        assertEquals(ProviderEngines.PROVIDERS, llama.subList(1, llama.size()));
        assertEquals(ProviderEngines.PROVIDERS, jit.subList(1, jit.size()));
    }

    /** Qwen-Image-Edit needs a picture, which /v1/images/generations doesn't take: refused, naming the image models that don't. */
    @Test void aModelThatNeedsAReferenceImageIsRefusedForGenerations() throws Exception {
        var set = ModelCatalog.require("qwen-image-edit");
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[]{0});
        }
        try (var e = engines(false)) {
            ApiError x = assertThrows(ApiError.class, () -> e.images("qwen-image-edit", new Engines.ImageJob("p", 64, 64, 1, null, 0, 1)));
            assertEquals(400, x.status);
            String others = String.join(", ", ModelCatalog.of(org.fornax4j.hub.ModelSet.Kind.IMAGE).stream()
                    .filter(m -> !ModelCatalog.needsRefImage(m)).map(org.fornax4j.hub.ModelSet::id).toList());
            assertTrue(x.getMessage().startsWith("qwen-image-edit edits an image"), x.getMessage());
            assertTrue(x.getMessage().endsWith("; use " + others), x.getMessage());
            assertTrue(others.contains("flux2-klein") && !others.contains("qwen-image-edit"), others);
        }
    }

    /** An image file to edit, as the route checked it: a PNG of this size. */
    static ImageFile png(int width, int height) throws Exception {
        return ImageFile.of("image", new Multipart.Part("image", "a.png", FornaxServerTest.picture("png", width, height)));
    }

    /**
     * A text encoder a request names is looked up on disk alone: one that isn't there is a 404 on text_encoder, with
     * nothing downloaded though this server downloads models; one of another shape than the set's own a 400 there, in
     * the words the CLI gives, naming both; a catalogue model of another kind a 400 there too, and a path, which a
     * client never names (not even of a file that is there). All before anything loads, for a draw and an edit; one of
     * the set's shape, named by its reference in the cache, reaches the provider as the file checked (#758).
     */
    @Test void aTextEncoderIsLookedUpOnDiskAndCheckedBeforeAnythingLoads() throws Exception {
        List<Object> pulled = new CopyOnWriteArrayList<>();
        try (var e = faked(hub(), List.of(), s -> {}, true, pulled::add)) {
            Path own = dir.resolve("models").resolve(ModelCatalog.require("flux2-klein").part("llm").orElseThrow().primary().file());
            Files.write(own, GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.embedding_length", 2560L, "qwen3.block_count", 36L));
            Path onDisk = gguf("tuned.gguf", "general.architecture", "qwen3", "qwen3.embedding_length", 2560L, "qwen3.block_count", 36L);
            var missing = new Engines.ImageJob("p", 64, 64, 1, null, 0, 1, "someone/enc-GGUF:Q8_0");
            var editMissing = new Engines.EditJob(missing, List.of(png(64, 64)), null);
            for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.images("flux2-klein", missing), () -> e.checkEdit("flux2-klein", editMissing),
                    () -> e.edit("flux2-klein", editMissing))) {
                ApiError x = assertThrows(ApiError.class, call);
                assertEquals(404, x.status, x.getMessage());
                assertEquals("text_encoder", x.param);
                assertEquals("model_not_found", x.code);
                assertTrue(x.getMessage().startsWith("no text encoder someone/enc-GGUF:Q8_0 on disk here"), x.getMessage());
            }
            assertEquals(List.of(), pulled, "nothing downloaded");
            assertFalse(Files.exists(dir.resolve("hf")), "nothing in the cache");

            // a path, there or not, is refused alike: whether a file is there is no answer a client gets
            var path = new Engines.ImageJob("p", 64, 64, 1, null, 0, 1, onDisk.toString());
            var gone = new Engines.ImageJob("p", 64, 64, 1, null, 0, 1, dir.resolve("gone.gguf").toString());
            for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.images("flux2-klein", path), () -> e.checkEdit("flux2-klein", new Engines.EditJob(path, List.of(png(64, 64)), null)),
                    () -> e.images("flux2-klein", gone), () -> e.checkEdit("flux2-klein", new Engines.EditJob(gone, List.of(png(64, 64)), null)))) {
                ApiError x = assertThrows(ApiError.class, call);
                assertEquals(400, x.status, x.getMessage());
                assertEquals("text_encoder", x.param);
                assertTrue(x.getMessage().startsWith("text_encoder names a model in this server's cache"), x.getMessage());
            }

            Path big = cachedGguf("someone/Big-GGUF", "big-Q8_0.gguf", "general.architecture", "qwen3", "qwen3.embedding_length", 4096L,
                    "qwen3.block_count", 36L);
            Path tuned = cachedGguf("someone/Tuned-GGUF", "tuned-Q8_0.gguf", "general.architecture", "qwen3", "qwen3.embedding_length", 2560L,
                    "qwen3.block_count", 36L);

            String words = org.fornax4j.hub.TextEncoders.refusal("flux2-klein", own, big).orElseThrow();
            var wrong = new Engines.ImageJob("p", 64, 64, 1, null, 0, 1, "someone/Big-GGUF:Q8_0");
            for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.images("flux2-klein", wrong), () -> e.edit("flux2-klein", new Engines.EditJob(wrong, List.of(png(64, 64)), null)))) {
                ApiError x = assertThrows(ApiError.class, call);
                assertEquals(400, x.status, x.getMessage());
                assertEquals("text_encoder", x.param);
                assertEquals(words, x.getMessage());
            }
            assertTrue(words.contains("4096 wide, 36 layers") && words.contains("2560 wide, 36 layers"), words);
            ApiError kind = assertThrows(ApiError.class, () -> e.images("flux2-klein",
                    new Engines.ImageJob("p", 64, 64, 1, null, 0, 1, "z-image-turbo")));
            assertEquals(400, kind.status);
            assertEquals("text_encoder", kind.param);
            assertEquals(List.of(), fake.loaded, "refused before anything loaded");

            var fits = new Engines.ImageJob("p", 64, 64, 1, null, 0, 1, "someone/Tuned-GGUF:Q8_0");
            assertEquals(1, e.edit("flux2-klein", new Engines.EditJob(fits, List.of(png(64, 64)), null)).size());
            assertEquals(tuned.toString(), fake.editRequests.getLast().textEncoder(),
                    "passed on to the provider as the file checked, by its path");
            assertEquals(List.of(), pulled);
        }
    }

    /** FLUX 3 Image Klein's prompt upsampler on disk, in a model folder named for each file's repo. */
    private void upsamplerOnDisk() throws Exception {
        for (var p : ModelCatalog.require("flux3-klein").group(ModelCatalog.UPSAMPLER).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().repo()).resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, p.role().equals(ModelCatalog.UPSAMPLER_PROMPTS)
                    ? "{\"t2i\": \"DRAW\", \"i2i\": \"EDIT\"}".getBytes() : header(1024));
        }
    }

    /**
     * A request that asks for upsampling is refused on upsample, before anything is downloaded or loaded, for a draw and
     * an edit (the edit before it waits its turn, in checkEdit): a 400 for a set without a prompt upsampler, naming the
     * sets with one; a 404 (model_not_found) for one whose upsampler isn't on disk, saying how to pull it, with nothing
     * downloaded though this server downloads models. With it on disk, the provider is asked to upsample; a caption it
     * finds too long to draw is a 500 on upsample of its own code (#825).
     */
    @Test void upsampleIsRefusedOnItsFieldBeforeAnythingLoads() throws Exception {
        List<Object> pulled = new CopyOnWriteArrayList<>();
        try (var e = faked(hub(), List.of(), s -> {}, true, pulled::add)) {
            downloaded("flux3-klein");
            var job = new Engines.ImageJob("a fox", 64, 64, 1, null, 0, 1, null, true);
            var edit = new Engines.EditJob(job, List.of(png(64, 64)), null);

            for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.images("flux2-klein", job), () -> e.checkEdit("flux2-klein", edit), () -> e.edit("flux2-klein", edit))) {
                ApiError x = assertThrows(ApiError.class, call);
                assertEquals(400, x.status, x.getMessage());
                assertEquals("upsample", x.param);
                assertEquals("flux2-klein has no prompt upsampler; flux3-klein has one", x.getMessage());
            }

            for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.images("flux3-klein", job), () -> e.checkEdit("flux3-klein", edit), () -> e.edit("flux3-klein", edit))) {
                ApiError x = assertThrows(ApiError.class, call);
                assertEquals(404, x.status, x.getMessage());
                assertEquals("upsample", x.param);
                assertEquals("model_not_found", x.code);
                assertEquals("flux3-klein's prompt upsampler is not downloaded: pull it with fornax pull flux3-klein --with pup, "
                        + "or leave upsample out: a request never downloads it", x.getMessage());
            }
            assertEquals(List.of(), pulled, "nothing downloaded");
            assertEquals(List.of(), fake.loaded, "refused before anything loaded");
            assertEquals(List.of(), fake.generated);
            assertEquals(List.of(), fake.editRequests);

            upsamplerOnDisk();
            assertEquals(1, e.images("flux3-klein", job).size());
            assertTrue(fake.generated.getLast().upsample(), "the provider upsamples");
            assertEquals("a fox", fake.generated.getLast().prompt(), "the request's own prompt, for the provider to rewrite");
            e.checkEdit("flux3-klein", edit);
            assertEquals(1, e.edit("flux3-klein", edit).size());
            assertTrue(fake.editRequests.getLast().upsample());
            assertEquals(List.of(), pulled);

            // a caption too long to draw: the model's answer is at fault, not the request
            fake.drawFailure = new org.fornax4j.sd.PromptUpsampler.TooLongException(4321);
            for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.images("flux3-klein", job), () -> e.edit("flux3-klein", edit))) {
                ApiError x = assertThrows(ApiError.class, call);
                assertEquals(500, x.status, x.getMessage());
                assertEquals("upsample", x.param);
                assertEquals("upsampled_prompt_too_long", x.code);
                assertEquals("the upsampled prompt is 4321 characters, more than the 4000 the image model takes; leave "
                        + "upsample out", x.getMessage());
            }
        }
    }

    /**
     * A draw and an edit tell their progress as the provider tells it; a stop asked for before the drawing begins (a
     * client that has gone) cancels it, and the wait ends in a CancellationException, which the route answers with 499.
     */
    @Test void aDrawAndAnEditTellTheirProgressAndStop() throws Exception {
        try (var e = faked(List.of(), s -> {}, true)) {
            downloaded("flux2-klein");
            var job = new Engines.ImageJob("a fox", 64, 64, 1, null, 0, 1);
            var edit = new Engines.EditJob(job, List.of(png(64, 64)), null);
            List<org.fornax4j.api.Progress> told = new CopyOnWriteArrayList<>();
            assertEquals(1, e.images("flux2-klein", job, told::add, new Stopper()).size());
            assertEquals(1, e.edit("flux2-klein", edit, told::add, new Stopper()).size());
            var step = new org.fornax4j.api.Progress(1, 1, "Step 1 of 1");
            assertEquals(List.of(step, step), told);

            // a stop asked for before the drawing: nothing is drawn or edited, however quick the drawing would be
            Stopper stopped = new Stopper();
            stopped.stop();
            int drawn = fake.generated.size(), edited = fake.editRequests.size();
            assertThrows(CancellationException.class, () -> e.images("flux2-klein", job, p -> {}, stopped));
            assertThrows(CancellationException.class, () -> e.edit("flux2-klein", edit, p -> {}, stopped));
            assertEquals(List.of(drawn, edited), List.of(fake.generated.size(), fake.editRequests.size()));
        }
    }

    /**
     * A transcription tells its progress as the provider tells it, in seconds of the audio heard: Whisper's through its
     * whole transcripts, a text-only set's (Qwen3-ASR) through fornax-api's transcribeAsync. A stop asked for before it
     * begins (a client that has gone) begins neither, and the wait ends in a CancellationException; one asked for while
     * it runs stops the engine.
     */
    @Test void aTranscriptionTellsItsProgressAndStops() throws Exception {
        try (var e = faked(List.of(), s -> {}, true)) {
            downloaded("qwen3-asr-0.6b");
            Audio twoSeconds = Audio.ofMono(new float[32000], 16000);
            for (String model : List.of("whisper-base.en", "qwen3-asr-0.6b")) {
                List<org.fornax4j.api.Progress> told = new CopyOnWriteArrayList<>();
                assertEquals("Hi.", e.transcribe(model, twoSeconds, null, null, told::add, new Stopper()).text().strip());
                assertEquals(List.of(1.0, 2.0), told.stream().filter(p -> p.progress() > 0)
                        .map(org.fornax4j.api.Progress::progress).toList(), model + ": " + told);
                assertTrue(told.stream().allMatch(p -> p.total() == 2.0), told.toString());
            }
            assertEquals(List.of("qwen3-asr-0.6b|32000|16000|null"), fake.heard, "mixed down to mono, as before");

            Stopper stopped = new Stopper();
            stopped.stop();
            int begun = fake.transcripts.get();
            for (String model : List.of("whisper-base.en", "qwen3-asr-0.6b"))
                assertThrows(CancellationException.class, () -> e.transcribe(model, twoSeconds, null, null, p -> {}, stopped));
            assertEquals(begun, fake.transcripts.get(), "neither begun");

            fake.block = true;
            try {
                Stopper stop = new Stopper();
                var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
                try {
                    var running = pool.submit(() -> e.transcribe("whisper-base.en", twoSeconds, null, null, p -> {}, stop));
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (fake.transcripts.get() == begun && System.nanoTime() < until) Thread.sleep(5);
                    stop.stop();   // once the engine has begun
                    var x = assertThrows(ExecutionException.class, () -> running.get(10, TimeUnit.SECONDS));
                    assertInstanceOf(CancellationException.class, x.getCause());
                    assertTrue(fake.engines.stream().anyMatch(en -> en.stopped), "the engine was stopped");
                } finally { pool.shutdownNow(); }
            } finally { fake.block = false; }
        }
    }

    /**
     * Where models load only when told to, a set with another text encoder can't be: its 409 names it with the encoder's
     * file name, says to leave text_encoder out, and gives the set's own id, not the variant's key with its path (#758).
     */
    @Test void aVariantNotLoadedIsNamedByItsSetsIdInTheBody() {
        var x = ApiError.notLoaded(new org.fornax4j.NotLoadedException(
                "IMAGE:flux2-klein" + LocalModels.VARIANT + "llm /models/x/enc.gguf)", 1L << 30));
        assertEquals(409, x.status);
        assertEquals("flux2-klein", x.model);
        assertTrue(x.getMessage().startsWith("flux2-klein (with llm enc.gguf) is not loaded"), x.getMessage());
        assertTrue(x.getMessage().endsWith("a model with another text encoder can't be: leave text_encoder out"), x.getMessage());
    }

    /**
     * A variant holding memory is named in a 409's holders by its set's id, the name that unloads it, never by its
     * encoder's path on the server's disk (#758).
     */
    @Test void aVariantHoldingMemoryIsNamedByItsSetsIdInTheHolders() {
        String variant = "IMAGE:flux2-klein" + LocalModels.VARIANT + "llm /models/x/enc.gguf)";
        try (var pool = new org.fornax4j.ModelPool(100, null)) {
            pool.acquire(variant, 60, () -> (AutoCloseable) () -> {}).close();
            var refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.acquire("IMAGE:other", 60, 1,
                    org.fornax4j.ModelPool.Admission.STRICT, () -> (AutoCloseable) () -> {}));
            ApiError x = ApiError.insufficientMemory(refused);
            assertEquals(List.of("flux2-klein"), ((List<?>) x.body().get("holders")).stream()
                    .map(h -> ((Map<?, ?>) h).get("id")).toList());
            assertFalse(x.getMessage().contains("/models/x"), x.getMessage());
        }
    }

    /**
     * An edit runs on the image provider's {@link ImageEdits}, leased under IMAGE; it is refused before anything is
     * downloaded or loaded for a set that edits nothing (on model), more images than the set takes (on image), and a
     * mask (on mask), which no catalogue set takes. The first edit model started with is the default for an edit, and
     * not for drawing when it needs a picture; flux2-klein is both.
     */
    @Test void anEditRunsOnTheImageProviderAndIsRefusedBeforeItLoads() throws Exception {
        downloaded("qwen-image-edit", "z-image-turbo");
        try (var e = faked(List.of("qwen-image-edit", "flux2-klein"), s -> {})) {
            var job = new Engines.EditJob(JOB, List.of(png(64, 48), png(32, 32)), null);
            assertEquals(1, e.edit("qwen-image-edit", job).size());
            assertEquals(List.of("qwen-image-edit|2|64x48,32x32"), fake.edited);
            assertEquals(List.of("IMAGE:qwen-image-edit"), fake.loaded);
            fake.loaded.clear();
            record Refused(String model, Engines.EditJob job, String param, String says) {}
            for (var r : List.of(
                    new Refused("z-image-turbo", job, "model", "z-image-turbo draws from a prompt alone and edits no image"),
                    new Refused("qwen-image-edit", new Engines.EditJob(JOB, java.util.Collections.nCopies(4, png(64, 64)), null),
                            "image", "qwen-image-edit takes at most 3 reference images, not 4"),
                    new Refused("flux2-klein", new Engines.EditJob(JOB, List.of(png(64, 64)), png(64, 64)), "mask",
                            "flux2-klein takes no mask"))) {
                for (var call : List.<org.junit.jupiter.api.function.Executable>of(() -> e.edit(r.model(), r.job()),
                        () -> e.checkEdit(r.model(), r.job()))) {
                    ApiError x = assertThrows(ApiError.class, call, r.says());
                    assertEquals(400, x.status, r.says());
                    assertEquals(r.param(), x.param, r.says());
                    assertTrue(x.getMessage().startsWith(r.says()), x.getMessage());
                }
            }
            e.checkEdit("qwen-image-edit", job);   // taken, with nothing loaded or edited for it
            assertEquals(List.of(), fake.loaded, "nothing loaded for a refused edit");
            assertEquals(1, fake.edited.size());
            assertEquals("qwen-image-edit", e.defaultModel(Capability.IMAGE_EDIT));
            assertEquals("flux2-klein", e.defaultModel(Capability.IMAGE), "qwen-image-edit draws nothing from a prompt");
        }
    }

    /**
     * An image whose header reads but whose image doesn't decode is a 400 on image, as Engines.edit says, before its
     * set is downloaded (qwen-image-edit isn't on disk here, though requests may name any model, and the Hub is
     * offline) or loaded (flux2-klein is on disk).
     */
    @Test void anImageThatDoesntDecodeIsRefusedBeforeTheSetIsFetched() throws Exception {
        byte[] cut = java.util.Arrays.copyOf(FornaxServerTest.picture("png", 64, 64), 40);   // its header, not its image
        var broken = ImageFile.of("image", new Multipart.Part("image", "a.png", cut));
        try (var e = faked(List.of(), s -> {}, true)) {
            for (String model : List.of("flux2-klein", "qwen-image-edit")) {
                ApiError x = assertThrows(ApiError.class, () -> e.edit(model, new Engines.EditJob(JOB, List.of(broken), null)));
                assertEquals(400, x.status, model + ": " + x.getMessage());
                assertEquals("image", x.param, model);
            }
            assertEquals(List.of(), fake.loaded, "nothing loaded");
            assertEquals(List.of(), fake.edited, "nothing edited");
        }
    }

    /**
     * An edit's prompt is held to a draw's length (Requests.imagePrompt): a 400 on prompt before any model is looked up
     * or loaded, whatever the model, one not served or not there included, and whatever its images.
     */
    @Test void anEditPromptTooLongIsRefusedBeforeAnyModelIsLookedUp() throws Exception {
        downloaded("qwen-image-edit");
        try (var e = faked(List.of("qwen-image-edit"), s -> {})) {
            var tooLong = new Engines.ImageJob("a".repeat(Requests.MAX_IMAGE_PROMPT + 1), 64, 64, null, null, 0, 1);
            var job = new Engines.EditJob(tooLong, java.util.Collections.nCopies(4, png(64, 64)), png(64, 64));
            for (String model : List.of("qwen-image-edit", "z-image-turbo", "no-such-model", "someone/absent-GGUF:Q4_K_M")) {
                ApiError x = assertThrows(ApiError.class, () -> e.edit(model, job), model);
                assertEquals(400, x.status, model);
                assertEquals("prompt", x.param, model);
                assertEquals("prompt can be at most 4000 characters", x.getMessage(), model);
            }
            assertEquals(List.of(), fake.loaded, "nothing loaded");
            assertEquals(List.of(), fake.edited, "nothing edited");
            var longest = new Engines.ImageJob("\u00e9".repeat(Requests.MAX_IMAGE_PROMPT), 64, 64, null, null, 0, 1);
            assertEquals(1, e.edit("qwen-image-edit", new Engines.EditJob(longest, List.of(png(64, 64)), null)).size(),
                    "the longest prompt is taken");
        }
    }

    /** A reference not in the cache has no facts, and listing it fetches nothing. */
    @Test void aReferenceNotInTheCacheHasNoFacts() {
        String ref = "someone/absent-embed-GGUF:Q4_K_M";
        try (var e = engines(false, ref)) {
            assertEquals(ModelFacts.NONE, factsOf(e, ref));
            assertFalse(Files.exists(dir.resolve("hf/models--someone--absent-embed-GGUF")));
        }
    }

    private ModelFacts factsOf(ProviderEngines e, String id) {
        return e.models().stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow().facts();
    }

    static byte[] header(int width) {
        return GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[] {"a", "b"},
                "qwen3.embedding_length", width, "qwen3.context_length", 32768);
    }

    /** A model loaded for a request is listed loaded, after those it was started with, with its use's traits. */
    @Test void aLoadedModelIsListedLoadedAfterTheConfiguredOnes() {
        AutoCloseable engine = () -> {};
        try (var e = engines(hub(), List.of("qwen3-0.6b"), 0, 1, PullListener.NONE, s -> {}, true)) {
            var pool = e.runtime().pool();
            pool.acquire("CHAT:qwen3-vl-4b", 1, () -> engine).close();   // given back, it stays loaded
            pool.acquire("EMBEDDING:" + REF, 1, () -> engine).close();
            var listed = e.models();
            assertEquals(List.of("qwen3-0.6b", "qwen3-vl-4b", REF), listed.stream().map(Engines.Listed::id).limit(3).toList());
            assertEquals(List.of(false, true, true), listed.stream().map(Engines.Listed::loaded).limit(3).toList());
            assertEquals(List.of("chat", "vision", "tools", "decide"), listed.get(1).capabilities(), "as the catalogue declares");
            assertEquals("embedding", listed.get(2).kind());
            assertEquals(List.of("embedding"), listed.get(2).capabilities());
        }
    }

    /**
     * A load under way, which any client's request may have started, is listed as loading with what its engine wrote of
     * its progress: a model it was started with, and one it lists only because it is in the pool.
     */
    @Test void aModelBeingLoadedIsListedLoadingWithItsProgress() throws Exception {
        AutoCloseable engine = () -> {};
        try (var e = engines(hub(), List.of("qwen3-0.6b"), 0, 1, PullListener.NONE, s -> {}, true)) {
            var pool = e.runtime().pool();
            var reported = new java.util.concurrent.CountDownLatch(2);
            var finish = new java.util.concurrent.CountDownLatch(1);
            List<Thread> loads = new java.util.ArrayList<>();
            for (var key : List.of("CHAT:qwen3-0.6b", "EMBEDDING:" + REF))
                loads.add(Thread.ofPlatform().start(() -> pool.acquire(key, 1, () -> {
                    org.fornax4j.internal.LoadProgress.current().orElseThrow().fraction()
                            .set(java.lang.foreign.ValueLayout.JAVA_FLOAT, 0, 0.25f);
                    reported.countDown();
                    try { finish.await(); } catch (InterruptedException x) { throw new RuntimeException(x); }
                    return engine;
                }).close()));
            try {
                assertTrue(reported.await(10, java.util.concurrent.TimeUnit.SECONDS));
                var listed = e.models();
                assertEquals(List.of("qwen3-0.6b", REF), listed.stream().map(Engines.Listed::id).limit(2).toList());
                for (var m : listed.subList(0, 2)) {
                    assertEquals(Engines.Status.LOADING, m.state().status(), m::toString);
                    assertEquals(0.25, m.state().progress(), 1e-6, m::toString);
                    assertFalse(m.loaded());
                }
            } finally { finish.countDown(); }
            for (Thread t : loads) t.join(10_000);
            assertEquals(List.of(Engines.State.LOADED, Engines.State.LOADED),
                    e.models().stream().map(Engines.Listed::state).limit(2).toList());
        }
    }

    @Test void aModelOnDiskIsListedWithItsHeadersFactsUnloaded() throws Exception {
        Path models = Files.createDirectories(dir.resolve("models"));
        var chat = ModelCatalog.byName("qwen3-0.6b").orElseThrow();
        for (var p : chat.parts()) {
            Path f = models.resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, header(1024));
        }
        Path embed = Files.write(dir.resolve("my-embed.gguf"), header(512));
        Path reranker = Files.write(dir.resolve("my-scorer.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3",
                "qwen3.pooling_type", 4L, "qwen3.embedding_length", 1024, "qwen3.context_length", 32768,
                "general.name", "My Scorer"));
        try (var e = engines(false, embed.toString(), reranker.toString())) {
            assertEquals(new ModelFacts(null, 32768), factsOf(e, "qwen3-0.6b"));
            assertEquals(new ModelFacts(512, 32768), factsOf(e, embed.toString()));
            assertEquals(new ModelFacts(null, 32768, "My Scorer"), factsOf(e, reranker.toString()),
                    "a reranker's context and its own name (its title), but no vectors");
            assertTrue(e.models().stream().noneMatch(Engines.Listed::loaded));
            Files.write(embed, GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.embedding_length", 256));
            assertEquals(new ModelFacts(256, null), factsOf(e, embed.toString()), "a replaced file is read again");
            Files.write(embed, java.util.Arrays.copyOf(header(512), 60));
            assertEquals(ModelFacts.NONE, factsOf(e, embed.toString()), "a damaged one says nothing");
        }
    }

    private void downloaded(String... ids) throws Exception {
        for (String id : ids) for (var p : ModelCatalog.require(id).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, header(1024));
        }
    }

    /**
     * Every served kind's, over HTTP; the image sets that edit, from the catalogue's edit sets: flux2-klein draws and
     * edits, and qwen-image-edit only edits.
     */
    @Test void aModelsCapabilitiesAreWhatARequestCanAskOfIt() throws Exception {
        downloaded("qwen3-0.6b", "qwen3-vl-4b", "flux2-klein", "qwen-image-edit", "kokoro", "whisper-base.en", "ace-step-turbo",
                "yue2", "qwen3-asr-0.6b", "qwen3-asr-1.7b", "lfm3-audio-asr");
        Files.write(dir.resolve("models/Qwen3-Embedding-0.6B-Q8_0.gguf"), header(1024));
        Files.write(dir.resolve("models/bge-m3-q8_0.gguf"), header(1024));
        try (var server = FornaxServer.builder().port(0).hub(hub()).log(s -> {}).build().start();
             var http = java.net.http.HttpClient.newHttpClient()) {
            var r = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + server.port() + "/v1/models"))
                    .build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            var data = (List<?>) ((java.util.Map<?, ?>) org.fornax4j.Json.parse(r.body())).get("data");
            var byId = new java.util.HashMap<String, java.util.Map<?, ?>>();
            for (Object m : data) byId.put((String) ((java.util.Map<?, ?>) m).get("id"), (java.util.Map<?, ?>) m);
            // as the catalogue declares: their files (headers alone here) aren't read
            assertEquals(List.of("chat", "tools", "thinking", "decide"), byId.get("qwen3-0.6b").get("capabilities"));
            assertEquals(List.of("chat", "vision", "tools", "decide"), byId.get("qwen3-vl-4b").get("capabilities"));
            assertEquals(List.of("image", "image_edit"), byId.get("flux2-klein").get("capabilities"));
            assertEquals(List.of("speech"), byId.get("kokoro").get("capabilities"));
            // Qwen3-ASR's and LFM3-Audio's too, each listed once, by fornax-llama's transcription provider (#553); only
            // Whisper's times its words (#582), and Whisper's and LFM3-Audio's take a language (#691)
            for (String id : List.of("whisper-base.en", "qwen3-asr-0.6b", "qwen3-asr-1.7b", "lfm3-audio-asr")) {
                assertEquals(id.startsWith("whisper") ? List.of("transcription", "word_times", "language")
                        : id.startsWith("lfm3") ? List.of("transcription", "language") : List.of("transcription"),
                        byId.get(id).get("capabilities"), id);
                assertEquals("transcription", byId.get(id).get("kind"), id);
                assertEquals(1, data.stream().filter(m -> id.equals(((java.util.Map<?, ?>) m).get("id"))).count(), id);
            }
            for (String song : List.of("ace-step-turbo", "yue2")) {   // each listed once, by its own engine's provider
                assertEquals(List.of("song"), byId.get(song).get("capabilities"), song);
                assertEquals("song", byId.get(song).get("kind"), song);
                assertEquals(1, data.stream().filter(m -> song.equals(((java.util.Map<?, ?>) m).get("id"))).count(), song);
            }
            var embed = byId.get(ProviderEngines.EMBEDDING);
            assertEquals(List.of("embedding"), embed.get("capabilities"));
            assertEquals(1024, ((Number) embed.get("dimensions")).intValue());
            assertEquals(8192, ((Number) embed.get("context_length")).intValue(), "the server's --ctx: the most a text takes");
            assertEquals(32768, ((Number) embed.get("max_context_length")).intValue(), "the one it was trained for");
            var bge = byId.get("bge-m3");
            assertEquals("embedding", bge.get("kind"));
            assertEquals(List.of("embedding"), bge.get("capabilities"));
            assertEquals(1024, ((Number) bge.get("dimensions")).intValue(), "its file's facts, before it is loaded");
            for (String id : List.of("flux2-klein", "kokoro", "whisper-base.en")) {
                assertFalse(byId.get(id).containsKey("context_length"), id);
                assertFalse(byId.get(id).containsKey("max_context_length"), id);
            }
            assertEquals(List.of("image_edit"), byId.get("qwen-image-edit").get("capabilities"));
            assertEquals("image", byId.get("qwen-image-edit").get("kind"));
        }
    }

    /** Qwen3's template, by its GGUF's name: it calls tools and thinks. Any other model's does neither. */
    static Set<Capability> qwen3Template(Path gguf) {
        return gguf.getFileName().toString().startsWith("Qwen3-")
                ? Set.of(Capability.TOOLS, Capability.THINKING) : Set.of();
    }

    /**
     * A chat model the server was started with by its path lists what its template can do, read from its GGUF on disk
     * by the language engine; a plain one lists only chat. A catalogue model lists what the catalogue declares, whatever
     * its file's template says. An embedding model never gets more, and jitllm's provider, which calls no tools, lists
     * only chat.
     */
    @Test void aChatModelListsWhatItsTemplateCanDo() throws Exception {
        downloaded("qwen3-vl-4b");
        Path qwen = gguf("Qwen3-local.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
        Path plain = gguf("plain.gguf", "general.architecture", "llama", "tokenizer.ggml.model", "gpt2");
        try (var e = faked(List.of(qwen.toString(), plain.toString()), s -> {})) {
            fake.template = gguf -> gguf.getFileName().toString().startsWith("e5") ? Set.of(Capability.TOOLS) : qwen3Template(gguf);
            var byId = e.models().stream().collect(java.util.stream.Collectors.toMap(Engines.Listed::id, Engines.Listed::capabilities));
            assertEquals(List.of("chat", "tools", "thinking"), byId.get(qwen.toString()));
            assertEquals(List.of("chat"), byId.get(plain.toString()), "a plain one");
            assertEquals(List.of("chat", "tools", "thinking"), byId.get("qwen3-0.6b"), "as the catalogue declares");
            assertEquals(List.of("chat", "vision", "tools"), byId.get("qwen3-vl-4b"), "whatever its template says");
            assertEquals(List.of("embedding"), byId.get(embedding()), "never more for an embedding model");
        }
        try (var e = jitllm(false)) {
            assertEquals(List.of("chat"), e.models().stream().filter(m -> m.id().equals("qwen3-0.6b")).findFirst().orElseThrow()
                    .capabilities(), "jitllm's own provider: no tools");
        }
    }

    /**
     * Qwen3 4B Instruct 2507's template takes thinking, as llama.cpp reads it, but the catalogue knows the model doesn't
     * think: /v1/models lists it without, its tools kept, as the in-process providers do. The same file by its path,
     * which the server was started with, isn't the catalogue's set, so it keeps llama.cpp's answer.
     */
    @Test void theCataloguesQwen3Instruct2507IsListedWithoutThinking() throws Exception {
        downloaded("qwen3-4b");
        Path path = gguf("Qwen3-4B-Instruct-2507-Q4_K_M.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
        try (var e = faked(List.of(path.toString()), s -> {})) {
            fake.template = gguf -> Set.of(Capability.TOOLS, Capability.THINKING);   // every chat template, as Qwen3's
            var byId = e.models().stream().collect(java.util.stream.Collectors.toMap(Engines.Listed::id, Engines.Listed::capabilities));
            assertEquals(List.of("chat", "tools"), byId.get("qwen3-4b"));
            assertEquals(List.of("chat", "tools", "thinking"), byId.get("qwen3-0.6b"), "a model that thinks");
            assertEquals(List.of("chat", "tools", "thinking"), byId.get(path.toString()), "by its path: llama.cpp's answer");
        }
    }

    /**
     * A request with tools for a model that can't call them is a 400 on tools, before anything loads, from the check a
     * stream makes before its status and from the chat itself (which checks again once the model is downloaded).
     */
    @Test void toolsForAModelThatCantCallThemAreABadRequest() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            fake.toolsRefusal = new IllegalArgumentException("qwen3-0.6b can't call tools: no tool-call format");
            e.checkChat("qwen3-0.6b", false, false);   // without tools: not asked
            for (var call : List.<org.junit.jupiter.api.function.Executable>of(() -> e.checkChat("qwen3-0.6b", false, true),
                    () -> e.chat("qwen3-0.6b", "{}", false, true, null, new Stopper(), LoadListener.NONE))) {
                ApiError x = assertThrows(ApiError.class, call);
                assertEquals(400, x.status);
                assertEquals("tools", x.param);
                assertEquals("qwen3-0.6b can't call tools: no tool-call format", x.getMessage());
            }
            assertTrue(fake.loaded.isEmpty(), "refused before loading");
            assertEquals(Fake.REPLY, e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
        }
    }

    /**
     * What the engine can't take of a request's tools (a response schema with them, on the generic format) is a 400 on
     * tools from the chat, which gives the engine the request to check, before anything loads; the check a stream makes
     * before its status hasn't the request, and asks only whether the model calls tools.
     */
    @Test void theChatChecksItsRequestsToolsBeforeLoading() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            String request = "{\"tools\": [], \"json_schema\": {}}";
            fake.requestRefusal = new IllegalArgumentException("qwen3-0.6b can't take tools and a response schema together");
            e.checkChat("qwen3-0.6b", false, true);
            ApiError x = assertThrows(ApiError.class,
                    () -> e.chat("qwen3-0.6b", request, false, true, null, new Stopper(), LoadListener.NONE));
            assertEquals(400, x.status);
            assertEquals("tools", x.param);
            assertEquals("qwen3-0.6b can't take tools and a response schema together", x.getMessage());
            assertEquals(request, fake.checkedRequest);
            assertTrue(fake.loaded.isEmpty(), "refused before loading");
        }
    }

    @Test void aVisionModelHasNoCapabilitiesWhereTheEngineDoesntRunIt() throws Exception {
        downloaded("qwen3-0.6b", "qwen3-vl-4b");
        try (var e = jitllm(false)) {
            var byId = e.models().stream().collect(java.util.stream.Collectors.toMap(Engines.Listed::id, Engines.Listed::capabilities));
            assertEquals(List.of("chat"), byId.get("qwen3-0.6b"));
            assertEquals(List.of(), byId.get("qwen3-vl-4b"));
        }
    }

    @Test void aModelOfAKindNoEndpointTakesHasNoCapabilities() {
        var masks = ModelCatalog.all().stream().filter(m -> m.kind() == ModelSet.Kind.SEGMENTATION).findFirst().orElseThrow();
        try (var e = engines(false, masks.id())) {
            var listed = e.models().stream().filter(m -> m.id().equals(masks.id())).findFirst().orElseThrow();
            assertEquals("segmentation", listed.kind());
            assertEquals(List.of(), listed.capabilities());
            assertEquals(ModelFacts.NONE, listed.facts());
            // started with one, the server refuses it as a load does, not as a use no engine module here runs
            ApiError refused = assertThrows(ApiError.class, e::warm);
            assertEquals("model", refused.param);
            assertTrue(refused.getMessage().contains("no route of this server runs"), refused.getMessage());
        }
    }

    /**
     * A video set on disk is listed with {@code video}, through fornax-sd's provider (#554); a clip asked of it is checked
     * as the route queues it, with nothing loaded ({@link ProviderEngines#checkVideo}): the clip's size by the set's
     * recipe (the distilled set's twice the draft, each side rounded to LTX's 32 first), its stages, a seed picked
     * where none is asked for; a cfg scale the distilled set doesn't take, a model of another kind and one that names
     * nothing refused; and no ffmpeg a 400 that says so, as {@code makesVideo} says too.
     */
    @Test void aVideoSetOnDiskIsListedAndAClipOfItCheckedBeforeItIsQueued() throws Exception {
        String distilled = "ltx-2.5-distilled", dev = "ltx-2.5-dev";
        downloaded(distilled, dev, "qwen3-0.6b");
        try (var e = engines(false)) {
            e.ffmpeg(() -> "ffmpeg");
            assertTrue(e.makesVideo());
            for (String id : List.of(distilled, dev)) {
                var listed = e.models().stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow();
                assertEquals("video", listed.kind());
                assertEquals(List.of("video"), listed.capabilities());
            }
            var job = e.checkVideo(distilled, VideoRequest.of("a kiln").withSeed(7));
            assertEquals(new Engines.VideoJob(distilled, VideoRequest.of("a kiln").withSeed(7), 1344, 896, 2), job);
            var odd = e.checkVideo(distilled, VideoRequest.of("a kiln").withSize(144, 128));
            assertEquals(List.of(320, 256), List.of(odd.width(), odd.height()), "drafted at 160x128, refined at twice");
            assertNotNull(odd.request().seed(), "a seed picked, to say in the job");
            var one = e.checkVideo(dev, VideoRequest.of("a kiln").withCfgScale(3));
            assertEquals(List.of(672, 448, 1), List.of(one.width(), one.height(), one.stages()));

            ApiError cfg = assertThrows(ApiError.class, () -> e.checkVideo(distilled, VideoRequest.of("a kiln").withCfgScale(3)));
            assertEquals("cfg_scale", cfg.param);
            ApiError chat = assertThrows(ApiError.class, () -> e.checkVideo("qwen3-0.6b", VideoRequest.of("a kiln")));
            assertEquals(400, chat.status);
            assertEquals("model", chat.param);
            assertEquals(404, assertThrows(ApiError.class, () -> e.checkVideo("no-such-model", VideoRequest.of("a"))).status);

            e.ffmpeg(() -> null);
            assertFalse(e.makesVideo());
            ApiError none = assertThrows(ApiError.class, () -> e.checkVideo(distilled, VideoRequest.of("a kiln")));
            assertEquals(400, none.status);
            assertEquals("ffmpeg_not_found", none.code);
            assertTrue(none.getMessage().contains("ffmpeg"), none.getMessage());
            assertEquals(List.of(), e.runtime().pool().entries(), "nothing loaded");
        }
    }

    /**
     * Every catalogue set of a kind the server has no endpoint for (segmentation, voice activity), on
     * disk: one rule for them all, so the listing leaves each out and every route that names it, a download's cancel
     * among them, is the same 400 on model. A cancel answered with the model would list one {@code GET /v1/models/{id}}
     * says isn't here.
     */
    @Test void everySetOfAKindWithNoRouteIsRefusedAlikeByEveryRoute() throws Exception {
        var noRoute = ModelCatalog.all().stream().filter(m -> !ModelCatalog.hasServerEndpoint(m.kind())).toList();
        assertEquals(Set.of(ModelSet.Kind.SEGMENTATION, ModelSet.Kind.VAD),
                noRoute.stream().map(ModelSet::kind).collect(java.util.stream.Collectors.toSet()));
        downloaded(noRoute.stream().map(ModelSet::id).toArray(String[]::new));
        try (var e = engines(false)) {
            var listed = e.models().stream().map(Engines.Listed::id).toList();
            for (ModelSet set : noRoute) {
                String id = set.id();
                assertFalse(listed.contains(id), id + ": " + listed);
                String message = id + " is a " + set.kind().name().toLowerCase(java.util.Locale.ROOT)
                        + " model, which no route of this server runs";
                List<org.junit.jupiter.api.function.Executable> routes = new java.util.ArrayList<>(List.of(
                        () -> e.download(id), () -> e.cancelDownload(id), () -> e.estimate(id, List.of(4096))));
                for (var action : LocalProvider.Action.values()) routes.add(() -> e.manage(id, action));
                for (var route : routes) {
                    ApiError refused = assertThrows(ApiError.class, route, id);
                    assertEquals(400, refused.status, refused.getMessage());
                    assertEquals("model", refused.param);
                    assertEquals(message, refused.getMessage());
                }
            }
        }
    }

    /** A reference already in the cache has its file's facts before any request finds it; nothing is fetched for them. */
    @Test void aCachedReferenceHasItsFilesFacts() throws Exception {
        Path snapshot = Files.createDirectories(dir.resolve("hf/models--someone--some-embed-GGUF/snapshots/abc"));
        Path gguf = Files.write(snapshot.resolve("some-embed-Q4_K_M.gguf"), header(384));
        String ref = "someone/some-embed-GGUF:Q4_K_M";
        try (var e = engines(false, ref)) {
            assertEquals(new ModelFacts(384, 32768), factsOf(e, ref));
            e.find(ref, Capability.EMBEDDING, true);
            assertEquals(new ModelFacts(384, 32768), factsOf(e, ref));
            Files.delete(gguf);
            assertEquals(ModelFacts.NONE, factsOf(e, ref), "deleted while the server runs");
        }
    }

    /** What LocalModels throws, as the HTTP error a request gets: the one place the server maps them. */
    @Test void localModelsRefusalsAreTheirHttpErrors() {
        var unknown = (ApiError) ProviderEngines.apiError(new UnknownModelException("no model x"));
        assertEquals(404, unknown.status);
        assertEquals("model_not_found", unknown.code);
        assertEquals("model", unknown.param);
        assertEquals("no model x", unknown.getMessage());
        var bad = (ApiError) ProviderEngines.apiError(new IllegalArgumentException("x is a text-to-image model"));
        assertEquals(400, bad.status);
        assertEquals("model", bad.param);
        assertNull(bad.code);
        assertEquals("x is a text-to-image model", bad.getMessage());
        var io = (ApiError) ProviderEngines.apiError(new java.io.UncheckedIOException("x: disk gone", new java.io.IOException("disk gone")));
        assertEquals(500, io.status);
        assertEquals("x: disk gone", io.getMessage());
        var state = (ApiError) ProviderEngines.apiError(new IllegalStateException("x has no gguf among []"));
        assertEquals(500, state.status);
        assertEquals("x has no gguf among []", state.getMessage());
        var other = new UnsupportedOperationException("other");
        assertSame(other, ProviderEngines.apiError(other));
    }

    // ---- the providers: one runtime, one pool, warm and close ----

    /**
     * One provider for chat, embeddings, images, speech and transcription, as fornax-llama's, fornax-sd's, fornax-tts's
     * and fornax-whisper's are four: an engine that loads nothing, and that blocks, when asked to, until close() or the
     * request's Stopper stops it. No native library.
     */
    static final class Fake extends InProcessProvider implements Transcripts, JsonChat, Separations, Songs, ImageEdits,
            ObjectDetections {
        static final String REPLY = "{\"message\": {\"role\": \"assistant\", \"content\": \"Hi.\"}, \"finish_reason\": \"stop\"}";
        final List<String> loaded = new CopyOnWriteArrayList<>();
        final CountDownLatch started = new CountDownLatch(1);
        volatile boolean block;
        /** Thrown by the engine, or null. */
        volatile RuntimeException failure;
        /** Thrown by check, or null. */
        volatile RuntimeException refusal;
        /** Thrown by load (once past {@link #loadGate}), or null. */
        volatile RuntimeException loadFailure;
        /** Thrown by load, as a native library's {@link UnsatisfiedLinkError} is, or null. */
        volatile Error loadError;
        /** Thrown by an engine's close, or null. */
        volatile RuntimeException closeFailure;
        /** Thrown by an engine's close, as a native library's {@link Error} is, or null. */
        volatile Error closeError;
        /** Held by load until it counts down (at most 10 seconds), with {@link #loadStarted} counted down; or null. */
        volatile CountDownLatch loadGate;
        volatile CountDownLatch loadStarted = new CountDownLatch(1);
        /** Thrown by checkTools, or null. */
        volatile RuntimeException toolsRefusal;
        /** Thrown by checkTools given the request, or null; and the request it was given last. */
        volatile RuntimeException requestRefusal;
        volatile String checkedRequest;
        /** What loading a model takes besides its files, in the pool's budget: none unless a test says. */
        volatile java.util.function.ToLongFunction<Found> extra = f -> 0;
        /**
         * What a chat model's KV cache takes besides that, for a load with a context of a known size, as llama.cpp's
         * provider counts it whatever the size came from: none unless a test says.
         */
        volatile java.util.function.ToLongBiFunction<Found, LocalRuntime.Context> kv = (f, c) -> 0;
        /** The context each load was given, by pool key, in order: "CHAT:qwen3-0.6b@4096". */
        final List<String> contexts = new CopyOnWriteArrayList<>();
        /** What a GGUF's template can do, standing in for llama.cpp's reading of it: none unless a test says. */
        volatile java.util.function.Function<Path, Set<Capability>> template = gguf -> Set.of();
        /** A speech model's voices, standing in for those its files say: none unless a test says. */
        volatile java.util.function.Function<Found, List<org.fornax4j.api.Voice>> voices = f -> List.of();

        @Override protected List<org.fornax4j.api.Voice> voices(Found f) { return voices.apply(f); }

        /** What it runs unless a test says: every use a route here runs. */
        static final Set<Capability> CAPABILITIES = Set.copyOf(EnumSet.of(Capability.CHAT, Capability.EMBEDDING,
                Capability.RERANK, Capability.IMAGE, Capability.IMAGE_EDIT, Capability.SPEECH, Capability.TRANSCRIPTION,
                Capability.STEMS, Capability.SONG, Capability.VIDEO, Capability.DETECTION));

        Fake(Shared shared) { this(shared, CAPABILITIES); }

        Fake(Shared shared, Set<Capability> capabilities) { super(shared, capabilities); }

        /** The engines loaded, in order: a test marks one failed, as an engine whose computation failed part-way is. */
        final List<Engine> engines = new CopyOnWriteArrayList<>();

        final class Engine implements org.fornax4j.FailableModel {
            volatile boolean stopped;
            /** Failed part-way: the pool lends it no more, and loads the model again. */
            volatile boolean broken;

            @Override public boolean failed() { return broken; }

            @Override public void close() {
                if (closeFailure != null) throw closeFailure;
                if (closeError != null) throw closeError;
            }
        }

        @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

        @Override protected AutoCloseable load(Found f) {
            CountDownLatch gate = loadGate;
            if (gate != null) {
                loadStarted.countDown();
                try { gate.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (loadFailure != null) throw loadFailure;   // after the gate: a load that fails once others wait on it
            if (loadError != null) throw loadError;
            loaded.add(f.key());
            Engine engine = new Engine();
            engines.add(engine);
            return engine;
        }

        @Override protected void stop(AutoCloseable model) { ((Engine) model).stopped = true; }

        @Override protected long extraBytes(Found f) { return extra.applyAsLong(f); }

        @Override protected long extraBytes(Found f, LocalRuntime.Context c) {
            return extra.applyAsLong(f) + (f.use() == Capability.CHAT && c.size() > 0 ? kv.applyAsLong(f, c) : 0);
        }

        /** Whether a chat model takes a context size, as llama.cpp's does (and jitllm's doesn't). */
        volatile boolean chatTakesASize = true;

        /** As llama.cpp's: a chat model takes a context size of the caller's choosing, unless told otherwise. */
        @Override protected boolean takesContextSize(Found f) { return chatTakesASize && f.use() == Capability.CHAT; }

        @Override protected AutoCloseable load(Found f, LocalRuntime.Context c) {
            AutoCloseable m = load(f);
            contexts.add(f.key() + "@" + c.size());
            return m;
        }

        <T> T run(Engine e, T result) {
            started.countDown();
            while (block && !e.stopped) LockSupport.parkNanos(1_000_000);
            if (failure != null) throw failure;
            return result;
        }

        /**
         * " Hi.", in the language asked for, as Whisper says it: one segment of one word, its times ones a double holds
         * only nearly and its text with whisper's space before it, so that a server's verbose_json and its client have to
         * carry them as they are.
         */
        Transcript hi(Engine e, String language) {
            return run(e, new Transcript(" Hi.", language, List.of(
                    new Transcript.Segment(0.1, 0.7, " Hi.", List.of(new Transcript.Word(0.1, 0.7, " Hi.", 0.9f))))));
        }

        /** The transcripts begun: none for a request stopped before it began. */
        final java.util.concurrent.atomic.AtomicInteger transcripts = new java.util.concurrent.atomic.AtomicInteger();

        /** {@link #hi}, off the caller's thread as fornax-whisper's provider runs it ({@link #heardAsync}). */
        @Override public CompletableFuture<Transcript> transcriptAsync(String model, Audio audio, String language,
                String prompt, Consumer<org.fornax4j.api.Progress> progress) {
            return heardAsync(model, audio.seconds(), progress, e -> hi(e, language));
        }

        /**
         * What {@code work} hears on the model, off the caller's thread as the engines' providers run a transcription:
         * {@code seconds} of audio, half of it told heard before the engine runs and the whole after, as whisper's
         * percent and Qwen3-ASR's pieces are ({@code AudioProgress}); cancelling stops the engine.
         */
        <R> CompletableFuture<R> heardAsync(String model, double seconds, Consumer<org.fornax4j.api.Progress> progress,
                java.util.function.Function<Engine, R> work) {
            var told = new org.fornax4j.internal.AudioProgress(seconds, progress);
            return callAsyncStopping(model, Capability.TRANSCRIPTION, told, (Engine e, CompletableFuture<R> out) -> {
                transcripts.incrementAndGet();
                told.heard(0.5);
                R r = work.apply(e);
                told.heardAll(out);
                return r;
            }, (r, timing) -> r);
        }

        /** Two stems, "a" the input and "b" silence, at its rate and length; empty audio refused as stems.cpp's model does. */
        @Override public Stems stems(String model, Audio audio) {
            return call(model, Capability.STEMS, (Engine e) -> {
                if (audio.left().length == 0) throw new IllegalArgumentException("no audio to separate");
                int n = audio.left().length;
                return run(e, Stems.of(List.of("a", "b"), List.of(audio, new Audio(new float[n], new float[n], audio.sampleRate()))));
            });
        }

        /** A second of silence but its first sample, the request's seed in hundredths (within a WAV's range for a small seed). */
        @Override public Audio song(String model, Songs.Request r) {
            return call(model, Capability.SONG, (Engine e) -> {
                sung.add(r);
                float[] l = new float[48000];
                l[0] = r.seed() / 100f;
                return run(e, Audio.ofMono(l, 48000));
            });
        }

        /** The video requests a clip was made for, as the engine is given them, in order. */
        final List<VideoRequest> filmed = new CopyOnWriteArrayList<>();
        /** How many clips were asked of a handle's {@code videoAsync}, before any is filmed. */
        final java.util.concurrent.atomic.AtomicInteger videoAsked = new java.util.concurrent.atomic.AtomicInteger();
        /**
         * Where set, a clip waits after its first step until this counts down, or it is stopped: for a test to catch it
         * mid-run. Counted down by nothing here.
         */
        volatile CountDownLatch videoHold;
        /** Counted down at each clip's first step. */
        volatile CountDownLatch videoStepped = new CountDownLatch(1);
        /** Counted down when a clip finds itself stopped (cancelled, or its engine stopped) between steps. */
        final CountDownLatch videoStopped = new CountDownLatch(1);
        /** Thrown by a clip after its first step, or null. */
        volatile RuntimeException videoFailure;

        /** An mp4's first box, {@code ftyp}, as fornax-api's client checks a clip for one: then the clip's seed. */
        static byte[] mp4(long seed) {
            var b = java.nio.ByteBuffer.allocate(20).putInt(12).put("ftypisom".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return b.putLong(seed).array();
        }

        /**
         * A stand-in for fornax-sd's clip: two steps a stage, in the set's recipe's stages (two for the distilled set),
         * told as {@code progress}, stopping between steps when {@code out} is cancelled or the engine stopped; then the
         * clip at the recipe's size ({@link VideoGeneration#clipSide}), its mp4 {@link #mp4} of its seed.
         */
        Video film(String model, Engine e, VideoRequest r, java.util.function.Consumer<VideoProgress> progress,
                   CompletableFuture<Video> out) {
            filmed.add(r);
            boolean twoStage = VideoGeneration.defaults(ModelCatalog.require(model)).twoStage();
            int stages = twoStage ? 2 : 1, steps = 2;
            for (int stage = 1; stage <= stages; stage++)
                for (int step = 1; step <= steps; step++) {
                    stopped(e, out);
                    progress.accept(new VideoProgress(VideoProgress.Phase.GENERATING, 0, step, steps, stage, stages,
                            ((stage - 1) * steps + step) / (double) (stages * steps),
                            java.time.Duration.ofSeconds(10L * (stages * steps - (stage - 1) * steps - step))));
                    videoStepped.countDown();
                    if (videoFailure != null) throw videoFailure;
                    CountDownLatch hold = videoHold;
                    while (hold != null && hold.getCount() > 0) {
                        stopped(e, out);
                        LockSupport.parkNanos(1_000_000);
                    }
                }
            stopped(e, out);
            progress.accept(new VideoProgress(VideoProgress.Phase.ENCODING, 0, steps, steps, stages, stages, 1));
            long seed = r.seed() != null ? r.seed() : 0;
            return new Video(mp4(seed), VideoGeneration.clipSide(r.width(), twoStage),
                    VideoGeneration.clipSide(r.height(), twoStage), r.frames(), r.fps(), r.seconds(), seed, r.audio());
        }

        private void stopped(Engine e, CompletableFuture<Video> out) {
            if (e.stopped || out != null && out.isCancelled()) {
                videoStopped.countDown();
                throw new java.util.concurrent.CancellationException("the clip was stopped");
            }
        }

        /** What edit was asked: "model|the number of images|their sizes". */
        final List<String> edited = new CopyOnWriteArrayList<>();
        /** The requests edit was given, as the engine is: the size, n, steps, guidance and seed asked for. */
        final List<ImageRequest> editRequests = new CopyOnWriteArrayList<>();
        /** The requests an image handle's generate was given. */
        final List<ImageRequest> generated = new CopyOnWriteArrayList<>();
        /** What a draw or an edit throws on the engine's thread, if a test sets it: none, by default. */
        volatile RuntimeException drawFailure;
        /** The requests song was given, as the engine is. */
        final List<Songs.Request> sung = new CopyOnWriteArrayList<>();
        /** Why detection can't run, as ONNX Runtime's library missing is told: null, it can, unless a test says. */
        volatile String unavailable;
        /** What detect was asked: "model|labels". */
        final List<String> looked = new CopyOnWriteArrayList<>();

        @Override public String unavailable() { return unavailable; }

        /**
         * As fornax-onnx's, by the set's family ({@code Florence2.isFlorence2}): Grounding DINO's needs labels; Florence-2's
         * takes none, nor a threshold or an overlap; each refusal begins with its field, as the provider's do.
         */
        @Override public void check(String model, DetectRequest request) {
            var set = ModelCatalog.byName(model).orElse(null);
            if (set == null) return;
            if (org.fornax4j.onnx.vision.Florence2.isFlorence2(set)) {
                if (!request.labels().isEmpty()) throw new IllegalArgumentException("labels aren't taken by " + set.title());
                if (request.threshold() != null) throw new IllegalArgumentException("threshold isn't taken by " + set.title());
                if (request.nmsIou() != null) throw new IllegalArgumentException("nms_iou isn't taken by " + set.title());
            } else if (request.labels().isEmpty()) throw new IllegalArgumentException("labels is required by " + set.title());
        }

        /**
         * As fornax-onnx's: the request checked first, as a server checks it and then for the model; then a box of the
         * whole image for each label, the first scoring 0.9 and each after a tenth less, so best first; with no labels,
         * the model's own ({@link #NAMED}) unscored, as Florence-2 names its finds, the first {@code maxDetections}. The
         * image's size is read as the engine reads it, and refused in its words where it doesn't decode; a label with a
         * '.' is refused once the model is loaded, as Grounding DINO's tokenizer refuses it.
         */
        @Override public Detections detect(String model, DetectRequest request, LoadListener loads) {
            Requests.detect(request);
            check(model, request);
            java.awt.image.BufferedImage image;
            try { image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(request.image())); }
            catch (java.io.IOException e) { image = null; }
            if (image == null) throw new org.fornax4j.onnx.vision.Rgb.Refused("the image can't be read");
            int w = image.getWidth(), h = image.getHeight();
            return call(model, Capability.DETECTION, loads, (Engine e) -> {
                if (request.labels().stream().anyMatch(l -> l.contains(".")))
                    throw new IllegalArgumentException("a label is empty or has a '.'");
                looked.add(model + "|" + String.join(",", request.labels()));
                List<Detections.Detection> found = new java.util.ArrayList<>();
                for (int i = 0; i < request.labels().size(); i++)
                    found.add(new Detections.Detection(request.labels().get(i), (9 - i) / 10f, 0, 0, w, h));
                if (request.labels().isEmpty())
                    NAMED.stream().limit(request.maxDetections() == null ? NAMED.size() : request.maxDetections())
                            .forEach(l -> found.add(new Detections.Detection(l, null, 0, 0, w, h)));
                return run(e, new Detections(w, h, found));
            });
        }

        /** What the fake finds with no labels, in its order: as Florence-2 names what it finds. */
        static final List<String> NAMED = List.of("car", "person");

        /** What a transcriber's handle heard: "model|samples|rate|language". */
        final List<String> heard = new CopyOnWriteArrayList<>();

        /** A 1x1 PNG: what an edit makes, a PNG as fornax-api's client reads it from a server. */
        static final byte[] PNG = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGNgAAAAAgABSK+kcQAAAABJRU5ErkJggg==");

        /** The n images asked for, each a 1x1 PNG ({@link #PNG}). */
        @Override public List<Image> edit(String model, ImageRequest request, List<java.awt.image.BufferedImage> images) {
            return call(model, Capability.IMAGE, (Engine e) -> {
                editRequests.add(request);
                if (drawFailure != null) throw drawFailure;
                edited.add(model + "|" + images.size() + "|" + String.join(",", images.stream()
                        .map(i -> i.getWidth() + "x" + i.getHeight()).toList()));
                return run(e, java.util.Collections.nCopies(request.n(), new Image(PNG, 1, 1)));
            });
        }

        /** {@link #edit(String, ImageRequest, List)}, off the calling thread, telling {@code progress} "Step 1 of 1" once drawn. */
        @Override public CompletableFuture<List<Image>> editAsync(String model, ImageRequest request,
                List<java.awt.image.BufferedImage> images, java.util.function.Consumer<org.fornax4j.api.Progress> progress) {
            return CompletableFuture.supplyAsync(() -> {
                List<Image> drawn = edit(model, request, images);
                progress.accept(new org.fornax4j.api.Progress(1, 1, "Step 1 of 1"));
                return drawn;
            });
        }

        @Override public void check(Found f, boolean images) { if (refusal != null) throw refusal; }

        @Override public void checkTools(Found f) { if (toolsRefusal != null) throw toolsRefusal; }

        @Override public void checkTools(Found f, String requestJson) {
            checkTools(f);
            checkedRequest = requestJson;
            if (requestRefusal != null) throw requestRefusal;
        }

        @Override public Set<Capability> templateTraits(Path gguf) { return template.apply(gguf); }

        /** As llama.cpp's: a catalogue chat model has what the catalogue declares. */
        @Override public boolean readsTemplates() { return true; }

        /** The chats begun: none for one given up before it was run. */
        final java.util.concurrent.atomic.AtomicInteger chats = new java.util.concurrent.atomic.AtomicInteger();
        /** The requests a chat model takes at once, its slots in the pool, as llama.cpp's with --parallel: 1 unless a test says. */
        volatile int chatSlots = 1;

        @Override protected int slots(Found f) { return f.use() == Capability.CHAT ? chatSlots : 1; }

        /** Run by a chat once its content is given, on the chat's thread, before it ends: nothing unless a test says. */
        volatile Runnable midChat = () -> {};

        /** As llama.cpp's: given up while it waits for its model or the GPU once {@code stop} is asked to stop. */
        @Override public String chatJson(String model, String requestJson, Consumer<String> onContent, Stopper stop,
                LoadListener loads) {
            return call(model, Capability.CHAT, loads, stop, (Engine e) -> stop.during(() -> e.stopped = true, () -> {
                chats.incrementAndGet();
                if (onContent != null) onContent.accept("Hi.");
                midChat.run();
                return run(e, REPLY);
            }));
        }

        @Override public Embeddings embed(String model, List<String> texts) {
            return call(model, Capability.EMBEDDING, (Engine e) -> run(e, new Embeddings(new float[texts.size()][1], 3)));
        }

        /**
         * Each document scores its index over 10, given last first; each pair takes the query's and the document's length
         * in tokens, and 5 for the template around them.
         */
        @Override public Ranking rerank(String model, String query, List<String> documents) {
            List<org.fornax4j.Scored> scores = new java.util.ArrayList<>();
            int tokens = 0;
            for (int i = documents.size() - 1; i >= 0; i--) {
                scores.add(new org.fornax4j.Scored(i, i / 10f));
                tokens += query.length() + documents.get(i).length() + 5;
            }
            int counted = tokens;
            return call(model, Capability.RERANK, (Engine e) -> run(e, new Ranking(scores, counted)));
        }

        /**
         * A model as fornax-api's interfaces, through the provider's own calls as the engines' handles go through theirs:
         * its reranking, edits, songs, stems and detections by the internal interfaces' fornax-api defaults, which the engines'
         * handles call too.
         */
        final class Handle extends InProcessProvider.Handle implements ImageMaker, Speaker,
                org.fornax4j.api.Reranker, org.fornax4j.api.ImageEditor,
                org.fornax4j.api.SongMaker, org.fornax4j.api.StemSeparator,
                org.fornax4j.api.Transcriber, VideoMaker, org.fornax4j.api.Detector {
            Handle(String id, Set<Capability> traits) { super(id, traits); }

            @Override public Detections detect(DetectRequest request) {
                need(Capability.DETECTION);
                return Fake.this.detect(id(), request);
            }

            @Override public Video video(VideoRequest request) {
                need(Capability.VIDEO);
                Requests.video(request);
                return call(id(), Capability.VIDEO, (Engine e) -> film(id(), e, request, p -> {}, null));
            }

            /** As fornax-sd's: checked first, then the clip off the caller's thread, its load told as LOADING. */
            @Override public CompletableFuture<Video> videoAsync(VideoRequest request,
                    java.util.function.Consumer<VideoProgress> progress) {
                need(Capability.VIDEO);
                Requests.video(request);
                videoAsked.incrementAndGet();
                LoadListener loads = LoadListener.of(() -> progress.accept(new VideoProgress(VideoProgress.Phase.LOADING,
                        0, 0, 0, 1, 1, 0)), took -> {});
                return callAsync(id(), Capability.VIDEO, loads,
                        (Engine e, CompletableFuture<Video> out) -> film(id(), e, request, progress, out));
            }

            /**
             * A Qwen3-ASR or LFM3-Audio set's "Hi.", with no language, as fornax-llama's handle gives it (the model
             * doesn't say what it heard): what it was given in {@link #heard}, the language asked for included. Any other model's is its {@link #hi} as fornax-whisper's handle
             * gives it, words and all ({@link Transcripts#transcription}).
             */
            @Override public org.fornax4j.api.Transcription transcribe(float[] samples, int sampleRate,
                    String language) {
                need(Capability.TRANSCRIPTION);
                if (!ModelCatalog.byName(id()).map(LocalModels::textOnly).orElse(false))
                    return Transcripts.transcription(call(id(), Capability.TRANSCRIPTION, (Engine e) -> hi(e, language)));
                return call(id(), Capability.TRANSCRIPTION, (Engine e) -> {
                    heard.add(id() + "|" + samples.length + "|" + sampleRate + "|" + language);
                    return run(e, new org.fornax4j.api.Transcription("Hi.", null));
                });
            }

            /**
             * {@link #transcribe}, off the caller's thread as the engines' handles run it ({@link #heardAsync}). The
             * server runs text-only sets through this.
             */
            @Override public CompletableFuture<org.fornax4j.api.Transcription> transcribeAsync(float[] samples,
                    int sampleRate, String language, Consumer<org.fornax4j.api.Progress> progress) {
                need(Capability.TRANSCRIPTION);
                double seconds = (double) samples.length / sampleRate;
                if (!ModelCatalog.byName(id()).map(LocalModels::textOnly).orElse(false))
                    return heardAsync(id(), seconds, progress, e -> Transcripts.transcription(hi(e, language)));
                return heardAsync(id(), seconds, progress, e -> {
                    heard.add(id() + "|" + samples.length + "|" + sampleRate + "|" + language);
                    return run(e, new org.fornax4j.api.Transcription("Hi.", null));
                });
            }

            @Override public org.fornax4j.api.Ranking rerank(String query, List<String> documents) {
                need(Capability.RERANK);
                return ranking(id(), query, documents);
            }

            @Override public List<Image> edit(org.fornax4j.api.ImageEditRequest request) {
                need(Capability.IMAGE_EDIT);
                return Fake.this.edit(id(), request);
            }

            @Override public CompletableFuture<List<Image>> editAsync(
                    org.fornax4j.api.ImageEditRequest request,
                    java.util.function.Consumer<org.fornax4j.api.Progress> progress) {
                throw new UnsupportedOperationException("the server edits through ImageEdits");
            }

            @Override public org.fornax4j.api.Song song(org.fornax4j.api.SongRequest request) {
                need(Capability.SONG);
                return Fake.this.song(id(), request);
            }

            @Override public CompletableFuture<org.fornax4j.api.Song> songAsync(
                    org.fornax4j.api.SongRequest request) {
                throw new UnsupportedOperationException("the server makes songs on its own thread");
            }

            @Override public org.fornax4j.api.Stems separate(org.fornax4j.api.Track song) {
                need(Capability.STEMS);
                return stems(id(), song);
            }

            @Override public List<Image> generate(ImageRequest request) {
                need(Capability.IMAGE);
                return call(id(), Capability.IMAGE, (Engine e) -> {
                    generated.add(request);
                    if (drawFailure != null) throw drawFailure;
                    return run(e, List.of(new Image(new byte[] {1}, 1, 1)));
                });
            }

            /**
             * {@link #generate}, off the calling thread, telling {@code progress} "Step 1 of 1" once drawn: never before
             * the lease, which refuses a model not loaded as the provider's does, before anything is told.
             */
            @Override public CompletableFuture<List<Image>> generateAsync(ImageRequest request,
                    java.util.function.Consumer<org.fornax4j.api.Progress> progress) {
                return CompletableFuture.supplyAsync(() -> {
                    List<Image> drawn = generate(request);
                    progress.accept(new org.fornax4j.api.Progress(1, 1, "Step 1 of 1"));
                    return drawn;
                });
            }

            @Override public Speech speak(String text, String voice, float speed) {
                need(Capability.SPEECH);
                return call(id(), Capability.SPEECH, (Engine e) -> {
                    if ("nobody".equals(voice)) throw new IllegalArgumentException("kokoro has no voice nobody");
                    return run(e, new Speech(new float[1], 24000));
                });
            }
        }
    }

    /**
     * A clip whose job was deleted (or the server closed) while its set was found, which may be a download of 40 GB, is
     * never asked of the provider: else the set would be loaded, and held, for a clip no one waits for, and the next
     * clip would wait for it to be given back.
     */
    @Test void aClipStoppedBeforeItsSetIsOpenedIsNeverAskedOfTheProvider() throws Exception {
        downloaded("ltx-2.5-distilled");
        try (var e = faked(List.of(), s -> {})) {
            e.ffmpeg(() -> "ffmpeg");
            var job = e.checkVideo("ltx-2.5-distilled", VideoRequest.of("a kiln").withFrames(9).withSeed(1));
            var stop = new Stopper();
            stop.stop();
            assertThrows(java.util.concurrent.CancellationException.class, () -> e.video(job, p -> {}, stop));
            assertEquals(0, fake.videoAsked.get(), "the provider wasn't asked");
            assertEquals(List.of(), fake.filmed);
        }
    }

    /**
     * A clip whose job is deleted while its set downloads stops the download, and its maker goes on at once to the next
     * clip, not when the download ends (#605). The download is held where the Hub tells of each file it checks, on the
     * downloading thread, as a slow one holds it; FornaxHubTest has an interrupt stopping a real transfer, keeping its part.
     */
    @Test void aClipStoppedWhileItsSetDownloadsStopsTheDownloadAndTheNextClipStartsAtOnce() throws Exception {
        downloaded("ltx-2.5-distilled");
        var downloading = new CountDownLatch(1);
        var held = new CountDownLatch(1);   // never counted down: only an interrupt lets the download go
        PullListener slow = p -> {
            downloading.countDown();
            try { held.await(); }
            catch (InterruptedException x) { Thread.currentThread().interrupt(); throw new CancellationException("interrupted"); }
        };
        FornaxHub online = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .endpoint(java.net.URI.create("http://127.0.0.1:9")).offline(false).build();   // never reached: held first
        try (var e = faked(online, List.of(), s -> {}, true, slow)) {
            e.ffmpeg(() -> "ffmpeg");
            var job = e.checkVideo("ltx-2.5-dev", VideoRequest.of("a kiln").withFrames(9).withSeed(1));
            var stop = new Stopper();
            var thrown = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var interruptedAfter = new java.util.concurrent.atomic.AtomicBoolean(true);
            var next = new java.util.concurrent.atomic.AtomicReference<Video>();
            var nextJob = e.checkVideo("ltx-2.5-distilled", VideoRequest.of("a kiln").withFrames(9).withSeed(1));
            Thread maker = Thread.ofPlatform().daemon().start(() -> {
                try { e.video(job, p -> {}, stop); }
                catch (Throwable x) { thrown.set(x); }
                interruptedAfter.set(Thread.currentThread().isInterrupted());
                next.set(e.video(nextJob, p -> {}, new Stopper()));   // the next clip, its set on disk, on the same thread
            });
            try { assertTrue(downloading.await(30, TimeUnit.SECONDS), "the set's download began"); }
            finally { stop.stop(); }   // also when it didn't: the maker never waits on for ever
            maker.join(30_000);
            assertFalse(maker.isAlive(), "the maker went on without the download ending");
            assertInstanceOf(CancellationException.class, thrown.get());
            assertFalse(interruptedAfter.get(), "the stop's interrupt isn't left for the next clip");
            assertNotNull(next.get(), "the next clip was made");
            assertEquals(1, fake.videoAsked.get(), "the stopped clip's set wasn't asked of the provider");
        }
    }

    /** The provider the engines made, once they are made. */
    volatile Fake fake;

    /** The embedding model the fake runs: a GGUF whose header says so, which faked() starts the engines with. */
    String embedding() { return dir.resolve("e5-embed.gguf").toString(); }

    /** The reranker the fake runs: a GGUF whose header's pooling type says so (rank), which faked() starts the engines with. */
    String reranker() { return dir.resolve("scorer.gguf").toString(); }

    /**
     * Engines over the fake provider, with a model for each route "downloaded" (files of a header), and started with
     * {@link #embedding} after these models.
     */
    ProviderEngines faked(List<String> models, Consumer<String> log) throws Exception { return faked(models, log, false); }

    /** {@link #faked(List, Consumer)}, letting requests name any model (downloaded on first use) when allowDownloads. */
    ProviderEngines faked(List<String> models, Consumer<String> log, boolean allowDownloads) throws Exception {
        return faked(hub(), models, log, allowDownloads, PullListener.NONE);
    }

    /** {@link #faked(List, Consumer, boolean)} over {@code hub}, its downloads told to {@code pulls}. */
    ProviderEngines faked(FornaxHub hub, List<String> models, Consumer<String> log, boolean allowDownloads,
            PullListener pulls) throws Exception {
        downloaded("qwen3-0.6b", "flux2-klein", "kokoro", "whisper-base.en");
        gguf("e5-embed.gguf", "general.architecture", "bert", "bert.pooling_type", 2L);
        gguf("scorer.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L);
        models = java.util.stream.Stream.concat(models.stream(), java.util.stream.Stream.of(embedding(), reranker())).toList();
        LocalProvider.Factory factory = (config, shared) -> fake = new Fake(shared);
        return new ProviderEngines(settings(hub, models, 0, 1, pulls, log, allowDownloads),
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory));
    }

    /**
     * A pinned model that fails keeps its pin, and a request then loads it again with the size it was pinned with, not
     * the default: a pin's size is the one it holds of the pin cap. No saved pins here (an application's in-process
     * pin), so only the pool knows that size.
     */
    @Test void aPinnedModelThatFailedIsLoadedAgainWithItsSize() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            assertEquals(4096, e.manage("qwen3-0.6b", LocalProvider.Action.PIN, 4096).contextLength());
            fake.engines.getLast().broken = true;
            assertEquals(Fake.REPLY, e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
            assertEquals(List.of("CHAT:qwen3-0.6b@4096", "CHAT:qwen3-0.6b@4096"),
                    fake.contexts.stream().filter(c -> c.startsWith("CHAT:")).toList(), "loaded again with its size");
            assertTrue(e.pinned("qwen3-0.6b"));
            assertEquals(4096, e.models().stream().filter(m -> m.id().equals("qwen3-0.6b")).findFirst().orElseThrow()
                    .contextLength());
        }
    }

    /**
     * {@code loaded} is the pool's: false for a name that names nothing and for a model not loaded, true while its load is
     * under way and once it is loaded, and false again once it is unloaded.
     */
    @Test void loadedIsTrueWhileLoadingAndOnceLoaded() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            assertFalse(e.loaded("no-such-model"));
            assertFalse(e.loaded("qwen3-0.6b"), "not loaded yet");
            var gate = new CountDownLatch(1);
            fake.loadGate = gate;
            try {
                var loading = CompletableFuture.supplyAsync(() -> e.manage("qwen3-0.6b", LocalProvider.Action.LOAD));
                assertTrue(fake.loadStarted.await(10, TimeUnit.SECONDS));
                assertTrue(e.loaded("qwen3-0.6b"), "loading");
                gate.countDown();
                loading.get(10, TimeUnit.SECONDS);
            } finally { gate.countDown(); }
            assertTrue(e.loaded("qwen3-0.6b"), "loaded");
            assertFalse(e.loaded("no-such-model"));
            e.manage("qwen3-0.6b", LocalProvider.Action.UNLOAD);
            assertFalse(e.loaded("qwen3-0.6b"), "unloaded");
        }
    }

    /**
     * With a gate, a reference and a path to its file in the Hub cache share one pooled model, keyed by the name that
     * leased it first ({@link LocalRuntime#poolKey}): {@code loaded}, {@code pinned} and the listing find it by either
     * name.
     */
    @Test void underAGateTwoNamesForOneFileAreLoadedAndPinnedAlike() throws Exception {
        String ref = "someone/Chat-GGUF:c-Q8_0.gguf";
        String path = cachedGguf("someone/Chat-GGUF", "c-Q8_0.gguf", "general.architecture", "qwen3",
                "tokenizer.ggml.model", "gpt2").toString();
        try (var e = faked(List.of(), s -> {}, true)) {
            e.runtime().gate((model, kind) -> {});
            e.manage(ref, LocalProvider.Action.PIN, 0);
            assertTrue(e.manage(path, LocalProvider.Action.LOAD, 0).pinned(), "listed as the pinned model it shares");
            assertEquals(1, e.runtime().pool().entries().size(), "one pooled model: " + e.runtime().pool().entries());
            for (String name : List.of(ref, path)) {
                assertTrue(e.loaded(name), "loaded, by " + name);
                assertTrue(e.pinned(name), "pinned, by " + name);
            }
        }
    }

    /**
     * A model that failed, still in the pool, isn't held to the size it was loaded with: a load with another size
     * loads it again with that one, as the pool would, rather than being refused for the dead model's.
     */
    @Test void aSizedLoadOfAFailedModelLoadsItAgainWithThatSize() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            assertEquals(4096, e.manage("qwen3-0.6b", LocalProvider.Action.LOAD, 4096).contextLength());
            fake.engines.getLast().broken = true;
            assertEquals(8192, e.manage("qwen3-0.6b", LocalProvider.Action.LOAD, 8192).contextLength());
            assertEquals(List.of("CHAT:qwen3-0.6b@4096", "CHAT:qwen3-0.6b@8192"),
                    fake.contexts.stream().filter(c -> c.startsWith("CHAT:")).toList());
        }
    }

    static final Engines.ImageJob JOB = new Engines.ImageJob("a kiln", 64, 64, 1, null, 0, 1);
    static final Audio AUDIO = Audio.ofMono(new float[1600], 16000);

    /**
     * Every route's engine call goes to a provider, whose models are kept in the runtime's pool: one pool and one
     * budget, and nothing loaded by the engines themselves. The listing reads the pool the models were loaded in.
     */
    @Test void everyRouteRunsOnTheProvidersOverTheRuntimesPool() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            List<String> streamed = new CopyOnWriteArrayList<>();
            assertEquals(Fake.REPLY, e.chat("qwen3-0.6b", "{}", false, false, streamed::add, new Stopper(), LoadListener.NONE));
            assertEquals(List.of("Hi."), streamed);
            var embedded = e.embed(embedding(), List.of("a", "b"));
            assertEquals(2, embedded.vectors().length);
            assertEquals(3, embedded.tokens());
            assertArrayEquals(new byte[] {1}, e.images("flux2-klein", JOB).getFirst().png());
            assertEquals(24000, e.speak("kokoro", "Hi", null, 0).sampleRate());
            assertEquals("Hi.", e.transcribe("whisper-base.en", AUDIO, "en", null).text().strip());
            assertEquals(List.of(1, 0), e.rerank(reranker(), "a kiln", List.of("a", "b")).scores().stream()
                    .map(org.fornax4j.Scored::index).toList());
            List<String> keys = List.of("CHAT:qwen3-0.6b", "EMBEDDING:" + embedding(), "IMAGE:flux2-klein", "SPEECH:kokoro",
                    "TRANSCRIPTION:whisper-base.en", "RERANK:" + reranker());
            assertEquals(keys, fake.loaded);
            ModelPool pool = e.runtime().pool();
            assertEquals(Set.copyOf(keys), pool.entries().stream().filter(ModelPool.Entry::loaded).map(ModelPool.Entry::key)
                    .collect(java.util.stream.Collectors.toSet()));
            assertTrue(e.models().stream().anyMatch(m -> m.id().equals("qwen3-0.6b") && m.loaded()), "listed from that pool");
            assertEquals(EnumSet.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK, Capability.IMAGE,
                    Capability.SPEECH, Capability.TRANSCRIPTION, Capability.STEMS, Capability.SONG, Capability.VIDEO, Capability.DETECTION),
                    e.runtime().leasable(), "every use leases from a provider");
        }
    }

    /**
     * A chat that loads its model tells its listener, before the engine runs: what a stream's load comments say. One on
     * the model loaded already, and one that doesn't stream, tell it nothing.
     */
    @Test void aChatThatLoadsItsModelSaysSo() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            List<String> told = new CopyOnWriteArrayList<>();
            var loads = LoadListener.of(() -> told.add("loading " + fake.loaded), took -> told.add("loaded " + fake.loaded));
            assertEquals(Fake.REPLY, e.chat("qwen3-0.6b", "{}", false, false, told::add, new Stopper(), loads));
            assertEquals(List.of("loading []", "loaded [CHAT:qwen3-0.6b]", "Hi."), told, "before the load, after it, then the reply");
            told.clear();
            assertEquals(Fake.REPLY, e.chat("qwen3-0.6b", "{}", false, false, told::add, new Stopper(), loads));
            assertEquals(List.of("Hi."), told, "loaded already");
        }
    }

    /** A chat's Stopper reaches the provider: a stop (a client that has gone) ends the engine's run, with its reply. */
    @Test void aStopEndsTheChatUnderWay() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            fake.block = true;
            Stopper stop = new Stopper();
            var running = CompletableFuture.supplyAsync(() -> e.chat("qwen3-0.6b", "{}", false, false, null, stop, LoadListener.NONE));
            assertTrue(fake.started.await(10, TimeUnit.SECONDS));
            stop.stop();
            assertEquals(Fake.REPLY, running.get(10, TimeUnit.SECONDS));
        }
    }

    /** A chat of the fake's model on a thread of {@code pool}'s, as a request's on its own. */
    static CompletableFuture<String> chatting(java.util.concurrent.ExecutorService pool, ProviderEngines e, Stopper stop,
                                              LoadListener loads) {
        return CompletableFuture.supplyAsync(() -> e.chat("qwen3-0.6b", "{}", false, false, null, stop, loads), pool);
    }

    /** {@link #chatting}, at batch class ({@link org.fornax4j.api.Priority#where}): it waits for the GPU's batch turn. */
    static CompletableFuture<String> batchChat(java.util.concurrent.ExecutorService pool, ProviderEngines e, Stopper stop) {
        return CompletableFuture.supplyAsync(() -> org.fornax4j.api.Priority.where(org.fornax4j.api.Priority.BATCH,
                () -> e.chat("qwen3-0.6b", "{}", false, false, null, stop, LoadListener.NONE)), pool);
    }

    /** Told when the chat waits its turn for its model ({@link LoadListener#waiting}). */
    static LoadListener queued(CountDownLatch told) {
        return new LoadListener.Forwarding(LoadListener.NONE) {
            @Override public void waiting() { told.countDown(); }
        };
    }

    /** The failure a chat ended with, waited for at most 5 seconds: one still waiting fails the test. */
    static Throwable failure(CompletableFuture<String> chat) {
        return assertThrows(ExecutionException.class, () -> chat.get(5, TimeUnit.SECONDS)).getCause();
    }

    /**
     * Holds the GPU's batch turn, on a thread of {@code pool}'s, until {@code release} opens (or a minute has gone):
     * batch work then waits for it. Returns once it holds it.
     */
    static void holdBatchTurn(java.util.concurrent.ExecutorService pool, CountDownLatch release) throws Exception {
        var holding = new CountDownLatch(1);
        pool.execute(() -> {
            try (var t = org.fornax4j.gpu.GpuGate.of("0").enter(org.fornax4j.gpu.WorkClass.BATCH, "a test's batch work")) {
                holding.countDown();
                release.await(60, TimeUnit.SECONDS);   // well past any wait a test makes: a waiter leaves only if stopped
            } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
        });
        assertTrue(holding.await(10, TimeUnit.SECONDS));
    }

    /** Waits until the process's gate has this many batch calls waiting for the batch turn. */
    static void awaitBatchWaiting(int n) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (org.fornax4j.gpu.GpuGate.of("0").stats().batchWaiting() != n) {
            assertTrue(System.nanoTime() < deadline, "never " + n + " waiting: " + org.fornax4j.gpu.GpuGate.of("0").stats());
            Thread.sleep(5);
        }
    }

    /**
     * A batch chat waiting for the GPU's batch turn whose client has gone leaves the queue at once, and is never run:
     * its model is given back for the chat behind it, which runs once the turn is free (#1054).
     */
    @Test void aChatStoppedWhileItWaitsForTheGpuLeavesTheQueueAndIsNeverRun() throws Exception {
        var pool = java.util.concurrent.Executors.newCachedThreadPool();
        var release = new CountDownLatch(1);
        try (var e = faked(List.of(), s -> {})) {
            holdBatchTurn(pool, release);
            Stopper gone = new Stopper();
            var waiting = batchChat(pool, e, gone);
            awaitBatchWaiting(1);
            var staying = batchChat(pool, e, new Stopper());
            gone.stop();
            assertInstanceOf(CancellationException.class, failure(waiting), "it left the GPU's queue, the turn still held");
            awaitBatchWaiting(1);   // the chat behind it, its model given back
            release.countDown();
            assertEquals(Fake.REPLY, staying.get(10, TimeUnit.SECONDS), "the chat whose client stayed runs");
            assertEquals(1, fake.chats.get(), "the one whose client had gone never ran");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * A chat waiting for a serial model in use whose client has gone is never run once its turn comes: the model is
     * given straight back, its prompt unread, and the chat behind it runs (#1054).
     */
    @Test void aChatStoppedWhileItWaitsForABusyModelIsNeverRun() throws Exception {
        var pool = java.util.concurrent.Executors.newCachedThreadPool();
        try (var e = faked(List.of(), s -> {})) {
            fake.block = true;
            var first = chatting(pool, e, new Stopper(), LoadListener.NONE);
            assertTrue(fake.started.await(10, TimeUnit.SECONDS));
            stoppedWhileQueued(pool, e, first, 1);
        } finally {
            fake.block = false;
            pool.shutdownNow();
        }
    }

    /**
     * The same on a model with slots, as llama.cpp's with --parallel: a chat waiting for a slot, all of them busy, whose
     * client has gone is never run once a slot is free, and the chat behind it runs (#1054).
     */
    @Test void aChatStoppedWhileItWaitsForASlotIsNeverRun() throws Exception {
        var pool = java.util.concurrent.Executors.newCachedThreadPool();
        try (var e = faked(List.of(), s -> {})) {
            fake.chatSlots = 2;
            fake.block = true;
            var first = chatting(pool, e, new Stopper(), LoadListener.NONE);
            var second = chatting(pool, e, new Stopper(), LoadListener.NONE);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (fake.chats.get() < 2) {
                assertTrue(System.nanoTime() < deadline, "both slots never busy");
                Thread.sleep(5);
            }
            stoppedWhileQueued(pool, e, CompletableFuture.allOf(first, second).thenApply(v -> first.join()), 2);
        } finally {
            fake.block = false;
            pool.shutdownNow();
        }
    }

    /**
     * With {@code busy} chats running and blocked, one chat whose client goes while it waits for the model, and one
     * behind it whose client stays: once the running ones end, the one gone has never run and the other has.
     */
    void stoppedWhileQueued(java.util.concurrent.ExecutorService pool, ProviderEngines e, CompletableFuture<String> running,
                            int busy) throws Exception {
        var goneQueued = new CountDownLatch(1);
        var stayingQueued = new CountDownLatch(1);
        Stopper gone = new Stopper();
        var waiting = chatting(pool, e, gone, queued(goneQueued));
        assertTrue(goneQueued.await(10, TimeUnit.SECONDS), "it waits for the model");
        var staying = chatting(pool, e, new Stopper(), queued(stayingQueued));
        assertTrue(stayingQueued.await(10, TimeUnit.SECONDS));
        gone.stop();
        fake.block = false;
        assertEquals(Fake.REPLY, running.get(10, TimeUnit.SECONDS));
        assertEquals(Fake.REPLY, staying.get(10, TimeUnit.SECONDS), "the chat whose client stayed runs");
        assertInstanceOf(CancellationException.class, failure(waiting));
        assertEquals(busy + 1, fake.chats.get(), "the one whose client had gone never ran");
    }

    /** A chat whose client had gone before its model was leased (as it was downloaded) loads nothing for it (#1054). */
    @Test void aChatStoppedBeforeItsModelIsLeasedLoadsNothing() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            Stopper gone = new Stopper();
            gone.stop();
            int loaded = fake.loaded.size();
            assertThrows(CancellationException.class,
                    () -> e.chat("qwen3-0.6b", "{}", false, false, null, gone, LoadListener.NONE));
            assertEquals(loaded, fake.loaded.size(), "nothing loaded for it");
            assertEquals(0, fake.chats.get(), "never run");
        }
    }

    /**
     * With a gate, a chat whose client had gone before its lease is decided on to run once by its provider, and leases
     * nothing.
     */
    @Test void aGatedChatStoppedBeforeItsLeaseIsDecidedOnOnceAndLeasesNothing() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            List<org.fornax4j.Gate.Kind> runs = new java.util.concurrent.CopyOnWriteArrayList<>();
            e.runtime().gate((model, kind) -> { if (kind == org.fornax4j.Gate.Kind.RUN) runs.add(kind); });
            Stopper gone = new Stopper();
            gone.stop();
            int loaded = fake.loaded.size();
            assertThrows(CancellationException.class, () -> fake.chatJson("qwen3-0.6b", "{}", null, gone, LoadListener.NONE));
            assertEquals(1, runs.size(), "decided on once");
            assertEquals(loaded, fake.loaded.size(), "nothing loaded for it");
            assertTrue(e.runtime().pool().entries().isEmpty(), "nothing leased: " + e.runtime().pool().entries());
            assertEquals(0, fake.chats.get(), "never run");
        }
    }

    /**
     * With a gate, each chat around a busy model is decided on to run once by its provider, the one whose client goes
     * while it waits as well (its lease checked against that decision, not decided again), and that one never runs.
     */
    @Test void aGatedChatStoppedWhileItWaitsForABusyModelIsDecidedOnOnce() throws Exception {
        var pool = java.util.concurrent.Executors.newCachedThreadPool();
        try (var e = faked(List.of(), s -> {})) {
            List<org.fornax4j.Gate.Kind> runs = new java.util.concurrent.CopyOnWriteArrayList<>();
            e.runtime().gate((model, kind) -> { if (kind == org.fornax4j.Gate.Kind.RUN) runs.add(kind); });
            fake.block = true;
            var first = CompletableFuture.supplyAsync(() -> fake.chatJson("qwen3-0.6b", "{}", null, new Stopper(),
                    LoadListener.NONE), pool);
            assertTrue(fake.started.await(10, TimeUnit.SECONDS));
            var queued = new CountDownLatch(1);
            Stopper gone = new Stopper();
            var waiting = CompletableFuture.supplyAsync(() -> fake.chatJson("qwen3-0.6b", "{}", null, gone,
                    queued(queued)), pool);
            assertTrue(queued.await(10, TimeUnit.SECONDS), "it waits for the model");
            gone.stop();
            fake.block = false;
            assertEquals(Fake.REPLY, first.get(10, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, failure(waiting));
            assertEquals(1, fake.chats.get(), "the one whose client had gone never ran");
            assertEquals(2, runs.size(), "each chat decided on once");
        } finally {
            fake.block = false;
            pool.shutdownNow();
        }
    }

    /**
     * End to end: a streamed batch chat whose client hangs up while it waits for the GPU leaves the gate's queue, and
     * is never run (#1054).
     */
    @Test void aStreamedChatWhoseClientHasGoneLeavesTheGpuQueue() throws Exception {
        Sse.keepAliveMillis = 50;
        var pool = java.util.concurrent.Executors.newCachedThreadPool();
        var release = new CountDownLatch(1);
        try (var e = faked(List.of(), s -> {});
             var server = FornaxServer.builder().port(0).engines(e).log(s -> {}).build().start()) {
            holdBatchTurn(pool, release);
            try (var s = new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), server.port())) {
                byte[] body = "{\"model\": \"qwen3-0.6b\", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                var out = s.getOutputStream();
                out.write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\n"
                        + org.fornax4j.api.Priority.HEADER + ": batch\r\nContent-Type: application/json\r\nContent-Length: "
                        + body.length + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                awaitBatchWaiting(1);
                assertTrue(s.getInputStream().read(new byte[200]) > 0, "the stream started: a keep-alive as it waits");
            }   // and the client hangs up while the chat waits for the GPU
            awaitBatchWaiting(0);   // the server found it gone, and it left the queue with the turn still held
            assertTrue(org.fornax4j.gpu.GpuGate.of("0").stats().batchRunning(), "the turn still held");
            assertEquals(0, fake.chats.get(), "not run in the turn");
            release.countDown();
            Thread.sleep(200);
            assertEquals(0, fake.chats.get(), "never run");
        } finally {
            release.countDown();
            pool.shutdownNow();
            Sse.keepAliveMillis = 3_000;
        }
    }

    /**
     * The engine's chat failures reach the server with their code: a prompt longer than the context is OpenAI's
     * context_length_exceeded, a bad schema a plain 400, any other the engine's own exception (a 500, or a 503 for a
     * model that failed), and a client that went away the CancellationException the route answers with 499.
     */
    @Test void theEnginesChatFailuresAreTheServersErrors() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            fake.failure = new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192");
            ApiError tooLong = assertThrows(ApiError.class, () -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
            assertEquals(400, tooLong.status);
            assertEquals("context_length_exceeded", tooLong.code);
            assertEquals("messages", tooLong.param);
            assertEquals("prompt (9000 tokens) exceeds context 8192", tooLong.getMessage());
            fake.failure = new IllegalStateException("llama chat failed (rc=6): bad schema");
            ApiError schema = assertThrows(ApiError.class, () -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
            assertEquals(400, schema.status);
            assertNull(schema.code);
            assertNull(schema.param);
            assertEquals("bad schema", schema.getMessage());
            var other = new IllegalStateException("llama chat failed (rc=3): llama_process failed: 1");
            fake.failure = other;
            assertSame(other, assertThrows(IllegalStateException.class, () -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE)));
            var failed = new ModelFailedException("the model failed (rc=17): the GPU device was lost");
            fake.failure = failed;
            assertSame(failed, assertThrows(ModelFailedException.class, () -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE)));
            var gone = new java.util.concurrent.CancellationException("the client has gone");
            fake.failure = gone;
            assertSame(gone, assertThrows(java.util.concurrent.CancellationException.class,
                    () -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE)));
        }
    }

    /**
     * The language engine's check before a chat: a refusal of the model is a 400 on model, of the request's images a 400
     * on messages, before the chat (or a stream) starts; and a chat with images is checked as checkChat checks it.
     */
    @Test void theLanguageEnginesCheckIsMappedToItsField() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            fake.refusal = new ModelRefusedException(new IllegalArgumentException("qwen3-0.6b is a vision model"));
            assertEquals("model", assertThrows(ApiError.class, () -> e.checkChat("qwen3-0.6b", false, false)).param);
            fake.refusal = new IllegalArgumentException("qwen3-0.6b takes no images");
            ApiError images = assertThrows(ApiError.class, () -> e.chat("qwen3-0.6b", "{}", true, false, null, new Stopper(), LoadListener.NONE));
            assertEquals(400, images.status);
            assertEquals("messages", images.param);
            assertEquals("qwen3-0.6b takes no images", images.getMessage());
            assertEquals(List.of(), fake.loaded, "refused before it loaded");
        }
    }

    /**
     * A model the language engine won't load for the request (jitllm's provider refuses a file it has no model for, rc=7,
     * as the lookup refuses one) is a 400 on model, for chat and embeddings, as when the server loaded it itself; any
     * other load failure is the engine's own (a 500), not read for a code as a chat's failure is.
     */
    @Test void aModelTheLanguageEngineWontLoadIsA400OnModel() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            fake.loadFailure = new IllegalArgumentException("qwen3-0.6b: unsupported architecture qwen3vl");
            ApiError chat = assertThrows(ApiError.class, () -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
            assertEquals(400, chat.status);
            assertEquals("model", chat.param);
            assertEquals("qwen3-0.6b: unsupported architecture qwen3vl", chat.getMessage());
            ApiError embed = assertThrows(ApiError.class, () -> e.embed(embedding(), List.of("a")));
            assertEquals(400, embed.status);
            assertEquals("model", embed.param);
            var engine = new IllegalStateException("jitllm ran out of GPU memory");
            fake.loadFailure = engine;
            assertSame(engine, assertThrows(IllegalStateException.class, () -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE)));
        }
    }

    /**
     * A text the engine refuses is a 400 on input with the provider's message, the engine's without its "(rc=N)", which
     * the server's log keeps; a model that failed is the engine's exception (a 503), and isn't logged as a refusal.
     */
    @Test void anEmbeddingTheEngineRefusesIsA400WithTheCodeInTheLog() throws Exception {
        List<String> logged = new CopyOnWriteArrayList<>();
        try (var e = faked(List.of(), logged::add)) {
            // as fornax-llama's provider throws it: the engine's message without its code, the engine's as its cause
            var engine = new IllegalStateException("llama embed failed (rc=2): input is too long for the context");
            fake.failure = new IllegalArgumentException("input is too long for the context", engine);
            ApiError x = assertThrows(ApiError.class, () -> e.embed(embedding(), List.of("a")));
            assertEquals(400, x.status);
            assertEquals("input", x.param);
            assertNull(x.code);
            assertEquals("input is too long for the context", x.getMessage());
            assertTrue(logged.contains("embeddings refused: llama embed failed (rc=2): input is too long for the context"), logged.toString());
            var failed = new ModelFailedException("the model failed (rc=17): the GPU device was lost");
            fake.failure = failed;
            assertSame(failed, assertThrows(ModelFailedException.class, () -> e.embed(embedding(), List.of("a"))));
            assertEquals(1, logged.stream().filter(l -> l.startsWith("embeddings refused")).count(), logged.toString());
        }
    }


    /**
     * A reranker is for reranking alone: chat and embeddings refuse it as a 400 on model, as reranking refuses a chat or
     * embedding model, before anything loads; a name that names nothing is a 404. Listed as a reranker, its default the
     * reranker the server was started with.
     */
    @Test void aRerankerIsOnlyForReranking() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            for (var call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.chat(reranker(), "{}", false, false, null, new Stopper(), LoadListener.NONE),
                    () -> e.checkChat(reranker(), false, false),
                    () -> e.embed(reranker(), List.of("a")),
                    () -> e.rerank("qwen3-0.6b", "q", List.of("a")),
                    () -> e.rerank(embedding(), "q", List.of("a")))) {
                ApiError refused = assertThrows(ApiError.class, call);
                assertEquals(400, refused.status);
                assertEquals("model", refused.param);
            }
            assertEquals(404, assertThrows(ApiError.class, () -> e.rerank("nobody/nothing-GGUF:Q8_0", "q", List.of("a"))).status);
            assertEquals(List.of(), fake.loaded, "refused before anything loaded");
            assertEquals("rerank", listedKind(e, reranker()));
            assertEquals(reranker(), e.defaultModel(Capability.RERANK));
        }
        try (var e = engines(false)) {
            assertEquals(ProviderEngines.RERANK, e.defaultModel(Capability.RERANK), "the catalogue's, as for embeddings");
        }
    }

    /**
     * The catalogue's reranker is known by name (#745), as the embedding models are: {@code "model":
     * "qwen3-reranker-0.6b"} on the rerank route finds its pinned file (here in a model folder), in any case, loads it
     * for reranking alone and lists it as a reranker; chat refuses it before anything loads. Where nothing reranks
     * (jitllm), a download of it by that name is refused before anything downloads, as one of a reranker's reference is.
     */
    @Test void theCataloguesRerankerIsFoundByName() throws Exception {
        Files.createDirectories(dir.resolve("models"));
        Files.write(dir.resolve("models/qwen3-reranker-0.6b-q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L));
        try (var e = faked(List.of(), s -> {})) {
            assertEquals(Capability.RERANK, e.use("Qwen3-Reranker-0.6B"));
            assertEquals(List.of(1, 0), e.rerank("Qwen3-Reranker-0.6B", "a kiln", List.of("a", "b")).scores().stream()
                    .map(org.fornax4j.Scored::index).toList());
            assertEquals(List.of("RERANK:qwen3-reranker-0.6b"), fake.loaded);
            assertEquals("rerank", listedKind(e, "qwen3-reranker-0.6b"));
            assertEquals(List.of("rerank"), e.models().stream().filter(m -> m.id().equals("qwen3-reranker-0.6b"))
                    .findFirst().orElseThrow().capabilities());
            ApiError chat = assertThrows(ApiError.class,
                    () -> e.chat("qwen3-reranker-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
            assertEquals(400, chat.status);
            assertEquals("model", chat.param);
        }
        LocalProvider.Factory language = (config, shared) -> fake = new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING));
        LocalProvider.Factory rest = (config, shared) -> new Fake(shared, EnumSet.of(Capability.IMAGE, Capability.SPEECH,
                Capability.TRANSCRIPTION, Capability.STEMS));
        try (var e = new ProviderEngines(settings(hub(), List.of(), 0, 1, PullListener.NONE, s -> {}, true),
                FornaxServer.LanguageEngine.JITLLM, List.of(language, rest))) {
            ApiError refused = assertThrows(ApiError.class, () -> e.download("Qwen3-Reranker-0.6B"));
            assertEquals(400, refused.status);
            assertEquals("model", refused.param);
            assertTrue(refused.getMessage().startsWith("qwen3-reranker-0.6b is a reranker, and this server's language engine"
                    + " doesn't rerank"), refused.getMessage());
        }
    }

    /** A stems.cpp GGUF as HTDemucs' header has it, in the test's directory. */
    Path htdemucs() throws Exception {
        return gguf("htdemucs-42M-v1.0-F32.gguf", "general.architecture", "htdemucs", "general.name", "htdemucs",
                "stems.model", "htdemucs", "stems.samplerate", 44100, "stems.audio_channels", 2);
    }

    /**
     * Stem separation runs on the provider for it, its model found and leased as every route's is, keyed for stem
     * separation in the one pool, listed as a stems model, and the default for a request that names none; audio the
     * engine refuses is a 400 on file.
     */
    @Test void stemsRunOnTheStemSeparationProvider() throws Exception {
        String demucs = htdemucs().toString();
        try (var e = faked(List.of(demucs), s -> {})) {
            Audio song = Audio.ofMono(new float[] {0.5f, -0.25f, 0.125f}, 44100);
            var stems = e.separate(demucs, song);
            assertEquals(List.of("a", "b"), stems.names());
            assertArrayEquals(song.left(), stems.get("a").left());
            assertEquals(44100, stems.sampleRate());
            assertEquals(List.of("STEMS:" + demucs), fake.loaded);
            assertEquals("stems", listedKind(e, demucs));
            assertEquals(List.of("stems"), e.models().stream().filter(m -> m.id().equals(demucs)).findFirst().orElseThrow().capabilities());
            assertEquals(demucs, e.defaultModel(Capability.STEMS));
            ApiError empty = assertThrows(ApiError.class, () -> e.separate(demucs, Audio.ofMono(new float[0], 44100)));
            assertEquals(400, empty.status);
            assertEquals("file", empty.param);
        }
        try (var e = engines(false)) {
            assertNull(e.defaultModel(Capability.STEMS), "none downloaded by default");
        }
    }

    /**
     * A stems model is for stem separation alone: every other route refuses it as a 400 on model, and stem separation a
     * chat model, a reranker or an embedding model, before anything loads; a name that names nothing is a 404.
     */
    @Test void aStemsModelIsOnlyForStemSeparation() throws Exception {
        String demucs = htdemucs().toString();
        try (var e = faked(List.of(), s -> {})) {
            for (var call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.chat(demucs, "{}", false, false, null, new Stopper(), LoadListener.NONE),
                    () -> e.checkChat(demucs, false, false),
                    () -> e.embed(demucs, List.of("a")),
                    () -> e.rerank(demucs, "q", List.of("a")),
                    () -> e.transcribe(demucs, AUDIO, null, null),
                    () -> e.separate("qwen3-0.6b", AUDIO),
                    () -> e.separate(reranker(), AUDIO),
                    () -> e.separate(embedding(), AUDIO),
                    () -> e.separate("whisper-base.en", AUDIO))) {
                ApiError refused = assertThrows(ApiError.class, call);
                assertEquals(400, refused.status, refused.getMessage());
                assertEquals("model", refused.param, refused.getMessage());
            }
            assertEquals(404, assertThrows(ApiError.class, () -> e.separate("nobody/nothing-GGUF:Q8_0", AUDIO)).status);
            assertEquals(List.of(), fake.loaded, "refused before anything loaded");
        }
    }

    /** A song provider for one engine's sets, as fornax-acestep's and fornax-yue2's are: it says which it loaded, and makes a second of the request's seed. */
    static final class Singer extends InProcessProvider implements Songs {
        final List<String> loaded = new CopyOnWriteArrayList<>();

        Singer(Shared shared, String engine) { super(shared, EnumSet.of(Capability.SONG), Set.of(engine)); }

        @Override protected Model model(String id, Set<Capability> traits) { return null; }
        @Override protected AutoCloseable load(Found f) { loaded.add(f.key()); return () -> {}; }
        @Override protected void stop(AutoCloseable model) {}

        /** What the engine throws for a request, as acestep.cpp and yue2.cpp refuse one they can't make; null for none. */
        volatile RuntimeException refusal;

        @Override public Audio song(String model, Songs.Request r) {
            return call(model, Capability.SONG, m -> {
                if (refusal != null) throw refusal;
                return Audio.ofMono(new float[] {r.seed()}, 48000);
            });
        }
    }

    Singer ace, yue;

    /** {@link #faked}, with a song provider for each song engine: ACE-Step's first, as the server makes them. */
    ProviderEngines sung(List<String> models) throws Exception {
        downloaded("qwen3-0.6b", "flux2-klein", "ace-step-turbo", "ace-step", "yue2");
        LocalProvider.Factory rest = (config, shared) -> fake = new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING,
                Capability.RERANK, Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION, Capability.STEMS));
        LocalProvider.Factory aceStep = (config, shared) -> ace = new Singer(shared, "acestep.cpp");
        LocalProvider.Factory yue2 = (config, shared) -> yue = new Singer(shared, "yue2.cpp");
        return new ProviderEngines(settings(hub(), models, 0, 1, PullListener.NONE, s -> {}, false),
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of(rest, aceStep, yue2));
    }

    static final Songs.Request SONG = new Songs.Request("folk", null, 1, 7, null);

    /**
     * A song runs on the provider for its set's engine, ACE-Step's or YuE2's, its model found and leased as every
     * route's is, keyed for songs in the one pool, listed as a song model, and the default for a request that names
     * none only where the server was started with one.
     */
    @Test void songsRunOnTheProviderForTheirSetsEngine() throws Exception {
        try (var e = sung(List.of("yue2"))) {
            assertEquals(7f, e.song("ace-step-turbo", SONG).left()[0]);
            assertEquals(7f, e.song("yue2", SONG).left()[0]);
            assertEquals(7f, e.song("song:yue2-3b", SONG).left()[0], "by its alias, as the same model");
            assertEquals(List.of("SONG:ace-step-turbo"), ace.loaded);
            assertEquals(List.of("SONG:yue2"), yue.loaded);
            assertEquals(List.of(), fake.loaded);
            assertEquals("song", listedKind(e, "ace-step"));
            assertEquals(List.of("song"), e.models().stream().filter(m -> m.id().equals("yue2")).findFirst().orElseThrow().capabilities());
            assertEquals("yue2", e.defaultModel(Capability.SONG));
        }
        try (var e = sung(List.of())) {
            assertNull(e.defaultModel(Capability.SONG), "none by default: song models are large");
        }
    }

    /**
     * A song model is for songs alone: every other route refuses it as a 400 on model, and songs a chat, image, speech
     * or stems model, or a reference or path (a song is a catalogue set), before anything loads.
     */
    @Test void aSongModelIsOnlyForSongs() throws Exception {
        String demucs = htdemucs().toString();
        try (var e = sung(List.of())) {
            for (var call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> e.chat("ace-step", "{}", false, false, null, new Stopper(), LoadListener.NONE),
                    () -> e.images("yue2", JOB),
                    () -> e.speak("ace-step", "Hi", null, 0),
                    () -> e.transcribe("yue2", AUDIO, null, null),
                    () -> e.separate("ace-step", AUDIO),
                    () -> e.song("qwen3-0.6b", SONG),
                    () -> e.song("flux2-klein", SONG),
                    () -> e.song("kokoro", SONG),
                    () -> e.song(demucs, SONG),
                    () -> e.song("someone/song-GGUF:Q8_0", SONG))) {
                ApiError refused = assertThrows(ApiError.class, call);
                assertEquals(400, refused.status, refused.getMessage());
                assertEquals("model", refused.param, refused.getMessage());
            }
            assertEquals(List.of(), ace.loaded, "refused before anything loaded");
            assertEquals(List.of(), yue.loaded);
            assertEquals(List.of(), fake.loaded);
        }
    }

    /**
     * A request the song engine refuses (its FORNAX_ENGINE_INVALID, an IllegalArgumentException) is the client's fault,
     * a 400, not a 500.
     */
    @Test void aSongTheEngineRefusesIsA400() throws Exception {
        try (var e = sung(List.of())) {
            yue.refusal = new IllegalArgumentException("lyrics too long for the model's sequence");
            ApiError refused = assertThrows(ApiError.class, () -> e.song("yue2", SONG));
            assertEquals(400, refused.status, refused.getMessage());
            assertEquals("lyrics too long for the model's sequence", refused.getMessage());
            assertNull(refused.code);
        }
    }

    /**
     * A prompt and lyrics longer than the song engine's LM's context (lm_context_full, a ContextFullException) is a 400
     * with OpenAI's context_length_exceeded, as chat's prompt too long is, on either engine, with the provider's message
     * as it is (the engine's providers name the limit there: #557), so that a client reads what an in-process caller
     * does; any other failure is the engine's own, a 500.
     */
    @Test void aSongLongerThanTheLmsContextIsA400ContextLengthExceeded() throws Exception {
        try (var e = sung(List.of())) {
            for (Singer singer : List.of(ace, yue)) {
                String said = "the prompt is longer than the language model's context: " + (singer == ace ? "ACE-Step's" : "YuE2's") + " limit";
                singer.refusal = new org.fornax4j.ContextFullException(said);
                ApiError full = assertThrows(ApiError.class, () -> e.song(singer == ace ? "ace-step-turbo" : "yue2", SONG));
                assertEquals(400, full.status);
                assertEquals("context_length_exceeded", full.code);
                assertNull(full.param, "the prompt and lyrics together: no one field");
                assertEquals(said, full.getMessage());
            }
            var other = new IllegalStateException("fornax_yue2_run failed (rc=2): pipeline_generate failed (see stderr)");
            yue.refusal = other;
            assertSame(other, assertThrows(IllegalStateException.class, () -> e.song("yue2", SONG)));
        }
    }

    /**
     * A request YuE2's provider refuses (Yue2Model.checked: here a prompt with half a surrogate pair) is a 400 with its
     * message before the set is downloaded: by song as by checkSong, over an offline hub that can't download it. One it
     * takes gets as far as the download, which fails.
     */
    @Test void aSongYue2RefusesIsA400BeforeItsSetDownloads() throws Exception {
        LocalProvider.Factory rest = (config, shared) -> fake = new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING,
                Capability.RERANK, Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION, Capability.STEMS));
        try (var e = new ProviderEngines(settings(hub(), List.of("yue2"), 0, 1, PullListener.NONE, s -> {}, false),
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of(rest, new org.fornax4j.yue2.Yue2Provider.Factory()))) {
            var bad = new Songs.Request("folk\ud800", null, 1, 7, null);
            for (var call : List.<org.junit.jupiter.api.function.Executable>of(() -> e.song("yue2", bad), () -> e.checkSong("yue2", bad))) {
                ApiError refused = assertThrows(ApiError.class, call);
                assertEquals(400, refused.status, refused.getMessage());
                assertEquals("malformed request JSON: a string in the request has half a surrogate pair", refused.getMessage());
            }
            e.checkSong("yue2", SONG);
            var taken = assertThrows(RuntimeException.class, () -> e.song("yue2", SONG));
            assertFalse(taken instanceof ApiError a && a.status == 400, taken.getMessage());
        }
    }

    /**
     * A request ACE-Step's provider refuses (AceStepModel.checked: here a prompt or lyrics with half a surrogate pair) is
     * a 400 with its message before the set is downloaded: by song as by checkSong, over an offline hub that can't
     * download it, for a set with the lyric LM and one without. One it takes gets as far as the download, which fails.
     */
    @Test void aSongAceStepRefusesIsA400BeforeItsSetDownloads() throws Exception {
        LocalProvider.Factory rest = (config, shared) -> fake = new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING,
                Capability.RERANK, Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION, Capability.STEMS));
        try (var e = new ProviderEngines(settings(hub(), List.of("ace-step-turbo", "ace-step"), 0, 1, PullListener.NONE, s -> {}, false),
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of(rest, new org.fornax4j.acestep.AceStepProvider.Factory()))) {
            for (String set : List.of("ace-step-turbo", "ace-step"))
                for (var bad : List.of(new Songs.Request("folk\ud800", null, 1, 7, null), new Songs.Request("folk", "la\udd1e", 1, 7, null)))
                    for (var call : List.<org.junit.jupiter.api.function.Executable>of(() -> e.song(set, bad), () -> e.checkSong(set, bad))) {
                        ApiError refused = assertThrows(ApiError.class, call);
                        assertEquals(400, refused.status, refused.getMessage());
                        assertEquals("malformed request JSON: a string in the request has half a surrogate pair", refused.getMessage());
                    }
            e.checkSong("ace-step-turbo", SONG);
            var taken = assertThrows(RuntimeException.class, () -> e.song("ace-step-turbo", SONG));
            assertFalse(taken instanceof ApiError a && a.status == 400, taken.getMessage());
        }
    }

    /** A prompt past ACE-Step's caption bound is a 400 from fornax-acestep's own provider, before its model loads. */
    @Test void anAceStepPromptTooLongIsA400() throws Exception {
        downloaded("ace-step-turbo");
        LocalProvider.Factory rest = (config, shared) -> fake = new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING,
                Capability.RERANK, Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION, Capability.STEMS));
        LocalProvider.Factory aceStep = new org.fornax4j.acestep.AceStepProvider.Factory();
        try (var e = new ProviderEngines(settings(hub(), List.of(), 0, 1, PullListener.NONE, s -> {}, false),
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of(rest, aceStep))) {
            int max = org.fornax4j.acestep.AceStepModel.MAX_CAPTION;
            var r = new Songs.Request("a".repeat(max + 1), null, 1, 7, null);
            ApiError refused = assertThrows(ApiError.class, () -> e.song("ace-step-turbo", r));
            assertEquals(400, refused.status, refused.getMessage());
            assertEquals("prompt can be at most " + max + " characters", refused.getMessage());
        }
    }

    /**
     * AceStepModel's own refusal of a caption past its bound, which the route's prompt check keeps from it, is a plain
     * 400 if it comes, not context_length_exceeded, though ContextFullException is an IllegalArgumentException too.
     */
    @Test void aCaptionAceStepModelRefusesIsAPlain400() throws Exception {
        try (var e = sung(List.of())) {
            String over = "a".repeat(org.fornax4j.acestep.AceStepModel.MAX_CAPTION + 1);
            ace.refusal = assertThrows(IllegalArgumentException.class,
                    () -> org.fornax4j.acestep.AceStepModel.checked("{\"caption\": \"" + over + "\"}"));
            ApiError refused = assertThrows(ApiError.class, () -> e.song("ace-step-turbo", SONG));
            assertEquals(400, refused.status, refused.getMessage());
            assertNull(refused.code);
            assertEquals("caption can be at most 2048 characters, not 2049", refused.getMessage());
        }
    }

    /** A song set whose engine no song provider here runs is a server error naming the set and the engine. */
    @Test void aSongSetNoProviderRunsIsRefused() throws Exception {
        downloaded("ace-step-turbo");
        LocalProvider.Factory rest = (config, shared) -> fake = new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING,
                Capability.RERANK, Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION, Capability.STEMS));
        LocalProvider.Factory yue2 = (config, shared) -> yue = new Singer(shared, "yue2.cpp");
        try (var e = new ProviderEngines(settings(hub(), List.of(), 0, 1, PullListener.NONE, s -> {}, false),
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of(rest, yue2))) {
            var x = assertThrows(IllegalStateException.class, () -> e.song("ace-step-turbo", SONG));
            assertEquals("ace-step-turbo runs on acestep.cpp, which no provider here has", x.getMessage());
            assertEquals(List.of(), yue.loaded);
        }
    }

    /** Engines whose song providers include one that gives no songs are refused when made. */
    @Test void enginesWithASongProviderThatGivesNoSongsAreRefused() {
        LocalProvider.Factory rest = (config, shared) -> new Fake(shared);
        LocalProvider.Factory plain = (config, shared) -> new InProcessProvider(shared, EnumSet.of(Capability.SONG)) {
            @Override protected Model model(String id, Set<Capability> traits) { return null; }
            @Override protected AutoCloseable load(Found f) { return () -> {}; }
            @Override protected void stop(AutoCloseable model) {}
        };
        var x = assertThrows(IllegalStateException.class, () -> new ProviderEngines(settings(hub(), List.of(), 0, 1,
                PullListener.NONE, s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of(rest, plain)));
        assertEquals("a song provider gives no songs (Songs)", x.getMessage());
    }

    /** Engines whose providers have none for stem separation, or one that gives no stems, are refused when made. */
    @Test void enginesWithoutAStemsProviderAreRefused() {
        LocalProvider.Factory noStems = (config, shared) -> new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING,
                Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION));
        var x = assertThrows(IllegalStateException.class, () -> new ProviderEngines(settings(hub(), List.of(), 0, 1,
                PullListener.NONE, s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of(noStems)));
        assertEquals("no provider here runs STEMS", x.getMessage());
        LocalProvider.Factory plain = (config, shared) -> new InProcessProvider(shared, EnumSet.of(Capability.STEMS)) {
            @Override protected Model model(String id, Set<Capability> traits) { return null; }
            @Override protected AutoCloseable load(Found f) { return () -> {}; }
            @Override protected void stop(AutoCloseable model) {}
        };
        x = assertThrows(IllegalStateException.class, () -> new ProviderEngines(settings(hub(), List.of(), 0, 1,
                PullListener.NONE, s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of(noStems, plain)));
        assertEquals("the stem separation provider gives no stems (Separations)", x.getMessage());
    }

    /**
     * A pair the engine refuses is a 400 on documents with the provider's message, the engine's code in the log, and a
     * query it refuses (too long for the context whatever the document) a 400 on query; with no provider that reranks
     * (jitllm), a reranker is a 400 on model, listed with no capabilities, before anything loads.
     */
    @Test void aRerankTheEngineRefusesIsA400AndOneWithNoRerankerToo() throws Exception {
        List<String> logged = new CopyOnWriteArrayList<>();
        try (var e = faked(List.of(), logged::add)) {
            var engine = new IllegalStateException("llama rerank failed (rc=2): input is too long for the context");
            fake.failure = new IllegalArgumentException("input is too long for the context", engine);
            ApiError x = assertThrows(ApiError.class, () -> e.rerank(reranker(), "q", List.of("a")));
            assertEquals(400, x.status);
            assertEquals("documents", x.param);
            assertEquals("input is too long for the context", x.getMessage());
            assertTrue(logged.contains("rerank refused: llama rerank failed (rc=2): input is too long for the context"), logged.toString());
            // the query refused on its own, before any document (fornax-llama's message for it): a 400 on query
            String query = ProviderEngines.QUERY_REFUSED + "9000 tokens with the reranker's template, more than the context of 2048 "
                    + "(raise the context size or shorten it)";
            fake.failure = new IllegalArgumentException(query, new IllegalStateException("llama rerank failed (rc=2): " + query));
            ApiError q = assertThrows(ApiError.class, () -> e.rerank(reranker(), "q", List.of("a")));
            assertEquals(400, q.status);
            assertEquals("query", q.param);
            assertEquals(query, q.getMessage());
            assertTrue(logged.contains("rerank refused: llama rerank failed (rc=2): " + query), logged.toString());
        }
        String reranker = gguf("scorer.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L).toString();
        LocalProvider.Factory language = (config, shared) -> fake = new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING));
        LocalProvider.Factory rest = (config, shared) -> new Fake(shared, EnumSet.of(Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION,
                Capability.STEMS));
        try (var e = new ProviderEngines(settings(hub(), List.of(reranker), 0, 1, PullListener.NONE, s -> {}, false),
                FornaxServer.LanguageEngine.JITLLM, List.of(language, rest))) {
            ApiError refused = assertThrows(ApiError.class, () -> e.rerank(reranker, "q", List.of("a")));
            assertEquals(400, refused.status);
            assertEquals("model", refused.param);
            assertTrue(refused.getMessage().contains("doesn't rerank"), refused.getMessage());
            assertEquals(reranker, e.defaultModel(Capability.RERANK), "the one started with");
            assertEquals(List.of(), e.models().stream().filter(m -> m.id().equals(reranker)).findFirst().orElseThrow().capabilities());
            for (var action : List.of(LocalProvider.Action.LOAD, LocalProvider.Action.PIN)) {   // the model routes too
                ApiError routed = assertThrows(ApiError.class, () -> e.manage(reranker, action));
                assertEquals(400, routed.status, action.toString());
                assertEquals("model", routed.param, action.toString());
            }
            assertEquals(400, assertThrows(ApiError.class, e::warm).status, "refused at start too");
            assertEquals(List.of(), fake.loaded);
        }
    }

    /** With jitllm and no reranker started, the default reranker is refused as naming it is: not downloaded, a 404, nothing fetched. */
    @Test void theDefaultRerankerWhereNothingReranksIsRefusedAsNamingItIs() throws Exception {
        LocalProvider.Factory language = (config, shared) -> fake = new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING));
        LocalProvider.Factory rest = (config, shared) -> new Fake(shared, EnumSet.of(Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION,
                Capability.STEMS));
        try (var e = new ProviderEngines(settings(hub(), List.of(), 0, 1, PullListener.NONE, s -> {}, false),
                FornaxServer.LanguageEngine.JITLLM, List.of(language, rest))) {
            ApiError refused = assertThrows(ApiError.class, () -> e.rerank(e.defaultModel(Capability.RERANK), "q", List.of("a")));
            assertEquals(ProviderEngines.RERANK, e.defaultModel(Capability.RERANK));
            assertEquals(404, refused.status, refused.getMessage());
            assertEquals("model", refused.param);
        }
    }

    /** warm is the runtime's: each model loaded by what leases its use, logged as the server logged it. */
    @Test void warmLoadsEachModelThroughTheRuntime() throws Exception {
        List<String> logged = new CopyOnWriteArrayList<>();
        var started = List.of("qwen3-0.6b", "flux2-klein", "kokoro", "whisper-base.en");
        try (var e = faked(started, logged::add)) {
            assertEquals(List.of(), fake.loaded, "nothing loaded until warm");
            e.warm();
            assertEquals(List.of("CHAT:qwen3-0.6b", "IMAGE:flux2-klein", "SPEECH:kokoro", "TRANSCRIPTION:whisper-base.en",
                    "EMBEDDING:" + embedding(), "RERANK:" + reranker()), fake.loaded);
            for (String id : List.of("qwen3-0.6b", "flux2-klein", "kokoro", "whisper-base.en", "e5-embed.gguf", "scorer.gguf"))
                assertTrue(logged.stream().anyMatch(l -> l.matches("loaded (\\S*/)?" + id.replace(".", "\\.") + " in \\d+\\.\\ds")), logged.toString());
        }
    }

    /**
     * --warm-up (#1001): once loaded, each model it started with runs a small request of its kind through the in-process
     * server's own request path, logged with its time; a pinned model it started with too is run once; a song set, and an
     * image set that only edits, get none, logged.
     */
    @Test void warmUpRunsASmallRequestOnEachModel() throws Exception {
        List<String> logged = new CopyOnWriteArrayList<>();
        downloaded("ace-step-turbo", "qwen-image-edit");
        var started = List.of("qwen3-0.6b", "flux2-klein", "kokoro", "whisper-base.en", "ace-step-turbo", "qwen-image-edit");
        try (var e = faked(started, logged::add)) {
            e.warm();
            int heard = fake.transcripts.get();
            e.warmUp(List.of("qwen3-0.6b"), logged::add);
            assertEquals(heard + 1, fake.transcripts.get(), "a second of silence transcribed");
            for (String id : List.of("qwen3-0.6b", "flux2-klein", "kokoro", "whisper-base.en", "e5-embed.gguf", "scorer.gguf"))
                assertEquals(1, logged.stream().filter(l -> l.matches("warmed up (\\S*/)?" + id.replace(".", "\\.") + " in \\d+\\.\\ds")).count(),
                        id + " warmed up once: " + logged);
            assertTrue(logged.contains("no warm-up for ace-step-turbo (a song's smallest request is a whole song)"), logged.toString());
            assertTrue(logged.contains("no warm-up for qwen-image-edit (an image edit needs an image to edit)"), logged.toString());
        }
    }

    /**
     * The server warms up only when told (FornaxServer.Builder.warmUp), at start, before it answers: the models it starts
     * with, and a saved pin it pins again (kokoro here, not one it was started with).
     */
    @Test void theServerWarmsUpWhenToldTo() throws Exception {
        for (boolean on : List.of(false, true)) {
            List<String> logged = new CopyOnWriteArrayList<>();
            Path data = Files.createDirectories(dir.resolve("data-" + on));
            SavedPins.write(data.resolve(SavedPins.FILE), Set.of("kokoro"), Map.of());
            try (var server = FornaxServer.builder().port(0).engines(faked(List.of("qwen3-0.6b"), s -> {})).dataDir(data)
                    .warmUp(on).log(logged::add).build().start()) {
                for (String id : List.of("qwen3-0.6b", "kokoro"))
                    assertEquals(on, logged.stream().anyMatch(l -> l.matches("warmed up " + id.replace(".", "\\.") + " in \\d+\\.\\ds")),
                            id + ", warm-up " + on + ": " + logged);
            }
        }
    }

    /**
     * A model the start loaded and then unloaded to make room for a later one (-m models more than the budget holds)
     * gets no warm-up, logged: one would load it again, unloading another, and under --load explicit fail the start.
     */
    @Test void aWarmUpSkipsAModelTheStartUnloaded() throws Exception {
        List<String> logged = new CopyOnWriteArrayList<>();
        try (var e = faked(List.of("qwen3-0.6b", "kokoro"), logged::add)) {
            fake.extra = f -> f.id().equals("qwen3-0.6b") || f.id().equals("kokoro") ? 600L << 20 : 0;
            e.warm();
            List<String> loads = List.copyOf(fake.loaded);
            e.warmUp(List.of(), logged::add);
            assertEquals(loads, fake.loaded, "nothing loaded again");
            assertTrue(logged.contains("no warm-up for qwen3-0.6b (not loaded: the start unloaded it to make room for another)"),
                    logged.toString());
            assertTrue(logged.stream().anyMatch(l -> l.matches("warmed up kokoro in \\d+\\.\\ds")), logged.toString());
        }
    }

    /** A warm-up that fails fails the start, naming the model: one that can't answer it can't answer a client. */
    @Test void aWarmUpThatFailsNamesTheModel() throws Exception {
        try (var e = faked(List.of("kokoro"), s -> {})) {
            e.warm();
            fake.failure = new IllegalStateException("the engine fell over");
            var x = assertThrows(IllegalStateException.class,
                    () -> e.warmUp(List.of(), s -> {}));
            assertTrue(x.getMessage().startsWith("warming up kokoro failed: "), x.getMessage());
            assertTrue(x.getMessage().contains("the engine fell over"), x.getMessage());
        }
    }

    /** A warm-up that fails fails FornaxServer.start, with the model named, and closes the server (#1001). */
    @Test void aFailingWarmUpFailsTheServersStart() throws Exception {
        try (var e = faked(List.of("qwen3-0.6b"), s -> {})) {
            fake.failure = new IllegalStateException("the engine fell over");
            var x = assertThrows(RuntimeException.class,
                    () -> FornaxServer.builder().port(0).engines(e).warmUp(true).build().start());
            assertTrue(x.getMessage().contains("warming up qwen3-0.6b failed"), x.getMessage());
            assertTrue(x.getMessage().contains("the engine fell over"), x.getMessage());
        }
    }

    /** What the lookup refuses at start fails as before: the HTTP error, which start() reports by its message. */
    @Test void warmFailsAsARequestWould() throws Exception {
        try (var e = faked(List.of("qwen3-0.6b"), s -> {})) {   // the language engine's check, before anything loads
            fake.refusal = new ModelRefusedException(new IllegalArgumentException("qwen3-0.6b is a vision model"));
            ApiError x = assertThrows(ApiError.class, e::warm);
            assertEquals("qwen3-0.6b is a vision model", x.getMessage());
            assertEquals(List.of(), fake.loaded);
        }
        try (var e = faked(List.of("qwen3-4b"), s -> {})) {   // started with it, and offline: it can't be downloaded
            ApiError x = assertThrows(ApiError.class, e::warm);
            assertEquals(500, x.status);
            assertTrue(x.getMessage().contains("HF_HUB_OFFLINE"), x.getMessage());
        }
        try (var e = faked(List.of(dir.resolve("no-such.bin").toString()), s -> {})) {
            assertThrows(ApiError.class, e::warm);
        }
    }

    /**
     * Started with a GGUF that is an encoder for another model to use (-m, by path), the start fails as a request for it
     * would: a 400 on model saying what it is, before anything loads (#590).
     */
    @Test void warmRefusesAnEncoder() throws Exception {
        String umt5 = gguf("umt5-xxl-encoder-Q8_0.gguf", "general.architecture", "t5encoder").toString();
        try (var e = faked(List.of(umt5), s -> {})) {
            ApiError x = assertThrows(ApiError.class, e::warm);
            assertEquals(400, x.status);
            assertEquals("model", x.param);
            assertEquals(umt5 + " is a text encoder that image and video models use (t5encoder), not a model to run on its own",
                    x.getMessage());
            assertEquals(List.of(), fake.loaded);
        }
    }

    /**
     * close() closes the providers before the runtime, so a chat, an embedding, an image, a speech, a transcription, a
     * separation or a song under way is stopped rather than waited for, and its call fails; then the runtime and its pool
     * close.
     */
    @Test void closeStopsWhatIsUnderWay() throws Exception {
        String demucs = htdemucs().toString();
        downloaded("ace-step-turbo");
        List<java.util.function.Function<ProviderEngines, Object>> calls = List.of(
                e -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE), e -> e.embed(embedding(), List.of("a")),
                e -> e.images("flux2-klein", JOB),
                e -> e.speak("kokoro", "Hi", null, 0), e -> e.transcribe("whisper-base.en", AUDIO, null, null),
                e -> e.separate(demucs, AUDIO), e -> e.song("ace-step-turbo", SONG));
        for (var call : calls) {
            var e = faked(List.of(demucs), s -> {});   // started with it: a path is served then
            fake.block = true;
            var running = CompletableFuture.supplyAsync(() -> call.apply(e));
            assertTrue(fake.started.await(10, TimeUnit.SECONDS));
            var closing = CompletableFuture.runAsync(e::close);
            closing.get(10, TimeUnit.SECONDS);   // else it waited for the call, which nothing would end
            var x = assertThrows(ExecutionException.class, () -> running.get(10, TimeUnit.SECONDS));
            assertEquals("this Fornax is closed", x.getCause().getMessage());
            assertTrue(e.runtime().closed());
        }
    }

    /** A pool key names its use after the model ("CHAT:id" as "id (chat)"), a key with no use is the model; in use is not loading. */
    @Test void aStuckModelIsNamedByItsIdAndUse() {
        var at = java.time.Instant.EPOCH;
        var timeout = Duration.ofSeconds(5);
        assertEquals("stopped waiting after 5 s for qwen3-0.6b (chat), still in use: leaving it to the process's end",
                FornaxServer.stuckWords(new ModelPool.Entry("CHAT:qwen3-0.6b", 1, true, true, at, false, Double.NaN, false), timeout));
        assertEquals("stopped waiting after 5 s for plain to finish loading: leaving it to the process's end",
                FornaxServer.stuckWords(new ModelPool.Entry("plain", 1, false, true, at, true, 0.5, false), timeout));
    }

    /**
     * A server's bounded close (its process's shutdown) doesn't wait past its time for a load stuck under way: it
     * returns, naming the model in the log, with the runtime closed. A close with nothing under way names nothing, and
     * one whose time is already up doesn't wait.
     */
    @Test void aBoundedCloseDoesntWaitForAStuckLoadAndNamesItsModel() throws Exception {
        var e = faked(List.of(), s -> {});
        List<String> logged = new CopyOnWriteArrayList<>();
        var server = FornaxServer.builder().port(0).engines(e).log(logged::add).build();
        var gate = new CountDownLatch(1);
        fake.loadGate = gate;
        try {
            var running = CompletableFuture.supplyAsync(() -> e.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE));
            assertTrue(fake.loadStarted.await(10, TimeUnit.SECONDS));
            assertFalse(server.close(Duration.ofMillis(100)), "the load was still under way");
            assertTrue(e.runtime().closed());
            assertTrue(logged.contains("stopped waiting after 100 ms for qwen3-0.6b (chat) to finish loading: leaving it to the"
                    + " process's end"), logged::toString);
            gate.countDown();
            var x = assertThrows(ExecutionException.class, () -> running.get(10, TimeUnit.SECONDS));
            assertEquals("this Fornax is closed", x.getCause().getMessage());
        } finally { gate.countDown(); }

        var idle = faked(List.of(), s -> {});
        var other = FornaxServer.builder().port(0).engines(idle).log(logged::add).build();
        idle.chat("qwen3-0.6b", "{}", false, false, null, new Stopper(), LoadListener.NONE);
        assertTrue(other.close(Duration.ofSeconds(10)));
        assertTrue(idle.runtime().closed());
        assertFalse(idle.runtime().pool().entries().stream().anyMatch(ModelPool.Entry::loaded));

        // a time already up waits for nothing (the HTTP server's stop refuses a negative delay); none isn't a time
        var none = faked(List.of(), s -> {});
        var third = FornaxServer.builder().port(0).engines(none).log(logged::add).build();
        assertThrows(NullPointerException.class, () -> third.close(null));
        assertTrue(third.close(Duration.ofSeconds(-1)));
        assertTrue(none.runtime().closed());
    }

    /** A model that failed is the engine's own exception, with its detail for the log, and still a 503 model_failed. */
    @Test void aModelThatFailedIsTheEnginesException() throws Exception {
        var failed = new ModelFailedException("ggml: device fault in /home/someone/models/flux.gguf");
        String demucs = htdemucs().toString();
        downloaded("ace-step-turbo", "qwen3-asr-0.6b");
        try (var e = faked(List.of(demucs), s -> {})) {
            fake.failure = failed;
            assertSame(failed, assertThrows(ModelFailedException.class, () -> e.images("flux2-klein", JOB)));
            assertSame(failed, assertThrows(ModelFailedException.class, () -> e.transcribe("whisper-base.en", AUDIO, null, null)));
            assertSame(failed, assertThrows(ModelFailedException.class, () -> e.transcribe("qwen3-asr-0.6b", AUDIO, null, null)),
                    "a text-only set's, through fornax-api's transcribeAsync, as through its transcribe");
            assertSame(failed, assertThrows(ModelFailedException.class, () -> e.embed(embedding(), List.of("a"))));
            assertSame(failed, assertThrows(ModelFailedException.class, () -> e.separate(demucs, AUDIO)), "not a 400 on file");
            assertSame(failed, assertThrows(ModelFailedException.class, () -> e.song("ace-step-turbo", SONG)), "not a 400");
            ApiError a = ApiError.server(failed);
            assertEquals(503, a.status);
            assertEquals("model_failed", a.code);
            assertEquals(org.fornax4j.api.ModelFailedException.FAILED, a.getMessage());
        }
    }

    @Test void aVoiceTheModelHasntIsA400OnVoice() throws Exception {
        try (var e = faked(List.of(), s -> {})) {
            ApiError x = assertThrows(ApiError.class, () -> e.speak("kokoro", "Hi", "nobody", 0));
            assertEquals(400, x.status);
            assertEquals("voice", x.param);
            assertEquals("kokoro has no voice nobody", x.getMessage());
        }
    }

    /** Whisper's refusals reach the route as they are, which places them ({@link FornaxServer#transcriptionError}). */
    @Test void whispersRefusalIsLeftToTheRoute() throws Exception {
        var unknown = new IllegalArgumentException("unknown language: xx");
        try (var e = faked(List.of(), s -> {})) {
            fake.failure = unknown;
            assertSame(unknown, assertThrows(IllegalArgumentException.class, () -> e.transcribe("whisper-base.en", AUDIO, "xx", null)));
        }
    }

    /** What the providers throw, as the HTTP errors the server gave when it ran the engines itself. */
    @Test void theProvidersFailuresAreTheServersErrors() {
        var unknown = (ApiError) ProviderEngines.provided(new UnknownModelException("no model x"), "prompt");
        assertEquals(404, unknown.status);
        assertEquals("model", unknown.param);
        assertEquals("model_not_found", unknown.code);
        var refused = (ApiError) ProviderEngines.provided(new ModelRefusedException(new IllegalArgumentException("x is a chat model")), "voice");
        assertEquals(400, refused.status);
        assertEquals("model", refused.param, "the model's fault, not the field's");
        assertEquals("x is a chat model", refused.getMessage());
        var io = (ApiError) ProviderEngines.provided(new java.io.UncheckedIOException("x: disk gone", new java.io.IOException()), null);
        assertEquals(500, io.status);
        assertEquals("x: disk gone", io.getMessage());
        var bad = (ApiError) ProviderEngines.provided(new IllegalArgumentException("a <image:x> prompt"), "prompt");
        assertEquals(400, bad.status);
        assertEquals("prompt", bad.param);
        var plain = new IllegalArgumentException("unknown language: xx");
        assertSame(plain, ProviderEngines.provided(plain, null));
        var engine = new ModelFailedException("ggml failed");
        assertSame(engine, ProviderEngines.provided(org.fornax4j.api.ModelFailedException.of(engine), null));
        var remote = new org.fornax4j.api.ModelFailedException("a computation failed");   // no engine's to give
        assertSame(remote, ProviderEngines.provided(remote, null));
        var closed = new IllegalStateException("this Fornax is closed");
        assertSame(closed, ProviderEngines.provided(closed, "prompt"));
    }

    /** A provider list without one for a route is refused, and what was made is closed: no pool reaper is left. */
    @Test void enginesWithoutAProviderForARouteAreRefused() {
        var x = assertThrows(IllegalStateException.class, () -> new ProviderEngines(settings(hub(), List.of(), 0, 1,
                PullListener.NONE, s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of()));
        assertEquals("no provider here runs CHAT", x.getMessage());
        LocalProvider.Factory language = (config, shared) -> new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING));
        x = assertThrows(IllegalStateException.class, () -> new ProviderEngines(settings(hub(), List.of(), 0, 1,
                PullListener.NONE, s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of(language)));
        assertEquals("no provider here runs IMAGE", x.getMessage());
    }

    /** A chat provider without the server's JSON chat is refused, and the provider made is closed, with its runtime. */
    @Test void aChatProviderWithoutJsonChatIsRefused() {
        List<InProcessProvider> made = new CopyOnWriteArrayList<>();
        LocalProvider.Factory plain = (config, shared) -> {
            var p = new InProcessProvider(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING)) {
                @Override protected Model model(String id, Set<Capability> traits) { return null; }
                @Override protected AutoCloseable load(Found f) { return () -> {}; }
                @Override protected void stop(AutoCloseable model) {}
            };
            made.add(p);
            return p;
        };
        var x = assertThrows(IllegalStateException.class, () -> new ProviderEngines(settings(hub(), List.of(), 0, 1,
                PullListener.NONE, s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of(plain)));
        assertEquals("the chat provider has no JSON chat (JsonChat)", x.getMessage());
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> made.getFirst().models()).getMessage());
    }

    /** A transcription provider without whole transcripts is refused too, and the provider made is closed, with its runtime. */
    @Test void aTranscriptionProviderWithoutWholeTranscriptsIsRefused() {
        List<InProcessProvider> made = new CopyOnWriteArrayList<>();
        LocalProvider.Factory partial = (config, shared) -> {
            var p = new InProcessProvider(shared, EnumSet.of(Capability.IMAGE, Capability.SPEECH, Capability.TRANSCRIPTION)) {
                @Override protected Model model(String id, Set<Capability> traits) { return null; }
                @Override protected AutoCloseable load(Found f) { return () -> {}; }
                @Override protected void stop(AutoCloseable model) {}
            };
            made.add(p);
            return p;
        };
        LocalProvider.Factory language = (config, shared) -> new Fake(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING));
        var x = assertThrows(IllegalStateException.class, () -> new ProviderEngines(settings(hub(), List.of(), 0, 1,
                PullListener.NONE, s -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of(language, partial)));
        assertEquals("no transcription provider gives whole transcripts (Transcripts)", x.getMessage());
        assertEquals(1, made.size());
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> made.getFirst().models()).getMessage());
    }

    /** The server's runtime has every setting its Builder was given, and the providers run on it. */
    @Test void theServersRuntimeHasItsBuildersSettings() throws Exception {
        var hub = hub();
        PullListener pulls = progress -> {};
        java.util.function.Consumer<String> log = s -> {};
        try (var server = FornaxServer.builder().port(0).hub(hub).budgetBytes(3L << 30).pinCapBytes(2L << 30).idleTimeout(Duration.ofMinutes(2))
                .contextSize(4096).parallel(3).model("qwen3-4b").model("kokoro").allowDownloads(true).pullListener(pulls)
                .log(log).build()) {
            var r = ((ProviderEngines) server.engines()).runtime();
            var s = r.settings();
            assertSame(hub, s.hub());
            assertEquals(3L << 30, s.budgetBytes());
            assertEquals(2L << 30, s.pinCapBytes());
            assertEquals(Duration.ofMinutes(2), s.idleTimeout());
            assertEquals(4096, s.contextSize());
            assertEquals(3, s.parallel());
            assertEquals(List.of("qwen3-4b", "kokoro"), s.models());
            assertTrue(s.allowDownloads());
            assertEquals(LocalRuntime.EMBEDDINGS, s.embeddings());
            assertSame(ProviderEngines.WORDING, s.wording());
            assertSame(pulls, s.pulls());
            assertSame(log, s.log());
            assertEquals(EnumSet.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK, Capability.IMAGE, Capability.SPEECH,
                    Capability.TRANSCRIPTION, Capability.STEMS, Capability.SONG, Capability.VIDEO, Capability.DETECTION), r.leasable());
        }
    }

    /**
     * The runtime a server makes in its constructor is closed with it, whether it stops or never starts (a model that
     * won't download): tests start many servers in one JVM, and each runtime's pool has a reaper thread.
     */
    @Test void aServerClosesTheRuntimeItMade() throws Exception {
        var server = FornaxServer.builder().port(0).hub(hub()).log(s -> {}).build().start();
        var r = ((ProviderEngines) server.engines()).runtime();
        assertFalse(r.closed());
        server.close();
        assertTrue(r.closed());

        var failing = FornaxServer.builder().port(0).hub(hub()).model("qwen3-4b").log(s -> {}).build();   // offline
        assertThrows(IllegalStateException.class, failing::start);
        assertTrue(((ProviderEngines) failing.engines()).runtime().closed());
    }

    /**
     * With no options, today's: this machine's budget ({@link org.fornax4j.Budget#of}), said at start, 15
     * minutes idle, 8192 tokens, one slot, no models, no downloads, the standard hub.
     */
    @Test void aServerWithNoOptionsHasTodaysDefaults() throws Exception {
        List<String> said = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var server = FornaxServer.builder().port(0).log(said::add).build()) {
            var s = ((ProviderEngines) server.engines()).runtime().settings();
            var budget = org.fornax4j.Budget.ofThisMachine();
            assertEquals(budget.bytes(), s.budgetBytes());
            assertEquals(budget.bytes() / 2, s.pinCapBytes(), "half the budget");
            assertTrue(said.stream().anyMatch(l -> l.endsWith(budget.describe())), said.toString());
            assertEquals(Duration.ofMinutes(15), s.idleTimeout());
            assertEquals(8192, s.contextSize());
            assertEquals(1, s.parallel());
            assertEquals(List.of(), s.models());
            assertFalse(s.allowDownloads());
            assertEquals(FornaxHub.standard().cacheRoot(), s.hub().cacheRoot());
            assertSame(ProviderEngines.WORDING, s.wording());
        }
    }
    // ---- the download route ----

    /** A hub over a Hub on localhost, downloading into this test's cache. */
    FornaxHub hub(org.fornax4j.hub.FakeHub fake) {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).build();
    }

    /**
     * The model as models() lists it, once {@code until} holds for it. After 30 seconds it fails, naming the model as
     * listed then (or not listed), so that a slow run isn't read as a wrong state (#860).
     */
    static Engines.Listed listedOnce(ProviderEngines e, String id, java.util.function.Predicate<Engines.Listed> until) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            var l = e.models().stream().filter(m -> m.id().equals(id)).findFirst();
            if (l.isPresent() && until.test(l.get())) return l.get();
            if (System.nanoTime() > deadline)
                return fail(id + " not as awaited after 30 s: " + (l.isPresent() ? l.get().state() : "not listed")
                        + "; downloads " + e.runtime().downloads().statuses());
            Thread.sleep(10);
        }
    }

    /** A download's cancel goes through the runtime: a gate set on it decides on it, and its refusal stops nothing. */
    @Test void aCancelIsDecidedOnByTheRuntimesGate() throws Exception {
        try (var fake = new org.fornax4j.hub.FakeHub()) {
            fake.add("test-org/Big-GGUF", "big-Q4_K_M.gguf", 2_000_000, true);
            fake.pauseMillis = 20;
            try (var e = engines(hub(fake), List.of(), 0, 1, PullListener.NONE, s -> {}, false)) {
                String big = "test-org/Big-GGUF:Q4_K_M";
                List<org.fornax4j.Gate.Kind> kinds = new java.util.concurrent.CopyOnWriteArrayList<>();
                boolean[] cancels = {false};
                e.runtime().gate((model, kind) -> {   // before the runtime's first call: set once
                    kinds.add(kind);
                    if (kind == org.fornax4j.Gate.Kind.CANCEL && !cancels[0])
                        throw new org.fornax4j.GateRefusedException(model, kind, "no");
                });
                assertTrue(e.download(big).underway());
                assertThrows(org.fornax4j.GateRefusedException.class, () -> e.cancelDownload(big));
                assertEquals(List.of(org.fornax4j.Gate.Kind.DOWNLOAD, org.fornax4j.Gate.Kind.CANCEL),
                        kinds.stream().filter(k -> k != org.fornax4j.Gate.Kind.INFO).toList(), "and a listing's INFO");
                assertTrue(e.runtime().downloads().active(e.runtime().downloadId(big)).isPresent(), "not cancelled");
                cancels[0] = true;
                assertEquals(Engines.Status.NOT_LOADED, e.cancelDownload(big).state().status());
            }
        }
    }

    /**
     * A cancel the runtime's gate can't be asked about, the Hub out of reach as it resolves what the download fetches (one
     * the runtime has no record of), is the Hub's error, as a download's is: not a 500.
     */
    @Test void aCancelWithTheHubOutOfReachIsTheHubsError() throws Exception {
        try (var fake = new org.fornax4j.hub.FakeHub()) {
            fake.add("test-org/Big-GGUF", "big-Q4_K_M.gguf", 2_000_000, true);
            try (var e = engines(hub(fake), List.of(), 0, 1, PullListener.NONE, s -> {}, false)) {
                e.runtime().gate((model, kind) -> {});
                fake.stopHub();
                var error = assertThrows(ApiError.class, () -> e.cancelDownload("test-org/Big-GGUF:Q4_K_M"));
                assertNotEquals(500, error.status, error.getMessage());
            }
        }
    }

    /** A download asked for with a gate set and the Hub out of reach is the Hub's error, as without a gate, not a 500. */
    @Test void aDownloadWithTheHubOutOfReachIsTheHubsError() throws Exception {
        try (var fake = new org.fornax4j.hub.FakeHub()) {
            try (var e = engines(hub(fake), List.of(), 0, 1, PullListener.NONE, s -> {}, false)) {
                e.runtime().gate((model, kind) -> {});
                fake.stopHub();
                var error = assertThrows(ApiError.class, () -> e.download("qwen3-0.6b"));
                assertNotEquals(500, error.status, error.getMessage());
            }
        }
    }

    /**
     * A download listed as downloading, with its bytes, from the route's answer on; joined by a second ask; served once
     * on disk though downloads aren't allowed; a failure listed with its code until the model's next download, which
     * a cancel forgets; a cancel answering with the model as listed after.
     */
    @Test void downloadsAreListedWithTheirProgressAndWhyTheyFailed() throws Exception {
        try (var fake = new org.fornax4j.hub.FakeHub()) {
            fake.add("test-org/Big-GGUF", "big-Q4_K_M.gguf", 2_000_000, true);
            byte[] tinyFile = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            fake.add("test-org/Tiny-GGUF", "tiny-Q4_K_M.gguf", tinyFile, true);
            fake.corrupt(fake.add("test-org/Bad-GGUF", "bad-Q4_K_M.gguf", 2000, true));
            fake.pauseMillis = 20;
            try (var e = engines(hub(fake), List.of(), 0, 1, PullListener.NONE, s -> {}, false)) {
                String big = "test-org/Big-GGUF:Q4_K_M";
                var started = e.download(big);
                assertTrue(started.underway());
                assertEquals(big, started.model().id());
                assertEquals(Engines.Status.DOWNLOADING, started.model().state().status());
                assertEquals(2_000_000, started.model().state().totalBytes());
                assertEquals(-1, started.model().sizeBytes(), "not wholly on disk: no size");
                assertEquals(-1, started.model().diskBytes());
                assertTrue(e.download(big).underway(), "joined");
                assertEquals(1, e.models().stream().filter(m -> m.id().equals(big)).count(), "listed once");
                var stopped = e.cancelDownload(big);
                assertEquals(big, stopped.id());
                assertEquals(Engines.Status.NOT_LOADED, stopped.state().status(), "stopped by the time it answers");
                assertTrue(e.models().stream().noneMatch(m -> m.id().equals(big)), "not on disk: not listed");

                String tiny = "test-org/Tiny-GGUF:Q4_K_M";
                e.download(tiny);
                var done = listedOnce(e, tiny, m -> m.state().status() == Engines.Status.NOT_LOADED);
                assertEquals(Engines.Status.NOT_LOADED, done.state().status(), "served once on disk, so listed");
                assertNull(done.state().error());
                assertEquals(tinyFile.length, done.diskBytes(), "on disk: sized");
                assertEquals(tinyFile.length, done.sizeBytes(), "nothing besides its file for one slot");
                assertFalse(e.download(tiny).underway(), "on disk: nothing to download");

                String bad = "test-org/Bad-GGUF:Q4_K_M";
                e.download(bad);
                var failed = listedOnce(e, bad, m -> m.state().error() != null);
                assertEquals(Engines.Status.NOT_LOADED, failed.state().status(), () -> "listed as " + failed.state());
                assertEquals("checksum_mismatch", failed.state().error().code());
                assertEquals(-1, failed.sizeBytes(), "its part isn't the model");
                assertFalse(failed.state().error().message().contains(dir.toString()), "no local paths");
                e.cancelDownload(bad);
                assertTrue(e.models().stream().noneMatch(m -> m.id().equals(bad)), "a cancel forgets why it failed");
            }
        }
    }

    /**
     * A failed download's error is listed while its model isn't on disk, and gone once it is, by another route (fornax
     * pull, say): it no longer says anything of the model (#489).
     */
    @Test void aFailuresErrorIsGoneOnceItsModelIsOnDisk() throws Exception {
        try (var fake = new org.fornax4j.hub.FakeHub()) {
            fake.corrupt(fake.add("test-org/Bad-GGUF", "bad-Q4_K_M.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"), true));
            try (var e = engines(hub(fake), List.of(), 0, 1, PullListener.NONE, s -> {}, false)) {
                String bad = "test-org/Bad-GGUF:Q4_K_M";
                e.download(bad);
                assertEquals("checksum_mismatch", listedOnce(e, bad, m -> m.state().error() != null).state().error().code());
                // the Hub's file now as it should be (a new etag), pulled into the same cache another way
                fake.add("test-org/Bad-GGUF", "bad-Q4_K_M.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3",
                        "general.name", "fixed"), true);
                var other = hub(fake);
                other.pull(other.resolve(org.fornax4j.hub.ModelRef.parse(bad)), PullListener.NONE);
                assertTrue(e.models().stream().noneMatch(m -> m.id().equals(bad) && m.state().error() != null),
                        "on disk: no failure listed: " + e.models());
            }
        }
    }

    /** What the route refuses before anything is downloaded, as the other model routes refuse a name. */
    @Test void aDownloadIsRefusedBeforeItStarts() throws Exception {
        Path file = Files.write(dir.resolve("m.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
        try (var e = engines(false)) {
            assertEquals(400, assertThrows(ApiError.class, () -> e.download(file.toString())).status, "a path");
            assertEquals(400, assertThrows(ApiError.class, () -> e.cancelDownload(file.toString())).status,
                    "nor is a path's download stopped: its file isn't read for the answer");
            assertEquals(400, assertThrows(ApiError.class, () -> e.download("https://huggingface.co/" + REF)).status, "a URL");
            var none = assertThrows(ApiError.class, () -> e.download("nothing-by-this-name"));
            assertEquals(404, none.status, "as GET /v1/models/{id} and the load route answer");
            assertEquals("model_not_found", none.code);
            String masks = ModelCatalog.of(ModelSet.Kind.SEGMENTATION).getFirst().id();
            var noRoute = assertThrows(ApiError.class, () -> e.download(masks));
            assertEquals(400, noRoute.status, "no route here runs it");
            assertEquals("model", noRoute.param);
            var edit = assertThrows(ApiError.class, () -> e.download("qwen-image-edit"));
            assertEquals("hub_offline", edit.code, "/v1/images/edits runs it: asked of the Hub, which is offline here");
            var offline = assertThrows(ApiError.class, () -> e.download(REF));
            assertEquals(503, offline.status, offline.getMessage());
            assertEquals("hub_offline", offline.code);
        }
    }

    /**
     * A reference named for reranking where nothing reranks (jitllm) is a 400 on model before the Hub is asked, as
     * {@code /v1/rerank} refuses it; where llama.cpp reranks it is downloaded, listed as a reranker while it downloads
     * by its name, and after by its header: one whose name doesn't say so too.
     */
    @Test void aRerankerIsDownloadedOnlyWhereSomethingReranks() throws Exception {
        String ref = "someone/Some-Reranker-GGUF:Q8_0";
        try (var e = jitllm(false)) {
            var refused = assertThrows(ApiError.class, () -> e.download(ref));
            assertEquals(400, refused.status, refused.getMessage());
            assertEquals("model", refused.param);
            assertTrue(refused.getMessage().contains("reranker"), refused.getMessage());
        }
        try (var fake = new org.fornax4j.hub.FakeHub()) {
            byte[] rank = GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L);
            fake.add("test-org/Some-Reranker-GGUF", "some-reranker-Q8_0.gguf", rank, true);
            fake.add("test-org/Scorer-GGUF", "scorer-Q8_0.gguf", rank, true);
            fake.pauseMillis = 20;
            try (var e = engines(hub(fake), List.of(), 0, 1, PullListener.NONE, s -> {}, false)) {
                for (String id : List.of("test-org/Some-Reranker-GGUF:Q8_0", "test-org/Scorer-GGUF:Q8_0")) {
                    var started = e.download(id);
                    if (id.contains("Reranker")) assertEquals("rerank", started.model().kind(), "by its name while it downloads");
                    var done = listedOnce(e, id, m -> m.state().status() == Engines.Status.NOT_LOADED);
                    assertEquals(Engines.Status.NOT_LOADED, done.state().status(), id);
                    assertEquals("rerank", done.kind(), id + ": by its header once on disk");
                    assertEquals(List.of("rerank"), done.capabilities(), id);
                }
            }
        }
    }

    /** Each download failure's HTTP status, by its code: the disk's a 409, the Hub's a 502 or 503, the server's a 500. */
    @Test void aDownloadsFailuresAreTheirStatuses() {
        record Case(org.fornax4j.hub.HubException.Reason reason, int status, String code) {}
        for (var c : List.of(new Case(org.fornax4j.hub.HubException.Reason.DISK_SPACE, 409, "insufficient_disk"),
                new Case(org.fornax4j.hub.HubException.Reason.NOT_FOUND, 404, "model_not_found"),
                new Case(org.fornax4j.hub.HubException.Reason.ACCESS_DENIED, 502, "hub_access_denied"),
                new Case(org.fornax4j.hub.HubException.Reason.CHECKSUM_MISMATCH, 502, "checksum_mismatch"),
                new Case(org.fornax4j.hub.HubException.Reason.OFFLINE, 503, "hub_offline"),
                new Case(org.fornax4j.hub.HubException.Reason.CACHE_NOT_WRITABLE, 500, "cache_not_writable"))) {
            var e = ApiError.download(new org.fornax4j.hub.HubException(c.reason(), null, "in /home/someone/.cache/hf"));
            assertEquals(c.status(), e.status, c.reason().name());
            assertEquals(c.code(), e.code, c.reason().name());
            assertFalse(e.getMessage().contains("/home/someone"), e.getMessage());
        }
        assertEquals(502, ApiError.download(new java.net.ConnectException("refused")).status);
        assertEquals("hub_unreachable", ApiError.download(new java.net.ConnectException("refused")).code);
        assertEquals(500, ApiError.download(new IllegalStateException("?")).status);
    }

    /** An engine's file failing in an isolated model's worker is the 500 it is in process, from either place. */
    @Test void aWorkersUncheckedIOExceptionIsAServerError() {
        try (var w = new org.fornax4j.Worker("unreadable", org.fornax4j.Worker.Options.DEFAULT)) {
            var svc = w.open(UnreadableService.class.getName(), null);
            var e = assertThrows(java.io.UncheckedIOException.class, () -> svc.invoke("load", null));
            assertEquals(500, assertInstanceOf(ApiError.class, ProviderEngines.provided(e, null)).status);
            assertEquals(500, assertInstanceOf(ApiError.class, ProviderEngines.apiError(e)).status);
        }
    }
}
