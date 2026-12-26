package org.fornax4j.examples;

import org.fornax4j.Models;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.fornax4j.Audio;
import org.fornax4j.HfCache;
import org.fornax4j.acestep.AceStepModel;
import org.fornax4j.demucs.DemucsModel;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.sd.DiffusionModel;
import org.fornax4j.tts.TtsModel;
import org.fornax4j.whisper.WhisperModel;
import org.fornax4j.yue2.Yue2Model;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A request opens no files and runs no programs, in every engine: what one names, and what it merely holds. Each engine
 * runs in a child JVM with opens.c preloaded, which logs each file its library opens or asks about, and each program run,
 * from when the model has loaded. An engine that reads its model's own files during a request says which.
 */
@EnabledOnOs(OS.LINUX)
class RequestOpensIT {
    /** The words every request names a file by: none may be in the log. */
    static final String NAMED = "opened-by-a-request";
    @TempDir Path dir;

    enum Engine {
        LLAMA(() -> LlamaModel.Weights.QWEN3_VL_4B.downloaded()), ASR(() -> LlamaModel.Weights.QWEN3_ASR_0_6B.downloaded()),
        EMBEDDINGS(() -> LlamaModel.Weights.QWEN3_EMBEDDING_0_6B.downloaded()), RERANK(() -> LlamaModel.Weights.QWEN3_RERANKER_0_6B.downloaded()),
        KOKORO(() -> TtsModel.Weights.KOKORO.downloaded()), VOXCPM2(() -> TtsModel.Weights.VOXCPM2.downloaded()),
        // sd.cpp loads its parts when they are first needed
        DIFFUSION(() -> found(KLEIN, KLEIN_FILE) && found(FLUX2, FLUX2_VAE) && found(Z, Z_LLM), KLEIN_FILE, FLUX2_VAE, Z_LLM),
        WHISPER(() -> WhisperModel.Weights.BASE_EN.downloaded()),
        DEMUCS(() -> DemucsModel.Weights.HTDEMUCS.downloaded()),
        // these two read their parts for each request
        ACESTEP(() -> found(ACE, "acestep-v15-turbo-Q8_0.gguf"), "acestep-5Hz-lm-4B-Q8_0.gguf", "Qwen3-Embedding-0.6B-Q8_0.gguf", "acestep-v15-turbo-Q8_0.gguf", "vae-BF16.gguf"),
        YUE2(() -> found(YUE, "YuE2-3B-Q8_0.gguf"), "YuE2-3B-Q8_0.gguf", "YuE2-Vae-F32.gguf"),
        /** No engine: loads the library it is given. */
        CONTROL(() -> false);

        final Supplier<Boolean> downloaded;
        /** The ends of the paths of its model's files, which it may open during a request. */
        final Set<String> own;

        Engine(Supplier<Boolean> downloaded, String... own) {
            this.downloaded = downloaded;
            this.own = Arrays.stream(own).map(f -> f.substring(f.lastIndexOf('/') + 1)).collect(java.util.stream.Collectors.toSet());
        }
    }

    static final String KLEIN = "black-forest-labs/FLUX.2-klein-base-4b-fp8", KLEIN_FILE = "flux-2-klein-base-4b-fp8.safetensors";
    static final String FLUX2 = "Comfy-Org/flux2-dev", FLUX2_VAE = "split_files/vae/flux2-vae.safetensors";
    static final String Z = "Comfy-Org/z_image_turbo", Z_LLM = "split_files/text_encoders/qwen_3_4b.safetensors";
    static final String ACE = "Serveurperso/ACE-Step-1.5-GGUF", YUE = "Serveurperso/YuE2-GGUF";

    static boolean found(String repo, String file) { return HfCache.find(repo, file).isPresent(); }

    @ParameterizedTest
    @EnumSource(value = Engine.class, mode = EnumSource.Mode.EXCLUDE, names = "CONTROL")
    @Models({"qwen3-vl-4b", "qwen3-asr-0.6b", "qwen3-embedding-0.6b", "qwen3-reranker-0.6b", "kokoro", "voxcpm2",
            "flux2-klein", "whisper-base.en", "thepatch/htdemucs-GGUF/htdemucs-42M-v1.0-F32.gguf", "ace-step", "yue2"})
    void aRequestOpensNothing(Engine engine) throws Exception {
        assumeTrue(engine.downloaded.get(), "model not downloaded");
        var log = run(engine);
        var unexpected = new TreeSet<String>();
        for (String line : log) {
            String path = line.substring(line.indexOf(' ', line.indexOf(' ') + 1) + 1);
            Path p = Path.of(path);
            // a Hugging Face cache's file may be opened by its link's name or by its blob's
            boolean own = engine.own.contains(String.valueOf(p.getFileName())) || ownBlobs(engine).contains(path);
            String at = p.normalize().toString();
            boolean system = at.startsWith("/proc/") || at.startsWith("/sys/") || at.startsWith("/dev/")
                    // ROCm's kernels, which rocBLAS reads when they are first needed
                    || at.matches("/(lib64|usr/lib64|usr/lib/[^/]+|opt/rocm[^/]*/lib)/(rocblas|hipblaslt)/library(/[^/]*)?");
            if (line.startsWith("exec") || line.startsWith("spawn") || path.contains(NAMED) || !own && !system) unexpected.add(line);
        }
        assertEquals(Set.of(), unexpected);
    }

    /** The watcher sees what it is for: a file an engine opens, its model's, while it loads. */
    @ParameterizedTest
    @EnumSource(value = Engine.class, names = {"KOKORO", "WHISPER"})
    @Models({"qwen3-vl-4b", "qwen3-asr-0.6b", "qwen3-embedding-0.6b", "qwen3-reranker-0.6b", "kokoro", "voxcpm2",
            "flux2-klein", "whisper-base.en", "thepatch/htdemucs-GGUF/htdemucs-42M-v1.0-F32.gguf", "ace-step", "yue2"})
    void theWatcherSeesAModelLoad(Engine engine) throws Exception {
        assumeTrue(engine.downloaded.get(), "model not downloaded");
        Files.createFile(dir.resolve("on"));
        assertTrue(run(engine).stream().anyMatch(l -> l.startsWith("open ") && (l.endsWith(".gguf") || l.endsWith(".bin") || l.contains("/blobs/"))));
    }

    /**
     * ggml's loader runs any backend it finds in the directory it is started in, and the one GGML_BACKEND_PATH names; the
     * stem engine's, any beside its own library. Each library planted here only leaves a mark. That no name like theirs is
     * even asked about while the model loads covers every other directory, the model's included.
     */
    @ParameterizedTest
    @EnumSource(value = Engine.class, mode = EnumSource.Mode.EXCLUDE, names = "CONTROL")
    @Models({"qwen3-vl-4b", "qwen3-asr-0.6b", "qwen3-embedding-0.6b", "qwen3-reranker-0.6b", "kokoro", "voxcpm2",
            "flux2-klein", "whisper-base.en", "thepatch/htdemucs-GGUF/htdemucs-42M-v1.0-F32.gguf", "ace-step", "yue2"})
    void aPlantedLibraryIsNotLoaded(Engine engine) throws Exception {
        assumeTrue(engine.downloaded.get(), "model not downloaded");
        Path lib = mark();
        Path here = Files.createDirectory(dir.resolve("here")), natives = Files.createDirectory(dir.resolve("natives"));
        for (Path planted : List.of(here, natives))
            for (String n : List.of("blas", "cpu", "cpu-x", "cuda", "hip", "metal", "vulkan", "vulkan-x", "rpc"))
                Files.copy(lib, planted.resolve("libggml-" + n + ".so"));
        try (var real = Files.list(Path.of(System.getProperty("fornax.library.path")))) {
            for (Path f : real.toList()) Files.createSymbolicLink(natives.resolve(f.getFileName()), f.toAbsolutePath());
        }
        Files.createFile(dir.resolve("on"));
        var log = run(engine, here, natives, java.util.Map.of("GGML_BACKEND_PATH", lib.toString()));
        assertFalse(Files.exists(dir.resolve("mark")), "a planted library was loaded");
        assertEquals(List.of(), log.stream().filter(l -> l.contains("libggml-") || l.endsWith(lib.toString())).toList());
    }

    /** The mark is left when its library is loaded, with the same environment: the test above isn't passing for nothing. */
    @org.junit.jupiter.api.Test
    @Models({})
    void theMarkIsLeftWhenALibraryIsLoaded() throws Exception {
        Path lib = mark();
        run(Engine.CONTROL, dir, Path.of(System.getProperty("fornax.library.path")), java.util.Map.of("CONTROL", lib.toString()));
        assertTrue(Files.exists(dir.resolve("mark")));
    }

    private Path mark() throws Exception {
        Path c = Files.writeString(dir.resolve("mark.c"), """
            #include <fcntl.h>
            #include <stdlib.h>
            __attribute__((constructor)) static void mark(void) { open(getenv("MARK"), O_CREAT | O_WRONLY, 0600); }
            int ggml_backend_score(void) { return 1; }
            """);
        Path lib = dir.resolve("mark.so");
        assertEquals(0, compile(c, lib), "the mark doesn't compile");
        return lib;
    }

    private static Set<String> ownBlobs(Engine e) {
        var out = new TreeSet<String>();
        for (String[] f : new String[][] {{KLEIN, KLEIN_FILE}, {FLUX2, FLUX2_VAE}, {Z, Z_LLM}, {ACE, "acestep-5Hz-lm-4B-Q8_0.gguf"},
                {ACE, "Qwen3-Embedding-0.6B-Q8_0.gguf"}, {ACE, "acestep-v15-turbo-Q8_0.gguf"}, {ACE, "vae-BF16.gguf"}, {YUE, "YuE2-3B-Q8_0.gguf"}, {YUE, "YuE2-Vae-F32.gguf"}})
            if (e.own.contains(f[1].substring(f[1].lastIndexOf('/') + 1)))
                HfCache.find(f[0], f[1]).ifPresent(p -> {
                    try { out.add(p.toRealPath().toString()); } catch (java.io.IOException x) { /* then it isn't opened by that name */ }
                });
        return out;
    }

    private static int compile(Path c, Path so) throws Exception {
        try {
            return new ProcessBuilder("cc", "-O1", "-fPIC", "-shared", "-o", so.toString(), c.toString(), "-ldl").inheritIO().start().waitFor();
        } catch (java.io.IOException e) {
            assumeTrue(false, "no C compiler to build the test's library with");
            return -1;
        }
    }

    private List<String> run(Engine engine) throws Exception { return run(engine, null, Path.of(System.getProperty("fornax.library.path")), java.util.Map.of()); }

    private List<String> run(Engine engine, Path in, Path natives, java.util.Map<String, String> environment) throws Exception {
        Path c = dir.resolve("opens.c"), so = dir.resolve("opens.so"), log = dir.resolve("log"), err = dir.resolve("err");
        try (var source = RequestOpensIT.class.getResourceAsStream("/opens.c")) { Files.write(c, source.readAllBytes()); }
        assertEquals(0, compile(c, so), "the watcher doesn't compile");
        var b = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Dfornax.library.path=" + natives.toAbsolutePath(),
                "-cp", System.getProperty("java.class.path"), RequestOpensIT.class.getName(), engine.name(), dir.toString())
                .redirectOutput(dir.resolve("out").toFile()).redirectError(err.toFile());
        if (in != null) b.directory(in.toFile());
        b.environment().putAll(environment);
        b.environment().put("MARK", dir.resolve("mark").toString());
        b.environment().put("LD_PRELOAD", so.toString());
        b.environment().put("OPENS_ON", dir.resolve("on").toString());
        b.environment().put("OPENS_LOG", log.toString());
        Process p = b.start();
        if (!p.waitFor(8, TimeUnit.MINUTES)) {
            p.destroyForcibly();
            fail("no answer in 8 minutes: " + Files.readString(err));
        }
        assertEquals(0, p.exitValue(), Files.readString(err));
        assertTrue(Files.readString(dir.resolve("out")).contains("made the requests"), Files.readString(err));
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    // ---- in the child JVM ----

    private static Path on;
    private static String named;

    /** Makes a request with the watcher on. One refused is as good as one answered: what matters is what was opened. */
    private static void request(Runnable r) throws Exception {
        if (!Files.exists(on)) Files.createFile(on);
        try { r.run(); } catch (IllegalStateException | IllegalArgumentException | DiffusionFailed e) { System.err.println("refused: " + e.getMessage()); }
    }

    private static final class DiffusionFailed extends RuntimeException {
        private static final long serialVersionUID = 1L;
        DiffusionFailed(Throwable t) { super(t); }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[1]);
        on = dir.resolve("on");
        named = Files.writeString(dir.resolve(NAMED), "x").toString();
        Audio second = Audio.ofMono(new float[16000], 16000);
        switch (Engine.valueOf(args[0])) {
            case CONTROL -> System.load(System.getenv("CONTROL"));
            case LLAMA -> {
                try (var m = new LlamaModel(LlamaModel.Weights.QWEN3_VL_4B)) {
                    chats(m, "image_url");
                    request(() -> m.complete("@" + named + " <image:" + named + ">", LlamaModel.Options.DEFAULT.withMaxTokens(2), null));
                    request(() -> m.chatJson("{\"max_tokens\": 4, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"json_schema\": {\"$ref\": \"file://"
                            + named + "\"}}", (Consumer<String>) null));
                    request(() -> m.chatJson("{\"max_tokens\": 2, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"chat_template\": \"" + named
                            + "\", \"grammar_file\": \"" + named + "\", \"chat_template_file\": \"" + named + "\"}", (Consumer<String>) null));
                }
            }
            case ASR -> { try (var m = new LlamaModel(LlamaModel.Weights.QWEN3_ASR_0_6B)) { chats(m, "input_audio"); } }
            case EMBEDDINGS -> { try (var m = new LlamaModel(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B)) { request(() -> m.embed(List.of(named, "@" + named))); } }
            case RERANK -> { try (var m = new LlamaModel(LlamaModel.Weights.QWEN3_RERANKER_0_6B)) { request(() -> m.rerank(named, List.of(named, "@" + named))); } }
            case KOKORO -> { try (var m = new TtsModel(TtsModel.Weights.KOKORO)) { speak(m, null); speak(m, "af_heart"); speak(m, named); } }
            case VOXCPM2 -> { try (var m = new TtsModel(TtsModel.Weights.VOXCPM2)) { speak(m, null); speak(m, named); } }
            case DIFFUSION -> {
                var c = DiffusionModel.Config.builder().diffusionModel(HfCache.require(KLEIN, KLEIN_FILE).toString())
                        .vae(HfCache.require(FLUX2, FLUX2_VAE).toString()).llm(HfCache.require(Z, Z_LLM).toString()).build();
                try (var m = new DiffusionModel(c)) {
                    for (String prompt : List.of("a cat", named, "@" + named, "<lora:" + named + ":1> a cat", "<image:" + named + ">", "\\<image:" + named + ">",
                            "<embedding:" + named + ">", "\\<embedding:" + named + ">"))
                        request(() -> {
                            try { m.generate(new DiffusionModel.Request(prompt, 256, 256, 1, 1, 1)); }
                            catch (IllegalArgumentException e) { throw e; }
                            catch (RuntimeException e) { throw new DiffusionFailed(e); }
                        });
                }
            }
            case WHISPER -> {
                try (var m = new WhisperModel(WhisperModel.Weights.BASE_EN)) {
                    request(() -> m.transcribe(second, WhisperModel.Options.DEFAULT.withInitialPrompt(named)));
                    request(() -> m.transcribe(second, WhisperModel.Options.DEFAULT.withLanguage(named)));
                }
            }
            case DEMUCS -> { try (var m = new DemucsModel(DemucsModel.Weights.HTDEMUCS)) { request(() -> m.separate(Audio.ofMono(new float[44100], 44100))); } }
            case ACESTEP -> {
                String lm = HfCache.require(ACE, "acestep-5Hz-lm-4B-Q8_0.gguf").toString();
                try (var m = new AceStepModel(lm, HfCache.require(ACE, "Qwen3-Embedding-0.6B-Q8_0.gguf").toString(),
                        HfCache.require(ACE, "acestep-v15-turbo-Q8_0.gguf").toString(), HfCache.require(ACE, "vae-BF16.gguf").toString(), true)) {
                    String n = quoted(named);
                    for (String extra : List.of("", ", \"adapter\": " + n + ", \"adapter_scale\": 1", ", \"synth_model\": " + n, ", \"lm_model\": " + n, ", \"vae\": " + n,
                            ", \"audio_codes\": " + n + ", \"task_type\": \"cover\"", ", \"track\": " + n, ", \"src_audio\": " + n + ", \"ref_audio\": " + n))
                        request(() -> m.generate("{\"caption\": " + n + ", \"lyrics\": " + n + ", \"duration\": 2, \"inference_steps\": 1, \"seed\": 1, \"lm_seed\": 1" + extra + "}"));
                }
            }
            case YUE2 -> {
                try (var m = new Yue2Model(HfCache.require(YUE, "YuE2-3B-Q8_0.gguf").toString(), HfCache.require(YUE, "YuE2-Vae-F32.gguf").toString(), true, 0)) {
                    String n = quoted(named);
                    for (String extra : List.of("", ", \"adapters\": [{\"name\": " + n + ", \"scale\": 1}]", ", \"abc\": " + n, ", \"source_tokens\": " + n))
                        request(() -> m.generate("{\"style\": " + n + ", \"lyrics\": \"la\", \"duration\": 2, \"steps\": 1, \"seed\": 1, \"lm_seed\": 1, \"cot\": false" + extra + "}"));
                }
            }
        }
        System.out.println("made the requests");
    }

    private static String quoted(String s) { return "\"" + s + "\""; }

    private static void speak(TtsModel m, String voice) throws Exception {
        request(() -> m.speak(named + " @" + named, voice, TtsModel.Options.DEFAULT.withSeed(1), null));
    }

    /** Media in a chat that holds, or names, what a decoder might follow. */
    private static void chats(LlamaModel m, String type) throws Exception {
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", png);
        List<byte[]> files = new ArrayList<>(List.of(png.toByteArray(), Arrays.copyOf(png.toByteArray(), 40), Audio.ofMono(new float[16000], 16000).wav()));
        for (String s : List.of("<MPD profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\"><Period><AdaptationSet><Representation><BaseURL>file://" + named
                        + "</BaseURL></Representation></AdaptationSet></Period></MPD>", "#EXTM3U\n#EXTINF:1,\n" + named + "\n", "ffconcat version 1.0\nfile '" + named + "'\n",
                "RIFF\u0004\0\0\0WEBPVP8 " + named, named, ""))
            files.add(s.getBytes(StandardCharsets.ISO_8859_1));
        List<String> data = new ArrayList<>(List.of(named, "file://" + named, "@" + named));
        for (byte[] f : files) data.add((type.equals("image_url") ? "data:image/png;base64," : "") + Base64.getEncoder().encodeToString(f));
        for (String d : data) {
            String part = type.equals("image_url") ? "{\"type\": \"image_url\", \"image_url\": {\"url\": \"" + d + "\"}}"
                    : "{\"type\": \"input_audio\", \"input_audio\": {\"data\": \"" + d + "\", \"format\": \"wav\"}}";
            request(() -> m.chatJson("{\"max_tokens\": 2, \"messages\": [{\"role\": \"user\", \"content\": [" + part
                    + ", {\"type\": \"text\", \"text\": \"hi\"}]}]}", (Consumer<String>) null));
        }
    }
}
