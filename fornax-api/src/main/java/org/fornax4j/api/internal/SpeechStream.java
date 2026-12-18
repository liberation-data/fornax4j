package org.fornax4j.api.internal;

import org.fornax4j.api.Priority;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Speech;
import org.fornax4j.api.SpeechChunk;
import org.fornax4j.api.UsageMeter;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * The future of streamed speech ({@link Speaker#speakAsync}), in-process and from a Fornax4j Server's client alike: it
 * gives each chunk to the caller's callback, and completes after the last.
 *
 * <p>A chunk is given under the lock that {@link #cancel} takes, so that once {@code cancel} has returned no chunk
 * comes: a voice agent that stops speaking when its user talks over it (barge-in) must not then play a sentence more.
 * (Chat's pieces don't promise that, as a stray piece of text costs nothing.) The price is that a cancel from another
 * thread waits for a chunk being given to be taken; a callback should hand it on (to a player's queue) and return. The
 * lock is fair, so that a waiting cancel comes before the next chunk rather than after the rest of a stream whose chunks
 * are ready at once (buffered events, a fast model). A callback may cancel from inside itself, as the lock is its own
 * thread's already.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class SpeechStream extends CompletableFuture<Void> {
    /**
     * The response header a Fornax4j Server's streamed speech says its rate in ({@code stream_format}): neither raw PCM
     * nor an event of it has a header of its own to say it, and it is known before the first chunk goes out.
     */
    public static final String SAMPLE_RATE_HEADER = "X-Sample-Rate";

    private final Consumer<SpeechChunk> onChunk;
    private final ReentrantLock lock = new ReentrantLock(true);

    public SpeechStream(Consumer<SpeechChunk> onChunk) { this.onChunk = Objects.requireNonNull(onChunk, "onChunk"); }

    /**
     * {@code speaker}'s default {@link Speaker#speakAsync}: checked here as {@link Speaker#speak(String, String, float,
     * int)} checks a call, then cut into pieces ({@link SpeechPieces}) and spoken one after another, each by that
     * method, on a virtual thread of its own, at the class asked for as it is called ({@link Priority#where}) and
     * counted by the meter set then ({@link UsageMeter#where}), as a {@link Speaker} that has nothing to stop part-way (a
     * model speaks a piece in one go) runs one. Each chunk says its piece's number, and how many there are, as the
     * pieces are all known before the first is spoken.
     *
     * @throws IllegalArgumentException as {@link Speaker#speak(String, String, float, int)} throws it for the call, here
     *         and not from the future
     */
    public static SpeechStream speak(Speaker speaker, String text, String voice, float speed, int sampleRate,
            Consumer<SpeechChunk> onChunk) {
        List<String> pieces = check(text, voice, speed, sampleRate);
        var out = new SpeechStream(onChunk);
        Priority asked = Priority.requested().orElse(null);   // as it is made: the thread below has none (Priority#where)
        UsageMeter meter = UsageMeter.current().orElse(null);   // and its meter, the same way
        Thread.ofVirtual().name("fornax-speech-stream").start(() -> UsageMeter.where(meter, () -> {
            try {
                for (int i = 0; i < pieces.size(); i++) {
                    if (out.isDone()) return;   // cancelled: the next piece isn't started
                    String piece = pieces.get(i);
                    Speech s = asked == null ? speaker.speak(piece, voice, speed, sampleRate)
                            : Priority.where(asked, () -> speaker.speak(piece, voice, speed, sampleRate));
                    if (!out.give(new SpeechChunk(s.samples(), s.sampleRate(), piece, i + 1, pieces.size(), s.speedMethod()))) return;
                }
                out.complete(null);
            } catch (Throwable t) { out.completeExceptionally(t); }
        }));
        return out;
    }

    /**
     * The checks {@link Speaker#speak(String, String, float, int)} makes before anything is sent or loaded, in its
     * order (the rate, then the text, voice and speed), and the text's pieces.
     *
     * @throws IllegalArgumentException as that method does
     */
    public static List<String> check(String text, String voice, float speed, int sampleRate) {
        Requests.speechRate(sampleRate);
        Requests.speechText(text, "text");
        Requests.voice(voice);
        Requests.speed(speed);
        return SpeechPieces.of(text);
    }

    /**
     * Gives {@code chunk} to the callback, unless this is done (cancelled, or failed); an exception the callback throws
     * fails this with it.
     *
     * @return whether the work goes on: false once this is done, so that it stops
     */
    public boolean give(SpeechChunk chunk) {
        lock.lock();
        try {
            if (isDone()) return false;
            try { onChunk.accept(chunk); }
            catch (RuntimeException | Error e) {
                completeExceptionally(e);
                return false;
            }
            return !isDone();
        } finally { lock.unlock(); }
    }

    /** Cancels it under the lock a chunk is given under: once this returns, no chunk comes. */
    @Override public boolean cancel(boolean mayInterruptIfRunning) {
        lock.lock();
        try { return super.cancel(mayInterruptIfRunning); }
        finally { lock.unlock(); }
    }
}
