package org.fornax4j.api.plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * What happened, for an organisation's records ({@link UsageRecorder}): who asked, for what, how it ended and when.
 * Never what was sent or answered: no prompt, text, audio or image is in it.
 *
 * <p>One per request the server's routes take, refusals included; and one per call a plugin makes on the server's
 * models ({@code PluginContext.fornax()}), or per {@link PluginContext#onBehalfOf} it runs its calls in.
 *
 * @param caller  who asked; null for a request refused before its caller was known (its Host, its Origin, or an
 *                identifier that knew no caller)
 * @param action  what it asked of a model, the first if it asked of several; null for a request that touched no model
 *                ({@code GET /v1/models}, {@code /health}) or was refused before one was named
 * @param outcome how it ended
 * @param status  the HTTP status it was answered with, 499 for a client that went away; 0 for a call with no HTTP
 *                request (a plugin's)
 * @param started when it came in
 * @param ended   when it was answered
 * @param gpuTime the GPU time it took, where the server knows it; null where it doesn't
 */
public record Event(Caller caller, Action action, Outcome outcome, int status, Instant started, Instant ended,
                    Duration gpuTime) {

    /** How a request or call ended. */
    public enum Outcome {
        /** It was answered as asked. */
        COMPLETED,
        /** Its caller wasn't identified, or its access rules refused it. */
        REFUSED,
        /** It failed: refused for what it held, or as the model or the server failed. */
        FAILED,
        /** Its client went away before it was answered. */
        CANCELLED
    }

    public Event {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(started, "started");
        Objects.requireNonNull(ended, "ended");
    }
}
