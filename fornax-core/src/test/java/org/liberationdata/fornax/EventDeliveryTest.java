package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.ListenEvent;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** The thread that gives a live transcription's events to its callback. */
class EventDeliveryTest {

    /**
     * A callback stuck while more events wait than it keeps: the one past the cap isn't queued, the failure is reported
     * as the listener falling behind, and the Failed that follows is still given, last, once the callback returns.
     */
    @Test
    void aStuckCallbackFailsTheStreamPastTheCap() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        List<ListenEvent> given = new CopyOnWriteArrayList<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        EventDelivery[] d = new EventDelivery[1];
        d[0] = new EventDelivery("fornax-events-test", e -> {
            given.add(e);
            entered.countDown();
            try { assertTrue(release.await(20, TimeUnit.SECONDS)); } catch (InterruptedException x) { throw new IllegalStateException(x); }
        }, t -> {
            failures.add(t);
            d[0].event(new ListenEvent.Failed(t));
            d[0].end();
        });
        d[0].start();
        d[0].event(new ListenEvent.SpeechStarted(0));
        assertTrue(entered.await(20, TimeUnit.SECONDS));
        for (int i = 0; i < EventDelivery.MOST_WAITING - 1; i++) d[0].event(new ListenEvent.SpeechEnded(i));
        d[0].event(new ListenEvent.Partial("a", 0, 1));
        d[0].event(new ListenEvent.Partial("b", 0, 1));   // replaces the one waiting: no more memory
        assertEquals(List.of(), failures, "at the cap, not past it");
        d[0].event(new ListenEvent.SpeechEnded(9999));
        assertEquals(1, failures.size());
        assertInstanceOf(StreamOverflowException.class, failures.getFirst());
        assertEquals("the listener fell behind: " + (EventDelivery.MOST_WAITING + 1) + " events waiting, more than this"
                + " stream keeps", failures.getFirst().getMessage());
        release.countDown();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (given.isEmpty() || !(given.getLast() instanceof ListenEvent.Failed)) {
            assertTrue(System.nanoTime() < until, "the Failed given");
            Thread.yield();
        }
        assertEquals(EventDelivery.MOST_WAITING + 2, given.size(), "the first, those waiting, the Partial, the Failed");
        assertSame(failures.getFirst(), ((ListenEvent.Failed) given.getLast()).error());
        assertTrue(given.stream().noneMatch(e -> e instanceof ListenEvent.SpeechEnded se && se.at() == 9999));
    }
}
