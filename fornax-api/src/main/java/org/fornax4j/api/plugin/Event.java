package org.fornax4j.api.plugin;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A record of one request to the server, or of the server's own work, given to a {@link UsageRecorder} once it ends:
 * only one that decided on a model, or that was refused or failed before its caller was known.
 *
 * @param caller  who it was for; null for a request refused before it was known
 * @param actions what it asked of models, each as decided, in order
 * @param outcome how it ended
 * @param status  its HTTP status; 0 for the server's own work
 * @param started when it began
 * @param ended   when it ended
 * @param request its id: one per request, unique for the server's life; a video's clip, made after its request ended
 *                and recorded on its own, has its request's
 */
public record Event(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started, Instant ended,
                    String request) {

    /** How a request ended. */
    public enum Outcome {
        /** It was answered in full (a 1xx to 3xx), even if a listing in it left out a model refused. */
        COMPLETED,
        /** A model it asked for, or the request itself, was refused (a 401, a 403, or a 404 for a model it may not know of). */
        REFUSED,
        /**
         * It failed: an error, a supplier that failed or was late (a 503), or a stream that ended in an error event once
         * its status (a 200) had gone out.
         */
        FAILED,
        /** Its client went before it was answered. */
        CANCELLED
    }

    public Event {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(started, "started");
        Objects.requireNonNull(ended, "ended");
        actions = actions == null ? List.of() : List.copyOf(actions);
    }
}
