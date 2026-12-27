package org.fornax4j.api.plugin;

/**
 * Where the server's records go ({@link Event}), supplied by a plugin ({@link ServerPlugin#usageRecorder}) that the
 * server's settings name for it. Called on a thread of the server's own, one record at a time in the order they end
 * (one whose engine work its client left, once that work ends or the wait for it runs out:
 * {@link Event#gpuTimeComplete}), never on a request's: a record that throws or takes longer than the server's time limit is logged, and the request
 * it is of is answered all the same. Records come in faster than it takes them are dropped past a queue of 10,000, and
 * counted ({@link #dropped}).
 *
 * <p>Past the server's time limit ({@link AccessPolicy#TIME_LIMIT}), the call's thread is interrupted, whatever it does
 * after that is ignored, and the record isn't given again: the next one is. A late record changes nothing for its
 * request, which has been answered already. A recorder should respond to the interrupt, as blocking calls that throw
 * {@link InterruptedException} do, or by checking {@link Thread#interrupted()}: while 64 calls to it are still
 * running, those past their time limit included, the next record is logged and not given. A recorder that waits on
 * something of its own (a store it writes to, a lock) should bound that wait below the limit, or hand the record to a
 * thread of its own, so that it takes each record in time.
 */
@FunctionalInterface
public interface UsageRecorder {

    /** Takes {@code event}, the record of one call ({@link Event}; one request can have several), once it has ended. */
    void record(Event event) throws Exception;

    /**
     * That {@code count} records were dropped since the last told, before the next record is given: calls whose
     * outcomes this recorder never sees, so one that relies on each call's outcome (a count of what was allowed, a
     * total per caller) can note the gap. Not told of a record whose {@link #record} threw or was late, which it was
     * given, nor of those still waiting as the server stops, which its log counts.
     */
    default void dropped(long count) throws Exception {}
}
