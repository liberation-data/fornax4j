package org.liberationdata.fornax.demucs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.ModelRefusedException;
import org.liberationdata.fornax.UnknownModelException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelFolders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-demucs' provider without a model or the native library: what it opens, refuses and gives back. */
class DemucsProviderTest {
    /** What separating takes beside the model, held against the budget (#460): 15 minutes of a song is gigabytes. */
    @Test void separatingHoldsTheInputsCopyAndEachStemTwice() {
        long frames = 44_100L * 900;
        assertEquals(frames * 4 * (2 + 2 * 4 * 2), DemucsModel.workingBytes(frames, 4, 2));
        assertTrue(DemucsModel.workingBytes(frames, 4, 2) > 2L << 30);
        assertEquals(frames * 4 * (2 + 6 * (1 + 2)), DemucsModel.workingBytes(frames, 6, 1), "a mono model's six stems, each copied to both sides");
    }

    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    DemucsProvider provider() {
        // the runtime a Fornax's first provider makes, but over a hub of the test's own
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new DemucsProvider(shared);
    }

    /** A GGUF header as stems.cpp's converter writes HTDemucs', and nothing after it. */
    Path htdemucs(String name) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf("general.architecture", "htdemucs", "stems.model", "htdemucs"));
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == DemucsProvider.Factory.class));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(Set.of(Capability.STEMS), fornax.open("thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf").capabilities());
        }
    }

    /** The demucs weights aren't in the catalogue, so a missing one is fetched with hf, not fornax pull. */
    @Test
    void weightsOutsideTheCatalogueAreFetchedWithHf() {
        assertEquals("hf download thepatch/htdemucs-GGUF htdemucs-42M-v1.0-F32.gguf", DemucsModel.Weights.HTDEMUCS.downloadCommand());
    }

    /** Stems models only: by a header that says so, or a name that does; a chat model or a name naming nothing is another's. */
    @Test
    void opensStemsModelsOnly() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.STEMS), p.capabilities());
            assertEquals(Set.of(Capability.STEMS), p.open("thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf").capabilities());
            assertEquals(Set.of(Capability.STEMS), p.open(htdemucs("separator.gguf").toString()).capabilities());
            Path chat = Files.write(dir.resolve("chat.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
            assertNull(p.open(chat.toString()));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.open("no such model"));
        }
    }

    /**
     * Its stems are found for stem separation: a stems model gets as far as loading (no native library here), a model of
     * another kind is refused by the lookup, one that names nothing too, and a closed provider refuses the call.
     */
    @Test
    void stemsFindTheModelForStemSeparation() throws Exception {
        Audio audio = Audio.ofMono(new float[4410], 44100);
        String model = htdemucs("htdemucs.gguf").toString();
        var p = provider();
        Throwable loading = assertThrows(Throwable.class, () -> p.stems(model, audio));
        assertFalse(loading instanceof IllegalArgumentException, "found, and refused only by stems.cpp as it loads: " + loading);
        assertThrows(ModelRefusedException.class, () -> p.stems("kokoro", audio));
        Path chat = Files.write(dir.resolve("chat.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
        var refused = assertThrows(ModelRefusedException.class, () -> p.stems(chat.toString(), audio));
        assertTrue(refused.getMessage().contains("isn't a stem-separation model"), refused.getMessage());
        assertThrows(UnknownModelException.class, () -> p.stems("no such model", audio));
        p.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> p.stems(model, audio)).getMessage());
    }
}
