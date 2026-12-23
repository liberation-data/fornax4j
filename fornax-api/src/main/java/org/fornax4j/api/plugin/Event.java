package org.fornax4j.api.plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * A record of one call to the server, given to a {@link UsageRecorder} once it ends: a request's own call, the server's
 * own work, or a call run later or beside a request under it (a video's clip, a saved pin); only one that decided on a
 * model, or that was refused or failed before its caller was known.
 *
 * <p>A later release may add components at the end. Read it by its accessors, and build one (in a plugin's tests) with
 * a constructor kept for older code; deconstructing it with a record pattern, or calling its canonical constructor,
 * may need changing when one is added.
 *
 * @param caller  who it was for; null for a request refused before it was known
 * @param actions what it asked of models, each as decided, in order: those the policy wasn't asked about too
 * @param outcome how it ended
 * @param status  its HTTP status; 0 for the server's own work
 * @param started when it began
 * @param ended   when it ended
 * @param request its request's id: a random UUID, one per request; a call recorded on its own under a request (a
 *                video's clip, made after its request ended; a saved pin) has its request's
 * @param asked   for each of {@code actions}, in the same order, whether it was handed to the server's access policy
 *                ({@link #asked(int)}); as long as {@code actions}
 * @param call    the id of the call it records: as the server gives it, every one of {@code actions} carries it
 *                ({@link Action#call}), so each
 *                record matches only the decisions made for it. A random UUID, as request ids are, never a counter, so
 *                ids kept across a restart don't repeat. For a request's own call it is {@code request}; a call recorded
 *                on its own under a request (a video's clip, a saved pin decided as {@code (server)}) has an id of its
 *                own, and its request's as {@code request}
 * @param gpuTime    how long its engine calls held the GPU: each call's work, once its turn of the GPU was given,
 *                   less the time it was parked for other work, added up; work its calls ran inside another call's
 *                   counts once. Zero for a call that ran none on the GPU (one refused before it ran, a listing, a
 *                   model on the CPU). A call recorded on its own under a request (a video's clip, a saved pin) counts
 *                   its own, which its request's doesn't. A drawing, clip or transcription cancelled (its client gone,
 *                   its job deleted) may still be stopping when the record is made: its time is then not in it.
 *                   Never null as the server gives it; null in an event built without it
 * @param bodySha256 the SHA-256 of its request's body, 64 lower-case hex digits, worked out as the server read it, so
 *                   a record can be tied to exactly the request it came from: never buffered, and never a part. Null
 *                   for a call with no body of its own (the server's own work, a video's clip, a saved pin), and for
 *                   a request whose body wasn't read to its end: one refused or failed before it was, or a route that
 *                   reads none (a {@code GET})
 */
public record Event(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started, Instant ended,
                    String request, List<Boolean> asked, String call, Duration gpuTime, String bodySha256) {

    /** How its call ended. */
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
        if (asked == null) asked = Collections.nCopies(actions.size(), false);
        else {
            asked = List.copyOf(asked);   // no nulls
            if (asked.size() != actions.size())
                throw new IllegalArgumentException(asked.size() + " asked for " + actions.size() + " actions");
        }
    }

    /** An event without {@code gpuTime} and {@code bodySha256}: both null. */
    public Event(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started, Instant ended,
                 String request, List<Boolean> asked, String call) {
        this(caller, actions, outcome, status, started, ended, request, asked, call, null, null);
    }

    /** An event of its request's own call ({@code call} is {@code request}). */
    public Event(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started, Instant ended,
                 String request, List<Boolean> asked) {
        this(caller, actions, outcome, status, started, ended, request, asked, request);
    }

    /** An event of its request's own call, none of whose actions was asked of the policy. */
    public Event(Caller caller, List<Action> actions, Outcome outcome, int status, Instant started, Instant ended,
                 String request) {
        this(caller, actions, outcome, status, started, ended, request, null, request);
    }

    /**
     * Whether the {@code i}th of {@link #actions} was handed to the server's access policy to decide: true for one it
     * allowed or refused, and for one whose call to it threw, returned null or ran past its time limit (the policy
     * may have kept its decision on it, so its outcome is this event's); false for one the allowed-models file
     * refused, one the policy wasn't called for because 64 calls to it were still
     * running, its call timed out before it began or the server was closing, and every action where the server has no
     * policy. Its event holds every action its call will ever decide on: an action still being handed to the policy
     * as the call ends is waited for, and is marked as it then was; and once the event is made, the call's
     * later decisions (work still running for a client that went) are refused with a 503, and the policy isn't asked.
     *
     * @throws IndexOutOfBoundsException for an {@code i} not in {@link #actions}
     */
    public boolean asked(int i) { return asked.get(i); }
}
