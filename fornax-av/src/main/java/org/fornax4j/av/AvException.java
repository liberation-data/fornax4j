package org.fornax4j.av;

import java.util.Objects;

/**
 * An input fornax-av couldn't decode, and why ({@link #reason()}). Its message never quotes the input: no tags, no
 * titles, no bytes of it, nothing of the worker's crash report.
 */
public final class AvException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Why an input wasn't decoded. */
    public enum Reason {
        /** Not a container or codec this build reads, or one the {@link Decode} allowlist leaves out. The message names what the build reads. */
        UNSUPPORTED_FORMAT,
        /** A format it reads, but invalid or cut short: the demuxer or decoder refused it, or it holds no audio. */
        CORRUPT,
        /** Longer than {@link Decode#maxDuration()}, by the container's word or by what was decoded. */
        TOO_LONG,
        /** More than {@link Decode#maxInputBytes()} in, or {@link Decode#maxDecodedBytes()} out, or more memory than the decoder is allowed. */
        TOO_LARGE,
        /** Not done within {@link Decode#timeLimit()}; a decoder that didn't stop within two seconds of it was killed with its worker. */
        TIMED_OUT,
        /** The decoder crashed its worker process on this input. Only this input fails: the next decode starts a new worker. */
        DECODER_CRASHED
    }

    private final Reason reason;

    public AvException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason);
    }

    public Reason reason() { return reason; }
}
