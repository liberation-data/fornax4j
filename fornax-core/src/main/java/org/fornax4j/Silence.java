package org.fornax4j;

import java.util.function.LongSupplier;

/**
 * How long a worker has been silent: since it last said anything. Copies on this side don't hold up the pings (each
 * sender copies its own call before it is queued), so all of the time counts, and a worker that has stopped is found
 * however long a caller's copy takes.
 */
final class Silence {
    private final LongSupplier clock;
    private volatile long heard;

    Silence(LongSupplier clock) {
        this.clock = clock;
        heard = clock.getAsLong();
    }

    /** The worker said something. */
    void heard() { heard = clock.getAsLong(); }

    long nanos() { return clock.getAsLong() - heard; }
}
