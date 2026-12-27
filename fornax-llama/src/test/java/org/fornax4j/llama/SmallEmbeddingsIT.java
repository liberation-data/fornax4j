package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.fornax4j.Vectors;
import org.fornax4j.llama.EmbeddingsIT.Reference;
import org.fornax4j.llama.LlamaModel.Mode;
import org.fornax4j.llama.LlamaModel.Weights;

import java.io.IOException;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The small English embedding models in the catalogue (#745): all-MiniLM-L6-v2, bge-small-en-v1.5 and
 * nomic-embed-text-v1.5, each run when its file at the commit it is pinned to is in the Hugging Face cache and the
 * native library is built; skipped otherwise. Each one's vectors match sentence-transformers' on the model's original
 * weights (scripts/sentence-transformers-reference.py writes them), so this checks the GGUF's conversion and its
 * pooling as well as Fornax4j: a cosine above 0.99 for each text, where Q8_0 against the original's float32 costs a
 * little. It prints each cosine.
 */
class SmallEmbeddingsIT {

    static Stream<Arguments> models() {
        return Stream.of(
                Arguments.of(Weights.ALL_MINILM_L6_V2, "all-minilm-l6-v2", 384),
                Arguments.of(Weights.BGE_SMALL_EN_V1_5, "bge-small-en-v1.5", 384),
                Arguments.of(Weights.NOMIC_EMBED_TEXT_V1_5, "nomic-embed-text-v1.5", 768));
    }

    /** The BERT models here with 512 learnt positions, MiniLM's and BGE small's. */
    static Stream<Arguments> bertModels() {
        return Stream.of(
                Arguments.of(Weights.ALL_MINILM_L6_V2, "all-minilm-l6-v2"),
                Arguments.of(Weights.BGE_SMALL_EN_V1_5, "bge-small-en-v1.5"));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("models")
    @Models({"all-minilm-l6-v2", "bge-small-en-v1.5", "nomic-embed-text-v1.5"})
    void matchesSentenceTransformers(Weights w, String name, int dimensions) throws IOException {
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

    /**
     * A text longer than a BERT model's 512 positions is refused as longer than its context, which is capped at those
     * positions whatever the default context asks; the model embeds the next text as before.
     */
    @ParameterizedTest(name = "{1}")
    @MethodSource("bertModels")
    @Models({"all-minilm-l6-v2", "bge-small-en-v1.5"})
    void aTextPastABertModelsPositionsIsRefused(Weights w, String name) {
        assumeTrue(w.downloaded(), name + " at its pinned commit isn't downloaded: " + w.downloadCommand());
        try (var model = new LlamaModel(w, Mode.EMBED)) {
            var refused = assertThrows(IllegalStateException.class, () -> model.embed(List.of("kiln ".repeat(700))));
            assertTrue(refused.getMessage().contains("more than the context of 512"), refused.getMessage());
            assertEquals(384, model.embed(List.of("kiln"))[0].length);
        }
    }

    /**
     * A text of exactly 512 positions (510 words of one token each, with the tokenizer's first and last tokens) is
     * embedded, and one more is refused; texts that together take more than 512 positions, each fitting alone, are
     * embedded in turn, each as it is alone.
     */
    @ParameterizedTest(name = "{1}")
    @MethodSource("bertModels")
    @Models({"all-minilm-l6-v2", "bge-small-en-v1.5"})
    void aBertModelTakesAllItsPositionsAndBatchesPastThem(Weights w, String name) {
        assumeTrue(w.downloaded(), name + " at its pinned commit isn't downloaded: " + w.downloadCommand());
        try (var model = new LlamaModel(w, Mode.EMBED)) {
            var full = model.embeddings(List.of("the ".repeat(510)), LlamaModel.EmbedOptions.DEFAULT);
            assertEquals(512, full.tokens(), name);
            var refused = assertThrows(IllegalStateException.class, () -> model.embed(List.of("the ".repeat(511))));
            assertTrue(refused.getMessage().contains("more than the context of 512"), refused.getMessage());
            List<String> texts = List.of("kiln ".repeat(150), "clay ".repeat(150), "glaze ".repeat(150));
            float[][] together = model.embed(texts);
            for (int i = 0; i < texts.size(); i++) {
                double cos = Vectors.cosine(together[i], model.embed(List.of(texts.get(i)))[0]);
                assertTrue(cos > 0.9999, name + ", text " + i + ": cosine " + cos);
            }
        }
    }

    /** nomic-embed-text's prefix options are the ones its reference was written with. */
    @Test
    @Models("nomic-embed-text-v1.5")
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
