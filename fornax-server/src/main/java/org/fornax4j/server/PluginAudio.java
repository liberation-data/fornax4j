package org.fornax4j.server;

import org.fornax4j.Audio;
import org.fornax4j.api.plugin.AudioDecodeException;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.DecodeOptions;
import org.fornax4j.api.plugin.DecodedAudio;
import org.fornax4j.av.AvException;
import org.fornax4j.av.Channels;
import org.fornax4j.av.Decode;

import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The server's audio decoder for its plugins ({@code PluginContext.audioDecoder()}): one fornax-av decoder, its worker
 * started from the server's own class path on the first decode and ended with the server. Whether it can decode here
 * is asked on the first {@link #decoder()}, without starting the worker, and kept once it has a settled answer.
 *
 * <p>Calls from every plugin queue on one fair lock, in the order they come, and the wait counts toward each call's time
 * limit: a call that can't start before its limit fails as TIMED_OUT, and one that starts is given what is left of it.
 */
final class PluginAudio implements AutoCloseable {
    /** What decodes: fornax-av's decoder, or a test's. */
    interface Backend extends AutoCloseable {
        /** Why it can't decode here, or empty when it can: without starting a worker. */
        Optional<org.fornax4j.av.AudioDecoder.Unavailable> unavailable();

        Audio decode(byte[] input, Decode options);

        @Override void close();

        /** fornax-av's decoder as one. */
        static Backend of(org.fornax4j.av.AudioDecoder av) {
            return new Backend() {
                @Override public Optional<org.fornax4j.av.AudioDecoder.Unavailable> unavailable() { return av.unavailable(); }
                @Override public Audio decode(byte[] input, Decode options) { return av.decode(input, options); }
                @Override public void close() { av.close(); }
            };
        }
    }

    private final Supplier<Backend> open;
    private final Consumer<String> log;
    final ReentrantLock queue = new ReentrantLock(true);   // package-private for tests
    private Backend av;                               // guarded by this: opened on the first decoder()
    private Optional<AudioDecoder> offered;           // guarded by this: the answer, once asked
    private boolean closed;                           // guarded by this

    /**
     * Over fornax-av's own decoder, with Fornax's default worker options: the server's class path.
     *
     * @param log the server's log, told once when it can't decode here, and why
     */
    PluginAudio(Consumer<String> log) { this(() -> Backend.of(org.fornax4j.av.AudioDecoder.open()), log); }

    /** @param open makes what decodes: for tests */
    PluginAudio(Supplier<Backend> open) { this(open, line -> {}); }

    PluginAudio(Supplier<Backend> open, Consumer<String> log) {
        this.open = Objects.requireNonNull(open, "open");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** The decoder plugins are given, or empty where this server can't decode (said once in the log, with why). */
    synchronized Optional<AudioDecoder> decoder() {
        if (offered != null) return offered;
        if (closed) return Optional.empty();
        Backend made = open.get();
        Optional<org.fornax4j.av.AudioDecoder.Unavailable> why = made.unavailable();
        if (why.isPresent()) {
            made.close();
            // no answer yet (the Landlock check got none in time), or asked on a plugin's request thread that a client
            // hanging up interrupted: keep nothing and say nothing, and ask again next time
            if (!why.get().settled() || Thread.currentThread().isInterrupted()) return Optional.empty();
            log.accept("plugins can't decode audio on this server: " + why.get().reason());
            offered = Optional.empty();
        } else {
            av = made;
            offered = Optional.of(new Offered());
        }
        return offered;
    }

    /** Ends the worker; a call under way fails, and later ones are refused. */
    @Override public synchronized void close() {
        closed = true;
        if (av != null) av.close();
    }

    /** What a plugin calls: the queue, the time limit, and the mapping to fornax-api's types. */
    private final class Offered implements AudioDecoder {
        @Override public DecodedAudio decode(byte[] input, DecodeOptions options) {
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(options, "options");
            Decode asked = fornaxAv(options, options.timeLimit());   // a container or codec the build lacks: before the wait
            if (input.length > options.maxInputBytes())
                throw new AudioDecodeException(AudioDecodeException.Reason.TOO_LARGE, "the input is " + input.length
                        + " bytes, over its limit of " + options.maxInputBytes());   // as fornax-av says it
            long limit = saturatedNanos(options.timeLimit()), start = System.nanoTime();
            try {
                if (!queue.tryLock(limit, TimeUnit.NANOSECONDS)) throw timedOut(options, true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AudioDecodeException(AudioDecodeException.Reason.TIMED_OUT,
                        "interrupted while waiting for the decodes before it");
            }
            try {
                long left = limit - (System.nanoTime() - start);   // never overflows, as start + limit could
                if (left <= 0) throw timedOut(options, true);
                Backend d;
                synchronized (PluginAudio.this) {
                    if (closed) throw new IllegalStateException("the server's audio decoder is closed: the server is stopping");
                    d = av;
                }
                return decoded(d.decode(input, asked.withTimeLimit(Duration.ofNanos(left))), options.channels());
            } catch (AvException e) {
                throw mapped(e);
            } finally {
                queue.unlock();
            }
        }

        @Override public Set<String> containers() { return org.fornax4j.av.AudioDecoder.formats().containers(); }

        @Override public Set<String> codecs() { return org.fornax4j.av.AudioDecoder.formats().codecs(); }
    }

    /** {@code d} in nanoseconds, a duration too long for a long as the longest one (as ModelPool reads its timeout). */
    private static long saturatedNanos(Duration d) {
        try { return d.toNanos(); }
        catch (ArithmeticException tooLong) { return Long.MAX_VALUE; }
    }

    private static AudioDecodeException timedOut(DecodeOptions o, boolean waiting) {
        return new AudioDecodeException(AudioDecodeException.Reason.TIMED_OUT, "not decoded within "
                + o.timeLimit().toMillis() + " ms" + (waiting ? ": the decodes before it took the time" : ""));
    }

    /** fornax-av's options for {@code o}, with {@code limit} as the time limit. */
    static Decode fornaxAv(DecodeOptions o, Duration limit) {
        Decode d = Decode.DEFAULT.withSampleRate(o.sampleRate()).withChannels(switch (o.channels()) {
                    case 1 -> Channels.MONO;
                    case 2 -> Channels.STEREO;
                    default -> Channels.ORIGINAL;
                })
                .withMaxDuration(o.maxDuration()).withTimeLimit(limit)
                .withMaxInputBytes(o.maxInputBytes()).withMaxDecodedBytes(o.maxDecodedBytes());
        if (!o.containers().isEmpty()) d = d.withContainers(o.containers().toArray(String[]::new));
        if (!o.codecs().isEmpty()) d = d.withCodecs(o.codecs().toArray(String[]::new));
        return d;
    }

    /**
     * fornax-av's audio as fornax-api's: one channel as it is, two interleaved. Asked for the input's own channels, a
     * result with the same samples on both sides is mono: fornax-av's Audio always has two sides (a mono input's are
     * copies), so a stereo input whose channels are the same comes as one too, losing nothing.
     */
    static DecodedAudio decoded(Audio a, int channels) {
        boolean mono = channels == 1 || channels == 0 && (a.left() == a.right() || Arrays.equals(a.left(), a.right()));
        if (mono) return new DecodedAudio(a.left(), a.sampleRate(), 1);
        float[] both = new float[a.left().length * 2];
        for (int i = 0; i < a.left().length; i++) {
            both[2 * i] = a.left()[i];
            both[2 * i + 1] = a.right()[i];
        }
        return new DecodedAudio(both, a.sampleRate(), 2);
    }

    /**
     * fornax-av's refusal as fornax-api's, reason for reason, for every reason a whole-input decode gives. The switch has
     * no default, so a reason fornax-av adds fails the build until it is mapped here.
     */
    static AudioDecodeException mapped(AvException e) {
        AudioDecodeException.Reason r = switch (e.reason()) {
            case UNSUPPORTED_FORMAT -> AudioDecodeException.Reason.UNSUPPORTED_FORMAT;
            case CORRUPT -> AudioDecodeException.Reason.CORRUPT;
            case TOO_LONG -> AudioDecodeException.Reason.TOO_LONG;
            case TOO_LARGE -> AudioDecodeException.Reason.TOO_LARGE;
            case TIMED_OUT -> AudioDecodeException.Reason.TIMED_OUT;
            case DECODER_CRASHED -> AudioDecodeException.Reason.DECODER_CRASHED;
            // a live stream's feed alone: a whole input is never refused as backlogged
            case BACKLOGGED -> throw new IllegalStateException("a whole-input decode was refused as backlogged", e);
        };
        AudioDecodeException out = new AudioDecodeException(r, e.getMessage());
        out.initCause(e);
        return out;
    }
}
