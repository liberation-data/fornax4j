package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.fornax4j.api.ListenEvent;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
            ListeningTest.awaitIn(release, 20);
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
        ListeningTest.await(() -> !given.isEmpty() && given.getLast() instanceof ListenEvent.Failed, "the Failed given");
        assertEquals(EventDelivery.MOST_WAITING + 2, given.size(), "the first, those waiting, the Partial, the Failed");
        assertSame(failures.getFirst(), ((ListenEvent.Failed) given.getLast()).error());
        assertTrue(given.stream().noneMatch(e -> e instanceof ListenEvent.SpeechEnded se && se.at() == 9999));
    }

    /**
     * A step asked for once the last event and the steps before it are given, and the thread has stopped, runs at once,
     * where it is asked for (a worker's finish() settled as the stream fails); once closed, a step is dropped.
     */
    @Test
    void aStepAfterTheThreadStopsRunsWhereItIsAsked() {
        List<String> ranOn = new CopyOnWriteArrayList<>();
        var d = new EventDelivery("fornax-events-test-steps", e -> {}, t -> {});
        d.start();
        d.event(new ListenEvent.Failed(new IllegalStateException("the end")));
        d.end();
        String here = Thread.currentThread().getName();
        // until the thread has stopped, a step runs on it; once it has, here
        ListeningTest.await(() -> {
            d.then(() -> ranOn.add(Thread.currentThread().getName()));
            return ranOn.contains(here);
        }, "a step run here");
        assertEquals(here, ranOn.getLast(), "nothing on the stopped thread after it");
        d.close();
        d.then(() -> ranOn.add("after close"));
        assertFalse(ranOn.contains("after close"), "closed: dropped");
    }

    /**
     * A progress report has a slot of its own, apart from the events: a callback that falls behind still has its waiting
     * Partial replaced by the next, however many reports come between them, and is given the latest report once.
     */
    @Test
    void progressWaitsInASlotOfItsOwnSoPartialsStillGiveWay() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        List<ListenEvent> given = new CopyOnWriteArrayList<>();
        List<String> told = new CopyOnWriteArrayList<>();
        var d = new EventDelivery("fornax-events-test-progress", e -> {
            given.add(e);
            entered.countDown();
            ListeningTest.awaitIn(release, 20);
        }, t -> {});
        d.start();
        d.event(new ListenEvent.SpeechStarted(0));
        assertTrue(entered.await(20, TimeUnit.SECONDS));
        d.event(new ListenEvent.Partial("a", 0, 1));
        d.progress(() -> told.add("first"));
        d.event(new ListenEvent.Partial("b", 0, 1));
        d.progress(() -> told.add("second"));
        d.event(new ListenEvent.Partial("c", 0, 1));
        release.countDown();
        ListeningTest.await(() -> given.size() >= 2 && !told.isEmpty(), "the latest Partial and report given");
        Thread.sleep(100);   // anything more would come by now
        assertEquals(List.of(new ListenEvent.SpeechStarted(0), new ListenEvent.Partial("c", 0, 1)), given,
                "the waiting Partials replaced by the latest");
        assertEquals(List.of("second"), told, "the latest report, once");
        d.close();
    }

    /**
     * A report slower than the ticks that ask for it finds the next report waiting each time it returns: an event
     * queued meanwhile still goes next, rather than waiting behind report after report.
     */
    @Test
    void aSlowReportDoesNotKeepTheEventsWaiting() throws Exception {
        var reports = new AtomicInteger();
        var reportsBeforeTheEvent = new AtomicInteger(-1);
        var given = new CountDownLatch(1);
        var d = new EventDelivery("fornax-events-test-progress-slow", e -> {
            reportsBeforeTheEvent.set(reports.get());
            given.countDown();
        }, t -> {});
        var report = new Runnable() {
            @Override public void run() {
                if (reports.incrementAndGet() == 1) d.event(new ListenEvent.SpeechStarted(0));
                if (reports.get() < 50) d.progress(this);   // the next tick, due before this one returns
            }
        };
        d.progress(report);
        d.start();
        assertTrue(given.await(20, TimeUnit.SECONDS));
        assertEquals(1, reportsBeforeTheEvent.get(), "the event next after the report it was queued in");
        d.close();
    }

    /** Once the last event is queued, or once closed, a report is dropped: nothing is told after a stream's end. */
    @Test
    void progressAfterTheEndOrCloseIsDropped() throws Exception {
        var told = new AtomicInteger();
        var ended = new EventDelivery("fornax-events-test-progress-end", e -> {}, t -> {});
        ended.start();
        ended.event(new ListenEvent.Failed(new IllegalStateException("the end")));
        ended.progress(told::incrementAndGet);
        var closed = new EventDelivery("fornax-events-test-progress-closed", e -> {}, t -> {});
        closed.start();
        closed.close();
        closed.progress(told::incrementAndGet);
        Thread.sleep(200);
        assertEquals(0, told.get());
    }

    /** A report still waiting when the last event is queued is dropped too, though events before it are still given. */
    @Test
    void aReportWaitingWhenTheLastEventIsQueuedIsDropped() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        List<ListenEvent> given = new CopyOnWriteArrayList<>();
        var told = new AtomicInteger();
        var d = new EventDelivery("fornax-events-test-progress-over", e -> {
            given.add(e);
            entered.countDown();
            ListeningTest.awaitIn(release, 20);
        }, t -> {});
        d.start();
        d.event(new ListenEvent.SpeechStarted(0));
        assertTrue(entered.await(20, TimeUnit.SECONDS));
        d.progress(told::incrementAndGet);
        d.event(new ListenEvent.SpeechEnded(1));
        d.end();
        release.countDown();
        ListeningTest.await(() -> given.size() == 2, "the events before the end given");
        Thread.sleep(100);   // a report would come by now
        assertEquals(0, told.get(), "nothing told once the last event is queued");
    }
}
