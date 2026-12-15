package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * Audio an {@link AudioDecoder} decoded: 32-bit float samples from -1 to 1, the channels interleaved (left, right, left,
 * right... for two).
 *
 * @param samples    the samples, {@code channels} per frame: the array itself, not a copy (the decoder keeps none of
 *                   it), so {@code equals} compares it by identity
 * @param sampleRate the rate, in Hz
 * @param channels   1 or 2
 */
public record DecodedAudio(float[] samples, int sampleRate, int channels) {
    public DecodedAudio {
        Objects.requireNonNull(samples, "samples");
        if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive, not " + sampleRate);
        if (channels != 1 && channels != 2) throw new IllegalArgumentException("channels must be 1 or 2, not " + channels);
        if (samples.length % channels != 0)
            throw new IllegalArgumentException(samples.length + " samples aren't whole frames of " + channels + " channels");
    }

    /** How long it lasts, in seconds. */
    public double seconds() { return samples.length / (double) channels / sampleRate; }
}
