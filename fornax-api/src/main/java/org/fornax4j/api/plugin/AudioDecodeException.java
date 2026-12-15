package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * An input an {@link AudioDecoder} didn't decode, and why ({@link #reason()}). Its message never quotes the input: no
 * tags, no titles, no bytes of it.
 */
public final class AudioDecodeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Why an input wasn't decoded. */
    public enum Reason {
        /** Not a container or codec the build reads, or one the options leave out. The message names what it reads. */
        UNSUPPORTED_FORMAT,
        /** A format it reads, but invalid or cut short, or with no audio in it. */
        CORRUPT,
        /** Longer than {@link DecodeOptions#maxDuration()}. */
        TOO_LONG,
        /** More than {@link DecodeOptions#maxInputBytes()} in or {@link DecodeOptions#maxDecodedBytes()} out, or more memory than the decoder is allowed. */
        TOO_LARGE,
        /** Not done within {@link DecodeOptions#timeLimit()}, the wait for the calls before it included. */
        TIMED_OUT,
        /** The decoder crashed its worker on this input. Only this call fails: the next starts a new worker. */
        DECODER_CRASHED
    }

    private final Reason reason;

    public AudioDecodeException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    /** Why the input wasn't decoded. */
    public Reason reason() { return reason; }
}
