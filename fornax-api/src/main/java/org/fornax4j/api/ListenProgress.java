package org.fornax4j.api;

import java.time.Duration;
import java.util.Objects;

/**
 * How a live transcription ({@link Transcriber#listen}) is keeping up, given now and then to the listener
 * {@link ListenOptions#withProgress} names: for an app to say "listening is slow" when the model is starved of its GPU
 * or CPU, which otherwise looks like silence. Both are counted in the audio, as {@link ListenEvent}'s times are.
 *
 * @param backlog   how far behind the audio fed the stream is: the audio it has been given but not yet heard, with a
 *                  read it is stuck in counted as it goes on. Near zero on a stream that keeps up, through speech,
 *                  silence and endpointing alike: those are heard as the audio comes, and only work owed counts.
 *                  {@link TranscriptionStream#backlog()} says the same
 * @param processed how far into the audio, from its start, the voice detector has heard; an event still to come may be
 *                  timed before it, as a {@link ListenEvent.Final} settles speech heard already
 * @throws IllegalArgumentException for a duration that is negative
 * @throws NullPointerException     for one that is null
 */
public record ListenProgress(Duration backlog, Duration processed) {
    public ListenProgress {
        Objects.requireNonNull(backlog, "backlog");
        Objects.requireNonNull(processed, "processed");
        if (backlog.isNegative()) throw new IllegalArgumentException("backlog must not be negative, not " + backlog);
        if (processed.isNegative()) throw new IllegalArgumentException("processed must not be negative, not " + processed);
    }
}
