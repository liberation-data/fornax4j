package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static org.junit.jupiter.api.Assertions.*;

class LoadProgressTest {

    /** Unknown until written, the fraction once written (kept to 1 at most), NaN once closed. */
    @Test void readsWhatTheEngineWrote() {
        var p = new LoadProgress();
        assertTrue(Double.isNaN(p.value()));
        p.fraction().set(JAVA_FLOAT, 0, 0.5f);
        assertEquals(0.5, p.value(), 0);
        p.fraction().set(JAVA_FLOAT, 0, 1.5f);
        assertEquals(1.0, p.value(), 0);
        p.close();
        assertTrue(Double.isNaN(p.value()));
    }

    /** A listing reads it on one thread as the pool closes it on another: NaN, never an exception. */
    @Test void closedWhileAnotherThreadReadsIt() throws Exception {
        for (int i = 0; i < 200; i++) {
            var p = new LoadProgress();
            p.fraction().set(JAVA_FLOAT, 0, 0.25f);
            var stop = new AtomicBoolean();
            var failed = new AtomicReference<Throwable>();
            Thread reader = Thread.ofPlatform().start(() -> {
                try {
                    while (!stop.get()) {
                        double v = p.value();
                        if (!(v == 0.25 || Double.isNaN(v))) throw new AssertionError(v);
                    }
                } catch (Throwable t) { failed.set(t); }
            });
            Thread.onSpinWait();
            p.close();
            stop.set(true);
            reader.join();
            if (failed.get() != null) fail(failed.get());
        }
    }

    /**
     * A reader is never left interrupted by a close as it reads: the JVM interrupts a thread it finds reading a shared
     * arena's memory as the arena closes, and a server thread that read a load's progress (a load or a listing beside
     * another model's load ending) would then lose its connection on its reply's write. Several readers at once, many
     * times: the race is narrow.
     */
    @Test void aCloseLeavesNoReaderInterrupted() throws Exception {
        var interrupted = new java.util.concurrent.atomic.AtomicInteger();
        for (int i = 0; i < 10_000 && interrupted.get() == 0; i++) {
            var p = new LoadProgress();
            var stop = new AtomicBoolean();
            var reading = new java.util.concurrent.CountDownLatch(4);
            Thread[] readers = new Thread[4];
            for (int r = 0; r < readers.length; r++)
                readers[r] = Thread.ofPlatform().start(() -> {
                    reading.countDown();
                    while (!stop.get()) p.value();
                    if (Thread.currentThread().isInterrupted()) interrupted.incrementAndGet();
                });
            reading.await();
            p.close();
            stop.set(true);
            for (Thread r : readers) r.join();
        }
        assertEquals(0, interrupted.get(), "readers left interrupted by the close");
    }

    /** current() is the load running on this thread, and what was before once it ends, however it ends. */
    @Test void currentOnlyDuringTheLoad() {
        var p = new LoadProgress();
        assertTrue(LoadProgress.current().isEmpty());
        assertSame(p, LoadProgress.during(p, () -> LoadProgress.current().orElseThrow()));
        assertThrows(IllegalStateException.class, () -> LoadProgress.during(p, () -> { throw new IllegalStateException(); }));
        assertTrue(LoadProgress.current().isEmpty());
        p.close();
    }
}
