package org.fornax4j.llama;

import org.junit.jupiter.api.Test;
import org.fornax4j.Scored;
import org.fornax4j.Wire;
import org.fornax4j.internal.CallScope;
import org.fornax4j.llama.LlamaModel.EmbedOptions;
import org.fornax4j.llama.LlamaModel.Image;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Result;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** An isolated model's encoding of its calls, both ways, as LlamaService decodes them: no native library needed. */
class LlamaServiceTest {
    static final Image RED = new Image(1, 2, new byte[]{(byte) 255, 0, 0, (byte) 255, 0, 0});
    static final Options ODD = new Options(-1, 0f, 0.5f, 0.25f, 42);

    /**
     * What a worker's model tells its parent once loaded crosses whole, where it runs among it (#1436): a CPU-light
     * model the worker's load found no GPU for is listed by the parent as on the CPU.
     */
    @Test
    void aWorkersModelTellsItsParentWhetherItRunsOnTheCpu() {
        for (var info : List.of(new LlamaService.Info(false, 1024, false, -1, true),
                new LlamaService.Info(true, 0, true, 16000, false)))
            assertEquals(info, LlamaService.Info.read(info.toBytes()));
    }

    @Test
    void chatJsonCompleteAndDecideArgumentsRoundTrip() {
        var c = LlamaService.ChatJsonCall.read(new Wire.In(
                LlamaService.chatJsonArgs(42L, "{\"messages\": []}", List.of(RED), List.of(), false)));
        assertEquals(42L, c.caller());
        assertEquals("{\"messages\": []}", c.request());
        assertImages(List.of(RED), c.images());
        assertEquals(List.of(), c.audio());
        assertFalse(c.stream());

        var in = new Wire.In(LlamaService.completeArgs("<__media__> what?", List.of(), ODD, true));
        assertEquals("<__media__> what?", in.string());
        assertEquals(List.of(), LlamaService.images(in));
        assertEquals(ODD, LlamaService.options(in));
        assertTrue(in.bool());

        in = new Wire.In(LlamaService.decideArgs("{\"labels\": [\"a\", \"b\"]}", List.of(RED)));
        assertEquals("{\"labels\": [\"a\", \"b\"]}", in.string());
        assertImages(List.of(RED), LlamaService.images(in));
    }

    /**
     * Who a chat is for crosses to the worker as its caller's token (#1130): the same key's the same number each time,
     * another key's another, and none bound is NONE; the worker reads back exactly what was sent, and compares nothing
     * else of it.
     */
    @Test
    void aChatsCallerCrossesToTheWorkerAsItsToken() {
        var ada = CallScope.of("test", "ada-1130");
        var bob = CallScope.of("test", "bob-1130");
        long a1 = CallScope.call(ada, CallScope::token), a2 = CallScope.call(ada, CallScope::token);
        long b1 = CallScope.call(bob, CallScope::token);
        assertEquals(a1, a2, "the same caller, the same token");
        assertNotEquals(a1, b1, "another caller, another token");
        assertNotEquals(CallScope.NONE, a1);
        assertEquals(CallScope.NONE, CallScope.token(), "none bound");
        for (long caller : new long[]{a1, b1, CallScope.NONE, Long.MIN_VALUE, -1L})
            assertEquals(caller, LlamaService.ChatJsonCall.read(new Wire.In(
                    LlamaService.chatJsonArgs(caller, "{}", List.of(), List.of(), true))).caller());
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
