package org.fornax4j.server;

import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The server's requests of work under way, and a stop asked for (#1449): {@code POST /v1/shutdown} with
 * {@code "when": "idle"} waits for the work to end, taking no more meanwhile, and {@code "when": "now"} stops it at
 * once. Admitting a request and starting to wait are decided under one lock, so no request is admitted once the wait
 * has begun, and none admitted before it is missed: the wait ends only once each has ended ({@link #end}).
 *
 * <p>A request's work is what it starts: a call, a load or pin, a download, an import, a clip. Reads aren't work, nor
 * is what ends work (an unload, a download's cancel, a clip's delete). The engines' work that no request waits on (a
 * plugin's call, a download running on, a load at start) and the clips queued are the server's to add, as
 * {@link #all} times them.
 */
final class Underway {
    /** One piece of work: what {@code waiting_for} calls it, its model's id (null until its request says), begun. */
    record Work(String kind, String model, Instant started) {
        Map<String, Object> json() {
            return Json.obj("kind", kind, "model", model, "started", started == null ? null : started.toString());
        }
    }

    /** A stop asked for: {@code idle} while it waits, {@code now} once it has begun; its deadline, or null for none. */
    record Stopping(String when, Instant deadline) {
        boolean idle() { return when.equals(IDLE); }
    }

    static final String IDLE = "idle", NOW = "now";

    /** What {@link #cancel} did. */
    enum Cancel {
        /** The wait was cancelled: the server takes work again. */
        CANCELLED,
        /** Nothing was waiting. */
        NOTHING,
        /** The stop has begun, and can't be cancelled. */
        TOO_LATE
    }

    private final InstantSource clock;
    /** Each request of work in hand, by its exchange, in the order admitted. */
    private final Map<Object, Work> requests = new LinkedHashMap<>();   // guarded by this
    /** When the engines' work not a request's was first seen while waiting, by kind and model. */
    private final Map<String, Instant> seen = new HashMap<>();   // guarded by this
    private Stopping stopping;   // guarded by this

    Underway(InstantSource clock) { this.clock = clock; }

    /**
     * Takes in a request of work of {@code kind}, for {@code model} (null where its body names it, {@link #model}):
     * false, taking nothing, once a stop is asked for.
     */
    synchronized boolean admit(Object request, String kind, String model) {
        if (stopping != null) return false;
        requests.put(request, new Work(kind, model, clock.instant()));
        return true;
    }

    /** The model the request's work is for, once its body has said it. */
    synchronized void model(Object request, String model) {
        requests.computeIfPresent(request, (k, w) -> new Work(w.kind(), model, w.started()));
    }

    /** The request has been answered: its work has ended. */
    synchronized void end(Object request) {
        if (requests.remove(request) != null) notifyAll();
    }

    /** The requests of work in hand, oldest first. */
    synchronized List<Work> requests() { return List.copyOf(requests.values()); }

    /** The stop asked for, or null for none. */
    synchronized Stopping stopping() { return stopping; }

    /**
     * What {@link #idle} did: the stop asked for now, and whether this began it, none having been asked for, so that
     * its caller starts the one wait. Decided under the lock, so a cancel just before can't leave a wait with no one
     * waiting.
     */
    record Idle(Stopping stopping, boolean began) {}

    /**
     * Begins waiting for idle, until {@code deadline} (null for none), and gives the wait: with a wait already begun,
     * the earlier of the two deadlines, as one caller's wait mustn't lengthen another's; with the stop begun, that.
     */
    synchronized Idle idle(Instant deadline) {
        boolean began = stopping == null;
        if (began) stopping = new Stopping(IDLE, deadline);
        else if (stopping.idle() && deadline != null && (stopping.deadline() == null
                || deadline.isBefore(stopping.deadline())))
            stopping = new Stopping(IDLE, deadline);
        notifyAll();
        return new Idle(stopping, began);
    }

    /**
     * The stop begins now, waiting or not, and gives the stop asked for before: null for none, so that its caller
     * starts the close; a wait for idle, whose own thread closes the server; or one begun.
     */
    synchronized Stopping now() {
        Stopping before = stopping;
        stopping = new Stopping(NOW, stopping == null ? null : stopping.deadline());
        notifyAll();
        return before;
    }

    /**
     * The wait for idle ends in the close: true where it was still waiting, or the close had begun; false where it was
     * cancelled meanwhile, so nothing is closed.
     */
    synchronized boolean begin() {
        if (stopping == null) return false;
        if (stopping.idle()) stopping = new Stopping(NOW, stopping.deadline());
        return true;
    }

    /** Cancels the wait for idle ({@code DELETE /v1/shutdown}), where there is one and the stop hasn't begun. */
    synchronized Cancel cancel() {
        if (stopping == null) return Cancel.NOTHING;
        if (!stopping.idle()) return Cancel.TOO_LATE;
        stopping = null;
        seen.clear();
        notifyAll();
        return Cancel.CANCELLED;
    }

    /**
     * The work under way: {@code requests}, as {@link #requests} gave them before {@code others} (the engines' and the
     * clips') were looked at, then those, each timed from when it was first seen here where it has no start of its own.
     * What is no longer seen is forgotten. The requests aren't looked at again: one that ended since, leaving work of
     * its own running on (a download, a clip queued) that the look at the others came too early to see, would be in
     * neither.
     */
    synchronized List<Work> all(List<Work> requests, List<Work> others) {
        List<Work> out = new ArrayList<>(requests);
        Map<String, Instant> still = new HashMap<>();
        for (Work w : others) {
            Instant started = w.started();
            if (started == null) {
                String key = w.kind() + " " + w.model();
                started = seen.getOrDefault(key, clock.instant());
                still.put(key, started);
            }
            out.add(new Work(w.kind(), w.model(), started));
        }
        seen.keySet().retainAll(still.keySet());
        seen.putAll(still);
        return out;
    }

    /** Waits up to {@code millis}, or until a request ends or the stop asked for changes. */
    synchronized void await(long millis) throws InterruptedException { wait(millis); }
}
