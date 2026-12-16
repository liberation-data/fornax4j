package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What /v1/models says of a model is read from its GGUF, and left out where the file doesn't say. */
class ModelFactsTest {
    @TempDir Path dir;

    private ModelFacts facts(boolean embeds, Object... kv) throws Exception {
        return ModelFacts.of(Files.write(dir.resolve("m.gguf"), GgufHeaderTest.gguf(kv)), embeds);
    }

    @Test void anEmbeddingModelsWidthAndContext() throws Exception {
        assertEquals(new ModelFacts(1024, 32768), facts(true, "general.architecture", "qwen3",
                "qwen3.embedding_length", 1024, "qwen3.context_length", 32768));
    }

    /** {@code general.name} is the model's own name, as /v1/models' title says it; none, or a blank one, is no name. */
    @Test void theModelsOwnName() throws Exception {
        assertEquals(new ModelFacts(1024, null, "BGE M3"), facts(true, "general.architecture", "bert",
                "bert.embedding_length", 1024, "general.name", "  BGE M3\n"));
        assertEquals(null, facts(false, "general.architecture", "qwen3", "qwen3.context_length", 4096).name());
        assertEquals(null, facts(false, "general.architecture", "qwen3", "general.name", " ").name());
        assertEquals(null, facts(false, "general.architecture", "qwen3", "general.name", 7).name());
    }

    /**
     * A name that is no name to show people is none, and the listing titles the model by its id: one with a control
     * character (a terminal escape, a line break inside it), or one longer than a name is (a header may hold 1 MiB).
     */
    @Test void aNameNotFitToShowIsNone() throws Exception {
        assertEquals(null, facts(false, "general.architecture", "qwen3", "general.name", "BGE\u001b[2J M3").name());
        assertEquals(null, facts(false, "general.architecture", "qwen3", "general.name", "BGE\nM3").name());
        assertEquals(null, facts(false, "general.architecture", "qwen3", "general.name", "x".repeat(257)).name());
        assertEquals("x".repeat(256), facts(false, "general.architecture", "qwen3", "general.name", "x".repeat(256)).name());
    }

    /** Names are held to the engine that loads the file: a stable-diffusion.cpp model's 78-byte ones hide nothing (#930). */
    @Test void aNamePastLlamaCppsLimitIsHeldToTheEnginesInstead() throws Exception {
        Path f = Files.write(dir.resolve("video.gguf"), GgufHeaderTest.gguf(java.util.List.of("t".repeat(78)),
                "general.architecture", "ltxv", "general.name", "Video"));
        assertEquals(ModelFacts.NONE, ModelFacts.of(f, false));
        assertEquals("Video", ModelFacts.of(f, false, "stable-diffusion.cpp").name());
    }

    @Test void aChatModelHasNoDimensions() throws Exception {
        assertEquals(new ModelFacts(null, 4096), facts(false, "general.architecture", "qwen3",
                "qwen3.embedding_length", 1024, "qwen3.context_length", 4096));
    }

    @Test void theOutputWidthWinsOverTheHiddenSize() throws Exception {
        assertEquals(512, facts(true, "general.architecture", "x", "x.embedding_length", 1024, "x.embedding_length_out", 512).dimensions());
    }

    @Test void aWidthTheFileLeavesUnclearIsLeftOut() throws Exception {
        assertEquals(null, facts(true, "general.architecture", "x", "x.embedding_length", 768, "x.dense_2_feat_out", 3072).dimensions());
        assertEquals(null, facts(true, "general.architecture", "x", "x.embedding_length_out", 768, "x.dense_2_feat_out", 3072).dimensions());
        assertEquals(ModelFacts.NONE, facts(true, "x.embedding_length", 768));
        assertEquals(null, facts(true, "general.architecture", "x", "x.embedding_length", 0).dimensions());
        assertEquals(ModelFacts.NONE, ModelFacts.of(Files.write(dir.resolve("bad.gguf"), new byte[]{0}), true));
    }

    /** Widths and contexts are uint32 in a real GGUF; one past the largest int is no width at all, not a negative one. */
    @Test void unsignedValuesAreReadAndOnesTooLargeLeftOut() throws Exception {
        assertEquals(new ModelFacts(768, 2048), facts(true, "general.architecture", "x", "x.embedding_length", 768L, "x.context_length", 2048L));
        assertEquals(new ModelFacts(Integer.MAX_VALUE, null), facts(true, "general.architecture", "x",
                "x.embedding_length", (long) Integer.MAX_VALUE, "x.context_length", 1L << 31));
        assertEquals(ModelFacts.NONE, facts(true, "general.architecture", "x", "x.embedding_length", "768", "x.context_length", 0xffffffffL));
    }

    /** A width is a whole number: a float in its place is none, not one rounded down. */
    @Test void aFloatIsNoWidth() throws Exception {
        assertEquals(ModelFacts.NONE, facts(true, "general.architecture", "x", "x.embedding_length", 768.5f, "x.context_length", 2048.0f));
    }

    @Test void aFileThatIsNotAGgufSaysNothing() throws Exception {
        assertEquals(ModelFacts.NONE, ModelFacts.of(Files.write(dir.resolve("zeros.gguf"), new byte[64]), true));
    }

    /** Every place the header can be cut, with the key that makes its width unclear coming last. */
    @Test void aHeaderNotReadToItsEndSaysNothing() throws Exception {
        byte[] whole = GgufHeaderTest.gguf("general.architecture", "x", "x.embedding_length", 768, "x.context_length", 2048,
                "x.dense_2_feat_out", 3072);
        for (int n = 0; n < whole.length; n++)
            assertEquals(ModelFacts.NONE, ModelFacts.of(Files.write(dir.resolve("cut.gguf"), java.util.Arrays.copyOf(whole, n)), true), "cut at " + n);
        assertEquals(new ModelFacts(null, 2048), ModelFacts.of(Files.write(dir.resolve("whole.gguf"), whole), true));
    }

    /** An array whose length in bytes overflows a long is a damaged header, not an exception that breaks /v1/models. */
    @Test void anArrayTooLongToSkipSaysNothing() throws Exception {
        var b = java.nio.ByteBuffer.allocate(64).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("GGUF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(1)
                .putLong(1).put((byte) 'k').putInt(9).putInt(10).putLong(1L << 61);   // 2^61 uint64s: 2^64 bytes
        assertEquals(ModelFacts.NONE, ModelFacts.of(Files.write(dir.resolve("long.gguf"), java.util.Arrays.copyOf(b.array(), b.position())), true));
    }

    @Test void aMissingFileSaysNothing() {
        assertEquals(ModelFacts.NONE, ModelFacts.of(dir.resolve("gone.gguf"), true));
    }
}
