package org.liberationdata.fornax.api;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A reply's body, as an {@link InputStream}, bounded in how long a read of it may wait for a byte
 * ({@link FornaxConfig.Builder#readTimeout}). The JDK's HTTP client bounds a request only until its headers come; after
 * them it waits on the body for as long as the server keeps the connection open, which for a streamed chat whose server
 * has stalled is for ever. A read blocked past the bound fails with {@link ReadTimeoutException}, and the body under it
 * is closed, which for the JDK's body stream cancels its subscription and closes the connection, so that no socket is
 * left open and the server's next write fails, which stops its work.
 *
 * <p>Only a read's wait counts: the clock runs while a read is blocked, from when it began, and not between reads,
 * while the reader is busy with what it has (a chat's {@code onDelta}).
 *
 * <p>The threads share only atomics, and take no lock of this class's: the reader's thread marks a read begun and
 * ended in {@link #state}; a watchdog on one timer thread for every body ({@link #CLOCK}), one check pending a body at
 * most ({@link #pending}), finds a read begun too long ago, marks it timed out by a compare-and-set on that very read,
 * and closes the body under it. So the JDK's {@code close}, and its cancel, are called with no lock of ours held,
 * and nothing calls into a caller's code at all; the blocked read wakes with the JDK's {@code IOException}, which the
 * reader's thread, seeing the mark, turns into {@link ReadTimeoutException}.
 */
final class IdleBound extends InputStream {

    /**
     * A read silent past its bound: an {@link IOException} as any reply lost mid-way is, of its own type so that the
     * client's message is the bound's whatever the JDK wraps it in. Not an {@code HttpTimeoutException}: the client's
     * {@code send} rethrows one of those as a new one without its message.
     */
    static final class ReadTimeoutException extends IOException {
        private static final long serialVersionUID = 1L;

        ReadTimeoutException(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * Runs every body's checks: one daemon thread, made when a body first needs it and gone once none has needed it for
     * a while, so a client that stops calling servers keeps no thread. A check cancelled is taken off at once, so a
     * body closed isn't held until its check's time.
     */
    private static final ScheduledThreadPoolExecutor CLOCK = clock();

    private static ScheduledThreadPoolExecutor clock() {
        var c = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "fornax-read-timeout");
            t.setDaemon(true);
            return t;
        });
        c.setRemoveOnCancelPolicy(true);
        c.setKeepAliveTime(10, TimeUnit.SECONDS);
        c.allowCoreThreadTimeOut(true);
        return c;
    }

    /** A read under way, since {@link #since} ({@link System#nanoTime}): one object a read, so a check can CAS on it. */
    private record Reading(long since) {}

    /** No read under way. */
    private static final Object IDLE = new Object();
    /** A read the watchdog timed out: the body under it is closed, and every read from now fails with the bound. */
    private static final Object TIMED_OUT = new Object();
    /** Closed by its reader. */
    private static final Object CLOSED = new Object();

    /**
     * A reply body handler whose body is the JDK's stream ({@link HttpResponse.BodyHandlers#ofInputStream}) under an
     * {@code IdleBound} of {@code bound}, its timeout saying {@code message}.
     */
    static HttpResponse.BodyHandler<InputStream> handler(Duration bound, String message) {
        return info -> HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofInputStream(),
                in -> new IdleBound(in, bound, message, CLOCK));
    }

    private final InputStream in;
    private final long bound;
    private final String message;
    private final ScheduledExecutorService clock;
    /** {@link #IDLE}, a {@link Reading}, {@link #TIMED_OUT} or {@link #CLOSED}. */
    private final AtomicReference<Object> state = new AtomicReference<>(IDLE);
    /** Whether a check is scheduled: at most one a body. */
    private final AtomicBoolean pending = new AtomicBoolean();
    /** The check scheduled last, cancelled at {@link #close} so that the clock doesn't hold the body until its time. */
    private volatile ScheduledFuture<?> check;

    /** {@code in}, its reads failing with {@code message} once one has waited {@code bound}, as {@code clock} checks. */
    IdleBound(InputStream in, Duration bound, String message, ScheduledExecutorService clock) {
        this.in = Objects.requireNonNull(in, "in");
        this.bound = bound.toNanos();
        this.message = Objects.requireNonNull(message, "message");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override public int read() throws IOException {
        Reading r = begin();
        int b;
        try { b = in.read(); }
        catch (IOException e) { throw failed(r, e); }
        end(r, null);
        return b;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) return 0;
        Reading r = begin();
        int n;
        try { n = in.read(b, off, len); }
        catch (IOException e) { throw failed(r, e); }
        end(r, null);
        return n;
    }

    /** What can be read without blocking: no wait, so no clock. */
    @Override public int available() throws IOException { return in.available(); }

    @Override public void close() throws IOException {
        state.getAndUpdate(s -> s == TIMED_OUT ? s : CLOSED);   // a read cut off says so, though closed meanwhile
        ScheduledFuture<?> c = check;
        if (c != null) c.cancel(false);
        in.close();
    }

    /** Marks a read begun, now, and sees that a check is pending for it. */
    private Reading begin() throws IOException {
        var r = new Reading(System.nanoTime());
        for (Object s = state.get(); ; s = state.get()) {
            if (s == TIMED_OUT) throw timedOut(null);
            if (s == CLOSED) throw new IOException("closed");
            if (state.compareAndSet(s, r)) break;
        }
        // after the state: a check that clears pending before this sees the read (see check), else this schedules one
        if (pending.compareAndSet(false, true)) schedule(bound);
        return r;
    }

    /**
     * Marks {@code r} ended. If the watchdog timed it out meanwhile, the body under it is closed: what it read, if
     * anything, is the last of a reply cut off, so it fails with the bound, its cause {@code e}.
     */
    private void end(Reading r, IOException e) throws IOException {
        if (!state.compareAndSet(r, IDLE) && state.get() == TIMED_OUT) throw timedOut(e);
    }

    /** {@code e} from a read, or the bound if the watchdog cut it off (the JDK's "closed" its cause). */
    private IOException failed(Reading r, IOException e) {
        try { end(r, e); }
        catch (IOException timedOut) { return timedOut; }
        return e;
    }

    private ReadTimeoutException timedOut(IOException cause) { return new ReadTimeoutException(message, cause); }

    private void schedule(long nanos) { check = clock.schedule(this::check, nanos, TimeUnit.NANOSECONDS); }

    /**
     * The watchdog: a read under way since the bound or longer is timed out, and the body under it closed; one under
     * way for less is looked at again when it would be; none under way, and none is watched until the next begins.
     */
    private void check() {
        pending.set(false);   // before reading the state: a read begun after this schedules its own check
        if (!(state.get() instanceof Reading r)) return;
        long left = r.since() + bound - System.nanoTime();
        if (left > 0) {
            if (pending.compareAndSet(false, true)) schedule(left);
            return;
        }
        // only this read: one that ended, or a later one, isn't r, so the CAS fails and it is left alone
        if (!state.compareAndSet(r, TIMED_OUT)) return;
        try { in.close(); }   // no lock held: the JDK's close cancels the exchange, and the blocked read wakes
        catch (IOException | RuntimeException e) { /* the read wakes all the same, or ends of its own */ }
    }
}
