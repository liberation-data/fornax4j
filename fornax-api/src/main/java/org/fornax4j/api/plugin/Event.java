package org.fornax4j.api.plugin;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A record of one request to the server, or of the server's own work, given to a {@link UsageRecorder} once it ends:
 * only one that decided on a model, or was refused.
 *
 * @param caller  who it was for; null for a request refused before it was known
 * @param actions what it asked of models, each as decided, in order
 * @param outcome how it ended
 * @param status  its HTTP status; 0 for the server's own work
 * @param request its id: one per request, unique for the server's life
 */
public record Event(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started, Instant ended,
                    String request) {

    public enum Outcome { COMPLETED, REFUSED, FAILED, CANCELLED }

    public Event {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(started, "started");
        Objects.requireNonNull(ended, "ended");
        actions = actions == null ? List.of() : List.copyOf(actions);
    }
}
