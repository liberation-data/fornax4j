package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Decide on a sliding-window model, Gemma 4 E4B (#769), with inputs longer than its window and a request kept after
 * one that ran past it. Gemma's template also folds the system message into the first user turn, so the shared part
 * ends inside that turn. Each request scores as it would alone to within {@link #TOLERANCE}: after a long request the
 * rest of the next sits elsewhere in the cache than it would alone, and the GPU sums its attention in another order (a
 * thousandth of a nat here; on Qwen3 0.6B, DecideIT's, under a millionth). When the model is in the Hugging Face
 * cache; skipped otherwise.
 */
class DecideSlidingWindowIT {
    static final Weights W = Weights.GEMMA4_E4B;
    /** How far a request in a batch may score from itself alone, in nats. */
    static final double TOLERANCE = 5e-3;

    @Test
    void aBatchPastTheWindowScoresEachRequestAsAlone() {
        assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand());
        String system = "Classify the user's issue. Answer with exactly one of: bug, feature, question.";
        String filler = "The log says nothing useful here, line after line, as it did yesterday and the day before. ";
        // the second after the first, which ran past the window; the third after the second; a short one after a short one
        List<String> inputs = List.of(filler.repeat(60) + "Then the app crashes when I click save.",
                filler.repeat(60) + "Please add a dark mode.", "How do I export to CSV?", "The save button does nothing.");
        List<String> labels = List.of("bug", "feature", "question");
        try (LlamaModel model = new LlamaModel(W, -1, 8192)) {
            List<double[]> batch = decide(model, system, inputs, labels);
            for (int i = 0; i < inputs.size(); i++)
                assertArrayEquals(decide(model, system, List.of(inputs.get(i)), labels).getFirst(), batch.get(i), TOLERANCE, "request " + i);
        }
    }

    static List<double[]> decide(LlamaModel model, String system, List<String> inputs, List<String> labels) {
        List<String> requests = new ArrayList<>();
        for (String in : inputs)
            requests.add("{\"messages\":[{\"role\":\"system\",\"content\":" + org.liberationdata.fornax.Json.quote(system)
                    + "},{\"role\":\"user\",\"content\":" + org.liberationdata.fornax.Json.quote(in) + "}]}");
        String req = "{\"shared_messages\":1,\"labels\":" + org.liberationdata.fornax.api.internal.Json.write(labels)
                + ",\"requests\":[" + String.join(",", requests) + "]}";
        List<double[]> out = new ArrayList<>();
        for (Object d : (List<?>) Json.get(Json.parse(model.decideJson(req, List.of())), "decisions")) {
            List<?> ls = (List<?>) Json.get(d, "labels");
            double[] lp = new double[ls.size()];
            for (int i = 0; i < lp.length; i++) lp[i] = ((Number) Json.get(ls.get(i), "logprob")).doubleValue();
            out.add(lp);
        }
        return out;
    }
}
