package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.fornax4j.Vectors;
import org.fornax4j.llama.EmbeddingsIT.Reference;
import org.fornax4j.llama.LlamaModel.EmbedOptions;
import org.fornax4j.llama.LlamaModel.Mode;
import org.fornax4j.llama.LlamaModel.Weights;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs EmbeddingGemma 2 (#152) when it's in the Hugging Face cache and the native library is built; skipped otherwise.
 * The reference embeddings are llama.cpp's own llama-embedding on the same model and texts, with EmbeddingGemma's
 * prefixes written out (scripts/embedding-reference.sh ... embeddinggemma-2 writes them).
 */
@Models("unsloth/embeddinggemma-2-GGUF/embeddinggemma-2-Q8_0.gguf")
class EmbeddingGemmaIT {
    static final Weights W = Weights.EMBEDDINGGEMMA_2;
    static LlamaModel model;

    @BeforeAll
    static void load() {
        assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand());
        model = new LlamaModel(W, Mode.EMBED);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    static List<Reference> reference() throws IOException { return EmbeddingsIT.reference("embeddinggemma-2"); }

    @Test
    void embedsInSevenHundredAndSixtyEightDimensions() {
        assertEquals(768, model.embeddingSize());
    }

    @Test
    void matchesLlamaEmbedding() throws IOException {
        List<Reference> ref = reference();
        float[][] v = model.embed(ref.stream().map(Reference::text).toList());
        assertEquals(ref.size(), v.length);
        for (int i = 0; i < v.length; i++) {
            for (float x : v[i]) assertTrue(Float.isFinite(x), "text " + i + " has a NaN or infinity");
            double cos = Vectors.cosine(v[i], ref.get(i).embedding());
            System.out.printf("llama-embedding parity, text %d: cosine %.7f%n", i, cos);
            assertTrue(cos > 0.999, "text " + i + ": cosine " + cos);
        }
    }

    @Test
    void thePrefixOptionsAreGemmasFormat() throws IOException {
        List<Reference> ref = reference();
        String doc = ref.get(0).text().substring("title: none | text: ".length());
        String query = ref.get(2).text().substring("task: search result | query: ".length());
        float[] d = model.embed(List.of(doc), EmbedOptions.gemmaDocument())[0];
        float[] q = model.embed(List.of(query), EmbedOptions.gemmaQuery("search result"))[0];
        assertTrue(Vectors.cosine(d, ref.get(0).embedding()) > 0.999);
        assertTrue(Vectors.cosine(q, ref.get(2).embedding()) > 0.999);
    }

    @Test
    void aQueryIsNearerItsAnswer() throws IOException {
        List<Reference> ref = reference();
        float[][] v = model.embed(ref.stream().map(Reference::text).toList());
        double kiln = Vectors.cosine(v[2], v[0]), nashville = Vectors.cosine(v[2], v[1]);
        assertTrue(kiln > nashville + 0.1, "kiln " + kiln + ", nashville " + nashville);
    }

    /**
     * A context that isn't a multiple of 256, given or grown to, aborted the process: llama.cpp reserves its graph for a
     * batch rounded up to a multiple of its 256 sequences, and mean pooling met two sizes.
     */
    @Test
    void anyContextSize() {
        assumeTrue(LlamaModel.Weights.EMBEDDINGGEMMA_2.downloaded(), LlamaModel.Weights.EMBEDDINGGEMMA_2.downloadCommand());
        String path = org.fornax4j.HfCache.find("unsloth/embeddinggemma-2-GGUF", "embeddinggemma-2-Q8_0.gguf").get().toString();
        for (int n : new int[]{100, 256, 257, 300, 511, 600, 1000, 2000}) {
            try (var m = new LlamaModel(path, -1, n, LlamaModel.Mode.EMBED)) {
                assertEquals(1, m.embed(java.util.List.of("a kiln")).length, "context " + n);
                assertEquals(1, m.embed(java.util.List.of("word ".repeat(n / 2))).length, "grown, context " + n);
                assertThrows(IllegalStateException.class, () -> m.embed(java.util.List.of("word ".repeat(n + 300))), "past the context " + n);
            }
        }
    }
}
