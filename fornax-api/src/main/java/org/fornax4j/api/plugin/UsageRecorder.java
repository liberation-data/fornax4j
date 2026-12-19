package org.fornax4j.api.plugin;

/**
 * Keeps an organisation's own record of what was used ({@link Event}): once per request, refusals included. Supplied by
 * a plugin ({@link ServerPlugin#usageRecorder}) that the server's settings name for it; without one, nothing is
 * recorded.
 *
 * <p>The server records off the request's thread, one record at a time on a thread of its own, each within the
 * server's time limit: a request never waits for its record, and a record that throws or takes too long is logged, the
 * request unaffected.
 */
@FunctionalInterface
public interface UsageRecorder {

    /** Records {@code event}; throwing says it couldn't be recorded. */
    void record(Event event) throws Exception;
}
