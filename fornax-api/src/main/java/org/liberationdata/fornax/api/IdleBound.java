package org.liberationdata.fornax.api;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A bound on how long a server's reply, once begun, may go without a byte ({@link FornaxConfig.Builder#readTimeout}).
 * The JDK's HTTP client bounds a request only until its headers come; after them it waits on the body for as long as
 * the server keeps the connection open, which for a streamed chat whose server has stalled is for ever. This wraps a
 * {@link HttpResponse.BodyHandler} so that its body fails with {@link ReadTimeoutException} once nothing has come for
 * the bound, and cancels the body's subscription, which closes the connection, so that no socket is left open and the
 * server's next write fails, which stops its work.
 *
 * <p>Only the server's silence counts: the clock runs while the reader has asked for more and nothing has come, and not
 * while the reader is busy with what it has (a chat's {@code onDelta}), as the client asks the server for nothing then.
 * One timer thread for every reply ({@link #CLOCK}), not one per reply: each reply has one check scheduled at a time,
 * for when its bound would run out, rescheduled from there when bytes came meanwhile, and cancelled when it ends.
 */
final class IdleBound {
    private IdleBound() {}

    /**
     * A reply silent past its bound: an {@link IOException} as any reply lost mid-way is, of its own type so that the
     * client's message is the bound's whatever the JDK wraps it in. Not an {@code HttpTimeoutException}: the client's
     * {@code send} rethrows one of those as a new one without its message.
     */
    static final class ReadTimeoutException extends IOException {
        private static final long serialVersionUID = 1L;

        ReadTimeoutException(String message) { super(message); }
    }

    /**
     * Runs every reply's checks: one daemon thread, made when a reply first needs it and gone once none has needed it
     * for a while, so a client that stops calling servers keeps no thread. A check cancelled is taken off at once, so a
     * reply that ended isn't held until its check's time.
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

    /**
     * {@code handler}'s body, failing with a {@link ReadTimeoutException} saying {@code message} once the server has
     * written nothing for {@code bound} while more was asked for.
     */
    static <T> HttpResponse.BodyHandler<T> of(HttpResponse.BodyHandler<T> handler, Duration bound, String message) {
        long nanos = bound.toNanos();
        return info -> new Body<>(handler.apply(info), nanos, message);
    }

    /**
     * The body subscriber between the client and {@code inner}. Its signals to {@code inner} go under its lock, so a
     * timeout never lands in the middle of a chunk being handed on, and nothing is handed on after it.
     */
    private static final class Body<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> inner;
        private final long bound;
        private final String message;
        /** What the reader has asked for and not yet been given: the clock runs only while it is above 0. */
        private final AtomicLong demand = new AtomicLong();
        /** When a byte last came, or the reader last asked for more ({@link System#nanoTime}). */
        private volatile long last;
        private Flow.Subscription upstream;   // under the lock, as are the two below
        private ScheduledFuture<?> check;
        private boolean done;

        Body(HttpResponse.BodySubscriber<T> inner, long bound, String message) {
            this.inner = inner;
            this.bound = bound;
            this.message = message;
        }

        @Override public CompletionStage<T> getBody() { return inner.getBody(); }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            synchronized (this) { upstream = subscription; }
            last = System.nanoTime();
            inner.onSubscribe(new Flow.Subscription() {
                @Override public void request(long n) {
                    last = System.nanoTime();   // before the demand, so a check that sees the demand sees this too
                    if (n > 0) demand.accumulateAndGet(n, (a, b) -> a + b < 0 ? Long.MAX_VALUE : a + b);
                    subscription.request(n);
                }

                @Override public void cancel() {
                    synchronized (Body.this) {
                        done = true;
                        stopClock();
                    }
                    subscription.cancel();
                }
            });
            synchronized (this) { if (!done) schedule(bound); }
        }

        @Override public void onNext(List<ByteBuffer> item) {
            synchronized (this) {
                if (done) return;
                last = System.nanoTime();
                demand.getAndUpdate(d -> d == Long.MAX_VALUE || d == 0 ? d : d - 1);
                inner.onNext(item);
            }
        }

        @Override public void onError(Throwable t) {
            synchronized (this) {
                if (done) return;
                done = true;
                stopClock();
                inner.onError(t);
            }
        }

        @Override public void onComplete() {
            synchronized (this) {
                if (done) return;
                done = true;
                stopClock();
                inner.onComplete();
            }
        }

        /** Fails the body if nothing has come for the bound while more was asked for; else looks again when it would. */
        private synchronized void check() {
            if (done) return;
            long asked = demand.get();   // before last: a request seen here has set last already (see request)
            long silent = System.nanoTime() - last;
            if (asked == 0 || silent < bound) {   // the reader is busy, or something came: not silent yet
                schedule(asked == 0 ? bound : bound - silent);
                return;
            }
            done = true;
            inner.onError(new ReadTimeoutException(message));   // first, so the body fails with it, not the cancel's
            upstream.cancel();   // closes the connection: nothing more is read, and the server's next write fails
        }

        private void schedule(long nanos) { check = CLOCK.schedule(this::check, nanos, TimeUnit.NANOSECONDS); }

        private void stopClock() {
            if (check != null) check.cancel(false);
        }
    }
}
