package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Vectors;
import org.liberationdata.fornax.llama.EmbeddingsIT.Reference;
import org.liberationdata.fornax.llama.LlamaModel.Mode;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * nomic-embed-text-v1.5 in the catalogue (#745), run when its file at the commit it is pinned to is in the Hugging
 * Face cache and the native library is built; skipped otherwise. Its vectors match sentence-transformers' on the
 * model's original weights (scripts/sentence-transformers-reference.py writes them), so this checks the GGUF's
 * conversion and its pooling as well as Fornax4j: a cosine above 0.99 for each text, where Q8_0 against the original's
 * float32 costs a little. It prints each cosine.
 */
class FastEmbeddingsIT {

    private static final Weights W = Weights.NOMIC_EMBED_TEXT_V1_5;
    private static final String NAME = "nomic-embed-text-v1.5";
    private static final int DIMENSIONS = 768;

    @Test
    void matchesSentenceTransformers() throws IOException {
        Weights w = W;
        String name = NAME;
        int dimensions = DIMENSIONS;
        assumeTrue(w.downloaded(), name + " at its pinned commit isn't downloaded: " + w.downloadCommand());
        List<Reference> ref = EmbeddingsIT.reference(name);
        try (var model = new LlamaModel(w, Mode.EMBED)) {
            assertEquals(dimensions, model.embeddingSize());
            float[][] v = model.embed(ref.stream().map(Reference::text).toList());
            assertEquals(ref.size(), v.length);
            for (int i = 0; i < v.length; i++) {
                assertEquals(dimensions, v[i].length);
                double cos = Vectors.cosine(v[i], ref.get(i).embedding());
                System.out.printf("%s, sentence-transformers parity, text %d: cosine %.7f%n", name, i, cos);
                assertTrue(cos > 0.99, name + ", text " + i + ": cosine " + cos);
            }
            // the query (last) is about the first document, not the second
            double kiln = Vectors.cosine(v[2], v[0]), nashville = Vectors.cosine(v[2], v[1]);
            assertTrue(kiln > nashville + 0.1, name + ": kiln " + kiln + ", nashville " + nashville);
        }
    }

    /** nomic-embed-text's prefix options are the ones its reference was written with. */
    @Test
    void nomicsPrefixOptionsAreItsFormat() throws IOException {
        Weights w = Weights.NOMIC_EMBED_TEXT_V1_5;
        assumeTrue(w.downloaded(), "nomic-embed-text-v1.5 at its pinned commit isn't downloaded: " + w.downloadCommand());
        List<Reference> ref = EmbeddingsIT.reference("nomic-embed-text-v1.5");
        String doc = ref.get(0).text().substring("search_document: ".length());
        String query = ref.get(2).text().substring("search_query: ".length());
        try (var model = new LlamaModel(w, Mode.EMBED)) {
            float[] d = model.embed(List.of(doc), LlamaModel.EmbedOptions.nomicDocument())[0];
            float[] q = model.embed(List.of(query), LlamaModel.EmbedOptions.nomicQuery())[0];
            assertTrue(Vectors.cosine(d, ref.get(0).embedding()) > 0.99);
            assertTrue(Vectors.cosine(q, ref.get(2).embedding()) > 0.99);
        }
    }
}
