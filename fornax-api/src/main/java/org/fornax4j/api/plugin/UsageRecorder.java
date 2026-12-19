package org.fornax4j.api.plugin;

/**
 * Keeps an organisation's own record of what was used ({@link Event}): once per request, refusals included. Supplied by
 * a plugin ({@link ServerPlugin#usageRecorder}) that the server's settings name for it; without one, nothing is
 * recorded.
 *
 * <p>By default the server records off the request's thread, and a record that fails is logged, the request unaffected.
 * With the server set to wait for its records, each request waits for its own, within the server's time limit; a
 * {@link Event.Outcome#STARTED} record is written before each action allowed runs, and the action refused (503) where it
 * can't be; and while records can't be written (the last one threw or took too long) the server refuses requests and
 * plugins' calls on its models (503) until one is written again.
 *
 * <p>Called on many threads, at once: make it safe for that, whatever the server's settings.
 */
@FunctionalInterface
public interface UsageRecorder {

    /** Records {@code event}; throwing says it couldn't be recorded. */
    void record(Event event) throws Exception;
}
