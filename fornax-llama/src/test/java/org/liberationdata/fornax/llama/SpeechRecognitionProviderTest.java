package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-llama's Qwen3-ASR provider without a model or the native library: what it opens, refuses and sizes (#553). */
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

    /** Only the catalogue's Qwen3-ASR sets: Whisper's, and any model named by reference or path, are fornax-whisper's. */
    @Test
    void opensQwen3AsrAlone() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.TRANSCRIPTION), p.capabilities());
            for (String id : List.of("qwen3-asr-0.6b", "qwen3-asr-1.7b", "transcription:qwen3-asr-0.6b"))
                assertEquals(Set.of(Capability.TRANSCRIPTION), p.open(id).as(Transcriber.class).capabilities(), id);
            assertNull(p.open("whisper-base.en"));
            assertNull(p.open("ggerganov/whisper.cpp:ggml-base.en.bin"));
            assertNull(p.open(Files.writeString(dir.resolve("ggml-whisper-tiny.bin"), "x").toString()));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.download("whisper-base.en", d -> {}), "the provider for Whisper downloads it");
        }
    }

    /** Refused before anything loads (no native library here: a load would fail with UnsatisfiedLinkError). */
    @Test
    void refusesALanguageAndBadAudioBeforeLoading() throws Exception {
        try (var p = provider()) {
            Transcriber t = p.open("qwen3-asr-0.6b").as(Transcriber.class);
            var language = assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[16000], 16000, "de"));
            assertEquals("qwen3-asr-0.6b detects the language itself and takes none: a language is for a Whisper model "
                    + "(whisper-large-v3-turbo, whisper-base.en)", language.getMessage());
            assertEquals("samples can't be empty",
                    assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[0], 16000)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[16000], 1000));
            assertEquals(List.of(), runtime.pool().entries(), "nothing loaded");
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
}
