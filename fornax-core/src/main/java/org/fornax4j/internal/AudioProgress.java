package org.fornax4j.internal;

import org.fornax4j.api.Progress;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A transcription's {@link Progress}, in its natural unit: seconds of the audio heard, of the audio's whole length,
 * from what share of it the engine says it has heard (whisper's percent, Qwen3-ASR's pieces). Before the engine says
 * anything it is told what the call waits on, at 0 of the total. The time left is the call's own pace: the time since
 * the engine began, over the share heard, for the share left; none before it has heard any. Progress only rises: a
 * share told below one told already goes untold, as does the same one again (whisper's 100 % and the whole told once
 * it is done).
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class AudioProgress implements LoadListener {
    private final Consumer<Progress> to;
    private final double seconds;
    private final LongSupplier clock;
    private double told = -1;
    private String toldMessage;
    /** When the engine began, in the clock's nanoseconds (any value, 0 too), valid once {@link #begun}. */
    private long began;
    private boolean begun;

    /** For audio {@code seconds} long, telling {@code to}, timed by the system's clock. */
    public AudioProgress(double seconds, Consumer<Progress> to) { this(seconds, to, System::nanoTime); }

    /** For audio {@code seconds} long, telling {@code to}, timed by {@code clock} (nanoseconds). */
    public AudioProgress(double seconds, Consumer<Progress> to, LongSupplier clock) {
        if (!(seconds >= 0) || Double.isInfinite(seconds))
            throw new IllegalArgumentException("seconds must be 0 or more, not " + seconds);
        this.seconds = seconds;
        this.to = Objects.requireNonNull(to, "to");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override public void waiting() { tell(0, "Waiting for the model", null); }

    @Override public void loading() { tell(0, "Loading the model", null); }

    @Override public void loaded(Duration took) {}

    /** The engine begins on the audio: its pace is timed from now. */
    public synchronized void began() {
        begin();
    }

    private void begin() {
        if (!begun) { begun = true; began = clock.getAsLong(); }
    }

    /** The engine has heard {@code share} of the audio, from 0 to 1 (clamped). */
    public synchronized void heard(double share) {
        if (Double.isNaN(share)) return;
        begin();
        double s = Math.clamp(share, 0, 1);
        Duration left = null;
        if (s > 0) {
            double elapsed = (clock.getAsLong() - began) / 1e9;
            left = Duration.ofMillis(Math.round(elapsed * (1 - s) / s * 1000));
        }
        long done = Math.round(seconds * s), all = Math.round(seconds);
        tell(seconds * s, String.format(Locale.ROOT, "%d s of %d s", done, all), left);
    }

    /**
     * The engine has heard all the audio, for the call's future {@code call}: told as the whole, as the engine may not
     * have told it (whisper's percent in steps, the last perhaps short of 100; Qwen3-ASR's audio too short to hear,
     * no pieces). A call done meanwhile was cancelled as the engine ended: nothing is told after its future is done.
     *
     * @throws CancellationException if {@code call} is done
     */
    public void heardAll(Future<?> call) {
        if (call.isDone()) throw new CancellationException("cancelled");
        heard(1);
    }

    private synchronized void tell(double progress, String message, Duration remaining) {
        if (progress < told || progress == told && message.equals(toldMessage)) return;
        told = progress;
        toldMessage = message;
        to.accept(new Progress(progress, seconds, message, remaining));
    }
}
