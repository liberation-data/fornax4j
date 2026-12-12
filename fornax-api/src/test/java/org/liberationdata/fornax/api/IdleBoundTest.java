package org.liberationdata.fornax.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link IdleBound} alone (#809), over a stand-in body whose read blocks until it is closed, with a clock that runs
 * nothing of its own: the test runs each check it was given, when it chooses, so nothing here waits on time.
 */
class IdleBoundTest {

    /** A clock that keeps each check it is given for the test to run ({@link #runNext}), and runs none itself. */
    static final class HeldClock extends ScheduledThreadPoolExecutor {
        final List<Runnable> checks = new CopyOnWriteArrayList<>();
        final List<Long> delays = new CopyOnWriteArrayList<>();

        HeldClock() { super(1); }

        @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            checks.add(command);
            delays.add(unit.toNanos(delay));
            return super.schedule(() -> { }, 1, TimeUnit.DAYS);   // a future to cancel; never runs in a test
        }

        void runNext() { checks.removeFirst().run(); }
    }

    /**
     * A body that gives {@code data} a byte a read, and then blocks until closed, when the blocked read fails as the
     * JDK's does ({@code IOException: closed}). Records who closed it and whether they held the bound's monitor.
     */
    static final class Stalling extends InputStream {
        final byte[] data;
        int at;
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        volatile Thread closedBy;
        volatile boolean closedHoldingTheBound;
        volatile IdleBound bound;

        Stalling(byte... data) { this.data = data; }

        @Override public int read() throws IOException {
            if (at < data.length) return data[at++];
            blocked.countDown();
            try { closed.await(); }
            catch (InterruptedException e) { throw new IOException(e); }
            throw new IOException("closed");
        }

        @Override public void close() {
            closedBy = Thread.currentThread();
            closedHoldingTheBound = Thread.holdsLock(bound);
            closed.countDown();
        }
    }

    final HeldClock clock = new HeldClock();

    @AfterEach
    void stop() { clock.shutdownNow(); }

    private IdleBound over(Stalling body, Duration bound) {
        var b = new IdleBound(body, bound, "nothing for a while", clock);
        body.bound = b;
        return b;
    }

    @Test
    void aReadBlockedPastTheBoundFailsWithItAndTheBodyIsClosedByTheWatchdog() throws Exception {
        var body = new Stalling();
        IdleBound in = over(body, Duration.ofNanos(1));   // any check after the read began finds it past the bound
        var read = CompletableFuture.supplyAsync(() -> {
            try { return in.read(); }
            catch (IOException e) { return e; }
        });
        assertTrue(body.blocked.await(10, TimeUnit.SECONDS));
        assertEquals(List.of(1L), clock.delays, "one check, at the bound from the read's start");
        Thread watchdog = Thread.currentThread();   // the test runs the check: it is the clock's thread here
        clock.runNext();

        var e = assertInstanceOf(IdleBound.ReadTimeoutException.class, read.get(10, TimeUnit.SECONDS));
        assertEquals("nothing for a while", e.getMessage());
        assertEquals("closed", e.getCause().getMessage(), "the body's own failure is its cause");
        assertSame(watchdog, body.closedBy, "the watchdog closed the body, which wakes the read");
        assertFalse(body.closedHoldingTheBound);
        assertTrue(clock.checks.isEmpty(), "nothing rescheduled once timed out");
        assertThrows(IdleBound.ReadTimeoutException.class, in::read, "every read after fails with the bound too");
    }

    /**
     * Nothing of the bound's runs under a lock: no method is synchronized and it holds no lock, so the body's close (and
     * the JDK's cancel under it) can't wait on one of ours, nor one of ours wait on the JDK's (the inversion of #809).
     */
    @Test
    void theBoundTakesNoLock() {
        for (Method m : IdleBound.class.getDeclaredMethods())
            assertFalse(Modifier.isSynchronized(m.getModifiers()), m + " is synchronized");
        assertTrue(Arrays.stream(IdleBound.class.getDeclaredFields()).noneMatch(f -> Lock.class.isAssignableFrom(f.getType())));
    }

    @Test
    void aCheckBeforeTheBoundLooksAgainWhenItWouldRunOut() throws Exception {
        var body = new Stalling();
        IdleBound in = over(body, Duration.ofHours(1));
        var read = CompletableFuture.runAsync(() -> { try { in.read(); } catch (IOException ignored) { } });
        assertTrue(body.blocked.await(10, TimeUnit.SECONDS));
        clock.runNext();
        assertEquals(1, body.closed.getCount(), "not closed before its bound");
        assertEquals(1, clock.checks.size(), "looked at again");
        assertTrue(clock.delays.get(1) <= Duration.ofHours(1).toNanos() && clock.delays.get(1) > 0,
                "when the bound would run out: " + clock.delays.get(1));
        in.close();
        read.get(10, TimeUnit.SECONDS);
    }

    /**
     * Between reads the clock doesn't run: a check that finds no read under way schedules none, however long since the
     * last; the next read begins a check of its own; reads while one is pending begin none.
     */
    @Test
    void aCheckFindingNoReadWatchesNothingUntilTheNextRead() throws Exception {
        var body = new Stalling((byte) 7, (byte) 8, (byte) 9);
        IdleBound in = over(body, Duration.ofNanos(1));
        assertEquals(7, in.read());
        assertEquals(8, in.read());
        assertEquals(1, clock.checks.size(), "one check pending for a stream, however many reads");
        clock.runNext();
        assertTrue(clock.checks.isEmpty(), "no read under way: nothing to watch");
        assertEquals(1, body.closed.getCount(), "not reading isn't being silent");
        assertEquals(9, in.read(), "the bound is long past, but no read waited for it");
        assertEquals(1, clock.checks.size(), "a read watched again");
    }

    /**
     * A read whose data comes just as the watchdog times it out: the body is already closed under it, so what it got is
     * the last of a reply cut off, and the read fails with the bound rather than giving it on as if all were well.
     */
    @Test
    void aReadThatGetsDataAfterTheWatchdogTimedItOutFailsWithTheBound() throws Exception {
        var arrived = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var body = new InputStream() {   // its read waits for the data, which its close doesn't hurry
            @Override public int read() throws IOException {
                blocked.countDown();
                try { arrived.await(); }
                catch (InterruptedException e) { throw new IOException(e); }
                return 42;
            }

            @Override public void close() { closed.countDown(); }
        };
        var in = new IdleBound(body, Duration.ofNanos(1), "nothing for a while", clock);
        var read = CompletableFuture.supplyAsync(() -> {
            try { return in.read(); }
            catch (IOException e) { return e; }
        });
        assertTrue(blocked.await(10, TimeUnit.SECONDS));
        clock.runNext();   // times the read out, and closes the body under it
        assertEquals(0, closed.getCount(), "the watchdog closed the body");
        arrived.countDown();   // and only now does the read get its byte

        var e = assertInstanceOf(IdleBound.ReadTimeoutException.class, read.get(10, TimeUnit.SECONDS));
        assertEquals("nothing for a while", e.getMessage());
        assertNull(e.getCause(), "the read itself didn't fail");
        assertThrows(IdleBound.ReadTimeoutException.class, in::read, "nor does a read after it get anything");
        in.close();
        assertThrows(IdleBound.ReadTimeoutException.class, in::read, "closed by its reader after, it still says why");
    }

    @Test
    void closedByItsReaderItFailsPlainlyAndIsNoLongerWatched() throws Exception {
        var body = new Stalling();
        IdleBound in = over(body, Duration.ofHours(1));
        var read = CompletableFuture.supplyAsync(() -> {
            try { return in.read(); }
            catch (IOException e) { return e; }
        });
        assertTrue(body.blocked.await(10, TimeUnit.SECONDS));
        in.close();   // as a cancelled chat closes its body from another thread
        var e = assertInstanceOf(IOException.class, read.get(10, TimeUnit.SECONDS));
        assertFalse(e instanceof IdleBound.ReadTimeoutException, "closed, not timed out");
        clock.runNext();
        assertTrue(clock.checks.isEmpty());
        assertThrows(IOException.class, in::read);
    }
}
