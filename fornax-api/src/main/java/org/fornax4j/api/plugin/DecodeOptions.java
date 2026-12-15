package org.fornax4j.api.plugin;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

/**
 * How an {@link AudioDecoder} decodes one input, and the bounds it keeps to: past one, the decode stops with an
 * {@link AudioDecodeException} saying which. Immutable; start from {@link #DEFAULT} and change what you need with the
 * {@code with} methods, named as fornax-av's {@code Decode} names them.
 *
 * @param sampleRate      the output's rate in Hz, from 1000 to 768000; 0 keeps the input's
 * @param channels        1 for mono (two channels averaged, more mixed down first), 2 for stereo (mono put on both
 *                        sides), or 0 to keep the input's (more than two mixed down to two, and two with the same
 *                        samples given as one)
 * @param maxDuration     the longest input decoded ({@link AudioDecodeException.Reason#TOO_LONG}): by the container's
 *                        word first, then by what is decoded
 * @param timeLimit       the most time the call takes ({@link AudioDecodeException.Reason#TIMED_OUT}), its wait for the
 *                        calls before it included; a worker's start (on the first call, and after a crash) isn't
 *                        counted, and a decoder that doesn't stop at it is ended with its worker within two seconds
 * @param maxInputBytes   the most bytes of input ({@link AudioDecodeException.Reason#TOO_LARGE}), checked before
 *                        anything is decoded
 * @param maxDecodedBytes the most PCM out, as 32-bit floats, every channel counted
 *                        ({@link AudioDecodeException.Reason#TOO_LARGE}): what the call's result holds in the server's
 *                        heap. While it decodes, the server briefly holds up to about four times this (the samples
 *                        as they arrive, and their copies), one call at a time
 * @param containers      the containers accepted, from {@link AudioDecoder#containers()}; empty: all of the build's
 * @param codecs          the codecs accepted, from {@link AudioDecoder#codecs()}; empty: all of the build's
 */
public record DecodeOptions(int sampleRate, int channels, Duration maxDuration, Duration timeLimit, long maxInputBytes,
                            long maxDecodedBytes, Set<String> containers, Set<String> codecs) {

    /**
     * The input's rate and channels; at most 30 minutes, 60 seconds, 100 MiB in and 128 MiB out (about 5.8 minutes of
     * 48 kHz stereo); every format of the build. Lower than fornax-av's own default for what comes out, as it lands in
     * the server's heap, which every plugin shares.
     */
    public static final DecodeOptions DEFAULT = new DecodeOptions(0, 0, Duration.ofMinutes(30), Duration.ofSeconds(60),
            100L << 20, 128L << 20, Set.of(), Set.of());

    public DecodeOptions {
        Objects.requireNonNull(maxDuration, "maxDuration");
        Objects.requireNonNull(timeLimit, "timeLimit");
        if (sampleRate != 0 && (sampleRate < 1000 || sampleRate > 768_000))
            throw new IllegalArgumentException("sampleRate is 0 (the input's) or from 1000 to 768000 Hz, not " + sampleRate);
        if (channels < 0 || channels > 2) throw new IllegalArgumentException("channels is 0 (the input's), 1 or 2, not " + channels);
        if (!maxDuration.isPositive() || !timeLimit.isPositive())
            throw new IllegalArgumentException("maxDuration and timeLimit must be longer than 0");
        if (maxInputBytes < 1 || maxDecodedBytes < 1)
            throw new IllegalArgumentException("maxInputBytes and maxDecodedBytes must be at least 1");
        containers = Set.copyOf(Objects.requireNonNull(containers, "containers"));
        codecs = Set.copyOf(Objects.requireNonNull(codecs, "codecs"));
    }

    public DecodeOptions withSampleRate(int hz) {
        return new DecodeOptions(hz, channels, maxDuration, timeLimit, maxInputBytes, maxDecodedBytes, containers, codecs);
    }

    public DecodeOptions withChannels(int n) {
        return new DecodeOptions(sampleRate, n, maxDuration, timeLimit, maxInputBytes, maxDecodedBytes, containers, codecs);
    }

    public DecodeOptions withMaxDuration(Duration d) {
        return new DecodeOptions(sampleRate, channels, d, timeLimit, maxInputBytes, maxDecodedBytes, containers, codecs);
    }

    public DecodeOptions withTimeLimit(Duration d) {
        return new DecodeOptions(sampleRate, channels, maxDuration, d, maxInputBytes, maxDecodedBytes, containers, codecs);
    }

    public DecodeOptions withMaxInputBytes(long bytes) {
        return new DecodeOptions(sampleRate, channels, maxDuration, timeLimit, bytes, maxDecodedBytes, containers, codecs);
    }

    public DecodeOptions withMaxDecodedBytes(long bytes) {
        return new DecodeOptions(sampleRate, channels, maxDuration, timeLimit, maxInputBytes, bytes, containers, codecs);
    }

    /** Only these containers ({@link AudioDecoder#containers()}'s names): an endpoint accepts only what it promises. */
    public DecodeOptions withContainers(String... names) {
        return new DecodeOptions(sampleRate, channels, maxDuration, timeLimit, maxInputBytes, maxDecodedBytes, Set.of(names), codecs);
    }

    /** Only these codecs ({@link AudioDecoder#codecs()}'s names). */
    public DecodeOptions withCodecs(String... names) {
        return new DecodeOptions(sampleRate, channels, maxDuration, timeLimit, maxInputBytes, maxDecodedBytes, containers, Set.of(names));
    }
}
