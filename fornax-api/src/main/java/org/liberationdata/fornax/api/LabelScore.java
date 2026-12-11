package org.liberationdata.fornax.api;

/**
 * One label of a {@link Decision}: how likely the model was to give it as its whole answer.
 *
 * @param label       the label, as the request gave it
 * @param logprob     the natural log of the model's probability of answering with exactly this label and then ending
 *                    its turn: comparable across labels, and across requests to the same model
 * @param probability its share of the labels' probabilities ({@code exp(logprob)} over their sum): the labels' add up
 *                    to 1, however much of the model's probability they had between them
 *                    ({@link Decision#coverage})
 */
public record LabelScore(String label, double logprob, double probability) {}
