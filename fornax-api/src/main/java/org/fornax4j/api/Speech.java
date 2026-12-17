package org.fornax4j.api;

import org.fornax4j.api.internal.Wav;

import java.util.Objects;

/**
 * Speech a {@link Speaker} made: mono samples from -1 to 1 at the model's own rate (24 kHz for Kokoro), or the one
 * asked for, as a {@link Transcriber} takes them. Each sample is a 16-bit one's value ({@code n / 32768}), as the WAV a
 * Fornax4j Server sends carries it: in-process speech goes through that WAV too, and is rounded to it once resampled, so
 * the two sides hand back speech the same way. (A model may still vary from run to run: Kokoro's waveform does, though
 * not its length.)
 *
 * @param timing      where the call's time went, in-process; null from a Fornax4j Server, and for speech made otherwise
 * @param speedMethod how it was made at the speed asked for ({@link SpeedMethod}); null where that isn't known: speech
 *                    read from a WAV, or from a server from before it said
 */
public record Speech(float[] samples, int sampleRate, CallTiming timing, SpeedMethod speedMethod) {
    public Speech {
        Objects.requireNonNull(samples, "samples");
        if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive, not " + sampleRate);
    }

    /** Speech with this timing, its speed's method unknown: as before speech said it. */
    public Speech(float[] samples, int sampleRate, CallTiming timing) { this(samples, sampleRate, timing, null); }

    /** Speech with no timing: read from a WAV, or from a server. */
    public Speech(float[] samples, int sampleRate) { this(samples, sampleRate, null, null); }

    /** The same speech, with where its call's time went. */
    public Speech withTiming(CallTiming timing) { return new Speech(samples, sampleRate, timing, speedMethod); }

    /** The same speech, saying how it was made at its speed. */
    public Speech withSpeedMethod(SpeedMethod method) { return new Speech(samples, sampleRate, timing, method); }

    /** How long it lasts. */
    public double seconds() { return samples.length / (double) sampleRate; }

    /**
     * A WAV file's bytes: mono 16-bit PCM at its own rate. Write them to a file as they are. Written as every Fornax WAV
     * is ({@link Wav#write}, by 32767), so a sample past half scale may come out a step nearer zero than the server's WAV
     * it was read from.
     */
    public byte[] wav() { return Wav.write(sampleRate, samples); }
}
