package org.fornax4j.api;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Live audio being transcribed ({@link Transcriber#listen}): fed as it arrives, its {@link ListenEvent}s given to the
 * callback it was opened with. Thread-safe, though audio from two threads at once is in no order.
 *
 * <p>The callback should return quickly: the stream goes on without it, and the events wait for it, a Partial
 * replaced by the next; once a thousand wait, the stream fails with a {@link ListenEvent.Failed} saying the listener
 * fell behind, given when the callback returns, as its last event.
 */
public interface TranscriptionStream extends AutoCloseable {

    /**
     * The next audio: mono samples from -1 to 1 at {@link ListenOptions#sampleRate}, copied, so the caller may reuse
     * the array. Never waits for the model, whose work is behind it on a thread of the stream's own; but the audio
     * it hasn't reached yet is held to what the stream's memory allows, and past that the stream fails with a
     * {@link ListenEvent.Failed} that says how far behind it fell.
     *
     * <p>Once the stream has failed, audio is ignored, without an exception: a reader thread may feed a frame just as
     * the failure arrives, and the {@link ListenEvent.Failed} says why already.
     *
     * @throws IllegalArgumentException for no samples, or a sample that is NaN or infinite
     * @throws IllegalStateException    after {@link #close()}: the caller's own doing
     */
    void feed(float[] samples);

    /**
     * Settles what has been fed so far: speech not yet settled is written down now, as a {@link ListenEvent.Final}
     * that isn't {@code endOfSpeech}, rather than at the speaker's next pause, and the future completes once the
     * callback has returned from it (or, with nothing to settle, from the events before it). The stream goes on: audio
     * fed afterwards is heard as before, speech still going on at this point as a new piece from it. Each call is a
     * flush of its own, taken in its place among the audio, so calls in a row complete in order; one with nothing new
     * since the last gives no Final. To end a stream, finish it, wait, then {@link #close()} it.
     *
     * <p>The future fails with the stream's failure, as its {@link ListenEvent.Failed} carries it, once the callback
     * has returned from that; and with a {@link java.util.concurrent.CancellationException} if the stream is closed
     * first. Cancelling it changes nothing.
     * It completes on the callback's thread, so the callback itself must not wait for it: that would wait for ever.
     *
     * @throws IllegalStateException after {@link #close()}
     */
    CompletableFuture<Void> finish();

    /**
     * How far behind the audio fed it the stream is: the audio given to {@link #feed} that the model hasn't heard yet,
     * counted in the audio's own time, with a read it is stuck in counted as it goes on. Near zero on a stream that
     * keeps up, through speech, silence and endpointing alike; growing while the model is starved of its GPU or CPU,
     * which otherwise looks like silence. Cheap, and safe to call from any thread at any time; zero once the stream is
     * closed or has failed, as it owes nothing then. {@link ListenOptions#withProgress} tells the same, unasked.
     *
     * @return empty for a stream that can't tell
     */
    default Optional<Duration> backlog() { return Optional.empty(); }

    /**
     * Stops the stream at once: a decode under way is stopped, events not yet given are dropped, and none is given
     * after it returns. It waits for a callback under way to return and for the model's work to stop, then gives back
     * the memory the stream held; called from the callback itself, it returns at once and the stream's own threads
     * finish the rest. Idempotent.
     */
    @Override void close();
}
