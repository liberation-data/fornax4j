package org.fornax4j.api.plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * What happened, for an organisation's records ({@link UsageRecorder}): who asked, for what, how it ended and when.
 * Never what was sent or answered: no prompt, text, audio or image is in it. Make one with
 * {@link #of(Caller, List, Outcome, int, Instant, Instant)} or {@link #started(Caller, Action, Instant)}: a later
 * version may add components, and keeps these factories as they are.
 *
 * <p>One per request the server's routes take that decided an action on a model or was refused (a request that ran no
 * model, such as {@code /health} or {@code GET /v1/models}, has none); one per call a plugin makes on the server's models
 * ({@code PluginContext.fornax()}) on its own, or per {@link PluginContext#onBehalfOf} it runs its calls in; and one
 * for the server's own work at start, where it decided any. With the server set to wait for its records, also one
 * {@link Outcome#STARTED} before each action allowed runs.
 *
 * @param caller  who asked; null for a request refused before its caller was known (its Host, its Origin, or an
 *                identifier that knew no caller)
 * @param actions every action decided for it, in the order first decided, each once (a chat and its default model;
 *                an image request's model and its text encoder; each model a plugin's session called): read-only,
 *                empty for a request refused before one was named. A {@link Outcome#STARTED} record has the one action about to run
 * @param outcome how it ended, or {@link Outcome#STARTED}
 * @param status  the HTTP status it was answered with, 499 for a client that went away; 0 for a call with no HTTP
 *                request (a plugin's, the server's own) and for a {@link Outcome#STARTED} record
 * @param started when it came in
 * @param ended   when it was answered; null for a {@link Outcome#STARTED} record, which comes before
 * @param gpuTime the GPU time it took, where the server knows it; null where it doesn't
 */
public record Event(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started, Instant ended,
                    Duration gpuTime) {

    /** How a request or call ended, or that an action of it is about to run. */
    public enum Outcome {
        /**
         * An action allowed is about to run: written, with the server set to wait for its records, before the model
         * runs, and the action refused (503) where it can't be. The request's own record follows as it ends.
         */
        STARTED,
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
        actions = actions == null ? List.of() : List.copyOf(actions);
        if (outcome == Outcome.STARTED) {
            if (ended != null) throw new IllegalArgumentException("a STARTED record hasn't ended");
        } else Objects.requireNonNull(ended, "ended");
    }

    /** A record of a request or call that has ended, of no GPU time known. */
    public static Event of(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started,
                           Instant ended) {
        return new Event(caller, actions, outcome, status, started, ended, null);
    }

    /** The record that {@code action}, allowed for {@code caller} in a request or call that came in at {@code started}, runs now. */
    public static Event started(Caller caller, Action action, Instant started) {
        return new Event(caller, List.of(Objects.requireNonNull(action, "action")), Outcome.STARTED, 0, started, null,
                null);
    }

    /** The first of {@link #actions}, or null for none. */
    public Action action() { return actions.isEmpty() ? null : actions.getFirst(); }
}
