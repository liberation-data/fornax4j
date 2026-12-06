package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Vectors;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.llama.EmbeddingsIT.Reference;
import org.liberationdata.fornax.llama.LlamaModel.Mode;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs bge-m3 (#347) when its file at the commit it is pinned to is in the Hugging Face cache and the native library is
 * built; skipped otherwise. Its vectors match llama.cpp's own llama-embedding on the same file and texts
 * (scripts/embedding-reference.sh writes them), as BERT's graph and its first-token pooling are new to Fornax4j. What it
 * is for: a sentence and its translations embed close together, and unrelated sentences, in any of the languages,
 * don't. It prints each pair's cosines.
 */
class BgeM3IT {
    static final Weights W = Weights.BGE_M3;
    static LlamaModel model;

    /** One sentence in English, French and German, then two unrelated ones (English, then French). */
    static final List<String> TEXTS = List.of(
            "The kiln fires stoneware at about 1300 degrees.",
            "Le four cuit le grès à environ 1300 degrés.",
            "Der Brennofen brennt Steinzeug bei etwa 1300 Grad.",
            "Nashville is the capital of Tennessee.",
            "Le chat dort sur le canapé.");

    @BeforeAll
    static void load() {
        assumeTrue(W.downloaded(), "bge-m3 at its pinned commit isn't downloaded: " + W.downloadCommand());
        model = new LlamaModel(W, Mode.EMBED);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    @Test
    void embedsInOneThousandAndTwentyFourDimensions() {
        assertEquals(1024, model.embeddingSize());
    }

    @Test
    void matchesLlamaEmbedding() throws IOException {
        List<Reference> ref = EmbeddingsIT.reference("bge-m3");
        float[][] v = model.embed(ref.stream().map(Reference::text).toList());
        assertEquals(ref.size(), v.length);
        for (int i = 0; i < v.length; i++) {
            double cos = Vectors.cosine(v[i], ref.get(i).embedding());
            System.out.printf("llama-embedding parity, text %d: cosine %.7f%n", i, cos);
            assertTrue(cos > 0.999, "text " + i + ": cosine " + cos);
        }
    }

    @Test
    void aSentenceIsNearerItsTranslationsThanAnythingUnrelated() {
        float[][] v = model.embed(TEXTS);
        for (float[] x : v) for (float f : x) assertTrue(Float.isFinite(f), "a NaN or infinity");
        for (int a = 0; a < 3; a++)
            for (int b = a + 1; b < 3; b++)
                for (int u = 3; u < 5; u++) {
                    double same = Vectors.cosine(v[a], v[b]), other = Vectors.cosine(v[a], v[u]);
                    System.out.printf("bge-m3: %d~%d %.3f, %d~%d %.3f%n", a, b, same, a, u, other);
                    assertTrue(same > other + 0.2, a + "~" + b + " " + same + " against " + a + "~" + u + " " + other);
                }
    }

    /** Known by name, as {@code Fornax.open().embedder("bge-m3")} and a server's {@code "model": "bge-m3"} find it. */
    @Test
    void fornaxEmbedsWithItByName() {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            float[][] v = fornax.embedder("bge-m3").embed(TEXTS.subList(0, 2)).vectors();
            assertEquals(1024, v[0].length);
            assertTrue(Vectors.cosine(v[0], v[1]) > 0.6, "English~French " + Vectors.cosine(v[0], v[1]));
        }
    }
}
