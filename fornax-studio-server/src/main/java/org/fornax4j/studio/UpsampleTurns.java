package org.fornax4j.studio;

import java.util.ArrayDeque;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * The turn to run a prompt upsampler ({@link Studio#upsampling}): one request at a time, the others served in the order
 * they asked. Each waiter holds a ticket in a queue and takes the turn only once its ticket is at the head and the turn
 * is free, so asking again whether its page is there (every {@link #pollMillis}) never costs it its place, as a timed
 * {@code tryAcquire} on a fair semaphore would: that keeps a place only for the one call. A waiter that gives up takes
 * its ticket out, so it holds up nobody behind it. Whether a page is there is asked outside the lock: a stream's check
 * can wait on a write under way, and the queue shouldn't wait with it.
 */
final class UpsampleTurns {
    /** How often a waiting request asks whether its page is still there (a test changes it; at least 1 ms is used). */
    static volatile long pollMillis = 1_000;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final ArrayDeque<Object> tickets = new ArrayDeque<>();
    private boolean taken;

    /**
     * Waits for the turn, asking {@code wanted} every {@link #pollMillis} and once more when the turn comes; the
     * returned action gives it back, once however often it is run, so a second run can't free a turn another request
     * has since taken.
     *
     * @throws CancellationException once {@code wanted} says no, or the wait is interrupted (the interrupt kept)
     */
    Runnable take(BooleanSupplier wanted) {
        Object ticket = new Object();
        lock.lock();
        try { tickets.addLast(ticket); } finally { lock.unlock(); }
        boolean mine = false;
        try {
            while (!awaitTurn(ticket))
                if (!wanted.getAsBoolean()) throw new CancellationException("the page has gone");
            mine = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("interrupted while waiting to upsample");
        } finally {
            if (!mine) leave(ticket);
        }
        // gone since it last asked: a turn that came within the interval isn't run
        boolean run = false;
        try { run = wanted.getAsBoolean(); } finally { if (!run) giveBack(); }
        if (!run) throw new CancellationException("the page has gone");
        AtomicBoolean given = new AtomicBoolean();
        return () -> { if (given.compareAndSet(false, true)) giveBack(); };
    }

    /** Requests waiting for the turn now. */
    int waiting() {
        lock.lock();
        try { return tickets.size(); } finally { lock.unlock(); }
    }

    /** Waits up to {@link #pollMillis} for ticket's turn: true with the turn taken and the ticket out of the queue. */
    private boolean awaitTurn(Object ticket) throws InterruptedException {
        lock.lock();
        try {
            long left = TimeUnit.MILLISECONDS.toNanos(Math.max(1, pollMillis));   // never a spin on wanted
            while (taken || tickets.peekFirst() != ticket) {
                if (left <= 0) return false;
                left = changed.awaitNanos(left);
            }
            tickets.removeFirst();
            taken = true;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** A waiter giving up: its ticket out, and the next one woken should it now be at the head. */
    private void leave(Object ticket) {
        lock.lock();
        try {
            tickets.remove(ticket);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void giveBack() {
        lock.lock();
        try {
            taken = false;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
