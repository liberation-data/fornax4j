package org.fornax4j.llama;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Model;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-llama's Qwen3-ASR and LFM3-Audio provider without a model or the native library: what it opens, refuses and sizes (#553). */
class SpeechRecognitionProviderTest {
    @TempDir Path dir;
    final SharedState shared = new SharedState();
    /** The KV caches asked for: "file@tokens". */
    final List<String> kvAsked = new CopyOnWriteArrayList<>();
    /** The runtime the provider shares, once made. */
    LocalRuntime runtime;

    @AfterEach
    void closeShared() { shared.close(); }

    /** Over a runtime of a hub of the test's own, the KV cache 1000 bytes a token. */
    SpeechRecognitionProvider provider() {
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).token(null).build();
        runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new SpeechRecognitionProvider(shared, (gguf, tokens) -> {
            kvAsked.add(Path.of(gguf).getFileName() + "@" + tokens);
            return 1000L * tokens;
        });
    }

    /** The set's files in the model folder, 100 bytes each: "downloaded". */
    long downloaded(String id) throws Exception {
        long bytes = 0;
        for (var p : ModelCatalog.require(id).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[100]);
            bytes += 100;
        }
        return bytes;
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream()
                .anyMatch(p -> p.type() == SpeechRecognitionProvider.Factory.class));
    }

    /**
     * A stand-in for fornax-whisper's provider, as Fornax makes it from its factory over the same shared state: for
     * whisper.cpp's sets and models named by reference or path. Made after this module's, as ServiceLoader may.
     */
    InProcessProvider whisper() {
        return new InProcessProvider(shared, EnumSet.of(Capability.TRANSCRIPTION), Set.of("whisper.cpp")) {
            @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits) {}; }

            @Override protected AutoCloseable load(Found f) { throw new AssertionError("nothing loads"); }

            @Override protected void stop(AutoCloseable model) {}
        };
    }

    /** Only the catalogue's llama.cpp transcription sets (Qwen3-ASR's, LFM3-Audio's): Whisper's, and any model named by reference or path, are fornax-whisper's. */
    @Test
    void opensTheLlamaCppSetsAlone() throws Exception {
        try (var p = provider(); var w = whisper()) {
            assertEquals(Set.of(Capability.TRANSCRIPTION), p.capabilities());
            for (String id : List.of("qwen3-asr-0.6b", "qwen3-asr-1.7b", "transcription:qwen3-asr-0.6b", "lfm3-audio-asr",
                    "transcription:lfm3-audio"))
                assertEquals(id.contains("lfm3") ? Set.of(Capability.TRANSCRIPTION, Capability.LANGUAGE)
                        : Set.of(Capability.TRANSCRIPTION), p.open(id).as(Transcriber.class).capabilities(), id);
            assertNull(p.open("whisper-base.en"));
            assertNull(p.open("ggerganov/whisper.cpp:ggml-base.en.bin"));
            assertNull(p.open(Files.writeString(dir.resolve("ggml-whisper-tiny.bin"), "x").toString()));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.download("whisper-base.en", d -> {}), "the provider for Whisper downloads it");
        }
    }

    /**
     * Without fornax-whisper, a Whisper model (a set, a reference or a file) isn't "no model here" but the module to add,
     * as Fornax says for a use no engine here has; nothing is downloaded or loaded.
     */
    @Test
    void withoutFornaxWhisperSaysToAddIt() throws Exception {
        String file = Files.writeString(dir.resolve("ggml-whisper-tiny.bin"), "x").toString();
        try (var p = provider()) {
            var set = assertThrows(IllegalStateException.class, () -> p.open("whisper-base.en"));
            assertEquals("No local provider for TRANSCRIPTION on whisper.cpp (whisper-base.en): add org.fornax4j:fornax-whisper "
                    + "(or org.fornax4j:fornax, every engine), or set fornax.server to use a Fornax4j Server", set.getMessage());
            for (String id : List.of("ggerganov/whisper.cpp:ggml-base.en.bin", file)) {
                var named = assertThrows(IllegalStateException.class, () -> p.open(id));
                assertTrue(named.getMessage().startsWith("No local provider for TRANSCRIPTION of a model named by reference "
                        + "or path (" + id + "): add org.fornax4j:fornax-whisper "), named.getMessage());
            }
            assertThrows(IllegalStateException.class, () -> p.download("whisper-base.en", d -> {}));
            assertThrows(IllegalStateException.class, () -> p.manage("whisper-base.en", LocalProvider.Action.LOAD));
            assertEquals(List.of(), runtime.pool().entries(), "nothing loaded");
        }
    }

    /** Refused before anything loads (no native library here: a load would fail with UnsatisfiedLinkError). */
    @Test
    void refusesALanguageAndBadAudioBeforeLoading() throws Exception {
        try (var p = provider()) {
            Transcriber t = p.open("qwen3-asr-0.6b").as(Transcriber.class);
            var language = assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[16000], 16000, "de"));
            assertEquals("qwen3-asr-0.6b detects the language itself and takes none: a language is for "
                    + "whisper-large-v3-turbo, whisper-base.en, lfm3-audio-asr", language.getMessage());
            assertEquals("samples can't be empty",
                    assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[0], 16000)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[16000], 1000));
            // async alike: thrown before a future is made
            assertEquals(language.getMessage(), assertThrows(IllegalArgumentException.class,
                    () -> t.transcribeAsync(new float[16000], 16000, "de", x -> {})).getMessage());
            assertThrows(IllegalArgumentException.class, () -> t.transcribeAsync(new float[0], 16000, null, x -> {}));
            assertThrows(NullPointerException.class, () -> t.transcribeAsync(new float[16000], 16000, null, null));
            assertEquals(List.of(), runtime.pool().entries(), "nothing loaded");
        }
    }

    /** LFM3-Audio's prompt takes a language: not refused, it goes on to load the model (not downloaded here). */
    @Test
    void lfm3AudioTakesALanguage() throws Exception {
        try (var p = provider()) {
            Transcriber t = p.open("lfm3-audio-asr").as(Transcriber.class);
            var e = assertThrows(RuntimeException.class, () -> t.transcribe(new float[16000], 16000, "de"));
            assertFalse(String.valueOf(e.getMessage()).contains("takes none"), e.toString());
            // a language it doesn't know is refused before anything loads; blank, "auto" and a region are not
            var unknown = assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[16000], 16000, "Welsh"));
            assertTrue(unknown.getMessage().contains("doesn't know the language Welsh"), unknown.getMessage());
            assertEquals(List.of(), runtime.pool().entries(), "nothing loaded");
            for (String ok : new String[] {"", " ", "auto", "en-US"}) {
                var r = assertThrows(RuntimeException.class, () -> t.transcribe(new float[16000], 16000, ok));
                assertFalse(r instanceof IllegalArgumentException, ok + ": " + r);
            }
        }
    }

    /**
     * Closing it stops the piece under way, which llama.cpp's chat answers with what it had: the pieces after it aren't
     * heard, and the transcription fails as closed, rather than going on through the rest of the audio. Open, a piece
     * goes by.
     */
    @Test
    void closingItStopsAtThePieceUnderWay() {
        try (var p = provider()) {
            p.pieces("qwen3-asr-0.6b").piece(1, 2, new LlamaModel.Result("Hi.", 10, 3));
            List<String> heard = new CopyOnWriteArrayList<>();
            Audio piece = Audio.ofMono(new float[16000], 16000);
            var e = assertThrows(IllegalStateException.class, () -> SpeechRecognition.transcribe(List.of(piece, piece, piece),
                    a -> {
                        heard.add("piece " + (heard.size() + 1));
                        p.close();   // as Fornax.close() stops the chat under way: it returns what it had
                        return new LlamaModel.Result("partial", 10, 1);
                    }, p.pieces("qwen3-asr-0.6b")));
            assertEquals("this Fornax is closed", e.getMessage());
            assertEquals(List.of("piece 1"), heard, "the pieces after it aren't heard");
        }
    }

    /**
     * Its size in the budget, as listed and as a load is held to it: its GGUF and its mmproj, and one slot's KV cache at
     * {@link SpeechRecognition#CONTEXT}, read from the GGUF, whatever the runtime's context for chat.
     */
    @Test
    void isSizedByItsTwoFilesAndItsKvCache() throws Exception {
        long files = downloaded("qwen3-asr-0.6b");
        try (var p = provider()) {
            var sizes = runtime.sizes("qwen3-asr-0.6b", Capability.TRANSCRIPTION);
            assertEquals(files, sizes.diskBytes(), "the GGUF and the mmproj");
            assertEquals(files + 1000L * SpeechRecognition.CONTEXT, sizes.sizeBytes());
            assertEquals(List.of("Qwen3-ASR-0.6B-Q8_0.gguf@" + SpeechRecognition.CONTEXT), kvAsked);
            var listed = p.models().stream().filter(m -> m.id().equals("qwen3-asr-0.6b")).findFirst().orElseThrow();
            assertEquals(files + 1000L * SpeechRecognition.CONTEXT, listed.sizeBytes());
            assertEquals(Set.of(Capability.TRANSCRIPTION), listed.capabilities());
            assertEquals(1, kvAsked.size(), "read once for the file");
        }
    }

    /**
     * A transcription model it loads in a worker ({@code fornax.isolation=process}) has the worker started with the
     * options the provider hands it, which carry the runtime's environment (#1273); stopped there by the runtime's edit.
     */
    @Test
    void itsWorkerIsGivenTheRuntimesEnvironment() throws Exception {
        String isolation = System.setProperty("fornax.isolation", "process");
        try (var p = provider()) {
            var given = new CopyOnWriteArrayList<String>();
            runtime.workerEnvironment(env -> {
                given.add("the runtime's");
                throw new IllegalStateException(LlamaProviderTest.STOPPED);
            });
            Path gguf = Files.write(dir.resolve("asr.gguf"), new byte[100]), mmproj = Files.write(dir.resolve("mmproj.gguf"),
                    new byte[100]);
            Found f = new Found("TRANSCRIPTION:qwen3-asr-0.6b", "qwen3-asr-0.6b", Capability.TRANSCRIPTION,
                    java.util.Map.of("gguf", gguf, "mmproj", mmproj), ModelCatalog.require("qwen3-asr-0.6b"));
            LlamaProviderTest.stoppedAtTheWorker(() -> p.load(f));
            assertEquals(List.of("the runtime's"), given);
        } finally {
            if (isolation == null) System.clearProperty("fornax.isolation");
            else System.setProperty("fornax.isolation", isolation);
        }
    }
}
