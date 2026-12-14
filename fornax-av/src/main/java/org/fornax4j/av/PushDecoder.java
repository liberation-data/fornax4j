package org.fornax4j.av;

import java.nio.ByteBuffer;
import java.util.Optional;
import org.fornax4j.Audio;
import org.fornax4j.Wire;

/**
 * A live stream decoded as it arrives ({@link AudioDecoder#stream}): {@link #feed} chunks in any sizes as they come
 * (WebM/Opus from a browser's MediaRecorder, an Ogg stream), {@link #pull} the PCM decoded so far, and {@link #finish}
 * at the input's end for the rest. Decoding happens in the decoder's worker as chunks arrive; the time limit counts the
 * time spent decoding, not the time waiting for the next chunk. Not thread-safe: one caller at a time.
 *
 * <p>After a failure (a limit, a corrupt chunk, the worker's crash) every further call throws the same
 * {@link AvException}.
 */
public final class PushDecoder implements AutoCloseable {
    private final AudioDecoder decoder;
    final long id;
    private final Decode options;
    private final int starts;
    private long fed;
    private AudioInfo info;
    private AvException failed;
    private boolean finished, closed;
    private int rate, channels;

    PushDecoder(AudioDecoder decoder, long id, Decode options, int starts) {
        this.decoder = decoder;
        this.id = id;
        this.options = options;
        this.starts = starts;
    }

    /** Hands the worker the chunk's remaining bytes (the buffer is read to its limit). */
    public void feed(ByteBuffer chunk) {
        live();
        fed += chunk.remaining();
        if (fed > options.maxInputBytes()) {   // before copying it

            close();
            throw fail(new AvException(AvException.Reason.TOO_LARGE, "the stream is over its limit of " + options.maxInputBytes() + " bytes"));
        }
        byte[] b = new byte[chunk.remaining()];
        chunk.get(b);
        check(call("stream.feed", new Wire.Out().longValue(id).bytes(b).toBytes(), null));
    }

    /**
     * The PCM decoded since the last pull: empty when nothing new is (at {@link Decode#sampleRate()}, or 0 Hz until
     * the stream's own rate is known).
     */
    public Audio pull() {
        live();
        AudioDecoder.Collector c = new AudioDecoder.Collector(options);
        check(call("stream.pull", new Wire.Out().longValue(id).toBytes(), c));
        return audio(c);
    }

    /** The input's end: decodes the rest and returns it. The stream is done after this. */
    public Audio finish() {
        live();
        AudioDecoder.Collector c = new AudioDecoder.Collector(options);
        try {
            check(decoder.call("stream.finish", new Wire.Out().longValue(id).toBytes(), options.timeLimit(), c));
        } catch (AvException e) {
            throw fail(e);
        } finally {
            finished = true;
        }
        return audio(c);
    }

    /** What the stream is, once its headers have been read (after a pull that found them). */
    public Optional<AudioInfo> info() { return Optional.ofNullable(info); }

    /** Stops decoding and forgets the stream in the worker. Idempotent. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        if (finished || failed != null || decoder.instanceStarts() != starts) return;
        try {
            decoder.call("stream.close", new Wire.Out().longValue(id).toBytes(), options.timeLimit(), e -> {});
        } catch (RuntimeException ignored) {
            // the worker is gone: so is the stream
        }
    }

    /** What a pull or finish gathered: the output's rate and channels came with the first PCM, and hold for the rest. */
    private Audio audio(AudioDecoder.Collector c) {
        if (c.info != null) {
            info = c.info;
            rate = c.rate;
            channels = c.channels;
        }
        c.rate = rate;
        c.channels = channels;
        return c.audio();
    }

    private byte[] call(String method, byte[] args, AudioDecoder.Collector events) {
        try {
            // timed as a decode is, though the worker answers at once: a worker that doesn't is killed, not waited for
            return decoder.call(method, args, options.timeLimit(), events == null ? e -> {} : events);
        } catch (AvException e) {
            throw fail(e);
        }
    }

    private void check(byte[] result) {
        try {
            AudioDecoder.Result.read(result).check();
        } catch (AvException e) {
            throw fail(e);
        }
    }

    private void live() {
        if (failed != null) throw new AvException(failed.reason(), failed.getMessage());
        if (closed || finished) throw new IllegalStateException("this stream is " + (closed ? "closed" : "finished"));
        if (decoder.instanceStarts() != starts)
            throw fail(new AvException(AvException.Reason.DECODER_CRASHED, "the worker this stream was decoding in crashed: the decoder's next stream starts a new one"));
    }

    private AvException fail(AvException e) {
        failed = e;
        return e;
    }
}
