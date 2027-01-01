package org.fornax4j.gpu;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the gate's tests here and its clients' tests (fornax-core's, binding turns to a model's thread) share: calls run
 * on threads of their own, waits for a park, and a look at a turn's state and the device's batch turn, which only the
 * gate's own package sees.
 */
public final class GpuGateTesting {
    private GpuGateTesting() {}

    /**
     * Each call a test makes off its own thread gets a new thread, never one used before. The common pool has as few as
     * one thread on a small CI runner, and a gate test blocks several calls at once: there, a later call never started,
     * and a test waiting for it to queue waited for ever. Nor may a thread be reused: a call that hands its open turn
     * back leaves its thread holding it, and a later call on that thread would share the turn as a nested call.
     */
    public static final ExecutorService CALLS = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon().factory());

    /** Runs a call on a thread of its own, see {@link #CALLS}. */
    public static <T> CompletableFuture<T> supplyOnItsOwn(java.util.function.Supplier<T> call) {
        return CompletableFuture.supplyAsync(call, CALLS);
    }

    /** Runs a call on a thread of its own, see {@link #CALLS}. */
    public static CompletableFuture<Void> runOnItsOwn(Runnable call) {
        return CompletableFuture.runAsync(call, CALLS);
    }

    /** Waits until a batch or background call is parked on {@code g}, failing after 10 seconds. */
    public static void awaitParked(GpuGate g) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!g.stats().batchParked() && !g.stats().backgroundParked()) {
            assertTrue(System.nanoTime() < deadline, "never parked: " + g.stats());
            Thread.sleep(5);
        }
    }

    /** Waits until the gate's queue for the batch turn holds this many calls, failing after 5 seconds. */
    public static void awaitQueued(GpuGate g, int n) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (g.queued().size() < n) {
            assertTrue(System.nanoTime() < deadline, "never queued: " + g.stats());
            Thread.sleep(5);
        }
    }

    /** The name of the turn's state: "HANDED_OVER", "WINDING_DOWN" and so on. */
    public static String state(GpuGate.Turn t) { return t.state().name(); }

    /** The device's batch turn's holder, if any. */
    public static GpuGate.Turn batchTurn(GpuGate g) { return g.batchTurn(); }
}
