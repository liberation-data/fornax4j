package org.fornax4j.api;

import java.util.Objects;

/**
 * How far a call has got, in MCP's shape for a progress notification: how much is done, of how much in all, and a
 * line to show a person. {@link ImageMaker#generateAsync(ImageRequest, java.util.function.Consumer)} counts sampling
 * steps across every image asked for. A caller can draw a bar from {@link #fraction} and show the message beside it.
 *
 * @param progress how much is done, in the units of {@code total}: 0 or more, and never less than the call's progress
 *                 before it
 * @param total    how much there is in all, or 0 where that isn't known
 * @param message  what the call is doing, for a person to read, such as "Image 2 of 4, step 13 of 20"
 */
public record Progress(double progress, double total, String message) {

    public Progress {
        Objects.requireNonNull(message, "message");
        if (!(progress >= 0) || Double.isInfinite(progress))
            throw new IllegalArgumentException("progress must be 0 or more, not " + progress);
        if (!(total >= 0) || Double.isInfinite(total))
            throw new IllegalArgumentException("total must be 0 or more, not " + total);
    }

    /** How far it has got, from 0 to 1, or NaN where the total isn't known. */
    public double fraction() { return total == 0 ? Double.NaN : Math.clamp(progress / total, 0.0, 1.0); }
}
