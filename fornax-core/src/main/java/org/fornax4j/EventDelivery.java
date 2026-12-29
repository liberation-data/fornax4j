package org.fornax4j;

import org.fornax4j.api.ListenEvent;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Gives a live transcription's events to its caller's callback, in order and one at a time, on a thread of its own:
 * the model's thread never waits for the caller, and the caller never waits for the model. A caller that falls behind
 * gets the latest {@link ListenEvent.Partial} in place of those it missed (a Partial waiting at the end of the queue is
 * replaced by the next), and every other event, a Final included, up to {@link #MOST_WAITING} waiting. Past that the
 * stream fails ({@link StreamOverflowException}): the memory a stuck callback leaves behind it is bounded too.
 *
 * <p>{@link #close()} waits for a callback under way to return, then drops what is waiting, so nothing is given once
 * it returns; from the callback itself it only marks it closed, as waiting there would wait for itself.
 */
final class EventDelivery {
    /**
     * The most events that wait for the callback before the stream fails. The detector's rules allow a start, an end, a
     * Partial and a Final every six frames or so (about 190 ms), some 20 a second, so this is at least 45 s of audio
     * even at that worst rate, past the stream's 30 s backlog of audio, and many minutes of speech as people speak. At
     * most a 30 s window's words each, they keep some 10 MB at the very worst.
     */
    static final int MOST_WAITING = 1000;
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
    private int waiting;         // guarded by state: the events in the queue, steps aside
    /** The progress report waiting, apart from the queue ({@link #progress}); null for none: guarded by state. */
    private Runnable progress;

    /**
     * @param onCallbackFailure told of an exception the callback throws (not for a {@link ListenEvent.Failed}, after
     *                          which there is nothing more to fail), on this thread; and of a callback that fell more
     *                          than {@link #MOST_WAITING} events behind, as a {@link StreamOverflowException}, on the
     *                          thread queuing the event past it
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
     * event: a {@link ListenEvent.Failed}, or the stream's end ({@link #end}). One that would make more than
     * {@link #MOST_WAITING} wait isn't queued, and fails the stream instead; a Failed always is.
     */
    void event(ListenEvent e) {
        StreamOverflowException behind = null;
        synchronized (state) {
            if (closed || over) return;
            if (e instanceof ListenEvent.Partial && queue.peekLast() instanceof ListenEvent.Partial) {
                queue.pollLast();
                waiting--;
            }
            if (waiting >= MOST_WAITING && !(e instanceof ListenEvent.Failed)) {
                behind = new StreamOverflowException("the listener fell behind: " + (waiting + 1) + " events waiting,"
                        + " more than this stream keeps");
            } else {
                queue.addLast(e);
                waiting++;
                if (e instanceof ListenEvent.Failed) over = true;
                state.notifyAll();
            }
        }
        if (behind != null) onCallbackFailure.accept(behind);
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
     * Runs {@code report} on this thread before the next thing queued, in place of one still waiting: a slot of its own,
     * apart from the events, so a report never stands between two Partials and stops the later replacing the earlier,
     * and a callback that falls behind is given the latest report once. Never two in a row while something is queued,
     * so a report slower than the ticks asking for it doesn't keep the events waiting. Dropped once closed or once
     * the last event is queued, though events before it are still given.
     */
    void progress(Runnable report) {
        Objects.requireNonNull(report, "report");
        synchronized (state) {
            if (closed || over) return;
            progress = report;
            state.notifyAll();
        }
    }

    /**
     * Gives nothing more: drops what is waiting, after a callback under way returns, unless called from the callback.
     * Steps dropped are not run. Idempotent.
     */
    void close() {
        synchronized (state) {
            closed = true;
            queue.clear();
            waiting = 0;
            progress = null;
            state.notifyAll();
        }
        if (!isDeliveryThread()) {
            delivering.lock();
            delivering.unlock();
        }
    }

    private void run() {
        boolean reported = false;   // the last thing run was a report: the queue goes next
        while (true) {
            Object next;
            synchronized (state) {
                while (queue.isEmpty() && progress == null && !closed && !over) {
                    try { state.wait(); } catch (InterruptedException ignored) {}
                }
                if (over) progress = null;   // nothing is told once the last event is queued
                if (closed || (queue.isEmpty() && progress == null)) {   // closed, or over with everything given
                    ended = true;
                    return;
                }
                if (progress != null && !(reported && !queue.isEmpty())) {
                    next = progress;
                    progress = null;
                    reported = true;
                } else {
                    reported = false;
                    next = queue.pollFirst();
                    if (next instanceof ListenEvent) waiting--;
                }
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
