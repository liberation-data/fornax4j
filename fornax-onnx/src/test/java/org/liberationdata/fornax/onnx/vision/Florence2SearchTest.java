package org.liberationdata.fornax.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Florence-2's decoding on a made-up decoder of five tokens, worked by hand: X, Y, the end token, A and B. The fake
 * keeps each sequence's history as a decoder's cache would, following the parents it is given, and scores the next
 * token from that history, so a search that loses track of its beams gets different tokens.
 */
class Florence2SearchTest {

    static final int X = 0, Y = 1, EOS = 2, A = 3, B = 4;
    static final String LETTERS = "XY.AB";

    static Florence2Search.Config config(int forcedEos, float lengthPenalty) {
        return new Florence2Search.Config(EOS, -1, forcedEos, EOS, 0, lengthPenalty, Florence2Search.EarlyStopping.TRUE);
    }

    /** Probabilities of X, Y, end, A, B after a history (the tokens after the start, as letters); uniform otherwise. */
    static final class Fake implements Florence2Search.Step {
        private final Map<String, double[]> table;
        private List<String> history;
        int steps;

        Fake(Map<String, double[]> table) {
            this.table = table;
        }

        @Override
        public float[][] next(long[] last, int[] parents) {
            var now = new ArrayList<String>();
            if (parents == null) {
                assertEquals(0, steps, "only the first step has no parents");
                for (long t : last) {
                    assertEquals(EOS, t, "every sequence starts with the start token");
                    now.add("");
                }
            } else {
                assertEquals(last.length, parents.length);
                for (int i = 0; i < last.length; i++) now.add(history.get(parents[i]) + LETTERS.charAt((int) last[i]));
            }
            history = now;
            steps++;
            float[][] out = new float[last.length][];
            for (int i = 0; i < last.length; i++) {
                double[] p = table.getOrDefault(now.get(i), new double[] {.2, .2, .2, .2, .2});
                out[i] = new float[p.length];
                for (int v = 0; v < p.length; v++) out[i][v] = (float) Math.log(p[v]);
            }
            return out;
        }
    }

    /** After the first step the beams are A and B; after the second, BX leads AX, so the cache rows swap. */
    static final Map<String, double[]> SWAP = Map.of(
            "", new double[] {.025, .025, .05, .5, .4},
            "A", new double[] {.6, .3, .05, .025, .025},
            "B", new double[] {.95, .02, .01, .01, .01},
            "AX", new double[] {.0025, .0025, .99, .0025, .0025},
            "BX", new double[] {.125, .125, .5, .125, .125});

    @Test
    void beamsFollowTheirParents() {
        // AX then the end: log .5 + log .6 + log .99 beats BX's log .4 + log .95 + log .5, though BX led after two
        var fake = new Fake(SWAP);
        assertArrayEquals(new long[] {EOS, A, X, EOS}, Florence2Search.beams(config(-1, 1f), 2, 10, fake));
        assertEquals(3, fake.steps);
    }

    @Test
    void greedyTakesTheLikeliestAndStopsAtTheEndOrTheLimit() {
        assertArrayEquals(new long[] {EOS, A, X, EOS}, Florence2Search.greedy(config(-1, 1f), 10, new Fake(SWAP)));
        assertArrayEquals(new long[] {EOS, A, X}, Florence2Search.greedy(config(-1, 1f), 2, new Fake(SWAP)), "cut by the limit");
        assertArrayEquals(new long[] {EOS, A, EOS}, Florence2Search.greedy(config(EOS, 1f), 2, new Fake(SWAP)), "the end forced last");
    }

    @Test
    void beamsStopAtTheLimit() {
        assertArrayEquals(new long[] {EOS, A}, Florence2Search.beams(config(-1, 1f), 2, 1, new Fake(SWAP)));
        assertArrayEquals(new long[] {EOS, EOS}, Florence2Search.beams(config(EOS, 1f), 2, 1, new Fake(SWAP)));
    }

    /**
     * One beam ends on the first step while the other runs on. With a length penalty of 1 the longer A-then-end wins
     * (log .3 + log .9 over 2 beats log .5 over 1); with 0, the raw scores, the early end does.
     */
    @Test
    void aBeamThatEndsEarlyIsKeptAndTheLengthPenaltyChoosesBetweenThem() {
        var early = Map.of(
                "", new double[] {.025, .025, .5, .3, .15},
                "A", new double[] {.025, .025, .9, .025, .025},
                "B", new double[] {.025, .025, .9, .025, .025});
        assertArrayEquals(new long[] {EOS, A, EOS}, Florence2Search.beams(config(-1, 1f), 2, 10, new Fake(early)));
        assertArrayEquals(new long[] {EOS, EOS}, Florence2Search.beams(config(-1, 0f), 2, 10, new Fake(early)));
    }

    @Test
    void theProcessorsBanRepeatsAndForceTheEnds() {
        var c = new Florence2Search.Config(EOS, 0, EOS, EOS, 3, 1f, Florence2Search.EarlyStopping.TRUE);
        float[] scores = new float[5];
        // X A B X A: X A was followed by B, so B can't follow X A again
        Florence2Search.process(c, List.of(2L, 0L, 3L, 4L, 0L, 3L), scores, 100);
        assertEquals(Float.NEGATIVE_INFINITY, scores[B]);
        assertEquals(0f, scores[A]);
        scores = new float[5];
        Florence2Search.process(c, List.of(2L), scores, 100);
        assertArrayEquals(new float[] {0, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY,
                Float.NEGATIVE_INFINITY}, scores, "<s> forced first");
        scores = new float[5];
        Florence2Search.process(c, List.of(2L, 0L, 3L), scores, 4);
        assertEquals(0f, scores[EOS], "</s> forced last");
        assertEquals(Float.NEGATIVE_INFINITY, scores[A]);
    }

    @Test
    void topKTakesTheLowerIndexOnATie() {
        assertArrayEquals(new int[] {1, 3, 2}, Florence2Search.topK(new float[] {1, 5, 2, 5, 0}, 3));
        assertArrayEquals(new int[] {0, 1}, Florence2Search.topK(new float[] {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY}, 2));
        assertThrows(IllegalArgumentException.class, () -> Florence2Search.topK(new float[] {1}, 2), "more beams than tokens");
        assertThrows(IllegalArgumentException.class, () -> Florence2Search.beams(config(-1, 1f), 1, 10, new Fake(SWAP)));
    }

    @Test
    void logSoftmaxIsNormalised() {
        float[] l = Florence2Search.logSoftmax(new float[] {1000, 1000, Float.NEGATIVE_INFINITY});
        assertEquals((float) Math.log(.5), l[0], 1e-6);
        assertEquals(Float.NEGATIVE_INFINITY, l[2]);
    }
}
