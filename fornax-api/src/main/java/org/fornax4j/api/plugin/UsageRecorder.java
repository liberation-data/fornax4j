package org.fornax4j.api.plugin;

/**
 * Keeps an organisation's own record of what was used ({@link Event}): once per request, refusals included. Supplied by
 * a plugin ({@link ServerPlugin#usageRecorder}) that the server's settings name for it; without one, nothing is
 * recorded.
 *
 * <p>By default the server records off the request's thread, and a record that fails is logged, the request unaffected.
 * With the server set to wait for its records, each request waits for its own, within the server's time limit, and
 * while records can't be written (the last one threw or took too long) the server refuses requests and plugins' calls
 * on its models (503) until one is written again. Called on one thread at a time when not waiting, on many when waiting.
 */
@FunctionalInterface
public interface UsageRecorder {

    /** Records {@code event}; throwing says it couldn't be recorded. */
    void record(Event event) throws Exception;
}
