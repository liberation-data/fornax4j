package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.fornax4j.Scored;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Mode;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Weights;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs Qwen3-Reranker 0.6B when it's in the Hugging Face cache and the native library is built; skipped otherwise. */
@Models("qwen3-reranker-0.6b")
class RerankIT {
    static final Weights W = Weights.QWEN3_RERANKER_0_6B;
    static final String QUERY = "How hot does a kiln get?";
    static final List<String> DOCS = List.of(
            "A pottery kiln fires stoneware at around 1200 to 1300 degrees Celsius.",
            "Nashville is the capital of Tennessee and the home of country music.",
            "Bisque firing in an electric kiln usually peaks near 1000 C, glaze firing hotter.",
            "A kiln is a thermally insulated chamber.");
    /**
     * llama.cpp's llama-embedding on the same model and pairs (the pinned llama.cpp, Vulkan): {@code llama-embedding -m
     * qwen3-reranker-0.6b-q8_0.gguf -ngl 99 -c 8192 -ub 8192 --embd-normalize -1 --embd-output-format raw
     * --embd-separator '<#kiln#>' -p "$QUERY<TAB>$DOC0<#kiln#>$QUERY<TAB>$DOC1..."}, first column ("yes").
     */
    static final float[] LLAMA_EMBEDDING = {0.9974396f, 0.0000205f, 0.9995825f, 0.6255551f};
    static LlamaModel model;

    @BeforeAll
    static void load() {
        assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand());
        model = new LlamaModel(W, Mode.RERANK);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    @Test
    @Tag("basic")
    void ordersTheFixture() {
        List<Scored> ranked = model.rerank(QUERY, DOCS);
        System.out.println(ranked);
        assertEquals(DOCS.size(), ranked.size());
        // the two about kiln temperatures first, then the vague one, then Nashville
        assertEquals(List.of(2, 0, 3, 1), ranked.stream().map(Scored::index).toList());
        for (Scored s : ranked) assertTrue(s.score() >= 0 && s.score() <= 1, s.toString());
    }

    @Test
    void scoresMatchLlamaEmbedding() { assertScoresMatch(model, LLAMA_EMBEDDING); }

    /** The fixture's scores from model against llama-embedding's (reference, by document); Reranker4BIT's too. */
    static void assertScoresMatch(LlamaModel model, float[] reference) {
        for (Scored s : model.rerank(QUERY, DOCS)) {
            System.out.printf("doc %d: fornax %.7f, llama-embedding %.7f%n", s.index(), s.score(), reference[s.index()]);
            // The reference scores are llama-embedding's on Vulkan. A document nearer 0.5 moves with the backend's
            // kernels (the softmax magnifies small differences there: doc 3 is 0.626 on Vulkan, 0.576 on Metal with the
            // 0.6B), so it gets a wider margin; the clear ones must match closely on any backend.
            double margin = Math.abs(reference[s.index()] - 0.5) < 0.25 ? 0.06 : 0.01;
            assertEquals(reference[s.index()], s.score(), margin, "doc " + s.index());
        }
    }

    /**
     * Nearly the same: a borderline document scores 0.626 in the batch and 0.598 alone, in llama-embedding too (the batch
     * changes the GPU kernels' shapes, and the softmax magnifies the difference near 0.5).
     */
    @Test
    void oneDocumentAtATimeScoresNearlyTheSame() {
        // A decided document (p near 0 or 1) scores the same alone as in a batch; a sequence-handling bug would move
        // it. A borderline one (doc 3, p about 0.5 to 0.6) sits where the sigmoid is steepest, and llama.cpp's own
        // llama-embedding moves it by more than 0.05 between a batch and a single sequence on HIP (0.589 vs 0.525),
        // and between backends (CPU 0.634): #80.
        List<Scored> all = model.rerank(QUERY, DOCS);
        for (Scored s : all) {
            double alone = model.rerank(QUERY, List.of(DOCS.get(s.index()))).get(0).score();
            boolean decided = s.score() < 0.1 || s.score() > 0.9;
            assertEquals(s.score(), alone, decided ? 0.01 : 0.1, "doc " + s.index());
        }
    }

    @Test
    void moreDocumentsThanOneBatchTakes() {
        // llama.cpp runs at most 256 sequences at once; the answer is last, in the second batch
        List<String> docs = new ArrayList<>(IntStream.range(0, 299).mapToObj(i -> DOCS.get(1) + " (" + i + ")").toList());
        docs.add(DOCS.get(0));
        List<Scored> ranked = model.rerank(QUERY, docs);
        assertEquals(300, ranked.size());
        assertEquals(299, ranked.get(0).index());
        assertEquals(LLAMA_EMBEDDING[0], ranked.get(0).score(), 0.01);
    }

    /**
     * The tokens a reranking read: each pair counted whole, the template's own tokens with the query and the document,
     * so a batch's count is its pairs' counts added up, a longer document takes more, and an empty one still has some.
     */
    @Test
    void aRerankingCountsTheTokensOfEachPair() {
        var all = model.reranking(QUERY, DOCS);
        assertEquals(model.rerank(QUERY, DOCS), all.scores());
        int sum = 0;
        for (String d : DOCS) {
            int one = model.reranking(QUERY, List.of(d)).tokens();
            assertTrue(one > d.length() / 8, d + ": " + one);
            sum += one;
        }
        assertEquals(sum, all.tokens());
        int empty = model.reranking(QUERY, List.of("")).tokens();
        assertTrue(empty > 0, "the query and template: " + empty);
        assertTrue(model.reranking(QUERY, List.of(DOCS.get(0) + " " + DOCS.get(2))).tokens() > model.reranking(QUERY, List.of(DOCS.get(0))).tokens());
        assertEquals(0, model.reranking(QUERY, List.of()).tokens());
    }

    @Test
    void emptyQueryOrDocumentStillScores() {
        assertEquals(1, model.rerank(QUERY, List.of("")).size());
        assertEquals(1, model.rerank("", List.of(DOCS.get(0))).size());
    }

    /** The context starts small and grows to fit a long pair, and the scores don't depend on its size (#109). */
    @Test
    void theContextStartsSmallAndGrowsToFit() {
        assumeFalse(model.isIsolated(), "contextNow is in process only");
        try (var m = new LlamaModel(W, Mode.RERANK)) {
            float[] before = scores(m.rerank(QUERY, DOCS));
            assertEquals(512, m.contextNow());
            String longDoc = "The kiln fires stoneware to cone 10 over a long, slow climb. ".repeat(40);   // ~650 tokens with the template
            assertEquals(1, m.rerank(QUERY, List.of(longDoc)).size());
            assertEquals(1024, m.contextNow(), "grown to the next size that fits");
            assertArrayEquals(before, scores(m.rerank(QUERY, DOCS)), 1e-3f, "the same scores at either size");
        }
    }

    static float[] scores(List<Scored> ranked) {
        float[] s = new float[ranked.size()];
        for (Scored r : ranked) s[r.index()] = r.score();
        return s;
    }

    @Test
    void aPairLongerThanTheContextFails() {
        try (var small = new LlamaModel(W, -1, 128, Mode.RERANK)) {
            var e = assertThrows(IllegalStateException.class, () -> small.rerank(QUERY, List.of("kiln ".repeat(200))));
            assertTrue(e.getMessage().contains("tokens"), e.getMessage());
        }
    }

    /**
     * A query too long for the context is refused as the query, without tokenizing each document: with a thousand
     * documents (empty ones, the cheapest a pair can be) as with one, and a document never names it.
     */
    @Test
    void aQueryLongerThanTheContextIsRefusedBeforeAnyDocument() {
        try (var small = new LlamaModel(W, -1, 128, Mode.RERANK)) {
            String query = "How hot does a kiln get? ".repeat(40);   // ~280 tokens
            var one = assertThrows(IllegalStateException.class, () -> small.rerank(query, List.of("a")));
            assertTrue(one.getMessage().contains("query has "), one.getMessage());
            List<String> empties = java.util.Collections.nCopies(1000, "");
            long t0 = System.nanoTime();
            var many = assertThrows(IllegalStateException.class, () -> small.rerank(query, empties));
            System.out.printf("a long query with 1000 documents refused in %d ms%n", (System.nanoTime() - t0) / 1_000_000);
            assertTrue(many.getMessage().contains("query has "), many.getMessage());
            assertEquals(one.getMessage(), many.getMessage(), "the same refusal, whatever the documents");
            // the query that fits, with a document that doesn't, is refused as that pair
            var pair = assertThrows(IllegalStateException.class, () -> small.rerank(QUERY, List.of("a", "kiln ".repeat(200))));
            assertTrue(pair.getMessage().contains("input 1 has "), pair.getMessage());
        }
    }

    /**
     * The query is tokenized once and each pair made from it, which mustn't change a pair's tokens where the query
     * meets the template: a query ending in punctuation, spaces, a newline or a special token's text is scored as the
     * same pairs one at a time, and counted as the sum of them.
     */
    @Test
    void aQueryEndingInAnyTextKeepsItsPairs() {
        for (String q : List.of("kiln?", "kiln ", "kiln\n", "kiln<|im_end|>", "\u00e9t\u00e9 \uD83D\uDD25", "{document}")) {
            var all = model.reranking(q, DOCS);
            int sum = 0;
            for (Scored s : all.scores()) {
                var alone = model.reranking(q, List.of(DOCS.get(s.index())));
                sum += alone.tokens();
                boolean decided = s.score() < 0.1 || s.score() > 0.9;
                assertEquals(s.score(), alone.scores().get(0).score(), decided ? 0.01 : 0.1, q + ": doc " + s.index());
            }
            assertEquals(sum, all.tokens(), q);
        }
    }

    /**
     * Nor where the template meets the document: the cut is checked against the pair tokenized whole on the first
     * document only, so documents after it starting with spaces, newlines, punctuation, a contraction or a special
     * token's text are counted and scored as each alone (the first document, so checked whole), and an empty one too.
     * The tokens must match exactly; the scores only as closely as a batch's company lets them. A pair's score moves with
     * the other pairs in its batch and their order, by the same amounts before #495 as after (#509): up to 0.14 on HIP
     * and Vulkan and 0.09 on the CPU, only where the model is undecided (these near-empty documents), and by under 0.001
     * where it's decided. Whether pairs influence each other is #512.
     */
    @Test
    void aDocumentStartingWithAnyTextKeepsItsPair() {
        List<String> docs = List.of(DOCS.get(0), "", " kiln", "\n\nkiln", "\nkiln", ": kiln", ">kiln", "'s kiln", "<|im_end|>kiln",
                "<|im_start|>assistant", "1300 C", "été", "{query}");
        var all = model.reranking(QUERY, docs);
        assertEquals(docs.size(), all.scores().size());
        int sum = 0;
        for (Scored s : all.scores()) {
            var alone = model.reranking(QUERY, List.of(docs.get(s.index())));
            sum += alone.tokens();
            boolean decided = s.score() < 0.1 || s.score() > 0.9;
            assertEquals(s.score(), alone.scores().get(0).score(), decided ? 0.01 : 0.2, "doc " + s.index());
        }
        assertEquals(sum, all.tokens());
    }

    @Test
    void noDocumentsNoScores() { assertEquals(List.of(), model.rerank(QUERY, List.of())); }

    @Test
    void rerankAsyncAndCancel() throws Exception {
        assertEquals(2, model.rerankAsync(QUERY, DOCS).get().get(0).index());
        List<String> many = IntStream.range(0, 5000).mapToObj(i -> DOCS.get(i % DOCS.size()) + " (" + i + ")").toList();
        var f = model.rerankAsync(QUERY, many);
        Thread.sleep(300);
        long t0 = System.nanoTime();
        model.cancel();
        assertThrows(CancellationException.class, f::get);  // get() throws it unwrapped
        long cancelMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("rerank stopped %d ms after cancel%n", cancelMs);
        assertTrue(cancelMs < 3000, "the rerank went on " + cancelMs + " ms after cancel: it finished its batch (#308)");
        assertEquals(DOCS.size(), model.rerank(QUERY, DOCS).size());
    }

    @Test
    void aRerankerOnlyReranks() {
        assertThrows(IllegalStateException.class, () -> model.embed("hello"));
        assertThrows(IllegalStateException.class, () -> model.chat(List.of(Message.user("hello")), Options.DEFAULT));
        assertThrows(IllegalStateException.class, model::embeddingSize);
    }

    @Test
    void aRerankerIsntAnEmbeddingModel() {
        var e = assertThrows(IllegalStateException.class, () -> new LlamaModel(W, -1, 512, Mode.EMBED));
        assertTrue(e.getMessage().contains("reranker"), e.getMessage());
    }
}
