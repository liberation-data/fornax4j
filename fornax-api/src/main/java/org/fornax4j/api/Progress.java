package org.fornax4j.api;

import java.time.Duration;
import java.util.Objects;

/**
 * How far a call has got, in MCP's shape for a progress notification: how much is done, of how much in all, and a
 * line to show a person, with an estimate of the time left. {@link ImageMaker#generateAsync(ImageRequest,
 * java.util.function.Consumer)} counts sampling steps across every image asked for, and tells the total from the first
 * progress on, while the call still waits for its model or loads it. Streamed speech counts the pieces of its text, on
 * each chunk ({@link SpeechChunk#progress()}). A caller can draw a bar from {@link #fraction}
 * and show the message, and the time left, beside it.
 *
 * @param progress  how much is done, in the units of {@code total}: 0 or more, and never less than the call's progress
 *                  before it
 * @param total     how much there is in all, or 0 where that isn't known
 * @param message   what the call is doing, for a person to read, such as "Image 2 of 4, step 13 of 20"
 * @param remaining about how long the work left will take, or null where there is nothing to go by: from the call's
 *                  own pace once it has done some, and before that from the pace this model kept in its earlier calls
 *                  that told progress in this process. The time to wait for the model or load it isn't counted. An
 *                  estimate, not a promise: it can go up as well as down
 */
public record Progress(double progress, double total, String message, Duration remaining) {

    public Progress {
        Objects.requireNonNull(message, "message");
        if (!(progress >= 0) || Double.isInfinite(progress))
            throw new IllegalArgumentException("progress must be 0 or more, not " + progress);
        if (!(total >= 0) || Double.isInfinite(total))
            throw new IllegalArgumentException("total must be 0 or more, not " + total);
        if (remaining != null && remaining.isNegative())
            throw new IllegalArgumentException("remaining must be 0 or more, not " + remaining);
    }

    /** With no estimate of the time left. */
    public Progress(double progress, double total, String message) { this(progress, total, message, null); }

    /** How far it has got, from 0 to 1, or NaN where the total isn't known. */
    public double fraction() { return total == 0 ? Double.NaN : Math.clamp(progress / total, 0.0, 1.0); }
}
