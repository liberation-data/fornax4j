package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.internal.Wav;

import java.util.Objects;

/**
 * Stereo audio: a song a {@link SongMaker} made, a song to give a {@link StemSeparator}, or one of its stems. Samples
 * from -1 to 1, a side each, at their own rate. What a model made is each sample a 16-bit one's value
 * ({@code n / 32768}), as the WAV a Fornax4j Server sends carries it: in-process audio goes through that WAV too, so
 * the two sides hand back audio the same way.
 */
public record Track(float[] left, float[] right, int sampleRate) {
    public Track {
        Objects.requireNonNull(left, "left");
        Objects.requireNonNull(right, "right");
        if (left.length != right.length)
            throw new IllegalArgumentException("left has " + left.length + " samples and right " + right.length);
        if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive, not " + sampleRate);
    }

    /**
     * A 16-bit PCM WAV file's audio, a mono file's on both sides: to read a song from a file.
     *
     * @throws IllegalArgumentException for bytes that aren't a WAV, or one that isn't 16-bit PCM, mono or stereo
     */
    public static Track of(byte[] wav) { return Wav.track(wav); }

    /** How long it lasts. */
    public double seconds() { return left.length / (double) sampleRate; }

    /**
     * A WAV file's bytes: stereo 16-bit PCM at its own rate, as every Fornax WAV is written ({@link Wav#write}, by
     * 32767), so a sample past half scale may come out a step nearer zero than the WAV it was read from.
     */
    public byte[] wav() { return Wav.write(sampleRate, left, right); }
}
