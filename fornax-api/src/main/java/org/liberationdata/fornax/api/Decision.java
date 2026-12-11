package org.liberationdata.fornax.api;

import java.util.List;

/**
 * The model's choice among a request's labels ({@link Decider#decide(DecideRequest)}): every label's score, in the
 * labels' order, and the tokens of the prompt it read.
 *
 * @param labels       each label's score, in the order the request gave them
 * @param promptTokens the tokens of the prompt the model read for this request: its system message and input as the
 *                     model's template renders them, images included
 */
public record Decision(List<LabelScore> labels, int promptTokens) {
    public Decision {
        labels = List.copyOf(labels);
        if (labels.isEmpty()) throw new IllegalArgumentException("a decision has at least one label");
    }

    /** The label the model was likeliest to answer with; of labels as likely, the first. */
    public LabelScore best() {
        LabelScore best = labels.getFirst();
        for (LabelScore s : labels) if (s.probability() > best.probability()) best = s;
        return best;
    }

    /**
     * How much of the model's probability the labels had between them (the sum of {@code exp(logprob)}), from 0 to 1.
     * The probabilities are shares of this: near 1, the model would have answered with one of the labels anyway; far
     * below it, it wanted to say something else, and the choice among the labels says less, such as for an input none
     * of them fits.
     */
    public double coverage() {
        double sum = 0;
        for (LabelScore s : labels) sum += Math.exp(s.logprob());
        return sum;
    }
}
