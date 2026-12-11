package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.DecideRequest;
import org.liberationdata.fornax.api.Decision;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.LabelScore;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What every side of a {@code Decider} builds and reads, so that a decision is the same in-process and on a Fornax4j
 * Server: the prompt the model reads ({@link #system}, {@link #user}), the engine's request
 * ({@link #engineRequest}), which requests go to it together ({@link #runs}), and its reply as {@link Decision}s, their
 * probabilities worked out here alone ({@link #decision}). The checks before any of it are {@link Requests}'.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Decisions {
    private Decisions() {}

    /**
     * The text of a decision's system message: the system prompt, if any, then the instruction and a line naming the
     * labels, so the model knows its answer is one of them, in the words the labels are scored as.
     */
    public static String system(String system, String instruction, List<String> labels) {
        return (system == null ? "" : system + "\n\n") + instruction + "\n\nAnswer with exactly one of: "
                + String.join(", ", labels) + ".";
    }

    /**
     * A decision's input as the user's message: its text alone, or with its images as {@code image_url} parts before it
     * (data: URIs, as a chat's are sent), which the engine decodes.
     *
     * @param imageUrls the images as data: URIs, possibly none
     */
    public static Map<String, Object> user(String input, List<String> imageUrls) {
        if (imageUrls.isEmpty()) return Json.obj("role", "user", "content", input);
        List<Object> parts = new ArrayList<>();
        for (String url : imageUrls) parts.add(Json.obj("type", "image_url", "image_url", Json.obj("url", url)));
        parts.add(Json.obj("type", "text", "text", input));
        return Json.obj("role", "user", "content", parts);
    }

    /** A PNG as the data: URI a chat sends it as. */
    public static String dataUrl(Image image) {
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(image.png());
    }

    /** An input's text and its images as data: URIs, possibly none. */
    public record Input(String text, List<String> imageUrls) {
        public Input { imageUrls = List.copyOf(imageUrls); }

        /** A request's input, its images as data: URIs. */
        public static Input of(DecideRequest r) {
            return new Input(r.input(), r.images().stream().map(Decisions::dataUrl).toList());
        }
    }

    /**
     * The engine's request ({@code fornax_llama_decide_json}'s) for inputs against one instruction: each a system message
     * ({@link #system}) and its user message ({@link #user}), the system message shared ({@code shared_messages: 1}),
     * so the engine reads it once for the run rather than for each input.
     */
    public static Map<String, Object> engineRequest(String system, String instruction, List<String> labels,
                                                    List<Input> inputs) {
        Map<String, Object> sys = Json.obj("role", "system", "content", system(system, instruction, labels));
        List<Object> requests = new ArrayList<>();
        for (Input in : inputs) requests.add(Json.obj("messages", List.of(sys, user(in.text(), in.imageUrls()))));
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("requests", requests);
        req.put("labels", labels);
        req.put("shared_messages", 1);
        return req;
    }

    /** {@link #engineRequest} for a run of requests ({@link #runs}): the first's instruction, labels and system. */
    public static Map<String, Object> engineRequest(List<DecideRequest> run) {
        DecideRequest first = run.getFirst();
        return engineRequest(first.system(), first.instruction(), first.labels(), run.stream().map(Input::of).toList());
    }

    /**
     * The requests split where the instruction, labels or system prompt change, in order: each run goes to the engine,
     * or a server, as one call, whose system message is shared. Requests out of order aren't gathered: each run is a
     * call, and the decisions come back in the requests' order.
     */
    public static List<List<DecideRequest>> runs(List<DecideRequest> requests) {
        List<List<DecideRequest>> runs = new ArrayList<>();
        List<DecideRequest> run = new ArrayList<>();
        for (DecideRequest r : requests) {
            if (!run.isEmpty() && !sameQuestion(run.getFirst(), r)) {
                runs.add(List.copyOf(run));
                run.clear();
            }
            run.add(r);
        }
        if (!run.isEmpty()) runs.add(List.copyOf(run));
        return runs;
    }

    private static boolean sameQuestion(DecideRequest a, DecideRequest b) {
        return a.instruction().equals(b.instruction()) && a.labels().equals(b.labels())
                && Objects.equals(a.system(), b.system());
    }

    /**
     * The engine's reply ({@code {"decisions": [{"labels": [{"logprob"}, ...], "prompt_tokens"}, ...], "usage"}}) as one
     * decision per request, in order.
     *
     * @param n how many requests it was sent
     * @throws IllegalStateException for a reply that isn't a decision for each request, with a finite logprob of at most
     *                               0 for each label: the engine's fault, not the request's
     */
    public static List<Decision> decisions(Object reply, List<String> labels, int n) {
        List<Object> ds = Json.list(Json.get(reply, "decisions"));
        if (ds == null || ds.size() != n) throw notDecisions(n + " decisions");
        List<Decision> out = new ArrayList<>(n);
        for (Object d : ds) {
            List<Object> ls = Json.list(Json.get(d, "labels"));
            if (ls == null || ls.size() != labels.size())
                throw notDecisions("a logprob for each of " + labels.size() + " labels");
            double[] lp = new double[ls.size()];
            for (int i = 0; i < lp.length; i++) {
                if (!(Json.get(ls.get(i), "logprob") instanceof Number x)) throw notDecisions("a logprob for each label");
                lp[i] = x.doubleValue();
            }
            out.add(decision(labels, lp, Json.whole(Json.get(d, "prompt_tokens"))));
        }
        return out;
    }

    /** The tokens a reply's usage counts, prompts and labels: {@code [prompt_tokens, label_tokens]}. */
    public static int[] usage(Object reply) {
        return new int[] {Json.whole(Json.get(reply, "usage", "prompt_tokens")),
                Json.whole(Json.get(reply, "usage", "label_tokens"))};
    }

    private static IllegalStateException notDecisions(String wanted) {
        return new IllegalStateException("the engine's decide reply hasn't " + wanted);
    }

    /**
     * A decision from each label's logprob, in the labels' order: each label's probability is its share of theirs
     * (a softmax over the logprobs), worked out from the largest down so that labels the model all but ruled out
     * (logprobs of -1000) still share 1 rather than divide 0 by 0. The one place probabilities are made, in-process,
     * on a server and in its client.
     *
     * @throws IllegalStateException for a logprob that isn't finite or is above 0 (by more than rounding): no
     *                               probability has it
     */
    public static Decision decision(List<String> labels, double[] logprobs, int promptTokens) {
        if (logprobs.length != labels.size())
            throw new IllegalArgumentException(logprobs.length + " logprobs for " + labels.size() + " labels");
        double max = Double.NEGATIVE_INFINITY;
        for (double lp : logprobs) {
            if (!Double.isFinite(lp) || lp > 1e-6)
                throw new IllegalStateException("a label's logprob is " + lp + ", which no probability has");
            max = Math.max(max, lp);
        }
        double[] e = new double[logprobs.length];
        double sum = 0;
        for (int i = 0; i < e.length; i++) sum += e[i] = Math.exp(logprobs[i] - max);
        List<LabelScore> scores = new ArrayList<>(labels.size());
        for (int i = 0; i < e.length; i++) scores.add(new LabelScore(labels.get(i), Math.min(logprobs[i], 0), e[i] / sum));
        return new Decision(scores, promptTokens);
    }
}
