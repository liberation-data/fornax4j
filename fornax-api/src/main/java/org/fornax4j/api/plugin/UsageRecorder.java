package org.fornax4j.api.plugin;

/**
 * Keeps an organisation's own record of what was used ({@link Event}): once per request, refusals included. Supplied by
 * a plugin ({@link ServerPlugin#usageRecorder}) that the server's settings name for it; without one, nothing is
 * recorded.
 *
 * <p>The server records off the request's thread, one record at a time on a thread of its own, each within the
 * server's time limit: a request never waits for its record, and a record that throws or takes too long is logged, the
 * request unaffected.
 *
 * <p>Records wait for that thread in a bounded queue. When records come faster than they are written and the queue is
 * full, a record is dropped: losing single records is accepted, so that a slow recorder never holds up requests. The
 * server counts what it drops, and tells the recorder through {@link #dropped}, so the trail says how big its gap is.
 */
@FunctionalInterface
public interface UsageRecorder {

    /** Records {@code event}; throwing says it couldn't be recorded. */
    void record(Event event) throws Exception;

    /**
     * Says that {@code count} records were dropped (above 0) since the last call, for a queue that was full. Called on
     * the records' thread before the next record is written, never on a request's, within the server's time limit; one
     * that throws or takes too long is logged with the count, as a record that fails is; so is a count the server
     * stops before giving. Does nothing by default.
     */
    default void dropped(long count) throws Exception {}
}
