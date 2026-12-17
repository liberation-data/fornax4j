package org.fornax4j;

import org.fornax4j.api.Capability;
import org.fornax4j.api.Priority;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.gpu.GpuGateTesting;
import org.fornax4j.gpu.WorkClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The GPU gate (fornax-gpu-arbiter) bound to a model's thread, as fornax-core binds it: a call's checkpoints on its
 * {@link ModelThread} are its turn's yield points; and each use's class ({@link GpuClasses}).
 */
class ModelThreadTurnTest {
    static final Duration LINGER = Duration.ofMillis(200);
    final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable c : closing.reversed()) c.close();
    }

    GpuGate gate(Duration maxPark) { return new GpuGate("test", LINGER, maxPark); }

    <T extends AutoCloseable> T closed(T c) {
        closing.add(c);
        return c;
    }

    static void awaitParked(GpuGate g) throws InterruptedException { GpuGateTesting.awaitParked(g); }

    static <T> CompletableFuture<T> supplyOnItsOwn(java.util.function.Supplier<T> call) {
        return GpuGateTesting.supplyOnItsOwn(call);
    }

    static CompletableFuture<Void> runOnItsOwn(Runnable call) { return GpuGateTesting.runOnItsOwn(call); }

    /** Waits until the gate's queue for the batch turn holds this many calls. */
    static void awaitQueued(GpuGate g, int n) throws InterruptedException { GpuGateTesting.awaitQueued(g, n); }

    /** Each Fornax4j class is the gate's class of the same name. */
    @Test
    void eachPriorityIsTheGatesClassOfTheSameName() {
        for (Priority p : Priority.values()) assertEquals(p.name(), GpuClasses.of(p).name());
        assertEquals(Priority.values().length, WorkClass.values().length);
    }

    @Test
    void theClassComesFromTheUse() {
        assertEquals(Priority.LIVE, GpuClasses.priority(Capability.SPEECH));
        for (Capability c : List.of(Capability.IMAGE, Capability.IMAGE_EDIT, Capability.VIDEO, Capability.SONG, Capability.STEMS))
            assertEquals(Priority.BATCH, GpuClasses.priority(c), c.name());
        for (Capability c : List.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK, Capability.TRANSCRIPTION,
                Capability.DETECTION, Capability.DECIDE, Capability.OCR, Capability.TRANSLATION, Capability.VISION))
            assertEquals(Priority.INTERACTIVE, GpuClasses.priority(c), c.name());
    }


    /** A call's checkpoint with no turn bound returns at once, even while live work has the process's GPU. */
    @Test
    void aCheckpointWithNoTurnIsNothing() throws Exception {
        var m = closed(new ModelThread("free", () -> {}));
        try (var live = GpuGate.of("0").enter(WorkClass.LIVE, "a decode")) {
            long took = m.submit(call -> {
                long t0 = System.nanoTime();
                for (int i = 0; i < 100; i++) call.checkpoint();
                return System.nanoTime() - t0;
            }).get(5, TimeUnit.SECONDS);
            assertTrue(took < TimeUnit.MILLISECONDS.toNanos(100));
        }
    }

    /**
     * The turn is bound to the model, not to a thread: the call's work runs on the model's own thread, where its
     * checkpoint parks, while the thread that entered the gate waits for it.
     */
    @Test
    void aCallParksOnItsModelsThreadAtItsCheckpoint() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var m = closed(new ModelThread("drawing", () -> {}));
        var steps = new CopyOnWriteArrayList<Integer>();
        var batch = g.enter(WorkClass.BATCH, "an image");
        m.bindTurn(batch);
        var live2 = g.enter(WorkClass.LIVE, "the next decode");
        var drawn = m.submit(call -> {
            for (int i = 1; i <= 3; i++) {
                steps.add(i);
                call.checkpoint();
            }
            return Thread.currentThread().getName();
        });
        awaitParked(g);
        assertEquals(List.of(1), steps, "parked after its first step");
        live2.close();
        assertEquals("fornax-drawing", drawn.get(5, TimeUnit.SECONDS));
        assertEquals(List.of(1, 2, 3), steps);
        m.bindTurn(null);
        batch.close();
    }

    /** Cancelling a parked call wakes it at once, and it ends cancelled, as a call cancelled mid-run does. */
    @Test
    void aCancelWakesAParkedCall() throws Exception {
        GpuGate g = new GpuGate("test", Duration.ofSeconds(30), Duration.ZERO);   // a linger that would hold it long
        var m = closed(new ModelThread("drawing", () -> {}));
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        m.bindTurn(batch);
        try (var live = g.enter(WorkClass.LIVE, "a decode")) {
            var drawn = m.submit(call -> {
                call.checkpoint();
                if (call.stopRequested()) throw new CancellationException("stopped at its step");
                return "drawn";
            });
            awaitParked(g);
            long t0 = System.nanoTime();
            drawn.cancel(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (g.stats().batchParked()) {
                assertTrue(System.nanoTime() < deadline, "still parked after the cancel");
                Thread.sleep(1);
            }
            assertTrue(System.nanoTime() - t0 < TimeUnit.MILLISECONDS.toNanos(1000));
            assertThrows(CancellationException.class, drawn::join);
            // the model is free for its next call at once
            assertEquals("next", m.submit(c -> "next").get(5, TimeUnit.SECONDS));
        }
    }

    /** Closing the model wakes a parked call too: close doesn't wait out the live work. */
    @Test
    void closingTheModelWakesAParkedCall() throws Exception {
        GpuGate g = new GpuGate("test", Duration.ofSeconds(30), Duration.ZERO);
        var m = new ModelThread("drawing", () -> {});
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        m.bindTurn(batch);
        try (var live = g.enter(WorkClass.LIVE, "a decode")) {
            var drawn = m.submit(call -> {
                call.checkpoint();
                return call.stopRequested();
            });
            awaitParked(g);
            runOnItsOwn(m::close).get(5, TimeUnit.SECONDS);
            assertTrue(drawn.get(5, TimeUnit.SECONDS), "woken, and told it was stopped");
        }
    }

    /**
     * A call woken by a close has its engine asked to stop by the time its checkpoint returns: the close wakes the park
     * before its native cancel, so the engine's own poll, right after the checkpoint, would otherwise miss it and run
     * one more graph.
     */
    @Test
    void aCallWokenByACloseIsCancelledInItsEngineBeforeItsCheckpointReturns() throws Exception {
        var flag = new AtomicBoolean();
        Runnable slowCancel = () -> {
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            flag.set(true);
        };
        GpuGate g = new GpuGate("test", Duration.ofSeconds(30), Duration.ZERO);
        var m = new ModelThread("song", () -> {}, slowCancel, () -> flag.set(false));
        var batch = closed(g.enter(WorkClass.BATCH, "a song"));
        m.bindTurn(batch);
        try (var live = g.enter(WorkClass.LIVE, "a decode")) {
            var seen = m.submit(call -> {
                call.checkpoint();
                return flag.get();
            });
            awaitParked(g);
            runOnItsOwn(m::close).get(5, TimeUnit.SECONDS);
            assertTrue(seen.get(5, TimeUnit.SECONDS), "the engine's flag, read as the checkpoint returns");
        }
    }

    /**
     * A background call interrupted, not stopped, while it had handed the batch turn to a batch call winds down as a
     * stopped one does: its engine is asked to cancel before its checkpoint returns, so it starts no step beside the
     * batch call, which holds the turn; and its interrupt is kept (#975).
     */
    @Test
    void anInterruptedBackgroundCallHandedOverRunsNoStepBesideTheBatchCall() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var cancelled = new AtomicBoolean();
        var m = closed(new ModelThread("indexing", () -> {}, () -> cancelled.set(true), () -> cancelled.set(false)));
        var index = closed(g.enter(WorkClass.BACKGROUND, "an index"));
        m.bindTurn(index);
        var image = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "an image"));
        awaitQueued(g, 1);
        var modelThread = new CompletableFuture<Thread>();
        var steps = new CopyOnWriteArrayList<Integer>();
        var interrupted = new AtomicBoolean();
        var indexed = m.submit(call -> {
            modelThread.complete(Thread.currentThread());
            for (int i = 1; i <= 3 && !call.stopRequested() && !cancelled.get(); i++) {   // the engine's own poll
                steps.add(i);
                call.checkpoint();
            }
            interrupted.set(Thread.interrupted());   // cleared: the model's thread runs its next call
            return call.stopRequested();
        });
        var t = closed(image.get(5, TimeUnit.SECONDS));   // handed over at its first step, the index parked
        assertEquals("HANDED_OVER", GpuGateTesting.state(index));
        modelThread.get(5, TimeUnit.SECONDS).interrupt();
        assertTrue(indexed.get(5, TimeUnit.SECONDS), "the call stopped, as for a stop");
        assertTrue(cancelled.get(), "its engine asked to cancel");
        assertEquals(List.of(1), steps, "a step ran beside the image");
        assertTrue(interrupted.get(), "the interrupt kept");
        assertEquals("WINDING_DOWN", GpuGateTesting.state(index));
        assertSame(t, GpuGateTesting.batchTurn(g));
        m.bindTurn(null);
    }

    /**
     * No deadlock: a batch call parked on its model's thread, and live calls running meanwhile on other models' threads,
     * on the threads that entered the gate, and on as many threads as there are models. Each live call finishes, and
     * then the batch call does.
     */
    @Test
    void liveCallsRunWhileABatchCallIsParked() throws Exception {
        GpuGate g = gate(Duration.ofMillis(200));
        var drawing = closed(new ModelThread("drawing", () -> {}));
        List<ModelThread> listening = new ArrayList<>();
        for (int i = 0; i < 4; i++) listening.add(closed(new ModelThread("listening-" + i, () -> {})));
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        drawing.bindTurn(batch);
        var firstLive = g.enter(WorkClass.LIVE, "the first decode");
        var drawn = drawing.submit(call -> {
            for (int i = 0; i < 5; i++) call.checkpoint();
            return "drawn";
        });
        awaitParked(g);
        var heard = new CopyOnWriteArrayList<String>();
        var latch = new CountDownLatch(40);
        for (int round = 0; round < 10; round++)
            for (ModelThread t : listening)
                runOnItsOwn(() -> {
                    try (var live = g.enter(WorkClass.LIVE, "a decode")) {
                        heard.add(t.submit(call -> {
                            call.checkpoint();   // a live call's model has no turn bound: nothing
                            return "heard";
                        }).join());
                    } finally { latch.countDown(); }
                });
        assertTrue(latch.await(10, TimeUnit.SECONDS), "live calls ran while the batch call was parked");
        assertEquals(40, heard.size());
        assertThrows(TimeoutException.class, () -> drawn.get(300, TimeUnit.MILLISECONDS), "still parked for the first");
        firstLive.close();
        assertEquals("drawn", drawn.get(10, TimeUnit.SECONDS));
    }
}
