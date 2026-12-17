package org.fornax4j.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Where a call's time went: waiting its turn for the model, loading it, waiting for the GPU, and the rest, the model's
 * own. A slow call's
 * figure alone can't tell a busy model's queue from a slow one; these parts can. In-process only: a call to a
 * Fornax4j Server has none ({@code timing()} is null), as the server doesn't report it yet.
 *
 * @param waited  queued for the model: its slots in use by other calls, or another call loading it; and the room made
 *                for this call's own load (idle models unloaded), which comes before it
 * @param loaded  this call's own load of the model; zero when it was loaded already (or another call loaded it, which
 *                is in {@code waited})
 * @param elapsed the whole call, from asking for the model to the answer: a download of the model first isn't in it
 * @param gpuWaited waiting for the GPU once the model was leased: a batch call (an image, a clip, a song) waiting for the
 *                  device's batch turn, and parked between its steps while live or interactive work ran; zero for
 *                  other calls, which never wait for it
 */
public record CallTiming(Duration waited, Duration loaded, Duration elapsed, Duration gpuWaited) {

    /** @throws IllegalArgumentException for a negative part, or parts that add up to more than the whole */
    public CallTiming {
        Objects.requireNonNull(waited, "waited");
        Objects.requireNonNull(loaded, "loaded");
        Objects.requireNonNull(elapsed, "elapsed");
        Objects.requireNonNull(gpuWaited, "gpuWaited");
        if (waited.isNegative() || loaded.isNegative() || gpuWaited.isNegative()
                || waited.plus(loaded).plus(gpuWaited).compareTo(elapsed) > 0)
            throw new IllegalArgumentException("waited " + waited + ", loaded " + loaded + " and gpuWaited " + gpuWaited
                    + " can't exceed elapsed " + elapsed + ", nor be negative");
    }

    /** A call that didn't wait for the GPU. */
    public CallTiming(Duration waited, Duration loaded, Duration elapsed) { this(waited, loaded, elapsed, Duration.ZERO); }

    /** The model's own time: the whole call, less its wait, its load and its wait for the GPU. */
    public Duration ran() { return elapsed.minus(waited).minus(loaded).minus(gpuWaited); }
}
