package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Scored;
import org.liberationdata.fornax.Wire;
import org.liberationdata.fornax.llama.LlamaModel.EmbedOptions;
import org.liberationdata.fornax.llama.LlamaModel.Image;
import org.liberationdata.fornax.llama.LlamaModel.Options;
import org.liberationdata.fornax.llama.LlamaModel.Result;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** An isolated model's encoding of its calls, both ways, as LlamaService decodes them: no native library needed. */
class LlamaServiceTest {
    static final Image RED = new Image(1, 2, new byte[]{(byte) 255, 0, 0, (byte) 255, 0, 0});
    static final Options ODD = new Options(-1, 0f, 0.5f, 0.25f, 42);

    @Test
    void chatJsonCompleteAndDecideArgumentsRoundTrip() {
        var in = new Wire.In(LlamaService.chatJsonArgs("{\"messages\": []}", List.of(RED), List.of(), false));
        assertEquals("{\"messages\": []}", in.string());
        assertImages(List.of(RED), LlamaService.images(in));
        assertFalse(in.bool());

        in = new Wire.In(LlamaService.completeArgs("<__media__> what?", List.of(), ODD, true));
        assertEquals("<__media__> what?", in.string());
        assertEquals(List.of(), LlamaService.images(in));
        assertEquals(ODD, LlamaService.options(in));
        assertTrue(in.bool());

        in = new Wire.In(LlamaService.decideArgs("{\"labels\": [\"a\", \"b\"]}", List.of(RED)));
        assertEquals("{\"labels\": [\"a\", \"b\"]}", in.string());
        assertImages(List.of(RED), LlamaService.images(in));
    }

    @Test
    void resultsRoundTrip() {
        var r = new Result("forty-two ✓", 17, 3);
        assertEquals(r, LlamaService.decodeResult(LlamaService.result(r)));
        assertEquals("", LlamaService.decodeResult(LlamaService.result(new Result("", 0, 0))).text());
    }

    @Test
    void embedAndRerankArgumentsRoundTrip() {
        var texts = Arrays.asList("glaze ✓", "", null);
        var in = new Wire.In(LlamaService.embedArgs(texts, EmbedOptions.query("find kilns").withNormalize(false)));
        assertEquals(texts, LlamaService.strings(in));
        assertEquals("Instruct: find kilns\nQuery:", in.string());
        assertFalse(in.bool());
        in = new Wire.In(LlamaService.embedArgs(List.of("x"), EmbedOptions.DEFAULT));
        assertEquals(List.of("x"), LlamaService.strings(in));
        assertNull(in.string());
        assertTrue(in.bool());

        in = new Wire.In(LlamaService.rerankArgs("how hot?", List.of("1200 C", "")));
        assertEquals("how hot?", in.string());
        assertEquals(List.of("1200 C", ""), LlamaService.strings(in));
    }

    @Test
    void embeddingsAndScoresRoundTrip() {
        float[][] v = {{1f, -0.5f, Float.MIN_VALUE}, {0f, Float.NaN, 3.25f}};
        var back = LlamaService.decodeEmbeddings(LlamaService.embeddings(new LlamaModel.Embeddings(v, 17)));
        assertEquals(2, back.vectors().length);
        for (int i = 0; i < v.length; i++) assertArrayEquals(v[i], back.vectors()[i]);
        assertEquals(17, back.tokens());
        var none = LlamaService.decodeEmbeddings(LlamaService.embeddings(new LlamaModel.Embeddings(new float[0][], 0)));
        assertEquals(0, none.vectors().length);
        assertEquals(0, none.tokens());

        var scores = List.of(new Scored(2, 0.99f), new Scored(0, 0.5f), new Scored(1, 0f));
        var ranked = LlamaService.decodeReranking(LlamaService.reranking(new LlamaModel.Reranking(scores, 42)));
        assertEquals(scores, ranked.scores());
        assertEquals(42, ranked.tokens(), "a worker's count reaches the parent, as an embedding's does");
        var empty = LlamaService.decodeReranking(LlamaService.reranking(new LlamaModel.Reranking(List.of(), 0)));
        assertEquals(List.of(), empty.scores());
        assertEquals(0, empty.tokens());
    }

    static void assertImages(List<Image> expected, List<Image> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i).width(), actual.get(i).width());
            assertEquals(expected.get(i).height(), actual.get(i).height());
            assertArrayEquals(expected.get(i).rgb(), actual.get(i).rgb());
        }
    }
}
