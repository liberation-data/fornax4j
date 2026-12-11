package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * A piece of streamed speech ({@link Speaker#speakAsync}): the speech of one piece of the text, a sentence or (for a
 * long first sentence) a clause, given as soon as it is spoken so that it can play while the rest is made. Its samples
 * are as {@link Speech}'s are: mono, from -1 to 1, 16-bit values.
 *
 * @param samples    the piece's speech
 * @param sampleRate its rate: the model's own, or the one asked for; the same for every chunk of a call
 * @param text       the piece of the text it speaks, as the text has it but for the whitespace around it: for captions,
 *                   or to know how far a conversation got before it was cut off
 */
public record SpeechChunk(float[] samples, int sampleRate, String text) {
    public SpeechChunk {
        Objects.requireNonNull(samples, "samples");
        Objects.requireNonNull(text, "text");
        if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive, not " + sampleRate);
    }

    /** How long it lasts. */
    public double seconds() { return samples.length / (double) sampleRate; }
}
