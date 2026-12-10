package org.liberationdata.fornax;

/**
 * A streaming subscriber fell so far behind that its buffer filled, so Fornax stopped the generation; or a live
 * transcription fell so far behind its audio that the audio waiting for it outgrew the memory it holds, or its
 * callback so far behind that more events waited for it than the stream keeps.
 *
 * <p>Why stop rather than wait: waiting would hold the GPU idle for the slowest consumer, and dropping items would
 * hand it a reply with holes in it. A subscriber that wants everything requests {@code Long.MAX_VALUE} and keeps up,
 * or is given a bigger buffer ({@link ModelThread#streamOn}).
 */
public final class StreamOverflowException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public StreamOverflowException(int capacity) {
        super("the subscriber fell " + capacity + " items behind, so the generation was stopped;"
                + " request more, keep up, or give it a bigger buffer");
    }

    /** In its own words: a live transcription's, which says how far behind it fell. */
    public StreamOverflowException(String message) { super(message); }
}
