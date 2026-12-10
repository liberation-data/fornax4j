package org.liberationdata.fornax.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Where a call's time went: waiting its turn for the model, loading it, and the rest, the model's own. A slow call's
 * figure alone can't tell a busy model's queue from a slow one; these parts can. In-process only: a call to a
 * Fornax4j Server has none ({@code timing()} is null), as the server doesn't report it yet.
 *
 * @param waited  queued for the model: its slots in use by other calls, or another call loading it; and the room made
 *                for this call's own load (idle models unloaded), which comes before it
 * @param loaded  this call's own load of the model; zero when it was loaded already (or another call loaded it, which
 *                is in {@code waited})
 * @param elapsed the whole call, from asking for the model to the answer: a download of the model first isn't in it
 */
public record CallTiming(Duration waited, Duration loaded, Duration elapsed) {

    /** @throws IllegalArgumentException for a negative part, or parts that add up to more than the whole */
    public CallTiming {
        Objects.requireNonNull(waited, "waited");
        Objects.requireNonNull(loaded, "loaded");
        Objects.requireNonNull(elapsed, "elapsed");
        if (waited.isNegative() || loaded.isNegative() || waited.plus(loaded).compareTo(elapsed) > 0)
            throw new IllegalArgumentException("waited " + waited + " and loaded " + loaded + " can't exceed elapsed "
                    + elapsed + ", nor be negative");
    }

    /** The model's own time: the whole call, less its wait and its load. */
    public Duration ran() { return elapsed.minus(waited).minus(loaded); }
}
