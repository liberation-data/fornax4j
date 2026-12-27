package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.Capability;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.Audio;
import org.fornax4j.LocalModels;
import org.fornax4j.acestep.AceStepModel;
import org.fornax4j.llama.Devices;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.sd.Mp4;
import org.fornax4j.yue2.Yue2Model;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Every route, over HTTP, with each engine a stub: the wiring the page relies on, with nothing loaded on the GPU. */
class StudioServerTest {
    @TempDir Path dir;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        Path cache = dir.resolve("hub");
        ModelFiles.put(cache, "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        put(cache, "black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors");
        put(cache, "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors");
        put(cache, "Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors");
        put(cache, "Comfy-Org/z_image_turbo", "split_files/diffusion_models/z_image_turbo_bf16.safetensors");
        put(cache, "Comfy-Org/z_image_turbo", "split_files/vae/ae.safetensors");
        put(cache, "Comfy-Org/Qwen-Image-Edit_ComfyUI", "split_files/diffusion_models/qwen_image_edit_2511_bf16.safetensors");
        put(cache, "Comfy-Org/Qwen-Image_ComfyUI", "split_files/vae/qwen_image_vae.safetensors");
        put(cache, "Comfy-Org/Qwen-Image_ComfyUI", "split_files/text_encoders/qwen_2.5_vl_7b_fp8_scaled.safetensors");
        for (String f : List.of("Qwen3-Embedding-0.6B-Q8_0.gguf", "acestep-v15-turbo-Q8_0.gguf", "vae-BF16.gguf")) {
            put(cache, "Serveurperso/ACE-Step-1.5-GGUF", f);
        }
        put(cache, "Serveurperso/YuE2-GGUF", "YuE2-3B-Q8_0.gguf");
        put(cache, "Serveurperso/YuE2-GGUF", "YuE2-Vae-F32.gguf");
        for (String f : List.of("diffusion_models/ltx-2.5-22b-distilled-transformer-comfy-int8-convrot.safetensors",
                "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors", "vae/ltx-2.5-video-vae-conv-bf16.safetensors",
                "vae/ltx-2.5-audio-vae-bf16.safetensors", "latent_upscale_models/ltx-2.5-latent-spatial-upscaler-x2-bf16-1.0.safetensors")) {
            put(cache, "Lightricks/LTX-2.5", f);
        }
        for (var w : List.of(LlamaModel.Weights.QWEN3_VL_4B, LlamaModel.Weights.PADDLEOCR_VL, LlamaModel.Weights.OCRIA_1)) {
            put(cache, w.repo, w.modelFile);
            put(cache, w.repo, w.mmprojFile);
        }
        put(cache, "ggerganov/whisper.cpp", "ggml-large-v3-turbo-q5_0.bin");
        put(cache, LlamaModel.Weights.QWEN3_ASR_0_6B.repo, LlamaModel.Weights.QWEN3_ASR_0_6B.modelFile);
        put(cache, LlamaModel.Weights.QWEN3_ASR_0_6B.repo, LlamaModel.Weights.QWEN3_ASR_0_6B.mmprojFile);
        studio = new Studio(new Catalog(cache), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        server = new StudioServer(studio, 0);
        server.start();
    }

    @AfterEach void stop() {
        server.stop();
        studio.close();
    }

    /** A file whose content isn't read: a preset's, which Studio finds by its name. */
    private static void put(Path cache, String repo, String file) throws Exception { ModelFiles.put(cache, repo, file, new byte[100]); }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> model(String id) throws Exception {
        var status = Json.object(call("GET", "/api/models", null).body());
        return Json.list(status, "models").stream().map(m -> (Map<String, Object>) m)
                .filter(m -> m.get("id").equals(id)).findFirst().orElseThrow();
    }

    /** The data of the last event of that name in a stream. */
    private static Map<String, Object> event(String stream, String name) {
        Map<String, Object> found = null;
        for (String block : stream.split("\n\n")) {
            if (block.startsWith("event: " + name + "\n")) found = Json.object(block.substring(block.indexOf("data: ") + 6));
        }
        assertNotNull(found, "no " + name + " event in:\n" + stream);
        return found;
    }

    /**
     * The shutdown hook doesn't wait past its time for a model still held (as a load stuck in native code holds its
     * own): it returns, naming the model, and the model is unloaded once given back.
     */
    @Test void shutdownDoesntWaitPastItsTimeForAModelInUseAndNamesIt() throws Exception {
        var lease = studio.lease(studio.model(QWEN, Catalog.Kind.chat), AutoCloseable.class);
        var err = new java.io.ByteArrayOutputStream();
        StudioServer.shutdown(server, studio, Duration.ofMillis(50), new java.io.PrintStream(err, true));
        assertTrue(err.toString().contains("[fornax-studio] stopped waiting after 50 ms for " + QWEN + ", still in use"),
                err.toString());
        lease.close();
    }

    @Test void healthSaysWhichGpuRuntimeTheLibrariesAreBuiltFor(@TempDir Path dir) throws Exception {
        assertTrue(Json.object(call("GET", "/api/health", null).body()).keySet().containsAll(List.of("fornaxVersion", "gpuBackend")));
        String before = System.getProperty("fornax.library.path");
        try {
            Files.writeString(dir.resolve(System.mapLibraryName("fornax_llama")), "\0libvulkan.so.1\0");
            System.setProperty("fornax.library.path", dir.toString());
            assertEquals("Vulkan", StudioServer.gpuBackend(List.of("fornax_llama", "stable-diffusion")));
            Files.writeString(dir.resolve(System.mapLibraryName("stable-diffusion")), "\0libamdhip64.so.7\0");
            assertEquals("HIP (ROCm), Vulkan", StudioServer.gpuBackend(List.of("fornax_llama", "stable-diffusion")));
            // what isn't a full path, or a path at all, is refused when an engine loads; health answers all the same
            System.setProperty("fornax.library.path", "natives");
            assertNull(StudioServer.gpuBackend(List.of("fornax_llama")));
            System.setProperty("fornax.library.path", "\0");
            assertNull(StudioServer.gpuBackend(List.of("fornax_llama")));
            assertEquals(200, call("GET", "/api/health", null).statusCode());
            System.setProperty("fornax.library.path", dir.toString());
            var fresh = new StudioServer(studio, 0);
            fresh.start();
            try {
                Object backend = null;
                for (long end = System.nanoTime() + 20_000_000_000L; backend == null && System.nanoTime() < end; Thread.sleep(10))
                    backend = Json.object(health(client, fresh).body()).get("gpuBackend");
                assertEquals("HIP (ROCm), Vulkan", backend);
            } finally {
                fresh.stop();
            }
        } finally {
            if (before == null) System.clearProperty("fornax.library.path");
            else System.setProperty("fornax.library.path", before);
        }
    }

    private static HttpResponse<String> health(HttpClient client, StudioServer s) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/api/health"))
                .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void healthAnswersWhenReadingTheLibrariesFails() throws Exception {
        var read = new CountDownLatch(1);
        var failed = new StudioServer(studio, 0);
        try {
            failed.start(() -> {
                read.countDown();
                throw new ExceptionInInitializerError("no linker");
            });
            assertTrue(read.await(20, TimeUnit.SECONDS));
            for (int i = 0; i < 5; i++, Thread.sleep(20)) {   // the failure is recorded just after it is thrown
                var r = health(client, failed);
                assertEquals(200, r.statusCode(), r.body());
                assertNull(Json.object(r.body()).get("gpuBackend"));
            }
        } finally {
            failed.stop();
        }
    }

    /**
     * Health says what models run on here, as read in the background (fornax4j#625): none until read, none where they
     * can't be, and none from a server started without them, as a test's is.
     */
    @Test void healthSaysTheDevicesModelsRunOnOnceRead() throws Exception {
        assertEquals(List.of(), Json.object(call("GET", "/api/health", null).body()).get("devices"), "none read");
        var go = new CountDownLatch(1);
        var gpu = Json.obj("name", "Vulkan0", "backend", "Vulkan", "type", "integrated_gpu",
                "label", "AMD Radeon 8060S Graphics (Vulkan, radv Mesa 26.2.8, 70 GB)");
        var listing = new StudioServer(studio, 0);
        try {
            listing.start(() -> null, () -> {
                try { go.await(20, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return List.of(gpu);
            });
            assertEquals(List.of(), Json.object(health(client, listing).body()).get("devices"), "not read yet");
            go.countDown();
            Object devices = List.of();
            for (long end = System.nanoTime() + 20_000_000_000L; devices.equals(List.of()) && System.nanoTime() < end; Thread.sleep(10))
                devices = Json.object(health(client, listing).body()).get("devices");
            assertEquals(List.of(gpu), devices);
        } finally {
            listing.stop();
        }
        var failed = new StudioServer(studio, 0);
        try {
            failed.start(() -> null, () -> { throw new IllegalStateException("no engine library"); });
            Thread.sleep(50);
            var r = health(client, failed);
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(List.of(), Json.object(r.body()).get("devices"));
        } finally {
            failed.stop();
        }
    }

    /**
     * The devices health gives are {@link Devices#list}'s in a server's health shape: name, backend, type in lower case
     * and label; none, saying why, where they can't be listed (no engine library, or one from before the list).
     */
    @Test void theDevicesAreListedInAServersShapeAndNoneWhereTheyCantBe() {
        var gpu = new Devices.Device("Vulkan0", "AMD Radeon 8060S Graphics", "Vulkan", Devices.Type.INTEGRATED_GPU,
                Optional.of(new Devices.Driver("radv", "Mesa 26.2.8")), 96_000_000_000L, 90_000_000_000L);
        var cpu = new Devices.Device("CPU", "AMD RYZEN AI MAX+ 395", "CPU", Devices.Type.CPU, Optional.empty(), 128_000_000_000L, 1);
        assertEquals(List.of(
                Json.obj("name", "Vulkan0", "backend", "Vulkan", "type", "integrated_gpu", "label", gpu.label()),
                Json.obj("name", "CPU", "backend", "CPU", "type", "cpu", "label", cpu.label())),
                StudioServer.devices(() -> List.of(gpu, cpu)));
        assertEquals(List.of(), StudioServer.devices(() -> { throw new IllegalStateException("no engine library"); }));
        assertEquals(List.of(), StudioServer.devices(() -> { throw new UnsatisfiedLinkError("fornax_llama_devices"); }));
        assertEquals(1, server.devicesHere(() -> List.of(gpu)).size(), "models run here: this computer's");
    }

    /** With a server, this computer's devices aren't listed: About says the server's, and listing starts a GPU runtime. */
    @Test void theDevicesHereArentListedWhereModelsRunOnAServer() throws Exception {
        var placement = new Placement("http://127.0.0.1:9", null, true, true);
        var withServer = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null, placement);
        try {
            assertEquals(List.of(), withServer.devicesHere(() -> { throw new AssertionError("listed with a server"); }));
        } finally {
            placement.close();
        }
    }

    @Test void healthAnswersAndTheServerStopsWhileTheLibrariesAreRead() throws Exception {
        var go = new CountDownLatch(1);
        var slow = new StudioServer(studio, 0);
        try {
            // the wait ends by itself, so that no failure here leaves a thread behind or the build waiting
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> slow.start(() -> {
                try { return go.await(60, TimeUnit.SECONDS) ? "Vulkan" : "never read"; }
                catch (InterruptedException e) { return "interrupted"; }
            }));
            var answer = Json.object(health(client, slow).body());
            assertTrue(answer.containsKey("gpuBackend"));
            assertNull(answer.get("gpuBackend"));
            assertTimeoutPreemptively(Duration.ofSeconds(10), slow::stop);
        } finally {
            go.countDown();
            slow.stop();
        }
    }

    @Test void healthAndCatalogue() throws Exception {
        assertEquals(true, Json.object(call("GET", "/api/health", null).body()).get("ok"));
        var qwen = model("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf");
        assertEquals(true, qwen.get("available"));
        assertEquals(false, qwen.get("loaded"));
        assertEquals(false, model("song:acestep-turbo-lm4b").get("available"));
        var yue2 = model("song:yue2-3b");
        assertEquals("yue2.cpp", yue2.get("engine"));
        assertTrue(yue2.get("license").toString().startsWith("CC BY-NC 4.0"));
        assertNull(model("song:acestep-turbo").get("license"));
        assertEquals(true, model("video:ltx-2.5-distilled").get("available"));
        assertEquals(false, model("video:ltx-2.5-dev").get("available"));
    }

    /**
     * A {@code .gguf} in the cache whose header can't be read isn't listed as a model, so no picker offers it: the list
     * says it is unreadable, and why, for the Models window to show (#715). A file fixed since is a model again.
     */
    @Test void aGgufThatCantBeReadIsListedAsUnreadableWithWhyNotAsAModel() throws Exception {
        Path blob = ModelFiles.put(dir.resolve("hub"), "acme/Blob-GGUF", "Blob-Q4_K_M.gguf", ModelFiles.unreadable(100));
        var status = Json.object(call("GET", "/api/models", null).body());
        assertTrue(Json.list(status, "models").stream().noneMatch(m -> Json.get(m, "id").toString().contains("Blob")), status.toString());
        assertEquals(List.of(Map.of("repo", "acme/Blob-GGUF", "file", "Blob-Q4_K_M.gguf", "path", blob.toString(),
                "reason", "its GGUF header can't be read: Blob-Q4_K_M.gguf isn't a GGUF")), status.get("unreadable"));
        String chat = call("POST", "/api/chat", "{\"model\": \"chat:acme/Blob-GGUF/Blob-Q4_K_M.gguf\","
                + " \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}").body();
        assertTrue(chat.contains("no model chat:acme/Blob-GGUF/Blob-Q4_K_M.gguf"), chat);

        Files.write(blob, ModelFiles.chat(1));   // another size: read again
        status = Json.object(call("GET", "/api/models", null).body());
        assertEquals(List.of(), status.get("unreadable"));
        assertTrue(Json.list(status, "models").stream().anyMatch(m -> Json.get(m, "id").equals("chat:acme/Blob-GGUF/Blob-Q4_K_M.gguf")), status.toString());
    }

    /**
     * A chat model in the cache whose card says it is a text encoder for image models is listed as a chat model, with
     * {@code textEncoderFor} naming the image presets that take it (#758); every other model has the field, null.
     */
    @Test void aTextEncoderIsListedAsChatWithTheImagePresetsThatTakeIt() throws Exception {
        Path cache = dir.resolve("hub");
        ModelFiles.put(cache, "someone/Klein-TE-GGUF", "te-Q4_K_M.gguf", org.fornax4j.hub.GgufHeaderTest.gguf(
                "general.architecture", "qwen3vl", "qwen3vl.embedding_length", 2560L, "qwen3vl.block_count", 36L,
                "tokenizer.ggml.model", "gpt2"));
        ModelFiles.put(cache, "someone/Klein-TE-GGUF", "README.md",
                "---\npipeline_tag: text-to-image\ntags: [text-encoder]\n---\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var te = model("chat:someone/Klein-TE-GGUF/te-Q4_K_M.gguf");
        assertEquals("chat", te.get("kind"));
        assertEquals(List.of("image:flux3-klein"), te.get("textEncoderFor"));
        var chat = model("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf");
        assertTrue(chat.containsKey("textEncoderFor") && chat.get("textEncoderFor") == null, chat.toString());
    }

    /**
     * Each model says what it can do, as a Fornax4j Server's {@code /v1/models} would (fornax4j#540): a catalogue chat
     * model what the catalogue declares, {@code tools} among it, though its chat is a stub; a preset its set's; and Get
     * models each set's declaration, the website's Tools segment's data.
     */
    @SuppressWarnings("unchecked")
    @Test void eachModelAndSetSaysWhatItCanDoToolsAmongIt() throws Exception {
        assertEquals(List.of("chat", "tools", "thinking", "decide"), model("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf").get("capabilities"));
        assertEquals(List.of("chat", "vision", "tools", "decide"), model("vision:qwen3-vl-4b").get("capabilities"));
        assertEquals(List.of("image", "image_edit"), model("image:flux2-klein").get("capabilities"));
        assertEquals(List.of("song"), model("song:acestep-turbo").get("capabilities"));
        var sets = Json.list(Json.object(call("GET", "/api/catalogue", null).body()), "models").stream()
                .map(o -> (Map<String, Object>) o).collect(java.util.stream.Collectors.toMap(m -> (String) m.get("id"), m -> m));
        assertEquals(List.of("chat", "tools"), sets.get("qwen3-4b").get("capabilities"), "not downloaded, but declared");
        assertEquals(List.of("speech"), sets.get("kokoro").get("capabilities"));
    }

    /**
     * A transcription model says whether it times its words (#582) and takes a language (#691), here as a server would,
     * so the Transcribe window's Word times option knows before a run: Whisper's presets and sets {@code word_times}
     * and {@code language}, LFM3-Audio's {@code language} alone, Qwen3-ASR's neither.
     */
    @SuppressWarnings("unchecked")
    @Test void eachTranscriptionModelAndSetSaysWhetherItTimesItsWords() throws Exception {
        var whisper = List.of("transcription", "word_times", "language");
        assertEquals(whisper, model("transcription:whisper-base.en").get("capabilities"));
        assertEquals(whisper, model("transcription:whisper-large-v3-turbo").get("capabilities"));
        assertEquals(List.of("transcription"), model("transcription:qwen3-asr-0.6b").get("capabilities"));
        assertEquals(List.of("transcription", "language"), model("transcription:lfm3-audio").get("capabilities"));
        var sets = Json.list(Json.object(call("GET", "/api/catalogue", null).body()), "models").stream()
                .map(o -> (Map<String, Object>) o).collect(java.util.stream.Collectors.toMap(m -> (String) m.get("id"), m -> m));
        assertEquals(whisper, sets.get("whisper-base.en").get("capabilities"));
        assertEquals(List.of("transcription"), sets.get("qwen3-asr-1.7b").get("capabilities"));
        assertEquals(List.of("transcription", "language"), sets.get("lfm3-audio-asr").get("capabilities"));
    }

    /**
     * A chat model that isn't the catalogue's says what its template can do once it is here, as a server reads it
     * ({@code LlamaModel.templateTraits}, a stand-in here): tools through the generic format, for one without a format.
     */
    @Test void aChatModelOutsideTheCatalogueSaysWhatItsTemplateCanDo() throws Exception {
        ModelFiles.put(dir.resolve("hub"), "acme/Plain-GGUF", "Plain-Q4.gguf", ModelFiles.chat());
        try (var s = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("out2"),
                (gguf, tokens) -> 0L, gguf -> gguf.toString().endsWith("Plain-Q4.gguf")
                        ? Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS) : Set.of())) {
            @SuppressWarnings("unchecked") var plain = Json.list(s.status(), "models").stream().map(o -> (Map<String, Object>) o)
                    .filter(m -> m.get("id").equals("chat:acme/Plain-GGUF/Plain-Q4.gguf")).findFirst().orElseThrow();
            assertEquals(List.of("chat", "tools", "generic_tools", "decide"), plain.get("capabilities"));
        }
    }

    @Test void loadAndUnload() throws Exception {
        String id = "chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf";
        assertEquals(200, call("POST", "/api/models/load", "{\"id\": \"" + id + "\"}").statusCode());
        assertEquals(true, model(id).get("loaded"));
        // A stub loads nothing, so it holds nothing of the budget.
        assertEquals(0L, Json.object(call("GET", "/api/models", null).body()).get("loadedBytes"));
        assertEquals(true, Json.object(call("POST", "/api/models/unload", "{\"id\": \"" + id + "\"}").body()).get("unloaded"));
        assertEquals(false, model(id).get("loaded"));
    }

    /** {"id": "*"} unloads every model, pinned ones aside unless it says includePinned (the pool's tests pin). */
    @Test void unloadEveryModel() throws Exception {
        String id = "chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf";
        for (String extra : new String[] {"", ", \"includePinned\": true"}) {
            assertEquals(200, call("POST", "/api/models/load", "{\"id\": \"" + id + "\"}").statusCode());
            assertEquals(true, model(id).get("loaded"));
            var r = Json.object(call("POST", "/api/models/unload", "{\"id\": \"*\"" + extra + "}").body());
            assertEquals(true, r.get("unloaded"));
            assertEquals(!extra.isEmpty(), r.get("includePinned"), extra);
            assertEquals(false, model(id).get("loaded"), extra);
        }
    }

    @Test void chatStreamsTokensThenTimings() throws Exception {
        String s = call("POST", "/api/chat", "{\"model\": \"chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf\","
                + "\"messages\": [{\"role\": \"user\", \"content\": \"hello there\"}], \"think\": false}").body();
        assertEquals("loading", Json.object(s.substring(s.indexOf("data: ") + 6, s.indexOf("\n\n"))).get("state"));
        assertTrue(s.contains("event: token"));
        var done = event(s, "done");
        assertEquals("(stub) You said: hello there (thinking off)", done.get("text"));
        assertTrue(((Number) done.get("generatedTokens")).intValue() > 0);
    }

    private static final String QWEN = "chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf";

    /** A chat's frequencyPenalty out of OpenAI's range, or not a number, is a 400 before the stream (#835). */
    @Test void aChatsFrequencyPenaltyOutOfRangeIsRefused() throws Exception {
        for (String bad : List.of("2.5", "\"0.3\"")) {
            var r = call("POST", "/api/chat", "{\"model\": \"" + QWEN + "\", \"frequencyPenalty\": " + bad
                    + ", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}");
            assertEquals(400, r.statusCode(), bad + ": " + r.body());
            assertTrue(r.body().contains("frequencyPenalty"), r.body());
        }
    }

    @Test void aPageThatLeavesStopsTheGeneration() throws Exception {
        // The stub says 500 words, 20 ms each: ten seconds, unless the page going stops it.
        String body = "{\"model\": \"" + QWEN + "\", \"messages\": [{\"role\": \"user\", \"content\": \""
                + "word ".repeat(500) + "\"}]}";
        try (var socket = new java.net.Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            socket.getOutputStream().write(("POST /api/chat HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + b.length + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().write(b);
            var in = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
            String line;
            while ((line = in.readLine()) != null && !line.equals("event: token")) {}
            assertNotNull(line, "no token: the generation never started");
        }
        // The model is free again within moments, not when the abandoned reply would have ended.
        long t0 = System.nanoTime();
        String s = call("POST", "/api/chat", "{\"model\": \"" + QWEN + "\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}").body();
        var done = event(s, "done");
        // the reasoning, kept apart from the answer by the engine, comes back between <think> tags, as the page reads it
        assertEquals("<think>\n(stub) Thinking it over.\n</think>\n\n(stub) You said: hi", done.get("text"));
        assertTrue(s.contains("<think>\\n") && s.contains("\\n</think>\\n\\n"), s);
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L, "waited " + (System.nanoTime() - t0) / 1e9 + " s for the abandoned reply");
    }

    @Test void anEngineThatCannotLoadSaysWhyInTheStream() throws Exception {
        // Chat on its real engine, which can't load here: Fornax refuses a missing library, or a GPU build on a machine
        // with no GPU, with an UnsatisfiedLinkError (an Error, so not a RuntimeException), each time it's tried (#1262).
        var real = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null,
                EnumSet.complementOf(EnumSet.of(Catalog.Kind.chat)), dir.resolve("outputs"));
        var bare = new StudioServer(real, 0, null);
        bare.start();
        try {
            String body = "{\"model\": \"" + QWEN + "\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}";
            List<String> messages = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + bare.port() + "/api/chat"))
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
                messages.add(event(r.body(), "error").get("message").toString());
            }
            // The second time too, it says why (not only that the class could not be initialised).
            assertTrue(messages.get(1).contains(messages.get(0)), messages.toString());
        } finally {
            bare.stop();
            real.close();
        }
    }

    /** A model the pool has no room for is a 409 saying why, with its code, not a 500: the request goes through once memory is freed. */
    @Test void aModelThatDoesntFitIsA409() throws Exception {
        // Its file made 8 TiB, sparse: no machine has that free to go over the 1 GiB budget for it, so the pool refuses
        // before the engine (a real one here, which couldn't load) is asked.
        try (var files = Files.walk(dir.resolve("hub"))) {
            Path gguf = files.filter(p -> p.endsWith("Qwen3-0.6B-Q8_0.gguf")).findFirst().orElseThrow();
            try (var f = new java.io.RandomAccessFile(gguf.toFile(), "rw")) { f.setLength(8L << 40); }
        }
        var real = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null,
                EnumSet.complementOf(EnumSet.of(Catalog.Kind.chat)), dir.resolve("outputs"));
        var bare = new StudioServer(real, 0, null);
        bare.start();
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + bare.port() + "/api/models/load"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"id\": \"" + QWEN + "\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(409, r.statusCode(), r.body());
            String error = (String) Json.object(r.body()).get("error");
            assertTrue(error.startsWith(QWEN + " needs 8192 GB; "), error);
            assertEquals("insufficient_memory", Json.object(r.body()).get("code"));
        } finally {
            bare.stop();
            real.close();
        }
    }

    @Test void toolsDemoAnswers() throws Exception {
        // no Hub address, so asking after the model's usage asks nothing of the network
        server.about = new ModelAbout(null, null, false, () -> null, java.time.Clock.systemUTC(), new PrintStream(new ByteArrayOutputStream()));
        String s = call("POST", "/api/chat/tools", "{\"model\": \"chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf\","
                + "\"messages\": [{\"role\": \"user\", \"content\": \"2+2?\"}]}").body();
        assertEquals("stop", event(s, "assistant").get("finishReason"));
        event(s, "done");
        // a use (fornax4j#678), but no speed: the exchange's, tool calls and every round's prompt included, isn't the model's
        var usage = (Map<?, ?>) server.about.about(QWEN).get("usage");
        assertEquals(1L, usage.get("uses"), usage.toString());
        assertNull(usage.get("tokensPerSecond"), usage.toString());
        assertNull(usage.get("firstTokenSeconds"), usage.toString());
    }

    @Test void imageReportsStepsAndServesThePng() throws Exception {
        server.about = new ModelAbout(null, null, false, () -> null, java.time.Clock.systemUTC(), new PrintStream(new ByteArrayOutputStream()));
        String s = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a neon sign\", \"steps\": 3,"
                + "\"width\": 256, \"height\": 256, \"seed\": 7}").body();
        assertEquals(3L, event(s, "progress").get("step"));
        var done = event(s, "done");
        assertEquals(7L, done.get("seed"));
        assertEquals(Placement.THIS_COMPUTER, done.get("ranOn"));
        assertEquals(1L, ((Map<?, ?>) server.about.about("image:flux2-klein").get("usage")).get("uses"), "a use (fornax4j#678)");
        var png = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + done.get("url"))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals("image/png", png.headers().firstValue("Content-Type").orElse(""));
        assertEquals((byte) 0x89, png.body()[0]);
    }

    /** Settings saves a model budget for the next start, and says the one in force and who chose it (fornax4j#638). */
    @Test void theModelBudgetIsSavedForTheNextStart() throws Exception {
        var none = Json.object(call("GET", "/api/settings/memory", null).body());
        assertEquals("machine", none.get("source"), "a test's Studio has its budget set, said as the machine's: " + none);
        assertEquals(studio.budget().json(), none.get("automatic"));
        assertNull(none.get("savedGb"));
        var nowhere = call("POST", "/api/settings/memory/budget", "{\"budgetGb\": 48}");
        assertEquals(500, nowhere.statusCode(), "a server with no home saves nothing: " + nowhere.body());

        server.memory = new MemorySetting(dir.resolve(MemorySetting.FILE), studio.budget(), MemorySetting.Source.MACHINE, studio.budget());
        var saved = call("POST", "/api/settings/memory/budget", "{\"budgetGb\": 48}");
        assertEquals(200, saved.statusCode(), saved.body());
        assertEquals(48.0, ((Number) Json.object(saved.body()).get("savedGb")).doubleValue());
        assertEquals(studio.budget().bytes(), ((Number) Json.object(saved.body()).get("budgetBytes")).longValue(), "in force at the next start");
        for (String bad : List.of("{\"budgetGb\": 0}", "{\"budgetGb\": \"48\"}", "{}")) {
            var r = call("POST", "/api/settings/memory/budget", bad);
            assertEquals(400, r.statusCode(), bad + ": " + r.body());
        }
        var cleared = call("POST", "/api/settings/memory/budget", "{\"budgetGb\": null}");
        assertNull(Json.object(cleared.body()).get("savedGb"), cleared.body());
    }

    /**
     * A model's about: its usage counted from the replies that finish (chat with its speed, a song without), its notes
     * saved in the home's settings.json beside the budget, and the routes' 400s (fornax4j#678).
     */
    @Test void aModelsAboutCountsItsUsesAndKeepsItsNotes() throws Exception {
        var clock = java.time.Clock.fixed(java.time.Instant.parse("2026-12-10T09:00:00Z"), java.time.ZoneOffset.UTC);
        var nowhere = call("POST", "/api/models/notes", "{\"id\": \"" + QWEN + "\", \"notes\": \"x\"}");
        assertEquals(500, nowhere.statusCode(), "a server with no home saves nothing, as for the budget: " + nowhere.body());
        Files.writeString(dir.resolve(MemorySetting.FILE), "{\"budgetGb\": 24}");
        // no Hub address: nothing is asked of the network, and the answer says why there is no description
        server.about = new ModelAbout(dir, null, false, () -> null, clock, new PrintStream(new ByteArrayOutputStream()));

        event(call("POST", "/api/chat", "{\"model\": \"" + QWEN + "\", \"messages\": [{\"role\": \"user\", \"content\":"
                + " \"hello there\"}], \"think\": false}").body(), "done");
        event(call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"caption\": \"country\", \"duration\": 1}").body(), "done");
        var about = Json.object(call("GET", "/api/models/about?id=" + java.net.URLEncoder.encode(QWEN, java.nio.charset.StandardCharsets.UTF_8), null).body());
        assertEquals("qwen/qwen3-0.6b-gguf/qwen3-0.6b-q8_0.gguf", about.get("key"));
        assertNull(about.get("description"));
        assertTrue(((String) about.get("descriptionProblem")).contains("HF_ENDPOINT"), about.toString());
        var usage = (Map<?, ?>) about.get("usage");
        assertEquals(1L, usage.get("uses"));
        assertEquals("2026-12-10T09:00:00Z", usage.get("lastUsed"));
        assertTrue(((Number) usage.get("tokensPerSecond")).doubleValue() > 0, usage.toString());
        assertTrue(((Number) usage.get("firstTokenSeconds")).doubleValue() > 0, usage.toString());
        var song = (Map<?, ?>) Json.object(call("GET", "/api/models/about?id=song:acestep-turbo", null).body()).get("usage");
        assertEquals(1L, song.get("uses"));
        assertNull(song.get("tokensPerSecond"));

        var saved = call("POST", "/api/models/notes", "{\"id\": \"" + QWEN + "\", \"notes\": \"Quick for drafts.\"}");
        assertEquals(200, saved.statusCode(), saved.body());
        assertEquals("Quick for drafts.", Json.object(saved.body()).get("notes"));
        assertEquals(usage, Json.object(saved.body()).get("usage"), "the answer as about has it");
        assertEquals(24L, Json.object(Files.readString(dir.resolve(MemorySetting.FILE))).get("budgetGb"));
        assertEquals("", Json.object(call("POST", "/api/models/notes", "{\"id\": \"" + QWEN + "\", \"notes\": \"\"}").body()).get("notes"));
        // a settings.json that is there but can't be read is refused, with why, never saved over
        var settings = dir.resolve(MemorySetting.FILE);
        String held = Files.readString(settings);
        Files.setPosixFilePermissions(settings, java.nio.file.attribute.PosixFilePermissions.fromString("-w-------"));
        try {
            if (!Files.isReadable(settings)) {   // root reads it whatever its permissions
                var refused = call("POST", "/api/models/notes", "{\"id\": \"" + QWEN + "\", \"notes\": \"x\"}");
                assertEquals(500, refused.statusCode(), refused.body());
                assertTrue(refused.body().contains("can't be read, so it isn't saved over"), refused.body());
            }
        } finally { Files.setPosixFilePermissions(settings, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        assertEquals(held, Files.readString(settings));

        for (String bad : List.of("{\"notes\": \"x\"}", "{\"id\": \"chat:a/b\", \"notes\": 3}",
                "{\"id\": \"chat:a/b\", \"notes\": \"" + "x".repeat(ModelAbout.MAX_NOTES + 1) + "\"}")) {
            var r = call("POST", "/api/models/notes", bad);
            assertEquals(400, r.statusCode(), r.body());
        }
        assertTrue(call("POST", "/api/models/notes", "{\"id\": \"chat:a/b\", \"notes\": \"" + "x".repeat(ModelAbout.MAX_NOTES + 1) + "\"}")
                .body().contains("Notes can be at most 10,000 characters; these are 10,001."));
        for (String query : List.of("", "?id=", "?id", "?other=chat:a/b")) {
            var r = call("GET", "/api/models/about" + query, null);
            assertEquals(400, r.statusCode(), query + ": " + r.body());
            assertTrue(r.body().contains("id is required"), r.body());
        }
    }

    /** Reference images go to the engine as OpenAI's images-edit request has them: one, or a list, beside the prompt. */
    @Test void referenceImagesReachTheEngine() throws Exception {
        String one = call("POST", "/api/image", "{\"model\": \"image:qwen-image-edit\", \"prompt\": \"make it night\", \"steps\": 1,"
                + "\"width\": 256, \"height\": 256, \"image\": \"" + pngDataUrl(300, 200) + "\"}").body();
        assertEquals(1L, event(one, "done").get("refImages"), one);
        String two = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"both together\", \"steps\": 1,"
                + "\"width\": 256, \"height\": 256, \"image\": [\"" + pngDataUrl(64, 64) + "\", \"" + pngDataUrl(80, 40) + "\"]}").body();
        assertEquals(2L, event(two, "done").get("refImages"), two);
        String none = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"alone\", \"steps\": 1,"
                + "\"width\": 256, \"height\": 256}").body();
        assertEquals(0L, event(none, "done").get("refImages"), "klein's are optional: " + none);
    }

    @Test void aModelThatEditsNeedsAReferenceAndOneThatDrawsTakesNone() throws Exception {
        var missing = call("POST", "/api/image", "{\"model\": \"image:qwen-image-edit\", \"prompt\": \"make it night\"}");
        assertEquals(400, missing.statusCode());
        assertTrue(missing.body().contains("Qwen-Image-Edit 2511 edits an image: add a reference image"), missing.body());
        var unwanted = call("POST", "/api/image", "{\"model\": \"image:z-image-turbo\", \"prompt\": \"a cat\", \"image\": \""
                + pngDataUrl(64, 64) + "\"}");
        assertEquals(400, unwanted.statusCode());
        assertTrue(unwanted.body().contains("takes no reference image"), unwanted.body());
        String five = String.join(",", java.util.Collections.nCopies(5, "\"" + pngDataUrl(32, 32) + "\""));
        var many = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"image\": [" + five + "]}");
        assertEquals(400, many.statusCode());
        assertTrue(many.body().contains("FLUX.2 [klein] base 4B takes at most 4 reference images, not 5"), many.body());
        // each set's own limit, as fornax server holds it (ModelCatalog.maxRefImages): Qwen-Image-Edit takes 3
        String four = String.join(",", java.util.Collections.nCopies(4, "\"" + pngDataUrl(32, 32) + "\""));
        var edits = call("POST", "/api/image", "{\"model\": \"image:qwen-image-edit\", \"prompt\": \"a cat\", \"image\": [" + four + "]}");
        assertEquals(400, edits.statusCode());
        assertTrue(edits.body().contains("Qwen-Image-Edit 2511 takes at most 3 reference images, not 4"), edits.body());
        var long_ = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \""
                + "a".repeat(Requests.MAX_IMAGE_PROMPT + 1) + "\"}");
        assertEquals(400, long_.statusCode());
        assertTrue(long_.body().contains("prompt can be at most 4000 characters"), long_.body());
        var emptyItem = call("POST", "/api/image", "{\"model\": \"image:qwen-image-edit\", \"prompt\": \"a cat\", \"image\": [\"\"]}");
        assertEquals(400, emptyItem.statusCode());
        assertTrue(emptyItem.body().contains("add a reference image"), "an empty item is none: " + emptyItem.body());
    }

    // ---- another text encoder (#813) ----

    /** FLUX.2 [klein]'s own text encoder in the test's cache: a safetensors header of Qwen3-4B's shape, 2560 wide, 36 layers. */
    private Path ownTextEncoder() throws Exception {
        StringBuilder json = new StringBuilder("{\"model.embed_tokens.weight\": {\"dtype\": \"BF16\", \"shape\": [151936, 2560], \"data_offsets\": [0, 0]}");
        for (int i = 0; i < 36; i++)
            json.append(", \"model.layers.").append(i).append(".mlp.up_proj.weight\": {\"dtype\": \"BF16\", \"shape\": [1, 1], \"data_offsets\": [0, 0]}");
        byte[] header = json.append('}').toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var out = java.nio.ByteBuffer.allocate(8 + header.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.putLong(header.length).put(header);
        return ModelFiles.put(dir.resolve("hub"), "Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors", out.array());
    }

    /** A language model's GGUF in the test's cache, as {@code someone/<repo>:Q8_0} names it, of the shape given. */
    private Path cachedEncoder(String repo, long width, long layers) throws Exception {
        return ModelFiles.put(dir.resolve("hub"), "someone/" + repo, "enc-Q8_0.gguf", org.fornax4j.hub.GgufHeaderTest.gguf(
                "general.architecture", "qwen3", "qwen3.embedding_length", width, "qwen3.block_count", layers,
                "tokenizer.ggml.model", "gpt2"));
    }

    private HttpResponse<String> drawWith(Object textEncoder) throws Exception {
        return call("POST", "/api/image", Json.write(Json.obj("model", "image:flux2-klein", "prompt", "a cat", "steps", 1,
                "width", 256, "height", 256, "textEncoder", textEncoder)));
    }

    /**
     * A cached text encoder of the set's shape draws, with the pool's variant of the set: another model from the plain
     * set, listed as the set's and unloaded with it; done says which encoder drew, and no status or listing has its path.
     */
    @Test void anImageIsDrawnWithACachedTextEncoderOfItsShape() throws Exception {
        ownTextEncoder();
        Path encoder = cachedEncoder("enc-GGUF", 2560, 36);
        String variant = LocalModels.variantKey("image:flux2-klein", "llm", encoder.toRealPath());
        var r = drawWith("someone/enc-GGUF:Q8_0");
        assertEquals(200, r.statusCode(), r.body());
        var done = event(r.body(), "done");
        assertEquals("someone/enc-GGUF:Q8_0", done.get("textEncoder"), "the name as given");
        assertEquals("image:flux2-klein", event(r.body(), "status").get("model"), "the set's id, not the variant's");
        assertFalse(r.body().contains(encoder.getParent().toString()), "no path in the stream: " + r.body());
        assertTrue(studio.isLoaded(variant), "the variant is loaded");
        assertFalse(studio.isLoaded("image:flux2-klein"), "not the plain set: they never share a loaded model");
        String listing = call("GET", "/api/models", null).body();
        assertFalse(listing.contains(LocalModels.VARIANT) || listing.contains(encoder.getParent().toString()),
                "the variant's key isn't listed");
        assertEquals(true, model("image:flux2-klein").get("loaded"), "its set is listed as loaded while it is");
        assertTrue(studio.filesInUse().contains(new CachedFiles.RepoFile("someone/enc-GGUF", "enc-Q8_0.gguf")),
                "the encoder's file isn't deleted while it is loaded");

        var plain = event(drawWith(null).body(), "done");
        assertNull(plain.get("textEncoder"), "the model's own");
        assertTrue(studio.isLoaded("image:flux2-klein") && studio.isLoaded(variant), "two models in the pool");
        assertEquals(200, call("POST", "/api/models/unload", "{\"id\": \"image:flux2-klein\"}").statusCode());
        assertFalse(studio.isLoaded("image:flux2-klein") || studio.isLoaded(variant), "unloading the set takes its variant too");
        assertEquals(false, model("image:flux2-klein").get("loaded"));
    }

    /** One of another shape is refused before anything loads, in words naming both shapes. */
    @Test void aTextEncoderOfAnotherShapeIsRefusedBeforeTheSetLoads() throws Exception {
        ownTextEncoder();
        Path encoder = cachedEncoder("small-GGUF", 2048, 28);
        var r = drawWith("someone/small-GGUF:Q8_0");
        assertEquals(400, r.statusCode(), r.body());
        String said = (String) Json.object(r.body()).get("error");
        assertTrue(said.contains("2048 wide, 28 layers") && said.contains("2560 wide, 36 layers") && said.contains("flux2-klein"), said);
        assertFalse(studio.isLoaded("image:flux2-klein"));
        assertFalse(studio.isLoaded(LocalModels.variantKey("image:flux2-klein", "llm", encoder.toRealPath())), "nothing loaded");
    }

    /** One not in the cache is a 404 naming it, and nothing is downloaded for it. */
    @Test void aTextEncoderNotInTheCacheIsA404AndIsntDownloaded() throws Exception {
        var r = drawWith("someone/missing-GGUF:Q8_0");
        assertEquals(404, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals("model_not_found", body.get("code"));
        assertEquals("textEncoder", body.get("field"));
        assertTrue(((String) body.get("error")).contains("someone/missing-GGUF:Q8_0"), r.body());
        assertFalse(Files.exists(dir.resolve("hub").resolve("models--someone--missing-GGUF")), "nothing fetched");
        assertFalse(model("image:flux2-klein").get("loaded") == Boolean.TRUE);
    }

    /**
     * A path is refused whether or not a file is there, as a server refuses one; so are a blank name, one that isn't a
     * string, one with a control character, and an image model's alias.
     */
    @Test void aPathOrABadNameIsRefused() throws Exception {
        ownTextEncoder();
        Path encoder = cachedEncoder("enc-GGUF", 2560, 36);
        for (String path : List.of(encoder.toString(), dir.resolve("gone.gguf").toString())) {
            var r = drawWith(path);
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains("not a path"), r.body());
        }
        var blank = drawWith("  ");
        assertEquals(400, blank.statusCode(), blank.body());
        assertTrue(blank.body().contains("textEncoder must not be blank"), blank.body());
        var number = drawWith(5);
        assertEquals(400, number.statusCode(), number.body());
        assertTrue(number.body().contains("textEncoder is a string"), number.body());
        var control = drawWith("someone/enc-GGUF:Q8_0\n");
        assertEquals(400, control.statusCode(), control.body());
        assertTrue(control.body().contains("textEncoder has a control character"), control.body());
        var image = drawWith("flux2-klein");
        assertEquals(400, image.statusCode(), image.body());
        assertTrue(image.body().contains("not a text encoder"), image.body());
        assertFalse(studio.isLoaded("image:flux2-klein"), "nothing loaded");
    }

    /** An edit here takes another text encoder too: its reference images go to the variant of the set that draws it. */
    @Test void anEditIsDrawnWithACachedTextEncoder() throws Exception {
        ownTextEncoder();
        Path encoder = cachedEncoder("enc-GGUF", 2560, 36);
        var r = call("POST", "/api/image", Json.write(Json.obj("model", "image:flux2-klein", "prompt", "make it night",
                "steps", 1, "width", 256, "height", 256, "image", List.of(pngDataUrl(64, 64)), "textEncoder", "someone/enc-GGUF:Q8_0")));
        assertEquals(200, r.statusCode(), r.body());
        var done = event(r.body(), "done");
        assertEquals(1L, done.get("refImages"), r.body());
        assertEquals("someone/enc-GGUF:Q8_0", done.get("textEncoder"));
        assertTrue(studio.isLoaded(LocalModels.variantKey("image:flux2-klein", "llm", encoder.toRealPath())));
    }

    /** A model with no text encoder of its own has none to replace: a 400's words, not a failure further on. */
    @Test void aModelWithNoTextEncoderOfItsOwnTakesNoOther() throws Exception {
        Path encoder = cachedEncoder("enc-GGUF", 2560, 36);
        var none = new Catalog.Model("image:bare", Catalog.Kind.image, "Bare", "stable-diffusion.cpp", List.of(), Map.of(), null);
        var e = assertThrows(IllegalArgumentException.class, () -> studio.withTextEncoder(none, encoder));
        assertTrue(e.getMessage().contains("Bare has no text encoder of its own"), e.getMessage());
    }

    /**
     * A variant the pool has no room for is refused by its set's id, as every listing names it: never by its pool key,
     * which has the encoder's path in it.
     */
    @Test void aVariantThatDoesntFitIsNamedByItsSet() throws Exception {
        ownTextEncoder();
        Path encoder = cachedEncoder("enc-GGUF", 2560, 36);
        // the encoder made 8 TiB, sparse: past the 1 GiB budget, so the pool refuses before the engine is asked
        try (var f = new java.io.RandomAccessFile(encoder.toRealPath().toFile(), "rw")) { f.setLength(8L << 40); }
        var real = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null,
                EnumSet.complementOf(EnumSet.of(Catalog.Kind.image)), dir.resolve("outputs"));
        var bare = new StudioServer(real, 0, null);
        bare.start();
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + bare.port() + "/api/image"))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.obj("model", "image:flux2-klein",
                            "prompt", "a cat", "steps", 1, "width", 256, "height", 256, "textEncoder", "someone/enc-GGUF:Q8_0"))))
                    .build(), HttpResponse.BodyHandlers.ofString());
            String said = (String) event(r.body(), "error").get("message");
            assertTrue(said.startsWith("image:flux2-klein needs "), said);
            assertFalse(said.contains(LocalModels.VARIANT) || said.contains(encoder.getFileName().toString()), said);
        } finally {
            bare.stop();
            real.close();
        }
    }

    /** "" alone or in a list is no reference image, as a blank first frame is none. */
    @Test void anEmptyReferenceInAListIsNone() throws Exception {
        var done = event(call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"steps\": 1,"
                + "\"width\": 256, \"height\": 256, \"image\": [\"\", \"" + pngDataUrl(32, 32) + "\"]}").body(), "done");
        assertEquals(1L, done.get("refImages"));
        var none = event(call("POST", "/api/image", "{\"model\": \"image:z-image-turbo\", \"prompt\": \"a cat\", \"steps\": 1,"
                + "\"width\": 256, \"height\": 256, \"image\": [\"\"]}").body(), "done");
        assertEquals(0L, none.get("refImages"));
    }

    /** Without a width and height, an edit is the first reference's size: down to a multiple of 16, from 256 to 2048. */
    @Test void withoutASizeAnEditIsTheFirstReferencesSize() throws Exception {
        var done = event(call("POST", "/api/image", "{\"model\": \"image:qwen-image-edit\", \"prompt\": \"night\", \"steps\": 1,"
                + "\"image\": [\"" + pngDataUrl(1000, 600) + "\", \"" + pngDataUrl(64, 64) + "\"]}").body(), "done");
        assertEquals(992L, done.get("width"));
        assertEquals(592L, done.get("height"));
        var small = event(call("POST", "/api/image", "{\"model\": \"image:qwen-image-edit\", \"prompt\": \"night\", \"steps\": 1,"
                + "\"image\": \"" + pngDataUrl(300, 200) + "\"}").body(), "done");
        assertEquals(288L, small.get("width"));
        assertEquals(256L, small.get("height"), "at least 256");
        var given = event(call("POST", "/api/image", "{\"model\": \"image:qwen-image-edit\", \"prompt\": \"night\", \"steps\": 1,"
                + "\"width\": 512, \"height\": 256, \"image\": \"" + pngDataUrl(1000, 600) + "\"}").body(), "done");
        assertEquals(512L, given.get("width"), "a size given is kept");
        assertEquals(2048, StudioServer.refSide(5000));
        assertEquals(256, StudioServer.refSide(17));
        var drawn = event(call("POST", "/api/image", "{\"model\": \"image:z-image-turbo\", \"prompt\": \"a cat\", \"steps\": 1}").body(), "done");
        assertEquals(1024L, drawn.get("width"), "without refs, the preset's");
    }

    /** One that can't be read is the request's fault: a 400 in fixed words, for a reference and for inspect alike. */
    @Test void aCutShortOrDamagedImageIsA400() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out);
        byte[] cut = java.util.Arrays.copyOf(out.toByteArray(), 8 + 25);   // the signature and IHDR, and nothing after
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(cut);
        var ref = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"image\": \"" + url + "\"}");
        assertEquals(400, ref.statusCode(), ref.body());
        assertTrue(ref.body().contains("the image could not be read"), ref.body());
        var inspect = call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"x\", \"image\": \"" + url + "\"}");
        assertEquals(400, inspect.statusCode(), inspect.body());
        assertTrue(inspect.body().contains("the image could not be read"), inspect.body());
        byte[] garbage = out.toByteArray().clone();
        for (int i = 41; i < garbage.length; i++) garbage[i] = (byte) 0xA5;   // a valid signature and IHDR, then noise
        var noise = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"image\": \"data:image/png;base64,"
                + Base64.getEncoder().encodeToString(garbage) + "\"}");
        assertEquals(400, noise.statusCode(), noise.body());
    }

    /** Only PNG and JPEG, of 8 bits a channel: a GIF or TIFF, or a 16-bit PNG, would be decoded to a larger raster. */
    @Test void onlyAnEightBitPngOrJpegIsTaken() throws Exception {
        for (String format : List.of("gif", "tiff", "bmp")) {
            var out = new java.io.ByteArrayOutputStream();
            assertTrue(javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_RGB), format, out), format);
            var r = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"image\": \"data:image/"
                    + format + ";base64," + Base64.getEncoder().encodeToString(out.toByteArray()) + "\"}");
            assertEquals(400, r.statusCode(), format);
            assertTrue(r.body().contains("not a PNG or JPEG"), format + ": " + r.body());
        }
        var deep = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"image\": \""
                + dataUrl(new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_USHORT_GRAY)) + "\"}");
        assertEquals(400, deep.statusCode());
        assertTrue(deep.body().contains("more than 8 bits a channel"), deep.body());
        var jpeg = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpeg", jpeg);
        var gray = new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_BYTE_GRAY);
        var done = event(call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"steps\": 1,"
                + "\"width\": 256, \"height\": 256, \"image\": [\"data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg.toByteArray())
                + "\", \"" + dataUrl(gray) + "\"]}").body(), "done");
        assertEquals(2L, done.get("refImages"), "a JPEG and an 8-bit grey PNG are taken");
    }

    /** The painter gets the pictures themselves: the stub draws them along the bottom, a transparent one laid on white. */
    @Test void referenceImagesArePaintedFromAndTransparencyIsLaidOnWhite() throws Exception {
        var red = new java.awt.image.BufferedImage(40, 40, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 40; y++) for (int x = 0; x < 40; x++) red.setRGB(x, y, 0xff0000);
        var clear = new java.awt.image.BufferedImage(40, 40, java.awt.image.BufferedImage.TYPE_INT_ARGB);   // all transparent
        var done = event(call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"x\", \"steps\": 1,"
                + "\"width\": 256, \"height\": 256, \"image\": [\"" + dataUrl(red) + "\", \"" + dataUrl(clear) + "\"]}").body(), "done");
        var out = javax.imageio.ImageIO.read(Path.of(done.get("file").toString()).toFile());
        // 256 / 5 = 51 a side, from x = 16 and y = 256 - 51 - 16; the second 8 px after the first
        assertEquals(0xff0000, out.getRGB(16 + 25, 189 + 25) & 0xffffff);
        assertEquals(0xffffff, out.getRGB(16 + 51 + 8 + 25, 189 + 25) & 0xffffff);
    }

    /** A body nested a million deep is a 400 that says why, on every route that reads one, not a StackOverflowError. */
    @Test void aDeeplyNestedBodyIsA400() throws Exception {
        for (String path : List.of("/api/chat", "/api/chat/tools", "/api/inspect", "/api/image", "/api/song", "/api/models/load")) {
            var r = call("POST", path, "{\"model\": " + "[".repeat(1_000_000));
            assertEquals(400, r.statusCode(), path + ": " + r.body());
            assertTrue(r.body().contains("nested more than 128 levels deep"), path + ": " + r.body());
        }
    }

    /** A model's answer to a schema nested past the parser's limit is shown as text, unparsed, as a cut-off one is. */
    @Test void aDeeplyNestedAnswerToASchemaIsNotJson() {
        assertEquals(Map.of("a", 1L), StudioServer.jsonOrNull("{\"a\": 1}"));
        assertNull(StudioServer.jsonOrNull("{\"a\": [1, 2"));
        assertNull(StudioServer.jsonOrNull("[".repeat(129) + "]".repeat(129)));
        assertNull(StudioServer.jsonOrNull("{\"a\":".repeat(1_000_000)));
    }

    @Test void aReferenceThatIsNoImageOrTooLargeIsRefusedAndABlankOneIsNone() throws Exception {
        var text = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"image\": \"data:text/plain;base64,"
                + Base64.getEncoder().encodeToString("hello".getBytes()) + "\"}");
        assertEquals(400, text.statusCode());
        assertTrue(text.body().contains("not a PNG or JPEG"), text.body());
        // a header that claims 100 megapixels: refused before it is decoded
        var ihdr = java.nio.ByteBuffer.allocate(17).put("IHDR".getBytes()).putInt(10_000).putInt(10_000)
                .put(new byte[] {8, 2, 0, 0, 0}).array();
        var crc = new java.util.zip.CRC32();
        crc.update(ihdr);
        var png = java.nio.ByteBuffer.allocate(8 + 4 + 17 + 4).put(new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10})
                .putInt(13).put(ihdr).putInt((int) crc.getValue()).array();
        var huge = call("POST", "/api/image", "{\"model\": \"image:qwen-image-edit\", \"prompt\": \"a cat\", \"image\": \"data:image/png;base64,"
                + Base64.getEncoder().encodeToString(png) + "\"}");
        assertEquals(400, huge.statusCode());
        assertTrue(huge.body().contains("too large"), huge.body());
        var object = call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"image\": {\"url\": \"x\"}}");
        assertEquals(400, object.statusCode());
        assertTrue(object.body().contains("a data: URL or a list"), object.body());
        var blank = event(call("POST", "/api/image", "{\"model\": \"image:z-image-turbo\", \"prompt\": \"a cat\", \"steps\": 1,"
                + "\"width\": 256, \"height\": 256, \"image\": \"\"}").body(), "done");
        assertEquals(0L, blank.get("refImages"));
    }

    private static String dataUrl(java.awt.image.BufferedImage img) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }

    @Test void songServesTheWavWithRanges() throws Exception {
        String s = call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"caption\": \"country\", \"lyrics\": \"la\","
                + "\"duration\": 2, \"seed\": 5}").body();
        var done = event(s, "done");
        assertEquals(2.0, done.get("audioSeconds"));
        assertEquals("country", ((Map<?, ?>) done.get("request")).get("caption"));
        assertEquals(Placement.THIS_COMPUTER, done.get("ranOn"));
        var part = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + done.get("url")))
                .header("Range", "bytes=0-43").build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, part.statusCode());
        assertEquals(44, part.body().length);
        assertEquals("RIFF", new String(part.body(), 0, 4));
    }

    @Test void aSongRequestSentAsItIsMayOnlySetTheMusic() throws Exception {
        String ok = call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"request\": {\"caption\": \"country\", \"duration\": 2}}").body();
        assertEquals("country", ((Map<?, ?>) event(ok, "done").get("request")).get("caption"));
        for (String field : List.of("adapter", "adapter_scale", "synth_model", "lm_model", "vae", "lm_batch_size", "synth_batch_size", "style", "nonsense")) {
            var r = call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"request\": {\"caption\": \"c\", \"" + field + "\": \"x\"}}");
            assertEquals(400, r.statusCode(), field + ": " + r.body());
            assertTrue(r.body().contains("can't set " + field), r.body());
        }
        for (String value : List.of("2", "0", "1.5", "\"1\"", "[1]", "null"))
            assertEquals(400, call("POST", "/api/song", "{\"model\": \"song:yue2-3b\", \"request\": {\"style\": \"s\", \"synth_batch_size\": " + value + "}}").statusCode(), value);
        assertEquals(400, call("POST", "/api/song", "{\"model\": \"song:yue2-3b\", \"request\": {\"style\": \"s\", \"adapters\": [{\"name\": \"a\"}]}}").statusCode());
        assertEquals(200, call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"request\": {\"caption\": \"c\", \"adapter\": \"\", \"adapter_scale\": 1.0,"
                + "\"synth_model\": \"\", \"lm_model\": \"\", \"vae\": \"\", \"lm_batch_size\": 1, \"synth_batch_size\": 1}}").statusCode());
        // what the engine's own request, sent back, holds
        assertEquals(200, call("POST", "/api/song", "{\"model\": \"song:yue2-3b\", \"request\": {\"style\": \"s\", \"lm_batch_size\": 1,"
                + "\"synth_batch_size\": 1, \"adapters\": [], \"mp3_bitrate\": 128, \"abc_sampling\": {\"top_k\": 5}, \"semantic_sampling\": {\"temperature\": 1}}}").statusCode());
        for (String field : List.of("adapters", "lm_batch_size", "synth_batch_size", "caption"))
            assertEquals(400, call("POST", "/api/song", "{\"model\": \"song:yue2-3b\", \"request\": {\"style\": \"s\", \"" + field + "\": 2}}").statusCode(), field);
    }

    /** A YuE2 request past Yue2Model.MAX_FRAMES is a 400 that says so, before the stream begins; one at it is taken. */
    @Test void aYue2RequestPastMaxFramesIsA400() throws Exception {
        int max = Yue2Model.MAX_FRAMES;
        String longest = String.join(",", java.util.Collections.nCopies(max, "7")), over = longest + ",7";
        String body = "{\"model\": \"song:yue2-3b\", \"request\": {\"style\": \"s\", \"duration\": 2, %s}}";
        for (String key : List.of("semantic_tokens", "source_tokens")) {
            var r = call("POST", "/api/song", body.formatted("\"" + key + "\": \"" + over + "\""));
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains("semantic_tokens and source_tokens can list at most " + max + " frames"), r.body());
            var ok = call("POST", "/api/song", body.formatted("\"" + key + "\": \"" + longest + "\""));
            assertEquals(200, ok.statusCode(), ok.body());
        }
        for (String key : List.of("abc_sampling", "semantic_sampling")) {
            var r = call("POST", "/api/song", body.formatted("\"" + key + "\": {\"max_tokens\": " + (max + 1) + "}"));
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains("abc_sampling.max_tokens and semantic_sampling.max_tokens can be at most " + max), r.body());
            assertEquals(200, call("POST", "/api/song", body.formatted("\"" + key + "\": {\"max_tokens\": " + max + "}")).statusCode());
        }
    }

    /** Half a surrogate pair, which Yue2Model refuses, is a 400 before the stream begins, in a request given or built. */
    @Test void aYue2RequestWithHalfASurrogatePairIsA400() throws Exception {
        for (String body : List.of("{\"model\": \"song:yue2-3b\", \"request\": {\"style\": \"s\", \"lyrics\": \"la\\ud800\"}}",
                "{\"model\": \"song:yue2-3b\", \"caption\": \"s\", \"lyrics\": \"la\\udd1e\"}")) {
            var r = call("POST", "/api/song", body);
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains("half a surrogate pair"), r.body());
        }
    }

    /**
     * A YuE2 request that Yue2Model.checked refuses is a 400 with checked's own message before any byte of the stream,
     * whichever refusal it is and whether given whole or built from fields: Studio runs that one check on the request it
     * sends rather than knowing its rules. Too many frames, a max_tokens out of range, half a surrogate pair, a key
     * written with an escape or given twice (the one Studio sends is the last), a float field a float can't hold.
     */
    @Test void aYue2RequestYue2ModelRefusesIsA400BeforeTheStream() throws Exception {
        String over = "\"" + String.join(",", java.util.Collections.nCopies(Yue2Model.MAX_FRAMES + 1, "7")) + "\"";
        List<String> given = List.of("\"semantic_tokens\": " + over, "\"source_tokens\": " + over,
                "\"semantic_tok\\u0065ns\": " + over, "\"source_tokens\": \"1\", \"source_tokens\": " + over,
                "\"abc_sampling\": {\"max_tokens\": " + (Yue2Model.MAX_FRAMES + 1) + "}", "\"semantic_sampling\": {\"max_tokens\": 0}",
                "\"semantic_sampling\": {\"max_tokens\": 4294967396}", "\"lyrics\": \"la\\ud800\"", "\"lyrics\": \"\\udd1e\\ud834\"",
                "\"cfg_scale\": 1e39", "\"source_end\": -1e39");
        Map<String, String> bodies = new java.util.LinkedHashMap<>();   // the body sent, and the request checked refuses
        for (String fields : given) {
            String request = "{\"style\": \"s\", \"duration\": 2, " + fields + "}";
            bodies.put("{\"model\": \"song:yue2-3b\", \"request\": " + request + "}", request);
        }
        bodies.put("{\"model\": \"song:yue2-3b\", \"caption\": \"s\\ud800\", \"duration\": 2}", "{\"style\": \"s\\ud800\"}");
        bodies.put("{\"model\": \"song:yue2-3b\", \"caption\": \"s\", \"lyrics\": \"la\\udd1e\", \"duration\": 2}", "{\"lyrics\": \"la\\udd1e\"}");
        bodies.forEach((body, request) -> {
            String message = assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked(request), request).getMessage();
            var r = assertDoesNotThrow(() -> call("POST", "/api/song", body));
            assertEquals(400, r.statusCode(), body + " -> " + r.body());
            assertFalse(r.headers().firstValue("Content-Type").orElse("").contains("event-stream"), body);
            assertFalse(r.body().contains("event:"), r.body());
            assertEquals(message, Json.str(Json.object(r.body()), "error", null), body);
        });
        assertEquals(200, call("POST", "/api/song", "{\"model\": \"song:yue2-3b\", \"request\": {\"style\": \"s\", \"duration\": 2}}").statusCode());
    }

    /** An ACE-Step caption past AceStepModel.MAX_CAPTION is a 400 that says so, before the stream begins, either way it is sent. */
    @Test void aCaptionTooLongIsA400() throws Exception {
        String longest = "a".repeat(AceStepModel.MAX_CAPTION), over = longest + "a";
        for (String body : List.of("{\"model\": \"song:acestep-turbo\", \"caption\": \"%s\", \"duration\": 2}",
                "{\"model\": \"song:acestep-turbo\", \"request\": {\"caption\": \"%s\", \"duration\": 2}}")) {
            var r = call("POST", "/api/song", body.formatted(over));
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains("caption can be at most " + AceStepModel.MAX_CAPTION + " characters"), r.body());
            var ok = call("POST", "/api/song", body.formatted(longest));
            assertEquals(200, ok.statusCode(), ok.body());
            assertEquals(longest, ((Map<?, ?>) event(ok.body(), "done").get("request")).get("caption"));
        }
    }

    /** ACE-Step lyrics past AceStepModel.MAX_LYRICS are a 400 that says so, before the stream begins, either way they are sent. */
    @Test void lyricsTooLongAreA400() throws Exception {
        String longest = "a".repeat(AceStepModel.MAX_LYRICS), over = longest + "a";
        for (String body : List.of("{\"model\": \"song:acestep-turbo\", \"caption\": \"folk\", \"lyrics\": \"%s\", \"duration\": 2}",
                "{\"model\": \"song:acestep-turbo\", \"request\": {\"caption\": \"folk\", \"lyrics\": \"%s\", \"duration\": 2}}")) {
            var r = call("POST", "/api/song", body.formatted(over));
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains("lyrics can be at most " + AceStepModel.MAX_LYRICS + " characters"), r.body());
            var ok = call("POST", "/api/song", body.formatted(longest));
            assertEquals(200, ok.statusCode(), ok.body());
            assertEquals(longest, ((Map<?, ?>) event(ok.body(), "done").get("request")).get("lyrics"));
        }
    }

    /**
     * More ACE-Step audio codes than AceStepModel.MAX_AUDIO_CODES, in a request sent as it is (the only way to send them),
     * are a 400 that says so, before the stream begins, under the key the engine reads whichever way it is written.
     */
    @Test void audioCodesPastTheLongestSongAreA400() throws Exception {
        var most = new StringBuilder("0");
        for (int i = 1; i < AceStepModel.MAX_AUDIO_CODES; i++) most.append(',').append(i);
        String body = "{\"model\": \"song:acestep-turbo\", \"request\": {\"caption\": \"folk\", \"%s\": \"%s\", \"duration\": 2}}";
        for (String key : List.of("audio_codes", "audio\\u005fcodes")) {
            var r = call("POST", "/api/song", body.formatted(key, most + ",7"));
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains("audio_codes can hold at most " + AceStepModel.MAX_AUDIO_CODES + " codes"), r.body());
        }
        var ok = call("POST", "/api/song", body.formatted("audio_codes", most));
        assertEquals(200, ok.statusCode(), ok.body());
        assertEquals(most.toString(), ((Map<?, ?>) event(ok.body(), "done").get("request")).get("audio_codes"));
    }

    /**
     * An ACE-Step request that AceStepModel.checked refuses is a 400 with checked's own message before any byte of the
     * stream, whichever refusal it is and whether given whole or built from fields: Studio runs that one check on the
     * request it sends rather than knowing its rules. A caption or lyrics too long, too many audio codes, half a
     * surrogate pair, a key written with an escape or given twice (the one Studio sends is the last), a duration or a
     * float setting the engine refuses once loaded.
     */
    @Test void anAceStepRequestAceStepModelRefusesIsA400BeforeTheStream() throws Exception {
        String caption = "\"" + "a".repeat(AceStepModel.MAX_CAPTION + 1) + "\"", lyrics = "\"" + "a".repeat(AceStepModel.MAX_LYRICS + 1) + "\"";
        var codes = new StringBuilder("0");
        for (int i = 1; i <= AceStepModel.MAX_AUDIO_CODES; i++) codes.append(',').append(i);
        String over = "\"" + codes + "\"";
        List<String> given = List.of("\"caption\": " + caption, "\"lyrics\": " + lyrics, "\"audio_codes\": " + over,
                "\"c\\u0061ption\": " + caption, "\"audio\\u005fcodes\": " + over, "\"lyrics\": \"la\", \"lyrics\": " + lyrics,
                "\"audio_codes\": \"1\", \"audio_codes\": " + over, "\"lyrics\": \"la\\ud800\"", "\"lyrics\": \"\\udd1e\\ud834\"",
                "\"duration\": 0.01", "\"guidance_scale\": 1e39", "\"lm_temperature\": -1e39");
        Map<String, String> bodies = new java.util.LinkedHashMap<>();   // the body sent, and the request checked refuses
        for (String fields : given) {
            String request = "{\"duration\": 2, " + (fields.startsWith("\"caption\"") || fields.startsWith("\"c\\") ? "" : "\"caption\": \"folk\", ")
                    + fields + "}";
            bodies.put("{\"model\": \"song:acestep-turbo\", \"request\": " + request + "}", request);
        }
        bodies.put("{\"model\": \"song:acestep-turbo\", \"caption\": " + caption + ", \"duration\": 2}", "{\"caption\": " + caption + "}");
        bodies.put("{\"model\": \"song:acestep-turbo\", \"caption\": \"folk\", \"lyrics\": " + lyrics + ", \"duration\": 2}", "{\"lyrics\": " + lyrics + "}");
        bodies.put("{\"model\": \"song:acestep-turbo\", \"caption\": \"folk\\ud800\", \"duration\": 2}", "{\"caption\": \"folk\\ud800\"}");
        bodies.put("{\"model\": \"song:acestep-turbo\", \"caption\": \"folk\", \"lyrics\": \"la\\udd1e\", \"duration\": 2}", "{\"lyrics\": \"la\\udd1e\"}");
        bodies.put("{\"model\": \"song:acestep-turbo\", \"caption\": \"folk\", \"cfg\": 1e39, \"duration\": 2}", "{\"guidance_scale\": 1e39}");
        bodies.forEach((body, request) -> {
            String message = assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked(request), request).getMessage();
            var r = assertDoesNotThrow(() -> call("POST", "/api/song", body));
            assertEquals(400, r.statusCode(), body + " -> " + r.body());
            assertFalse(r.headers().firstValue("Content-Type").orElse("").contains("event-stream"), body);
            assertFalse(r.body().contains("event:"), r.body());
            assertEquals(message, Json.str(Json.object(r.body()), "error", null), body);
        });
        assertEquals(200, call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"request\": {\"caption\": \"folk\", \"duration\": 2}}").statusCode());
        assertEquals(200, call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"caption\": \"folk\", \"duration\": 2}").statusCode());
    }

    /** The requests the examples send are ones Studio would take. */
    @Test void theExamplesSongRequestsSetNothingElse() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"));
        while (!Files.exists(root.resolve("settings.gradle"))) root = root.getParent();
        Path requests = root.resolve("fornax-examples/src/main/resources/requests");
        assertTrue(StudioServer.ACE_FIELDS.containsAll(Json.object(Files.readString(requests.resolve("acestep-rusty.json"))).keySet()));
        assertTrue(StudioServer.YUE2_FIELDS.containsAll(Json.object(Files.readString(requests.resolve("yue2-rusty.json"))).keySet()));
    }

    /** On both sides of the limit, declared and in chunks. Over it, nothing but the limit (and one byte) is read. */
    @Test void aBodyOverTheLimitIsRefused() throws Exception {
        for (boolean chunked : new boolean[] {false, true})
            for (int over : new int[] {0, 1}) {
                byte[] json = "{\"id\": \"nothing\"}".getBytes();
                long length = StudioServer.MAX_BODY_BYTES + over;
                var body = HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.SequenceInputStream(new java.io.ByteArrayInputStream(json),
                        new java.io.InputStream() {   // then spaces, made as they are read
                            long left = length - json.length;
                            @Override public int read() { return left-- > 0 ? ' ' : -1; }
                        }));
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull/cancel"))
                        .POST(chunked ? body : HttpRequest.BodyPublishers.fromPublisher(body, length)).build();
                // one declared too long is refused unread, so past the drain a client still sending it can lose the 413 to the reset
                int tries = over == 1 && !chunked ? 10 : 1;
                HttpResponse<String> r = null;
                while (r == null) {
                    tries--;
                    try { r = client.send(request, HttpResponse.BodyHandlers.ofString()); }
                    catch (java.io.IOException reset) { if (tries == 0) throw reset; }
                }
                String what = "chunked " + chunked + ", over by " + over + ": " + r.body();
                assertEquals(over == 0 ? 400 : 413, r.statusCode(), what);
                assertTrue(r.body().contains(over == 0 ? "no model set named nothing" : "larger than 64 MB"), what);
            }
    }

    @Test void yue2SongTakesItsOwnRequestAndKeepsTheScore() throws Exception {
        String s = call("POST", "/api/song", "{\"model\": \"song:yue2-3b\", \"caption\": \"country rock\", \"lyrics\": \"la\","
                + "\"duration\": 2, \"bpm\": 120, \"keyscale\": \"D major\", \"seed\": 5}").body();
        var done = event(s, "done");
        var request = (Map<?, ?>) done.get("request");
        // yue2-rusty.json's shape: a style, no caption, BPM or key.
        assertEquals("country rock", request.get("style"));
        assertEquals(5L, request.get("lm_seed"));
        assertFalse(request.containsKey("caption") || request.containsKey("bpm") || request.containsKey("keyscale"));
        assertTrue(done.get("score").toString().startsWith("X:1"));
        assertTrue(done.get("license").toString().startsWith("CC BY-NC"));
        assertEquals(2.0, done.get("audioSeconds"));
        String name = done.get("url").toString().replaceAll(".*/|\\.wav$", "");
        assertTrue(Files.readString(dir.resolve("outputs").resolve(name + ".abc")).startsWith("X:1"));
    }

    private static boolean hasFfmpeg() { return Mp4.find(null) != null; }

    @Test void videoReportsBothStagesAndServesTheMp4() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        String png = java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(stillPng()));
        String s = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"a fornax at dusk\","
                + "\"image\": \"data:image/png;base64," + png + "\", \"width\": 160, \"height\": 128, \"frames\": 9, \"fps\": 8, \"seed\": 3}").body();
        var progress = event(s, "progress");
        assertEquals(2L, progress.get("stage"));
        assertEquals(3L, progress.get("steps"));
        assertTrue(s.contains("\"state\":\"encoding\""));
        var done = event(s, "done");
        assertEquals(320L, done.get("width"));  // the refine doubles the draft
        assertEquals(9L, done.get("frames"));
        assertEquals(true, done.get("audio"));
        var mp4 = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + done.get("url"))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals("video/mp4", mp4.headers().firstValue("Content-Type").orElse(""));
        assertEquals("ftyp", new String(mp4.body(), 4, 4));
        // Only the .mp4 is kept.
        try (var files = Files.list(dir.resolve("outputs"))) {
            assertEquals(List.of(done.get("url").toString().substring("/api/outputs/".length())),
                    files.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test void aFirstFrameOfAnySizeIsMadeTheClips() throws Exception {
        var square = new java.awt.image.BufferedImage(1024, 1024, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var one = server.keyframe(Requests.FIRST_FRAME, square, 672, 448, false);
        assertEquals("672x448", one.getWidth() + "x" + one.getHeight());
        var two = server.keyframe(Requests.FIRST_FRAME, square, 672, 448, true);
        assertEquals("1344x896", two.getWidth() + "x" + two.getHeight(), "the refine's, which is twice the draft's");
        // LTX's sizes are multiples of 32: the engine rounds others, halves up, and would scale a frame that isn't.
        var odd = server.keyframe(Requests.FIRST_FRAME, square, 144, 272, false);
        assertEquals("160x288", odd.getWidth() + "x" + odd.getHeight());
        odd = server.keyframe(Requests.FIRST_FRAME, square, 144, 272, true);
        assertEquals("320x576", odd.getWidth() + "x" + odd.getHeight());
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(500, 60, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out);
        var r = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"image\": \""
                + java.util.Base64.getEncoder().encodeToString(out.toByteArray()) + "\"}");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("too small"), r.body());
    }

    /** The stub, as the engine would not, fails on a first or end frame of another size. */
    @Test void theEngineHasTheFirstFrameAtItsOwnSize() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        for (boolean twoStage : new boolean[]{false, true}) {
            String s = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"width\": 144,"
                    + "\"height\": 128, \"frames\": 9, \"fps\": 8, \"steps\": 1, \"twoStage\": " + twoStage
                    + ", \"image\": \"" + pngDataUrl(300, 200) + "\"}").body();
            assertEquals(9L, event(s, "done").get("frames"), s);
        }
    }

    /** An end frame is made the clip's as the first is, beside it or alone; one of a shape no clip takes is refused. */
    @Test void anEndFrameIsMadeTheClipsAsTheFirstIs() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        for (String frames : List.of(", \"image\": \"" + pngDataUrl(300, 200) + "\", \"endImage\": \"" + pngDataUrl(200, 300) + "\"",
                ", \"endImage\": \"" + pngDataUrl(200, 300) + "\"")) {
            String s = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"width\": 144,"
                    + "\"height\": 128, \"frames\": 9, \"fps\": 8, \"steps\": 1, \"twoStage\": true" + frames + "}").body();
            assertEquals(9L, event(s, "done").get("frames"), s);
        }
        var r = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"endImage\": \""
                + pngDataUrl(500, 60) + "\"}");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("the end frame is too small"), r.body());
    }

    /** A bad end frame is refused before the first frame goes through ffmpeg: no ffmpeg runs, nor does the engine. */
    @Test void aBadEndFrameIsRefusedBeforeAnyWork() throws Exception {
        Path ran = dir.resolve("ffmpeg-ran");
        Path fake = dir.resolve("fake-ffmpeg");
        Files.writeString(fake, "#!/bin/sh\ntouch '" + ran + "'\nexit 1\n");
        assertTrue(fake.toFile().setExecutable(true));
        var checking = new StudioServer(studio, 0, fake.toString());
        checking.start();
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + checking.port() + "/api/video"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\","
                            + "\"width\": 144, \"height\": 128, \"frames\": 9, \"twoStage\": true, \"image\": \""
                            + pngDataUrl(300, 200) + "\", \"endImage\": \"" + pngDataUrl(500, 60) + "\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains("the end frame is too small"), r.body());
            assertFalse(Files.exists(ran), "ffmpeg ran for a clip that was to be refused");
        } finally {
            checking.stop();
        }
    }

    /** Two-stage's goes through H.264, as LTX was trained; one pass's doesn't. */
    @Test void twoStagesFirstFrameIsCompressed() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        var noise = new java.awt.image.BufferedImage(256, 256, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var random = new java.util.Random(1);
        for (int y = 0; y < 256; y++) for (int x = 0; x < 256; x++) noise.setRGB(x, y, random.nextInt(1 << 24));
        assertEquals(noise.getRGB(100, 100), server.keyframe(Requests.FIRST_FRAME, noise, 256, 256, false).getRGB(100, 100));
        var two = server.keyframe(Requests.FIRST_FRAME, noise, 128, 128, true);
        int same = 0;
        for (int x = 0; x < 256; x++) if (two.getRGB(x, 100) == noise.getRGB(x, 100)) same++;
        assertTrue(same < 128, same + " of 256 pixels are as they were");
    }

    /** A JPEG's start and its EXIF segment, of this byte order and orientation (as ExifOrientationTest makes one). */
    private static byte[] exifHeader(boolean le, int orientation) {
        var b = new java.io.ByteArrayOutputStream();
        b.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 4, 1, 2});   // another segment first
        b.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xE1, 0, 2 + 6 + 8 + 2 + 12, 'E', 'x', 'i', 'f', 0, 0});
        b.writeBytes(le ? new byte[]{'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, (byte) orientation, 0, 0, 0}
                : new byte[]{'M', 'M', 0, 42, 0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) orientation, 0, 0});
        return b.toByteArray();
    }

    /** A phone's picture is turned before its size is looked at: 500x60 stored, 60x500 as it is seen. */
    @Test void aPicturesExifOrientationIsApplied() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(500, 60, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpg", out);
        byte[] plain = out.toByteArray(), exif = exifHeader(false, 6);
        var turned = new java.io.ByteArrayOutputStream();
        turned.write(plain, 0, 2);
        turned.write(exif, 8, exif.length - 8);   // its EXIF segment alone
        turned.write(plain, 2, plain.length - 2);
        var r = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"image\": \""
                + Base64.getEncoder().encodeToString(turned.toByteArray()) + "\"}");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("60x500"), r.body());
    }

    /** The dev model too, beside the distilled one. */
    private void withDev() throws Exception {
        put(dir.resolve("hub"), "Lightricks/LTX-2.5", "diffusion_models/ltx-2.5-22b-dev-transformer-comfy-int8-convrot.safetensors");
    }

    private HttpResponse<String> videoRefused(String model, String rest) throws Exception {
        return call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-" + model + "\", \"prompt\": \"x\", \"width\": 160, \"height\": 128,"
                + " \"frames\": 9" + rest + "}");
    }

    @Test void devHasNoTwoStageRecipe() throws Exception {
        withDev();
        var r = videoRefused("dev", ", \"twoStage\": true");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("no two-stage recipe"), r.body());
        assertEquals(false, ((Map<?, ?>) model("video:ltx-2.5-dev").get("defaults")).get("twoStage"));
        assertEquals(true, ((Map<?, ?>) model("video:ltx-2.5-distilled").get("defaults")).get("twoStage"));
    }

    @Test void devIsOnePassByDefault() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        withDev();
        String s = videoRefused("dev", ", \"seed\": 3").body();
        assertEquals(20L, event(s, "progress").get("steps"));   // what reached the engine
        assertEquals(1L, event(s, "progress").get("stages"));
        var done = event(s, "done");
        assertEquals(false, done.get("twoStage"));
        assertEquals(160L, done.get("width"));   // not refined to twice it
        assertEquals(20L, done.get("steps"));
        assertEquals(3.0, done.get("cfg"));
    }

    @Test void theDistilledModelsGuidanceIsOne() throws Exception {
        for (String cfg : List.of("3", "1.5", "0")) {
            var r = videoRefused("distilled", ", \"cfg\": " + cfg);
            assertEquals(400, r.statusCode(), cfg);
            assertTrue(r.body().contains("guidance"), r.body());
        }
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        var done = event(videoRefused("distilled", ", \"cfg\": 1, \"twoStage\": false").body(), "done");
        assertEquals(1.0, done.get("cfg"));
        assertEquals(160L, done.get("width"));
    }

    /** What Studio's window sends for each model, and the one it sent for dev before it knew. */
    @Test void theWindowsRequestsForEachRecipe() throws Exception {
        withDev();
        for (String audio : List.of("true", "false")) {
            var old = videoRefused("dev", ", \"cfg\": 3, \"twoStage\": true, \"audio\": " + audio);
            assertEquals(400, old.statusCode());
            assertTrue(old.body().contains("distilled model"), old.body());   // what to use instead
            assertEquals(400, videoRefused("distilled", ", \"cfg\": 3, \"twoStage\": false, \"audio\": " + audio).statusCode());
        }
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        var two = event(videoRefused("distilled", ", \"cfg\": 1, \"twoStage\": true").body(), "done");
        assertEquals(true, two.get("twoStage"));
        assertEquals(320L, two.get("width"));
        String s = videoRefused("dev", ", \"cfg\": 2.5, \"steps\": 4, \"twoStage\": false, \"audio\": false").body();
        assertEquals(4L, event(s, "progress").get("steps"));
        assertEquals(2.5, event(s, "done").get("cfg"));   // only the distilled model's guidance is fixed
        assertEquals(false, event(s, "done").get("audio"));
    }

    @Test void videoWithoutAudioIsAModelOfItsOwn() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        String s = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"rain\", \"width\": 128,"
                + "\"height\": 128, \"frames\": 9, \"fps\": 8, \"steps\": 2, \"twoStage\": false, \"audio\": false}").body();
        var done = event(s, "done");
        assertEquals(false, done.get("audio"));
        assertEquals(128L, done.get("width"));
        assertEquals(2L, event(s, "progress").get("steps"));
        var silent = model("video:ltx-2.5-distilled+silent");
        assertEquals(true, silent.get("loaded"));
        assertFalse(((List<?>) silent.get("parts")).stream().anyMatch(p -> ((Map<?, ?>) p).get("role").equals("audio_vae")));
        assertEquals(false, model("video:ltx-2.5-distilled").get("loaded"));
        // the variant's files are in use as the model's own are (#749)
        var part = (Map<?, ?>) ((List<?>) silent.get("parts")).getFirst();
        var held = call("POST", "/api/models/files/delete", Json.write(Map.of("repo", part.get("repo"), "file", part.get("file"))));
        assertEquals(409, held.statusCode(), held.body());
        assertEquals("IN_USE", Json.object(held.body()).get("code"));
        assertEquals(true, Json.object(call("POST", "/api/models/unload", "{\"id\": \"video:ltx-2.5-distilled+silent\"}").body()).get("unloaded"));
    }

    @Test void videoWithoutFfmpegSaysWhereTheFramesAre() throws Exception {
        var bare = new StudioServer(studio, 0, null);
        bare.start();
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + bare.port() + "/api/video"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\","
                            + "\"width\": 128, \"height\": 128, \"frames\": 9, \"twoStage\": false, \"steps\": 1}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            String message = event(r.body(), "error").get("message").toString();
            assertTrue(message.contains("needs ffmpeg") && message.contains("-frames"), message);
        } finally {
            bare.stop();
        }
    }

    private Path stillPng() throws Exception {
        var img = new java.awt.image.BufferedImage(96, 64, java.awt.image.BufferedImage.TYPE_INT_RGB);
        Path p = dir.resolve("still.png");
        javax.imageio.ImageIO.write(img, "png", p.toFile());
        return p;
    }

    private static String pngDataUrl(int w, int h) throws Exception {
        return dataUrl(new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB));
    }

    /** seconds of silence at 16 kHz, mono, as a WAV data: URL. */
    private static String wavDataUrl(double seconds) {
        byte[] wav = Audio.ofMono(new float[(int) (seconds * 16000)], 16000).wav();
        return "data:audio/wav;base64," + Base64.getEncoder().encodeToString(wav);
    }

    @Test void whisperTranscribesWithWordTimesWhenAsked() throws Exception {
        var whisper = model("transcription:whisper-large-v3-turbo");
        assertEquals("transcription", whisper.get("kind"));
        assertEquals("whisper.cpp", whisper.get("engine"));
        assertEquals(true, whisper.get("available"));
        assertEquals(Map.of("words", true, "fast", false), whisper.get("defaults"));
        String s = call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \""
                + wavDataUrl(2) + "\", \"language\": \"de\", \"words\": true}").body();
        assertEquals("generating", event(s, "status").get("state"));
        assertEquals(100L, event(s, "progress").get("percent"));
        var done = event(s, "done");
        assertEquals("(stub) 2.0 seconds of audio.", done.get("text"));
        assertEquals("de", done.get("language"));
        assertEquals(2.0, done.get("audioSeconds"));
        assertEquals(true, done.get("stub"));
        assertEquals(Placement.THIS_COMPUTER, done.get("ranOn"));
        assertTrue(Json.dbl(done, "realtime", 0) > 0, done.toString());
        @SuppressWarnings("unchecked") var first = (Map<String, Object>) Json.list(done, "words").getFirst();
        assertEquals("(stub)", first.get("text"));   // stripped of whisper's leading space
        assertEquals(0.0, first.get("start"));
        assertEquals(1.0, first.get("end"));
        // without words asked for, none are sent, and the language is detected
        var plain = event(call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \""
                + wavDataUrl(1) + "\", \"language\": \"auto\"}").body(), "done");
        assertNull(plain.get("words"));
        assertEquals("en", plain.get("language"));
    }

    /** LFM3-Audio's prompt names the language spoken (#660): its 18, offered by name, asked for by code or name. */
    @Test void lfm3AudioTakesOneOfItsLanguages() throws Exception {
        put(dir.resolve("hub"), LlamaModel.Weights.LFM3_AUDIO.repo, LlamaModel.Weights.LFM3_AUDIO.modelFile);
        put(dir.resolve("hub"), LlamaModel.Weights.LFM3_AUDIO.repo, LlamaModel.Weights.LFM3_AUDIO.mmprojFile);
        @SuppressWarnings("unchecked") var defaults = (Map<String, Object>) model("transcription:lfm3-audio").get("defaults");
        assertEquals(false, defaults.get("words"));
        List<Object> languages = Json.list(defaults, "languages");
        assertEquals(18, languages.size());
        assertEquals(Map.of("code", "ar", "name", "Arabic"), languages.getFirst());   // in order of name
        assertTrue(languages.contains(Map.of("code", "de", "name", "German")), languages.toString());
        String audio = "\"audio\": \"" + wavDataUrl(1) + "\"";
        var unknown = call("POST", "/api/transcribe", "{\"model\": \"transcription:lfm3-audio\", " + audio + ", \"language\": \"xx\"}");
        assertEquals(400, unknown.statusCode(), unknown.body());
        assertTrue(unknown.body().contains("LFM3-Audio 2B (speech to text) doesn't know the language xx: it knows Arabic, Chinese,"),
                unknown.body());
        assertEquals(false, model("transcription:lfm3-audio").get("loaded"));   // refused before it loads
        var german = event(call("POST", "/api/transcribe", "{\"model\": \"transcription:lfm3-audio\", " + audio
                + ", \"language\": \"de\"}").body(), "done");
        assertEquals("(stub) 1.0 seconds of audio.", german.get("text"));
        assertEquals("German", german.get("language"));   // the name its prompt was given
        assertEquals("Japanese", event(call("POST", "/api/transcribe", "{\"model\": \"transcription:lfm3-audio\", " + audio
                + ", \"language\": \"japanese\"}").body(), "done").get("language"));
        assertNull(event(call("POST", "/api/transcribe", "{\"model\": \"transcription:lfm3-audio\", " + audio
                + ", \"language\": \"auto\"}").body(), "done").get("language"));   // left to the model
        var words = call("POST", "/api/transcribe", "{\"model\": \"transcription:lfm3-audio\", " + audio + ", \"words\": true}");
        assertEquals(400, words.statusCode(), words.body());   // text alone, as before
    }

    @Test void qwen3AsrIsFastAndTextOnlyAndRefusesWordsAndALanguage() throws Exception {
        var asr = model("transcription:qwen3-asr-0.6b");
        assertEquals(Map.of("words", false, "fast", true), asr.get("defaults"));
        assertEquals("llama.cpp", asr.get("engine"));
        assertEquals(false, model("transcription:qwen3-asr-1.7b").get("available"));
        String audio = "\"audio\": \"" + wavDataUrl(1) + "\"";
        var words = call("POST", "/api/transcribe", "{\"model\": \"transcription:qwen3-asr-0.6b\", " + audio + ", \"words\": true}");
        assertEquals(400, words.statusCode());
        assertTrue(words.body().contains("Qwen3-ASR 0.6B gives text only, with no word times: choose a Whisper model for them"), words.body());
        var language = call("POST", "/api/transcribe", "{\"model\": \"transcription:qwen3-asr-0.6b\", " + audio + ", \"language\": \"de\"}");
        assertEquals(400, language.statusCode());
        assertTrue(language.body().contains("detects the language itself"), language.body());
        assertNull(asr.get("defaults") instanceof Map<?, ?> d ? d.get("languages") : null);   // nothing to choose from
        assertEquals(false, model("transcription:qwen3-asr-0.6b").get("loaded"));   // refused before it loads
        var done = event(call("POST", "/api/transcribe", "{\"model\": \"transcription:qwen3-asr-0.6b\", " + audio
                + ", \"language\": \"auto\", \"words\": false}").body(), "done");
        assertEquals("(stub) 1.0 seconds of audio.", done.get("text"));
        assertNull(done.get("language"));
        assertNull(done.get("words"));
    }

    @Test void longAudioIsHeardInPiecesByQwen3Asr() throws Exception {
        String s = call("POST", "/api/transcribe", "{\"model\": \"transcription:qwen3-asr-0.6b\", \"audio\": \""
                + wavDataUrl(500) + "\"}").body();   // over two 240 s pieces: cut twice
        var percents = java.util.Arrays.stream(s.split("\n\n")).filter(b -> b.startsWith("event: progress\n"))
                .map(b -> Json.object(b.substring(b.indexOf("data: ") + 6)).get("percent")).toList();
        assertEquals(List.of(33L, 66L, 100L), percents);
        String text = (String) event(s, "done").get("text");
        assertEquals(3, text.split("\\(stub\\)").length - 1, text);
        assertEquals(false, event(s, "done").get("cutShort"));
    }

    @Test void cutShortIsWhenAnyPieceOfQwen3AsrsMayBe() throws Exception {
        // 500 s is three pieces; the stub's takes every token when it starts at full scale: the first piece does, alone.
        float[] pcm = new float[16000 * 500];
        pcm[0] = 1;
        String audio = "\"audio\": \"" + Base64.getEncoder().encodeToString(Audio.ofMono(pcm, 16000).wav()) + "\"}";
        assertEquals(true, event(call("POST", "/api/transcribe", "{\"model\": \"transcription:qwen3-asr-0.6b\", " + audio).body(), "done")
                .get("cutShort"));
        // Whisper never, of audio that Qwen3-ASR's is
        audio = "\"audio\": \"" + Base64.getEncoder().encodeToString(Audio.ofMono(new float[]{1, 0, 0, 0}, 16000).wav()) + "\"}";
        assertEquals(false, event(call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", " + audio).body(), "done")
                .get("cutShort"));
    }

    @Test void audioTooShortToHearIsTheEmptyTextFromQwen3AsrWithoutLoadingIt() throws Exception {
        String s = call("POST", "/api/transcribe", "{\"model\": \"transcription:qwen3-asr-0.6b\", \"audio\": \""
                + wavDataUrl(0.05) + "\"}").body();
        var done = event(s, "done");
        assertEquals("", done.get("text"));
        assertNull(done.get("realtime"));
        assertEquals(false, done.get("cutShort"));
        assertFalse(s.contains("\"loading\""), s);
        assertEquals(false, model("transcription:qwen3-asr-0.6b").get("loaded"));
        // Whisper pads it, and is asked
        assertEquals("(stub) 0.1 seconds of audio.", event(call("POST", "/api/transcribe",
                "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \"" + wavDataUrl(0.06) + "\"}").body(), "done").get("text"));
    }

    @Test void transcribeRefusesWhatIsntAWavOrNotATranscriptionModel() throws Exception {
        var notWav = call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \"aGVsbG8=\"}");
        assertEquals(400, notWav.statusCode());
        assertTrue(notWav.body().contains("the audio is not a WAV (")
                && notWav.body().contains("); convert other formats first, e.g. ffmpeg -i in.mp3 in.wav"), notWav.body());
        var none = call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\"}");
        assertEquals(400, none.statusCode());
        assertTrue(none.body().contains("no audio"), none.body());
        var slow = Audio.ofMono(new float[10], 1000).wav();
        var rate = call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \""
                + Base64.getEncoder().encodeToString(slow) + "\"}");
        assertEquals(400, rate.statusCode());
        assertTrue(rate.body().contains("sample rate must be from 8000"), rate.body());
        var fast = call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \""
                + Base64.getEncoder().encodeToString(Audio.ofMono(new float[10], 384_001).wav()) + "\"}");
        assertEquals(400, fast.statusCode());
        assertTrue(fast.body().contains("not 384001"), fast.body());
        var notBase64 = call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \"A\"}");
        assertEquals(400, notBase64.statusCode());
        assertTrue(notBase64.body().contains("the audio is not base64"), notBase64.body());
        var chat = call("POST", "/api/transcribe", "{\"model\": \"chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf\", \"audio\": \""
                + wavDataUrl(1) + "\"}");
        assertEquals(400, chat.statusCode());
        assertTrue(chat.body().contains("not a transcription model"), chat.body());
    }

    @Test void aTranscriptionThatFailsIsAnErrorEvent() throws Exception {
        studio.close();   // its pool then refuses to load anything
        var r = call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \"" + wavDataUrl(0.2) + "\"}");
        assertEquals(200, r.statusCode());
        assertNotNull(event(r.body(), "error").get("message"));
        assertFalse(r.body().contains("event: done"), r.body());
    }

    @Test void aTranscribeRequestOverItsLimitIsA413() throws Exception {
        server.maxTranscribeBytes = 1 << 10;
        String whisper = "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \"" + wavDataUrl(0.2) + "\"}";
        var declared = call("POST", "/api/transcribe", whisper);
        assertEquals(413, declared.statusCode(), declared.body());
        // with no length declared, as it is read
        var chunked = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/transcribe"))
                .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofInputStream(
                        () -> new java.io.ByteArrayInputStream(whisper.getBytes()))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(413, chunked.statusCode(), chunked.body());
        assertEquals(false, model("transcription:whisper-large-v3-turbo").get("loaded"));
        server.maxTranscribeBytes = whisper.length();   // at the limit, taken
        assertEquals(200, call("POST", "/api/transcribe", whisper).statusCode());
    }

    /** Past the drain the 413 closes the connection (a caller still sending may see a reset), and the server goes on. */
    @Test void aTranscribeRequestFarOverItsLimitLeavesTheServerFit() throws Exception {
        server.maxTranscribeBytes = 1 << 10;
        int length = StudioServer.DRAIN_BYTES * 4;
        for (boolean chunked : new boolean[]{false, true}) {
            int refused = 0;
            for (int i = 0; i < 10; i++) {
                var reply = new java.io.ByteArrayOutputStream();   // kept when a reset follows it
                try (var socket = new java.net.Socket("127.0.0.1", server.port())) {
                    socket.setSoTimeout(5000);
                    var out = socket.getOutputStream();
                    out.write(("POST /api/transcribe HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\n"
                            + (chunked ? "Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(length) + "\r\n"
                            : "Content-Length: " + length + "\r\n\r\n")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    out.write(new byte[length]);
                    if (chunked) out.write("\r\n0\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    for (int c; (c = socket.getInputStream().read()) != -1; ) reply.write(c);   // to its close: not kept open
                } catch (java.net.SocketException reset) { /* accepted past the drain; a timeout is not */ }
                String r = reply.toString(java.nio.charset.StandardCharsets.UTF_8);
                if (r.isEmpty()) continue;   // the reset came first
                assertTrue(r.startsWith("HTTP/1.1 413"), r);
                assertTrue(r.toLowerCase(java.util.Locale.ROOT).contains("\r\nconnection: close"), r);
                refused++;
            }
            assertTrue(refused > 0, "the 413 arrived at least once in 10, chunked " + chunked);
        }
        server.maxTranscribeBytes = StudioServer.MAX_TRANSCRIBE_BYTES;
        assertEquals(200, call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \""
                + wavDataUrl(0.2) + "\"}").statusCode());
    }

    @Test void aPageThatLeavesStopsTheTranscription() throws Exception {
        // The stub hears 100 s of audio in ten steps of a second each, unless the page going stops it.
        String body = "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \"" + wavDataUrl(100) + "\"}";
        try (var socket = new java.net.Socket("127.0.0.1", server.port())) {
            byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            socket.getOutputStream().write(("POST /api/transcribe HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + b.length + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().write(b);
            var in = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
            String line;
            while ((line = in.readLine()) != null && !line.equals("event: progress")) {}
            assertNotNull(line, "no progress: the transcription never started");
        }
        // The model is free again within moments, not when the abandoned transcription would have ended.
        long t0 = System.nanoTime();
        var done = event(call("POST", "/api/transcribe", "{\"model\": \"transcription:whisper-large-v3-turbo\", \"audio\": \""
                + wavDataUrl(1) + "\"}").body(), "done");
        assertEquals("(stub) 1.0 seconds of audio.", done.get("text"));
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L, "waited " + (System.nanoTime() - t0) / 1e9 + " s for the abandoned transcription");
    }

    @Test void inspectStreamsAReplyAboutTheImage() throws Exception {
        assertEquals(true, model("vision:qwen3-vl-4b").get("available"));
        assertEquals(false, model("vision:medgemma-4b").get("available"));
        assertTrue(model("vision:medgemma-4b").get("license").toString().contains("regulator"));
        // The vision models are the Inspect window's, not chat models.
        var status = Json.object(call("GET", "/api/models", null).body());
        assertFalse(Json.list(status, "models").stream().map(m -> ((Map<?, ?>) m).get("id").toString())
                .anyMatch(id -> id.startsWith("chat:") && id.contains("VL")));
        String s = call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"What is this?\","
                + "\"image\": \"" + pngDataUrl(2000, 1000) + "\"}").body();
        assertTrue(s.contains("event: token"));
        var done = event(s, "done");
        // Scaled down to 1280 on its longest side before the model sees it.
        assertEquals(1280L, done.get("width"));
        assertEquals(640L, done.get("height"));
        assertTrue(done.get("text").toString().contains("1280×640"), done.get("text").toString());
        assertNull(done.get("json"));
        assertTrue(((Number) done.get("generatedTokens")).intValue() > 0);
    }

    @Test void ocria1IsAskedWithThinkingOffAndItsOwnPromptWhenNoneIsGiven() throws Exception {
        assertTrue(model("vision:ocria-1").get("license").toString().contains("LlamaParse"));
        var done = event(call("POST", "/api/inspect", "{\"model\": \"vision:ocria-1\", \"image\": \"" + pngDataUrl(64, 48) + "\"}").body(),
                "done");
        assertTrue(done.get("text").toString().endsWith("thinking off."), done.toString());
        // a model without the default is asked as before
        var qwen = event(call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"What?\", \"image\": \""
                + pngDataUrl(64, 48) + "\"}").body(), "done");
        assertFalse(qwen.get("text").toString().contains("thinking off"), qwen.toString());
    }

    /** MedGemma is asked with its frequency penalty, which ends its greedy reviews (fornax4j#832); other models without one. */
    @Test void medgemmaIsAskedWithItsFrequencyPenalty() throws Exception {
        put(dir.resolve("hub"), LlamaModel.Weights.MEDGEMMA_4B.repo, LlamaModel.Weights.MEDGEMMA_4B.modelFile);
        put(dir.resolve("hub"), LlamaModel.Weights.MEDGEMMA_4B.repo, LlamaModel.Weights.MEDGEMMA_4B.mmprojFile);
        assertEquals(Catalog.MEDGEMMA_FREQUENCY_PENALTY, ((Map<?, ?>) model("vision:medgemma-4b").get("defaults")).get("frequencyPenalty"));
        var done = event(call("POST", "/api/inspect", "{\"model\": \"vision:medgemma-4b\", \"prompt\": \"Describe it.\", \"image\": \""
                + pngDataUrl(64, 48) + "\"}").body(), "done");
        assertTrue(done.get("text").toString().endsWith(", frequency penalty 0.3."), done.toString());
        var off = event(call("POST", "/api/inspect", "{\"model\": \"vision:medgemma-4b\", \"prompt\": \"Describe it.\","
                + " \"frequencyPenalty\": 0, \"image\": \"" + pngDataUrl(64, 48) + "\"}").body(), "done");
        assertFalse(off.get("text").toString().contains("frequency penalty"), "the page's 0 wins: " + off);
        for (String bad : List.of("2.5", "\"0.3\"")) {   // refused as the chat route and a server's frequency_penalty are
            var r = call("POST", "/api/inspect", "{\"model\": \"vision:medgemma-4b\", \"prompt\": \"Describe it.\","
                    + " \"frequencyPenalty\": " + bad + ", \"image\": \"" + pngDataUrl(64, 48) + "\"}");
            assertEquals(400, r.statusCode(), bad + ": " + r.body());
            assertTrue(r.body().contains("frequencyPenalty"), r.body());
        }
        var qwen = event(call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"What?\", \"image\": \""
                + pngDataUrl(64, 48) + "\"}").body(), "done");
        assertFalse(qwen.get("text").toString().contains("frequency penalty"), qwen.toString());
    }

    @Test void inspectWithASchemaGivesItsJson() throws Exception {
        String schema = "{\"type\": \"object\", \"properties\": {\"vendor\": {\"type\": \"string\"}, \"total\": {\"type\": \"number\"},"
                + "\"box\": {\"type\": \"array\", \"items\": {\"type\": \"integer\"}, \"minItems\": 4, \"maxItems\": 4}}}";
        String s = call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"Read it.\", \"schema\": " + schema
                + ", \"image\": \"" + pngDataUrl(64, 48) + "\"}").body();
        var json = (Map<?, ?>) event(s, "done").get("json");
        assertEquals("(stub)", json.get("vendor"));
        assertEquals(1L, json.get("total"));
        assertEquals(List.of(250L, 250L, 500L, 500L), json.get("box"));
    }

    @Test void aSchemaSentAsTextIsReadAsJson() throws Exception {
        String schema = Json.write("{\"type\": \"object\", \"properties\": {\"total\": {\"type\": \"number\"}}}");
        var done = event(call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"Read it.\", \"schema\": " + schema
                + ", \"image\": \"" + pngDataUrl(8, 8) + "\"}").body(), "done");
        assertEquals(1L, ((Map<?, ?>) done.get("json")).get("total"));
        // Text that isn't a JSON object is refused before anything is loaded.
        var r = call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"x\", \"schema\": \"[1]\","
                + "\"image\": \"" + pngDataUrl(8, 8) + "\"}");
        assertEquals(400, r.statusCode());
        // Nor is a schema that is neither an object nor its text: it isn't taken as none, for free text.
        var array = call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"x\", \"schema\": [1],"
                + "\"image\": \"" + pngDataUrl(8, 8) + "\"}");
        assertEquals(400, array.statusCode());
        assertTrue(array.body().contains("JSON object"), array.body());
        // Nor is text nested past the parser's limit, in a body that isn't.
        var deep = call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"x\", \"schema\": \""
                + "[".repeat(1_000_000) + "\", \"image\": \"" + pngDataUrl(8, 8) + "\"}");
        assertEquals(400, deep.statusCode(), deep.body());
        assertTrue(deep.body().contains("nested more than 128 levels deep"), deep.body());
    }

    @Test void anOcrModelReadsThenAnotherFillsTheSchema() throws Exception {
        // no Hub address, so asking after the models' usage asks nothing of the network
        server.about = new ModelAbout(null, null, false, () -> null, java.time.Clock.systemUTC(), new PrintStream(new ByteArrayOutputStream()));
        String s = call("POST", "/api/inspect", "{\"model\": \"vision:paddleocr-vl\", \"prompt\": \"Read the invoice.\","
                + "\"schema\": {\"type\": \"object\", \"properties\": {\"total\": {\"type\": \"number\"}}},"
                + "\"image\": \"" + pngDataUrl(64, 48) + "\"}").body();
        assertTrue(s.contains("\"state\":\"structuring\""), s);
        var done = event(s, "done");
        assertEquals("vision:qwen3-vl-4b", done.get("filledBy"));
        assertTrue(done.get("read").toString().startsWith("(stub)"));
        assertEquals(1L, ((Map<?, ?>) done.get("json")).get("total"));
        // a use of each (fornax4j#678), the answer's speed the filler's that made it, not the reader's
        var read = (Map<?, ?>) server.about.about("vision:paddleocr-vl").get("usage");
        var filled = (Map<?, ?>) server.about.about("vision:qwen3-vl-4b").get("usage");
        assertEquals(List.of(1L, 1L), List.of(read.get("uses"), filled.get("uses")), read + " " + filled);
        assertNull(read.get("tokensPerSecond"), read.toString());
    }

    @Test void aFillerWhoseThinkingIsOffFillsWithItOff() throws Exception {
        // Qwen3.5 can reason until maxTokens runs out: as the filler too, it is asked with its thinking off
        var qwen = LlamaModel.Weights.QWEN3_VL_4B;
        Files.delete(dir.resolve("hub").resolve("models--" + qwen.repo.replace("/", "--")).resolve("snapshots")
                .resolve(CatalogTest.pinned(qwen.repo, qwen.modelFile, "abc")).resolve(qwen.modelFile));
        var q35 = LlamaModel.Weights.QWEN3_5_4B;
        put(dir.resolve("hub"), q35.repo, q35.modelFile);
        put(dir.resolve("hub"), q35.repo, q35.mmprojFile);
        var done = event(call("POST", "/api/inspect", "{\"model\": \"vision:paddleocr-vl\", \"prompt\": \"Read the invoice.\","
                + "\"schema\": {\"type\": \"object\", \"properties\": {\"vendor\": {\"type\": \"string\"}}},"
                + "\"image\": \"" + pngDataUrl(64, 48) + "\"}").body(), "done");
        assertEquals("vision:qwen3.5-4b", done.get("filledBy"));
        assertEquals("(stub, thinking off)", ((Map<?, ?>) done.get("json")).get("vendor"));
    }

    @Test void anOcrModelWithASchemaAndNothingToFillItIsRefused() throws Exception {
        var qwen = LlamaModel.Weights.QWEN3_VL_4B;
        Files.delete(dir.resolve("hub").resolve("models--" + qwen.repo.replace("/", "--")).resolve("snapshots")
                .resolve(CatalogTest.pinned(qwen.repo, qwen.modelFile, "abc")).resolve(qwen.modelFile));
        var r = call("POST", "/api/inspect", "{\"model\": \"vision:paddleocr-vl\", \"prompt\": \"OCR:\","
                + "\"schema\": {\"type\": \"object\"}, \"image\": \"" + pngDataUrl(8, 8) + "\"}");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("download Qwen3-VL 4B"), r.body());
        // Without a schema it reads on its own.
        var done = event(call("POST", "/api/inspect", "{\"model\": \"vision:paddleocr-vl\", \"image\": \"" + pngDataUrl(8, 8) + "\"}").body(), "done");
        assertNull(done.get("read"));
        assertNull(done.get("filledBy"));
    }

    @Test void anImageClaimingTooManyPixelsIsRefusedBeforeItIsDecoded() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out);
        byte[] png = out.toByteArray();
        // IHDR's width and height (bytes 16 to 23) say 50000 × 50000, and its CRC (over bytes 12 to 28) agrees.
        var b = java.nio.ByteBuffer.wrap(png);
        b.putInt(16, 50_000).putInt(20, 50_000);
        var crc = new java.util.zip.CRC32();
        crc.update(png, 12, 17);
        b.putInt(29, (int) crc.getValue());
        var r = call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"x\", \"image\": \"data:image/png;base64,"
                + java.util.Base64.getEncoder().encodeToString(png) + "\"}");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("too large"), r.body());
    }

    @Test void aTransparentImageIsLaidOnWhite() {
        var clear = new java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        assertEquals(0xFFFFFF, StudioServer.fit(clear, StudioServer.INSPECT_MAX_SIDE).getRGB(1, 1) & 0xFFFFFF);
        var big = new java.awt.image.BufferedImage(2560, 100, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var fitted = StudioServer.fit(big, StudioServer.INSPECT_MAX_SIDE);
        assertEquals(1280, fitted.getWidth());
        assertEquals(0xFFFFFF, fitted.getRGB(10, 10) & 0xFFFFFF);
    }

    @Test void aSilentStreamIsKeptAlive() throws Exception {
        long was = Sse.keepAliveMillis;
        Sse.keepAliveMillis = 100;
        try {
            // The stub singer says nothing for 800 ms.
            String s = call("POST", "/api/song", "{\"model\": \"song:yue2-3b\", \"caption\": \"folk\", \"duration\": 1}").body();
            assertTrue(s.contains(": keep-alive\n\n"), s);
            event(s, "done");
        } finally {
            Sse.keepAliveMillis = was;
        }
    }

    @Test void refusesWhatItCannotDo() throws Exception {
        assertEquals(400, call("POST", "/api/chat", "{\"model\": \"chat:nope\"}").statusCode());
        assertEquals(400, call("POST", "/api/image", "{\"model\": \"song:acestep-turbo\", \"prompt\": \"x\"}").statusCode());
        assertEquals(400, call("POST", "/api/song", "{\"model\": \"song:acestep-turbo-lm4b\", \"caption\": \"x\"}").statusCode());
        assertEquals(400, call("POST", "/api/image", "{\"model\": \"image:flux2-klein\", \"prompt\": \"x\", \"width\": 100}").statusCode());
        assertEquals(400, call("POST", "/api/song", "{\"model\": \"song:yue2-3b\", \"caption\": \" \"}").statusCode());
        assertEquals(400, call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"frames\": 50}").statusCode());
        var tooLong = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"frames\": 321}");
        assertEquals(400, tooLong.statusCode(), tooLong.body());   // fornax-api's cap, Studio's too (#554)
        assertTrue(tooLong.body().contains("from 9 to 313"), tooLong.body());
        assertEquals(400, call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"width\": 100}").statusCode());
        assertEquals(400, call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\", \"image\": \"bm90IGFuIGltYWdl\"}").statusCode());
        assertEquals(400, call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-dev\", \"prompt\": \"x\"}").statusCode());
        // LTX's text encoder takes the prompt whole, as the image models' do: fornax-sd caps it for both
        var longVideo = call("POST", "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \""
                + "a".repeat(Requests.MAX_IMAGE_PROMPT + 1) + "\"}");
        assertEquals(400, longVideo.statusCode());
        assertTrue(longVideo.body().contains("prompt can be at most 4000 characters"), longVideo.body());
        assertEquals(400, call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"prompt\": \"x\"}").statusCode());
        assertEquals(400, call("POST", "/api/inspect", "{\"model\": \"vision:qwen3-vl-4b\", \"image\": \"" + pngDataUrl(8, 8) + "\"}").statusCode());
        assertEquals(400, call("POST", "/api/inspect", "{\"model\": \"vision:medgemma-4b\", \"prompt\": \"x\"}").statusCode());
        assertEquals(405, call("GET", "/api/chat", null).statusCode());
        assertEquals(404, call("GET", "/api/outputs/..%2Fsecret.png", null).statusCode());
        assertEquals(404, call("GET", "/api/models/extra", null).statusCode());
    }

    /** FORNAX_STUDIO_STUB takes the kinds Studio runs itself, and refuses one no stub answers, naming those it takes. */
    @Test
    void theStubSettingTakesOnlyKindsAStubAnswers() {
        assertEquals(EnumSet.of(Catalog.Kind.chat, Catalog.Kind.image), StudioServer.stubKinds(" chat, ,image "));
        assertEquals(EnumSet.noneOf(Catalog.Kind.class), StudioServer.stubKinds(""));
        for (String bad : new String[] {"embedding", "chat,embedding", "speech", "stems", "rerank", "imag"}) {
            var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.stubKinds(bad));
            assertTrue(e.getMessage().contains("the kinds it takes are chat, image, song, video, vision, transcription"),
                    e.getMessage());
        }
    }

    /** Health says the pool's budget and where it came from (#247): this one's, set by its test. */
    @Test
    void healthSaysTheBudget() throws Exception {
        assertEquals(Map.of("bytes", 1L << 30, "source", "set", "reason", "set"),
                Json.object(call("GET", "/api/health", null).body()).get("budget"));
    }

    /** FORNAX_STUDIO_PARENT_PID: a pid above 0, or none when unset or blank; anything else refused in one line naming it. */
    @Test
    void theParentSettingTakesAPidOrNothing() {
        assertEquals(java.util.OptionalLong.of(4242), StudioServer.parentPid(" 4242\n"));
        assertEquals(java.util.OptionalLong.empty(), StudioServer.parentPid(null));
        assertEquals(java.util.OptionalLong.empty(), StudioServer.parentPid(" "));
        for (String bad : new String[] {"the-app", "12 34", "0", "-5", "4242x", "99999999999999999999"}) {
            var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.parentPid(bad));
            assertEquals("FORNAX_STUDIO_PARENT_PID is \"" + bad.strip() + "\", not a process id; leave it unset to run without a"
                    + " parent", e.getMessage());
        }
        var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.parentPid("1\n2"));
        assertEquals("FORNAX_STUDIO_PARENT_PID is \"1?2\", not a process id; leave it unset to run without a parent", e.getMessage(),
                "one line, whatever the value holds");
    }

    @Test void movesTheHomeFromBeforeTheRenameOnceWhenItIsTheOnlyOne() throws Exception {
        Path user = Files.createDirectories(dir.resolve("user"));
        var err = new ByteArrayOutputStream();
        assertEquals(user.resolve(".fornax-studio"), StudioServer.defaultHome(user, new PrintStream(err, true)));
        assertFalse(Files.exists(user.resolve(".fornax-studio")), "nothing made when there is nothing to move");

        Files.writeString(Files.createDirectories(user.resolve(".kiln-studio/outputs")).resolve("a.png"), "png");
        assertEquals(user.resolve(".fornax-studio"), StudioServer.defaultHome(user, new PrintStream(err, true)));
        assertEquals("png", Files.readString(user.resolve(".fornax-studio/outputs/a.png")));
        assertFalse(Files.exists(user.resolve(".kiln-studio")));
        assertTrue(err.toString().contains("Moved " + user.resolve(".kiln-studio")), err.toString());
    }

    @Test void leavesBothHomesWhereTheyAreWhenTheNewOneExists() throws Exception {
        Path user = Files.createDirectories(dir.resolve("user"));
        Files.createDirectories(user.resolve(".kiln-studio"));
        Files.createDirectories(user.resolve(".fornax-studio"));
        var err = new ByteArrayOutputStream();
        assertEquals(user.resolve(".fornax-studio"), StudioServer.defaultHome(user, new PrintStream(err, true)));
        assertTrue(Files.isDirectory(user.resolve(".kiln-studio")), "the old one isn't merged or removed");
        assertEquals("", err.toString());
    }

    @Test void keepsTheHomeFromBeforeTheRenameAndSaysWhyWhenItCantBeMoved() throws Exception {
        Path user = Files.createDirectories(dir.resolve("user"));
        Files.createDirectories(user.resolve(".kiln-studio"));
        assumeTrue(user.toFile().setWritable(false), "a folder that can't be written to");
        try {
            assumeTrue(!Files.isWritable(user), "not as root, who writes anywhere");
            var err = new ByteArrayOutputStream();
            assertEquals(user.resolve(".kiln-studio"), StudioServer.defaultHome(user, new PrintStream(err, true)));
            assertTrue(Files.isDirectory(user.resolve(".kiln-studio")));
            assertTrue(err.toString().startsWith("[fornax-studio] WARN: keeping " + user.resolve(".kiln-studio")), err.toString());
            assertTrue(err.toString().contains("AccessDeniedException"), err.toString());
        } finally {
            user.toFile().setWritable(true);
        }
    }

    @Test void healthSaysTheCommitAndTheEnginesItIsBuiltFrom() throws Exception {
        var health = Json.object(call("GET", "/api/health", null).body());
        var built = BuildFacts.read();
        assertEquals(built.commit(), health.get("fornaxCommit"));
        assertNotNull(health.get("fornaxCommit"), "the build writes the commit (git is there)");
        var engines = Json.list(health, "engines");
        assertEquals(built.shipped(BuildFacts::located).stream().map(e -> Map.of("name", e.name(), "version", e.version())).toList(), engines);
        assertTrue(engines.stream().map(e -> ((Map<?, ?>) e).get("name")).toList()
                .containsAll(List.of("llama.cpp", "stable-diffusion.cpp", "acestep.cpp", "yue2.cpp", "whisper.cpp")), engines.toString());
    }
}
