package org.liberationdata.fornax.onnx.vision;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Florence-2's decoding, greedy or by beam search, as transformers' {@code generate} does it (transformers 5.26), so that
 * the same logits give the same tokens: the generation config's logits processors in its order (no repeated n-gram,
 * {@code <s>} forced first, {@code </s>} forced last), greedy's argmax over the processed logits, and beam search's
 * bookkeeping step for step, in float32 and with its -1e9 penalties, ties going to the lower index.
 *
 * <p>Beam search keeps transformers' quirks because they choose tokens: a candidate is scored by the log-softmax of its
 * logits plus its beam's score; of the best {@code 2n}, those among the first {@code n} that end ({@code </s>}, or the
 * token limit) are finished, their score divided by their length to the power of the length penalty; the best {@code n}
 * that don't end run on. With early stopping (Florence-2's), the search ends once {@code n} are finished; without it, when
 * the best running beam can't beat the worst finished one by transformers' estimate. The answer is the best finished.
 */
final class Florence2Search {

    private Florence2Search() {}

    /** transformers' stand-in for minus infinity in beam scores, which float32 rounding makes absorb small scores. */
    static final float PENALTY = -1.0e9f;

    /** When beam search stops: the generation config's {@code early_stopping}, true, false or "never". */
    enum EarlyStopping { TRUE, FALSE, NEVER }

    /**
     * The decoding settings, from the generation config.
     *
     * @param start         the decoder's first token ({@code decoder_start_token_id})
     * @param forcedBos     the token forced as the first generated one, or -1
     * @param forcedEos     the token forced as the last one the limit allows, or -1
     * @param eos           the token that ends a sequence
     * @param noRepeatNgram no n-gram of this size is generated twice (0 for no limit)
     * @param lengthPenalty a finished beam's score is divided by its length to this power
     * @param earlyStopping when beam search stops
     */
    record Config(int start, int forcedBos, int forcedEos, int eos, int noRepeatNgram, float lengthPenalty, EarlyStopping earlyStopping) {}

    /**
     * One step of the decoder: the next token's logits for each running sequence. {@code parents[i]} is the sequence of
     * the previous step that sequence {@code i} continues (null on the first step, when every sequence is the start
     * token), so that the decoder's cache can follow the beams; {@code last} is each sequence's newest token.
     */
    interface Step {
        float[][] next(long[] last, int[] parents);
    }

    /** Greedy search: transformers' {@code _sample} without sampling. Returns the sequence, the start token first. */
    static long[] greedy(Config config, int maxNewTokens, Step step) {
        int maxLength = 1 + maxNewTokens;
        var seq = new ArrayList<Long>(List.of((long) config.start()));
        int[] parents = null;
        while (true) {
            float[] scores = step.next(new long[] {seq.getLast()}, parents)[0];
            process(config, seq, scores, maxLength);
            int best = 0;
            for (int v = 1; v < scores.length; v++) if (scores[v] > scores[best]) best = v;
            seq.add((long) best);
            if (best == config.eos() || seq.size() >= maxLength) break;
            parents = new int[] {0};
        }
        return seq.stream().mapToLong(Long::longValue).toArray();
    }

    /** One beam, or candidate: its tokens, its score, and the running beam it came from. */
    private record Beam(long[] seq, float score, int parent) {}

    /** Beam search with {@code n} beams: transformers' {@code _beam_search}, batch of one. */
    static long[] beams(Config config, int n, int maxNewTokens, Step step) {
        if (n < 2) throw new IllegalArgumentException("beam search needs 2 beams or more; 1 is greedy");
        final int k = 2 * n, maxLength = 1 + maxNewTokens, promptLength = 1;
        float lp = config.lengthPenalty();
        long[][] running = new long[n][];
        float[] runningScores = new float[n];
        for (int b = 0; b < n; b++) {
            running[b] = new long[] {config.start()};
            runningScores[b] = b == 0 ? 0 : PENALTY;   // the copies of the first beam don't compete with it
        }
        var finished = new Beam[n];
        var done = new boolean[n];
        for (int b = 0; b < n; b++) finished[b] = new Beam(running[b], PENALTY, -1);
        boolean improvable = true;
        int curLen = promptLength;
        int[] parents = null;
        while (true) {
            long[] last = new long[n];
            for (int b = 0; b < n; b++) last[b] = running[b][running[b].length - 1];
            float[][] logits = step.next(last, parents);
            int vocab = logits[0].length;
            // each beam's processed log-probabilities plus its score, over all beams' vocabularies at once
            float[] acc = new float[n * vocab];
            for (int b = 0; b < n; b++) {
                float[] lps = logSoftmax(logits[b]);
                process(config, asList(running[b]), lps, maxLength);
                for (int v = 0; v < vocab; v++) acc[b * vocab + v] = lps[v] + runningScores[b];
            }
            int[] top = topK(acc, k);
            var candidates = new Beam[k];
            var ends = new boolean[k];
            for (int i = 0; i < k; i++) {
                int beam = top[i] / vocab, token = top[i] % vocab;
                long[] seq = Arrays.copyOf(running[beam], running[beam].length + 1);
                seq[seq.length - 1] = token;
                candidates[i] = new Beam(seq, acc[top[i]], beam);
                ends[i] = token == config.eos() || seq.length >= maxLength;
            }
            // the best n candidates that don't end run on (an ending one is pushed down by the penalty)
            float[] runOn = new float[k];
            for (int i = 0; i < k; i++) runOn[i] = candidates[i].score() + (ends[i] ? PENALTY : 0f);
            int[] next = topK(runOn, n);
            long[][] nextRunning = new long[n][];
            int[] nextParents = new int[n];
            for (int b = 0; b < n; b++) {
                nextRunning[b] = candidates[next[b]].seq();
                runningScores[b] = runOn[next[b]];
                nextParents[b] = candidates[next[b]].parent();
            }
            // the candidates among the first n that end join the finished, if they beat them
            boolean full = allTrue(done) && config.earlyStopping() == EarlyStopping.TRUE;
            float[] merged = new float[n + k];
            var mergedBeams = new Beam[n + k];
            var mergedDone = new boolean[n + k];
            for (int b = 0; b < n; b++) {
                merged[b] = finished[b].score();
                mergedBeams[b] = finished[b];
                mergedDone[b] = done[b];
            }
            float norm = (float) Math.pow(curLen + 1 - promptLength, lp);
            for (int i = 0; i < k; i++) {
                boolean justFinished = ends[i] && i < n;
                float s = candidates[i].score() / norm;
                s += full ? PENALTY : 0f;
                s += improvable ? 0f : PENALTY;
                s += justFinished ? 0f : PENALTY;
                merged[n + i] = s;
                mergedBeams[n + i] = new Beam(candidates[i].seq(), s, candidates[i].parent());
                mergedDone[n + i] = justFinished;
            }
            int[] keep = topK(merged, n);
            var nextFinished = new Beam[n];
            var nextDone = new boolean[n];
            for (int b = 0; b < n; b++) {
                nextFinished[b] = new Beam(mergedBeams[keep[b]].seq(), merged[keep[b]], -1);
                nextDone[b] = mergedDone[keep[b]];
            }
            finished = nextFinished;
            done = nextDone;
            running = nextRunning;
            parents = nextParents;
            curLen++;
            // could a running beam still beat the worst finished one? transformers' heuristic, as it estimates it
            int bestLength = config.earlyStopping() == EarlyStopping.NEVER && lp > 0 ? maxLength - promptLength : curLen - promptLength;
            float bestPossible = runningScores[0] / (float) Math.pow(bestLength, lp);
            float worst = Float.POSITIVE_INFINITY;
            for (var f : finished) worst = Math.min(worst, f.score());
            boolean beats = false;
            for (int b = 0; b < n; b++) beats |= bestPossible > (done[b] ? worst : PENALTY);
            improvable &= beats;
            boolean open = !(allTrue(done) && config.earlyStopping() == EarlyStopping.TRUE);
            if (!(improvable && open && !allTrue(ends))) break;
        }
        return finished[0].seq();
    }

    /**
     * The generation config's logits processors, in transformers' order, on one sequence's scores: an n-gram already
     * in the sequence isn't completed again; {@code <s>} is forced as the first token after the start; {@code </s>} as
     * the last that fits.
     */
    static void process(Config config, List<Long> seq, float[] scores, int maxLength) {
        int len = seq.size(), n = config.noRepeatNgram();
        if (n > 0 && len >= n) {
            for (int i = 0; i + n <= len; i++) {
                boolean match = true;
                for (int j = 0; j < n - 1 && match; j++) match = seq.get(i + j).equals(seq.get(len - n + 1 + j));
                long banned = seq.get(i + n - 1);
                if (match && banned < scores.length) scores[(int) banned] = Float.NEGATIVE_INFINITY;
            }
        }
        if (config.forcedBos() >= 0 && len == 1) force(scores, config.forcedBos());
        if (config.forcedEos() >= 0 && len == maxLength - 1) force(scores, config.forcedEos());
    }

    private static void force(float[] scores, int token) {
        Arrays.fill(scores, Float.NEGATIVE_INFINITY);
        scores[token] = 0;
    }

    /** log_softmax in float32, as torch computes it: x - max - log(sum(exp(x - max))). */
    static float[] logSoftmax(float[] x) {
        float max = Float.NEGATIVE_INFINITY;
        for (float v : x) max = Math.max(max, v);
        double sum = 0;
        for (float v : x) sum += Math.exp(v - max);
        float log = (float) Math.log(sum);
        float[] out = new float[x.length];
        for (int i = 0; i < x.length; i++) out[i] = x[i] - max - log;
        return out;
    }

    /** The indices of the {@code k} largest values, largest first; equal values by lower index first. */
    static int[] topK(float[] values, int k) {
        int[] best = new int[k];
        int size = 0;
        for (int i = 0; i < values.length; i++) {
            float v = values[i];
            if (size == k && !(v > values[best[k - 1]])) continue;
            int at = size < k ? size++ : k - 1;
            while (at > 0 && v > values[best[at - 1]]) {
                best[at] = best[at - 1];
                at--;
            }
            best[at] = i;
        }
        if (size < k) throw new IllegalArgumentException("fewer than " + k + " values");
        return best;
    }

    private static boolean allTrue(boolean[] b) {
        for (boolean x : b) if (!x) return false;
        return true;
    }

    private static List<Long> asList(long[] seq) {
        return Arrays.stream(seq).boxed().toList();
    }
}
