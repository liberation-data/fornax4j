package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Labels scored as a chat prompt's answer, in one pass rather than sampled (#769): against Qwen3 0.6B, when it's in the
 * Hugging Face cache and the native library is built; skipped otherwise.
 */
@Models("qwen3-0.6b")
class DecideIT {
    private static LlamaModel model;

    @BeforeAll
    static void load() {
        var p = HfCache.find(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE));
        model = new LlamaModel(p.get().toString(), -1, 2048);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    private static String request(List<String> users, List<String> labels) { return request(null, users, labels); }

    /** With an instruction, each request is it as the system message, shared, and its input as the user's. */
    private static String request(String instruction, List<String> users, List<String> labels) {
        StringBuilder r = new StringBuilder("{\"requests\":[");
        String system = instruction == null ? ""
                : "{\"role\":\"system\",\"content\":" + org.fornax4j.Json.quote(instruction) + "},";
        for (int i = 0; i < users.size(); i++)
            r.append(i == 0 ? "" : ",").append("{\"messages\":[").append(system).append("{\"role\":\"user\",\"content\":")
                    .append(org.fornax4j.Json.quote(users.get(i))).append("}]}");
        r.append("],").append(instruction == null ? "" : "\"shared_messages\":1,").append("\"labels\":[");
        for (int i = 0; i < labels.size(); i++) r.append(i == 0 ? "" : ",").append(org.fornax4j.Json.quote(labels.get(i)));
        return r.append("]}").toString();
    }

    /** Each request's labels' logprobs, in order. */
    private static List<double[]> decide(List<String> users, List<String> labels) { return decide(null, users, labels); }

    private static List<double[]> decide(String instruction, List<String> users, List<String> labels) {
        Object reply = Json.parse(model.decideJson(request(instruction, users, labels), List.of()));
        assertEquals(Boolean.TRUE, Json.get(reply, "ends_with_turn_end"), String.valueOf(reply));
        List<double[]> out = new ArrayList<>();
        for (Object d : (List<?>) Json.get(reply, "decisions")) {
            List<?> ls = (List<?>) Json.get(d, "labels");
            double[] lp = new double[ls.size()];
            for (int i = 0; i < lp.length; i++) lp[i] = ((Number) Json.get(ls.get(i), "logprob")).doubleValue();
            out.add(lp);
        }
        return out;
    }

    private static double[] probabilities(double[] lp) {
        double max = Double.NEGATIVE_INFINITY, sum = 0;
        for (double v : lp) max = Math.max(max, v);
        double[] p = new double[lp.length];
        for (int i = 0; i < lp.length; i++) sum += p[i] = Math.exp(lp[i] - max);
        for (int i = 0; i < lp.length; i++) p[i] /= sum;
        return p;
    }

    private static final String CAPITAL = "What is the capital of France? Answer with one of: Paris, London, Berlin.";

    @Test
    void theAnswerTheModelKnowsTakesNearlyAllTheProbability() {
        double[] lp = decide(List.of(CAPITAL), List.of("Paris", "London", "Berlin")).getFirst();
        double[] p = probabilities(lp);
        assertTrue(p[0] > 0.9, java.util.Arrays.toString(p));
        for (double v : lp) assertTrue(v <= 0, "a logprob: " + v);
    }

    /** "Paris" is a beginning of "Paris, France": scored with the turn's end, the shorter answer isn't the longer's sum. */
    @Test
    void labelsThatShareABeginningStandApart() {
        double[] lp = decide(List.of(CAPITAL), List.of("Paris", "Paris, France", "Berlin")).getFirst();
        assertTrue(lp[0] > lp[1], "the answer asked for, alone, over a longer one: " + java.util.Arrays.toString(lp));
        assertTrue(Math.exp(lp[0]) + Math.exp(lp[1]) <= 1 + 1e-6, "neither holds the other's mass");
    }

    /**
     * A batch against one instruction keeps its tokens from one request to the next, and each request scores exactly as
     * it would alone: its prompt is evaluated in the same two pieces either way, so the GPU runs the same kernels on it
     * (evaluated whole instead, a reused prefix moved the logprobs by a tenth), and the cells an earlier request left
     * are zeroed before the next one reads them, so the cells a request masks hold what they would on a fresh cache
     * (#875). The last input starts with a newline, which merges with the template's own before it: its shared part
     * ends a token earlier than the one before's, so it is evaluated again rather than kept.
     */
    @Test
    void aBatchScoresEachRequestExactlyAsItWouldAlone() {
        List<String> labels = List.of("bug", "feature", "question");
        String ask = "Classify the user's issue as bug, feature or question. Answer with one of: bug, feature, question.";
        List<String> users = List.of("The app crashes when I click save.", "Please add dark mode.", "How do I export to CSV?",
                "The app crashes when I click save.", "\nPlease add dark mode.");
        List<double[]> batch = decide(ask, users, labels);
        for (int i = 0; i < users.size(); i++)
            assertArrayEquals(decide(ask, List.of(users.get(i)), labels).getFirst(), batch.get(i), "request " + i);
        String[] best = new String[users.size()];
        for (int i = 0; i < best.length; i++) {
            double[] p = probabilities(batch.get(i));
            int top = 0;
            for (int j = 1; j < p.length; j++) if (p[j] > p[top]) top = j;
            best[i] = labels.get(top);
        }
        // the clear cases; a model this small takes "How do I ...?" for a feature request
        assertEquals(List.of("bug", "feature", "bug"), List.of(best[0], best[1], best[3]));
    }

    /**
     * Requests in one batch whose shared messages differ by a word, the same number of tokens (so split at the same
     * place): the second's shared part is evaluated again, not taken from the first's, and each scores as it would alone.
     */
    @Test
    void aSharedPartThatDiffersIsNotKept() {
        List<String> labels = List.of("bug", "feature");
        String input = "The app crashes when I click save.";
        String a = "Classify the user's issue. Answer with one of: bug, feature.";
        String b = "Classify the user's report. Answer with one of: bug, feature.";
        String one = "{\"messages\":[{\"role\":\"system\",\"content\":%s},{\"role\":\"user\",\"content\":%s}]}";
        String both = "{\"requests\":[" + one.formatted(org.fornax4j.Json.quote(a), org.fornax4j.Json.quote(input))
                + "," + one.formatted(org.fornax4j.Json.quote(b), org.fornax4j.Json.quote(input))
                + "],\"shared_messages\":1,\"labels\":[\"bug\",\"feature\"]}";
        Object reply = Json.parse(model.decideJson(both, List.of()));
        List<?> ds = (List<?>) Json.get(reply, "decisions");
        assertEquals(2, ds.size(), both);
        for (int r = 0; r < 2; r++) {
            List<?> ls = (List<?>) Json.get(ds.get(r), "labels");
            double[] lp = new double[ls.size()];
            for (int i = 0; i < lp.length; i++) lp[i] = ((Number) Json.get(ls.get(i), "logprob")).doubleValue();
            assertArrayEquals(decide(r == 0 ? a : b, List.of(input), labels).getFirst(), lp, "request " + r);
        }
    }

    @Test
    void labelsAndRequestsItCantScoreAreRefusedBeforeAnythingRuns() {
        for (String bad : List.of(request(List.of(CAPITAL), List.of("Paris")), request(List.of(CAPITAL), List.of("Paris", "Paris")),
                request(List.of(CAPITAL), List.of("Paris", "")), request(List.of(), List.of("a", "b")),
                request(List.of(CAPITAL), List.of("Paris", "one two three four five six seven eight nine ten ".repeat(7)))))
            assertThrows(IllegalArgumentException.class, () -> model.decideJson(bad, List.of()), bad);
        double[] after = decide(List.of(CAPITAL), List.of("Paris", "Berlin")).getFirst();
        assertTrue(after[0] > after[1], "and the model goes on: " + java.util.Arrays.toString(after));
    }

    /**
     * A request refused part-way through a batch (its prompt past the context), after the ones before it changed the
     * cache: the call fails, and the next scores as it would have before, its shared part not taken from what was left.
     */
    @Test
    void aRequestRefusedPartWayLeavesNothingTheNextCallReads() {
        List<String> labels = List.of("bug", "feature");
        String ask = "Classify the user's issue. Answer with one of: bug, feature.";
        double[] before = decide(ask, List.of("The app crashes."), labels).getFirst();
        String tooLong = request(ask, List.of("Please add dark mode.", "word ".repeat(4000)), labels);
        assertThrows(IllegalArgumentException.class, () -> model.decideJson(tooLong, List.of()));
        assertArrayEquals(before, decide(ask, List.of("The app crashes."), labels).getFirst());
    }
}
