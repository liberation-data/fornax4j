package org.liberationdata.fornax;

import org.liberationdata.fornax.api.ListenEvent;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Gives a live transcription's events to its caller's callback, in order and one at a time, on a thread of its own:
 * the model's thread never waits for the caller, and the caller never waits for the model. A caller that falls behind
 * gets the latest {@link ListenEvent.Partial} in place of those it missed (a Partial waiting at the end of the queue is
 * replaced by the next), and every other event, however far behind it is: a Final is never dropped.
 *
 * <p>{@link #close()} waits for a callback under way to return, then drops what is waiting, so nothing is given once
 * it returns; from the callback itself it only marks it closed, as waiting there would wait for itself.
 */
final class EventDelivery {
    private final Consumer<ListenEvent> onEvent;
    private final Consumer<Throwable> onCallbackFailure;
    private final Thread thread;
    /** Held while a callback runs, so that close() can wait for it. */
    private final ReentrantLock delivering = new ReentrantLock();
    private final Object state = new Object();
    /** Events, and the steps to run once those before them are given ({@link #then}): guarded by state. */
    private final ArrayDeque<Object> queue = new ArrayDeque<>();
    private boolean closed;      // guarded by state
    private boolean over;        // guarded by state: the last event is queued ({@link #end}, or a Failed)
    private boolean ended;       // guarded by state: the thread has stopped, so steps run where they are asked for

    /**
     * @param onCallbackFailure told of an exception the callback throws (not for a {@link ListenEvent.Failed}, after
     *                          which there is nothing more to fail), on this thread
     */
    EventDelivery(String name, Consumer<ListenEvent> onEvent, Consumer<Throwable> onCallbackFailure) {
        this.onEvent = Objects.requireNonNull(onEvent, "onEvent");
        this.onCallbackFailure = onCallbackFailure;
        this.thread = Thread.ofPlatform().name(name).daemon(true).unstarted(this::run);
    }

    void start() { thread.start(); }

    /** Whether the calling thread is the one that runs the callback. */
    boolean isDeliveryThread() { return Thread.currentThread() == thread; }

    /**
     * Queues an event: a Partial replaces one waiting at the end of the queue. Ignored once closed, or after the last
     * event: a {@link ListenEvent.Failed}, or the stream's end ({@link #end}).
     */
    void event(ListenEvent e) {
        synchronized (state) {
            if (closed || over) return;
            if (e instanceof ListenEvent.Partial && queue.peekLast() instanceof ListenEvent.Partial) queue.pollLast();
            queue.addLast(e);
            if (e instanceof ListenEvent.Failed) over = true;
            state.notifyAll();
        }
    }

    /** No event comes after those queued: once they and the steps after them are given, the thread stops. */
    void end() {
        synchronized (state) {
            over = true;
            state.notifyAll();
        }
    }

    /**
     * Runs {@code step} on this thread once the events queued before it are given (completing a future the caller
     * waits on); dropped if it is closed first. Once the thread has stopped, it runs here.
     */
    void then(Runnable step) {
        synchronized (state) {
            if (closed) return;
            if (!ended) {
                queue.addLast(step);
                state.notifyAll();
                return;
            }
        }
        step.run();
    }

    /**
     * Gives nothing more: drops what is waiting, after a callback under way returns, unless called from the callback.
     * Steps dropped are not run. Idempotent.
     */
    void close() {
        synchronized (state) {
            closed = true;
            queue.clear();
            state.notifyAll();
        }
        if (!isDeliveryThread()) {
            delivering.lock();
            delivering.unlock();
        }
    }

    private void run() {
        while (true) {
            Object next;
            synchronized (state) {
                while (queue.isEmpty() && !closed && !over) {
                    try { state.wait(); } catch (InterruptedException ignored) {}
                }
                if (closed || queue.isEmpty()) {   // closed, or over with everything given
                    ended = true;
                    return;
                }
                next = queue.pollFirst();
            }
            delivering.lock();
            try {
                synchronized (state) { if (closed) continue; }
                if (next instanceof Runnable step) step.run();
                else deliver((ListenEvent) next);
            } finally {
                delivering.unlock();
            }
        }
    }

    private void deliver(ListenEvent e) {
        try {
            onEvent.accept(e);
        } catch (RuntimeException | Error t) {
            if (!(e instanceof ListenEvent.Failed)) onCallbackFailure.accept(t);
        }
    }
}
