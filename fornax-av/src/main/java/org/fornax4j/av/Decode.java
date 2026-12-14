package org.fornax4j.av;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * How to decode one input, and the limits it must keep to: past one, the decode stops with an {@link AvException}
 * saying which. Immutable; start from {@link #DEFAULT} and change what you need with the {@code with} methods.
 *
 * @param sampleRate      the output's sample rate in Hz, through libswresample; 0 keeps the input's
 * @param channels        the output's channels
 * @param maxDuration     the longest input decoded (TOO_LONG): by the container's word first, then by what is decoded
 * @param maxInputBytes   the most bytes read in (TOO_LARGE)
 * @param maxDecodedBytes the most PCM out, as 32-bit floats, every channel counted (TOO_LARGE)
 * @param timeLimit       the most time spent decoding (TIMED_OUT): for a stream, the time it decodes, not the time it
 *                        waits for the next chunk. A decoder that doesn't stop within two seconds of it is killed with
 *                        its worker
 * @param containers      the containers allowed, from {@link Formats#containers()}; empty: all of the build's
 * @param codecs          the codecs allowed, from {@link Formats#codecs()}; empty: all of the build's
 */
public record Decode(int sampleRate, Channels channels, Duration maxDuration, long maxInputBytes, long maxDecodedBytes,
                     Duration timeLimit, Set<String> containers, Set<String> codecs) {
    /** The input's rate and channels; at most 30 minutes, 100 MiB in, 512 MiB out and 60 seconds; every format of the build. */
    public static final Decode DEFAULT = new Decode(0, Channels.ORIGINAL, Duration.ofMinutes(30), 100L << 20, 512L << 20,
            Duration.ofSeconds(60), Set.of(), Set.of());

    public Decode {
        Objects.requireNonNull(channels);
        Objects.requireNonNull(maxDuration);
        Objects.requireNonNull(timeLimit);
        if (sampleRate != 0 && (sampleRate < 1000 || sampleRate > 768_000))
            throw new IllegalArgumentException("sampleRate is 0 (the input's) or from 1000 to 768000 Hz, not " + sampleRate);
        if (!maxDuration.isPositive() || !timeLimit.isPositive()) throw new IllegalArgumentException("maxDuration and timeLimit must be longer than 0");
        if (maxInputBytes < 1 || maxDecodedBytes < 1) throw new IllegalArgumentException("maxInputBytes and maxDecodedBytes must be at least 1");
        containers = java.util.Collections.unmodifiableSet(Formats.narrow(containers, Formats.build().containers(), "containers"));
        codecs = java.util.Collections.unmodifiableSet(Formats.narrow(codecs, Formats.build().codecs(), "codecs"));
        // stored as given, so that equals sees what was asked: all of the build's stays all of them
        if (containers.equals(Formats.build().containers())) containers = Set.of();
        if (codecs.equals(Formats.build().codecs())) codecs = Set.of();
    }

    public Decode withSampleRate(int hz) { return new Decode(hz, channels, maxDuration, maxInputBytes, maxDecodedBytes, timeLimit, containers, codecs); }
    public Decode withChannels(Channels c) { return new Decode(sampleRate, c, maxDuration, maxInputBytes, maxDecodedBytes, timeLimit, containers, codecs); }
    public Decode withMaxDuration(Duration d) { return new Decode(sampleRate, channels, d, maxInputBytes, maxDecodedBytes, timeLimit, containers, codecs); }
    public Decode withMaxInputBytes(long bytes) { return new Decode(sampleRate, channels, maxDuration, bytes, maxDecodedBytes, timeLimit, containers, codecs); }
    public Decode withMaxDecodedBytes(long bytes) { return new Decode(sampleRate, channels, maxDuration, maxInputBytes, bytes, timeLimit, containers, codecs); }
    public Decode withTimeLimit(Duration d) { return new Decode(sampleRate, channels, maxDuration, maxInputBytes, maxDecodedBytes, d, containers, codecs); }

    /** Only these containers ({@link Formats#containers()}'s names), narrowing the build's. */
    public Decode withContainers(String... names) { return new Decode(sampleRate, channels, maxDuration, maxInputBytes, maxDecodedBytes, timeLimit, Set.of(names), codecs); }

    /** Only these codecs ({@link Formats#codecs()}'s names), narrowing the build's. */
    public Decode withCodecs(String... names) { return new Decode(sampleRate, channels, maxDuration, maxInputBytes, maxDecodedBytes, timeLimit, containers, Set.of(names)); }

    /** The containers a decode allows: these, or all of the build's. */
    Set<String> allowedContainers() { return containers.isEmpty() ? Formats.build().containers() : containers; }

    Set<String> allowedCodecs() { return codecs.isEmpty() ? Formats.build().codecs() : codecs; }

    /** For the worker: what it needs of these, in order. */
    void write(org.fornax4j.Wire.Out out) {
        out.integer(sampleRate).integer(channels.count()).longValue(saturatedNanos(maxDuration)).longValue(maxInputBytes)
                .longValue(maxDecodedBytes).longValue(saturatedNanos(timeLimit))
                .string(String.join(",", List.copyOf(allowedContainers()))).string(String.join(",", List.copyOf(allowedCodecs())));
    }

    private static long saturatedNanos(Duration d) {
        try { return d.toNanos(); } catch (ArithmeticException tooLong) { return Long.MAX_VALUE; }
    }
}
