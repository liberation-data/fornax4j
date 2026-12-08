package org.liberationdata.fornax.api;

import java.util.Comparator;
import java.util.List;

/**
 * How well each document answers a query ({@link Reranker#rerank}): one score per document, best first (equal scores
 * in the documents' order), and the tokens the reranker read for them, as a Fornax4j Server's {@code /v1/rerank}
 * answers.
 */
public record Ranking(List<Score> scores, int tokens) {
    public Ranking { scores = List.copyOf(scores); }

    /** The order {@link #scores} are in: best first, equal scores in the documents' order. */
    public static final Comparator<Score> BEST_FIRST =
            Comparator.comparingDouble((Score s) -> s.score).reversed().thenComparingInt(Score::index);

    /**
     * A document's score: its {@code index} in the documents given, and the reranker's relevance score, higher for a
     * better answer. A score is the model's own, comparable only with the others of the same query.
     */
    public record Score(int index, float score) {}
}
