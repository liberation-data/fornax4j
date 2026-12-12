package org.fornax4j.internal;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** A request's stop: before, during and after the model it stops is attached. */
class StopperTest {

    @Test void aStopWhileAttachedCancelsAndIsRemembered() {
        var stop = new Stopper();
        var cancels = new AtomicInteger();
        stop.attach(cancels::incrementAndGet);
        assertFalse(stop.requested());
        stop.stop();
        assertEquals(1, cancels.get());
        assertTrue(stop.requested());
    }

    /** The client went before the model was attached: it is stopped as soon as it is. */
    @Test void aStopBeforeAttachingCancelsOnAttach() {
        var stop = new Stopper();
        stop.stop();
        var cancels = new AtomicInteger();
        stop.attach(cancels::incrementAndGet);
        assertEquals(1, cancels.get());
    }

    @Test void aStopAfterDetachingCancelsNothing() {
        var stop = new Stopper();
        var cancels = new AtomicInteger();
        stop.attach(cancels::incrementAndGet);
        stop.detach();
        stop.stop();
        assertEquals(0, cancels.get());
        assertTrue(stop.requested());
    }

    /** during: attached while the work runs (a stop from inside it cancels), detached after it, even when it throws. */
    @Test void duringAttachesForTheWorkOnly() {
        var stop = new Stopper();
        var cancels = new AtomicInteger();
        assertEquals("ok", stop.during(cancels::incrementAndGet, () -> { stop.stop(); return "ok"; }));
        assertEquals(1, cancels.get());
        stop.stop();
        assertEquals(1, cancels.get(), "detached once it returned");

        var failing = new Stopper();
        var failed = new IllegalStateException("llama chat failed (rc=1)");
        assertSame(failed, assertThrows(IllegalStateException.class,
                () -> failing.during(cancels::incrementAndGet, () -> { throw failed; })));
        failing.stop();
        assertEquals(1, cancels.get(), "detached once it threw");
    }
}
