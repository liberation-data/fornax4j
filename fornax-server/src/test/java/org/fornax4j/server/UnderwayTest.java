package org.fornax4j.server;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.InstantSource;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Underway} (#1449): admitting work and asking for a stop decided under one lock, and which request for a stop
 * starts the one wait for idle.
 */
class UnderwayTest {
    final Instant t0 = Instant.parse("2027-01-01T00:00:00Z");
    final Underway u = new Underway(InstantSource.fixed(t0));

    @Test void workIsAdmittedUntilAStopIsAskedForAndEndsOnce() {
        Object a = new Object(), b = new Object();
        assertTrue(u.admit(a, "chat", null));
        u.model(a, "qwen3-4b");
        assertEquals(List.of(new Underway.Work("chat", "qwen3-4b", t0)), u.requests());
        u.idle(null);
        assertFalse(u.admit(b, "embed", null), "nothing admitted once a stop is asked for");
        assertEquals(1, u.requests().size(), "and nothing of it kept");
        u.end(a);
        u.end(a);
        assertEquals(List.of(), u.requests());
    }

    /**
     * The first ask begins the wait, and only it; once a cancel has ended that wait, the next ask begins one again, as
     * the cancelled wait's thread has gone: decided in the ask itself, not from a look at the stop before it, which a
     * cancel between the two would leave with no thread waiting, and the server taking no work for ever.
     */
    @Test void anAskBeginsTheWaitOnlyWhereNoneIsAskedFor() {
        var first = u.idle(null);
        assertTrue(first.began());
        assertEquals(new Underway.Stopping(Underway.IDLE, null), first.stopping());
        assertFalse(u.idle(t0.plusSeconds(60)).began(), "a second ask only sets its deadline");
        assertEquals(Underway.Cancel.CANCELLED, u.cancel());
        assertNull(u.stopping());
        assertTrue(u.idle(null).began(), "asked again after the cancel: a new wait");
    }

    @Test void theEarlierDeadlineIsKept() {
        Instant later = t0.plusSeconds(600), sooner = t0.plusSeconds(60);
        assertEquals(later, u.idle(later).stopping().deadline());
        assertEquals(sooner, u.idle(sooner).stopping().deadline());
        assertEquals(sooner, u.idle(later).stopping().deadline(), "a later one doesn't lengthen it");
        assertEquals(sooner, u.idle(null).stopping().deadline(), "nor does none");
    }

    @Test void nowGivesWhatWasAskedBeforeAndCantBeCancelled() {
        assertNull(u.now(), "none before: its caller starts the close");
        assertEquals(Underway.NOW, u.now().when(), "begun already");
        assertEquals(Underway.Cancel.TOO_LATE, u.cancel());
        assertFalse(u.idle(null).began(), "an ask for idle once the close has begun begins no wait");
        assertEquals(Underway.NOW, u.stopping().when());
    }

    @Test void aWaitHurriedGivesTheWaitBefore() {
        u.idle(t0.plusSeconds(60));
        var before = u.now();
        assertTrue(before.idle(), "its own thread closes the server");
        assertEquals(t0.plusSeconds(60), u.stopping().deadline());
    }

    /** The wait's thread closes the server only where the wait is still asked for: not once it was cancelled. */
    @Test void beginIsFalseOnceCancelled() {
        assertFalse(u.begin(), "nothing asked");
        u.idle(null);
        assertEquals(Underway.Cancel.CANCELLED, u.cancel());
        assertFalse(u.begin());
        u.idle(null);
        assertTrue(u.begin());
        assertEquals(Underway.Cancel.TOO_LATE, u.cancel(), "once begun");
    }
}
