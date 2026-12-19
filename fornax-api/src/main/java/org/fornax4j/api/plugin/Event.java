package org.fornax4j.api.plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * What happened, for an organisation's records ({@link UsageRecorder}): who asked, for what, how it ended and when.
 * Never what was sent or answered: no prompt, text, audio or image is in it. Make one with
 * {@link #of(Caller, List, Outcome, int, Instant, Instant)}: a later version may add components, and keeps this
 * factory as it is. The server fills in {@link #request} on the records it makes; the factory leaves it null.
 *
 * <p>One per request the server's routes take that decided an action on a model or was refused (a request that ran no
 * model, such as {@code /health} or {@code GET /v1/models}, has none); one per call a plugin makes on the server's models
 * ({@code PluginContext.fornax()}) on its own, or per {@link PluginContext#onBehalfOf} it runs its calls in; and one
 * for the server's own work at start, where it decided any.
 *
 * @param caller  who asked; null for a request refused before its caller was known (its Host, its Origin, or an
 *                identifier that knew no caller)
 * @param actions every action decided for it, in the order first decided, each once (a chat and its default model;
 *                an image request's model and its text encoder; each model a plugin's session called): read-only,
 *                empty for a request refused before one was named
 * @param outcome how it ended
 * @param status  the HTTP status it was answered with, 499 for a client that went away; 0 for a call with no HTTP
 *                request (a plugin's, the server's own)
 * @param started when it came in
 * @param ended   when it was answered
 * @param gpuTime the GPU time it took, where the server knows it; null where it doesn't
 * @param request the id the server gave the request or call ({@link Action#request}, which says what one covers): the
 *                same as each of its actions', so a plugin matches the decisions it took with this record; set on a
 *                record with no actions too (a request refused before one was named). Null for a record not made by
 *                the server (the factory's)
 */
public record Event(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started, Instant ended,
                    Duration gpuTime, String request) {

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
        actions = actions == null ? List.of() : List.copyOf(actions);
        if (request != null && (request.isEmpty() || request.chars().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("a request's id is one line and not empty");
    }

    /** A record of a request or call that has ended, of no GPU time known. */
    public static Event of(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started,
                           Instant ended) {
        return new Event(caller, actions, outcome, status, started, ended, null, null);
    }

    /** The first of {@link #actions}, or null for none. */
    public Action action() { return actions.isEmpty() ? null : actions.getFirst(); }
}
