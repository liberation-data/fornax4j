package org.fornax4j;

import org.fornax4j.api.Priority;
import org.fornax4j.api.Capability;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** The GPU gate with stand-in engines: threads that "compute" by waiting, and ModelThreads whose calls checkpoint. */
class GpuGateTest {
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

    /** Each turn's stand-in model thread: a turn's yield points come from its model's thread only. */
    final Map<GpuGate.Turn, ExecutorService> models = new ConcurrentHashMap<>();

    /**
     * Runs a batch call's yield point off this thread, on the turn's model's thread, one of its own, telling when it
     * has returned and how long it took.
     */
    CompletableFuture<Long> yieldingAt(GpuGate.Turn batch, java.util.function.BooleanSupplier stop) {
        var model = models.computeIfAbsent(batch, t -> {
            var e = Executors.newSingleThreadExecutor();
            closing.add(e::shutdownNow);   // a yield point still parked is interrupted
            return e;
        });
        return CompletableFuture.supplyAsync(() -> {
            long t0 = System.nanoTime();
            batch.yieldPoint(stop);
            return System.nanoTime() - t0;
        }, model);
    }

    /** A step of the batch call: its yield point on its model's thread, waited for. */
    void step(GpuGate.Turn batch) {
        try {
            yieldingAt(batch, () -> false).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static void awaitParked(GpuGate g) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!g.stats().batchParked() && !g.stats().backgroundParked()) {
            assertTrue(System.nanoTime() < deadline, "never parked: " + g.stats());
            Thread.sleep(5);
        }
    }

    @Test
    void theClassComesFromTheUse() {
        assertEquals(Priority.LIVE, GpuGate.priority(Capability.SPEECH));
        for (Capability c : List.of(Capability.IMAGE, Capability.IMAGE_EDIT, Capability.VIDEO, Capability.SONG, Capability.STEMS))
            assertEquals(Priority.BATCH, GpuGate.priority(c), c.name());
        for (Capability c : List.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK, Capability.TRANSCRIPTION,
                Capability.DETECTION, Capability.DECIDE, Capability.OCR, Capability.TRANSLATION, Capability.VISION))
            assertEquals(Priority.INTERACTIVE, GpuGate.priority(c), c.name());
    }

    /** Live and interactive work enter at once, whatever runs: batch work never holds them up. */
    @Test
    void onlyBatchWorkEverWaits() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var batch = g.enter(Priority.BATCH, "an image");
        var f = supplyOnItsOwn(() -> {
            try (var live = g.enter(Priority.LIVE, "a decode"); var chat = g.enter(Priority.INTERACTIVE, "a chat");
                 var live2 = g.enter(Priority.LIVE, "another decode")) {
                return g.stats();
            }
        });
        var s = f.get(1, TimeUnit.SECONDS);
        assertEquals(2, s.liveRunning());
        assertEquals(1, s.interactiveRunning());
        assertTrue(s.batchRunning());
        assertEquals("live", s.state());
        batch.close();
        assertEquals("idle", g.stats().state());
        assertEquals(new GpuGate.Stats("test", "idle", 0, 0, false, false, 0, false, false, 0, 2, 1, 1, 0, 0, 0,
                Duration.ZERO, Duration.ZERO, 0, new GpuGate.Job("an image", 0, 0, Duration.ZERO, Duration.ZERO, 0)),
                g.stats());
    }

    @Test
    void aBatchCallAloneNeverParks() {
        GpuGate g = gate(Duration.ZERO);
        try (var batch = g.enter(Priority.BATCH, "an image")) {
            long t0 = System.nanoTime();
            for (int i = 0; i < 100; i++) batch.yieldPoint(() -> false);
            assertTrue(System.nanoTime() - t0 < TimeUnit.MILLISECONDS.toNanos(100));
            assertEquals(0, g.stats().parks());
            assertEquals(Duration.ZERO, batch.waited());
        }
    }

    /**
     * A batch call parks at its yield point while live work runs, and goes on the linger after the last live call is
     * done, not at once: a decode's gap to the next is no room for a step.
     */
    @Test
    void batchParksWhileLiveWorkRunsAndResumesAfterTheLinger() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var batch = closed(g.enter(Priority.BATCH, "an image"));
        var live = g.enter(Priority.LIVE, "a decode");
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        assertEquals("live", g.stats().state());
        Thread.sleep(300);
        assertFalse(resumed.isDone(), "parked while live work runs");
        var again = g.enter(Priority.LIVE, "the next decode");
        live.close();
        Thread.sleep(300);
        assertFalse(resumed.isDone(), "one live call done, another running");
        long closedAt = System.nanoTime();
        again.close();
        assertEquals("batch parked", g.stats().state());
        resumed.get(5, TimeUnit.SECONDS);
        long after = System.nanoTime() - closedAt;
        assertTrue(after >= LINGER.toNanos() - TimeUnit.MILLISECONDS.toNanos(5), "went on " + after / 1e6 + " ms after the last");
        var s = g.stats();
        assertEquals(1, s.parks());
        assertTrue(s.parked().toMillis() >= 800, s.toString());
        assertEquals(s.parked(), s.longestPark());
        assertEquals(s.parked(), batch.waited(), "the call's own wait for the GPU");
        assertFalse(s.batchParked());
        assertEquals("batch", s.state());
    }

    /** Interactive work parks batch work as live work does. */
    @Test
    void batchParksForInteractiveWorkToo() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var batch = closed(g.enter(Priority.BATCH, "a song"));
        var chat = g.enter(Priority.INTERACTIVE, "a chat");
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        assertEquals("interactive", g.stats().state());
        chat.close();
        resumed.get(5, TimeUnit.SECONDS);
    }

    /** A batch call parked for maxPark while interactive work runs runs one step, then parks again for as long. */
    @Test
    void aLongParkRunsOneStepWhileInteractiveWorkRuns() throws Exception {
        GpuGate g = gate(Duration.ofMillis(400));
        var batch = closed(g.enter(Priority.BATCH, "an image"));
        try (var chat = g.enter(Priority.INTERACTIVE, "a long chat")) {
            long first = yieldingAt(batch, () -> false).get(5, TimeUnit.SECONDS);
            assertTrue(first >= TimeUnit.MILLISECONDS.toNanos(400), "parked " + first / 1e6 + " ms");
            assertEquals(1, g.stats().maxParkSteps());
            long second = yieldingAt(batch, () -> false).get(5, TimeUnit.SECONDS);
            assertTrue(second >= TimeUnit.MILLISECONDS.toNanos(400), "parked again, as long: " + second / 1e6 + " ms");
            assertEquals(2, g.stats().maxParkSteps());
            assertEquals(2, g.stats().parks());
            assertEquals(2, batch.job().maxParkSteps(), "the call's own");
        }
    }

    /** Never while live work runs: maxPark doesn't make live work share the GPU. It runs once live work is done. */
    @Test
    void aLongParkRunsNoStepWhileLiveWorkRuns() throws Exception {
        GpuGate g = gate(Duration.ofMillis(300));
        var batch = closed(g.enter(Priority.BATCH, "an image"));
        var chat = closed(g.enter(Priority.INTERACTIVE, "a chat"));
        var live = g.enter(Priority.LIVE, "dictation");
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        Thread.sleep(1000);
        assertFalse(resumed.isDone(), "parked past maxPark while live work runs");
        live.close();
        long took = resumed.get(5, TimeUnit.SECONDS);
        assertEquals(1, g.stats().maxParkSteps(), "let go for maxPark, though interactive work runs and in the linger");
        assertTrue(took >= TimeUnit.MILLISECONDS.toNanos(1000));
    }

    /** One batch call per device: the others wait, in the order they came, for its turn before they start. */
    @Test
    void oneBatchCallAtATimeInArrivalOrder() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var order = new CopyOnWriteArrayList<String>();
        var first = g.enter(Priority.BATCH, "a");
        List<CompletableFuture<Void>> others = new ArrayList<>();
        for (String name : List.of("b", "c")) {
            others.add(runOnItsOwn(() -> {
                try (var t = g.enter(Priority.BATCH, name)) {
                    order.add(name);
                    assertEquals(Priority.BATCH, t.priority());
                }
            }));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (g.stats().batchWaiting() < others.size()) {
                assertTrue(System.nanoTime() < deadline, "never queued");
                Thread.sleep(5);
            }
        }
        Thread.sleep(200);
        assertTrue(order.isEmpty(), "waited for the first");
        assertEquals(2, g.stats().batchWaiting());
        first.close();
        CompletableFuture.allOf(others.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("b", "c"), order);
        assertEquals(3, g.stats().batchTurns());
    }

    /**
     * Each call a test makes off its own thread gets a new thread, never one used before. The common pool has as few as
     * one thread on a small CI runner, and a gate test blocks several calls at once: there, a later call never started,
     * and a test waiting for it to queue waited for ever. Nor may a thread be reused: a call that hands its open turn
     * back leaves its thread holding it, and a later call on that thread would share the turn as a nested call.
     */
    static final ExecutorService CALLS = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon().factory());

    /** Runs a call on a thread of its own, see {@link #CALLS}. */
    static <T> CompletableFuture<T> supplyOnItsOwn(java.util.function.Supplier<T> call) {
        return CompletableFuture.supplyAsync(call, CALLS);
    }

    /** Runs a call on a thread of its own, see {@link #CALLS}. */
    static CompletableFuture<Void> runOnItsOwn(Runnable call) {
        return CompletableFuture.runAsync(call, CALLS);
    }

    /** Waits until the gate's queue for the batch turn holds this many calls. */
    static void awaitQueued(GpuGate g, int n) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (g.queued().size() < n) {
            assertTrue(System.nanoTime() < deadline, "never queued: " + g.stats());
            Thread.sleep(5);
        }
    }

    /**
     * Background calls wait for the batch turn after every batch call waiting, whenever those came; each class in
     * arrival order (#975).
     */
    @Test
    void backgroundCallsGetTheBatchTurnAfterTheBatchCallsWaiting() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var order = new CopyOnWriteArrayList<String>();
        var first = g.enter(Priority.BATCH, "a");
        List<CompletableFuture<Void>> others = new ArrayList<>();
        var calls = List.of(Map.entry("an index", Priority.BACKGROUND), Map.entry("b", Priority.BATCH),
                Map.entry("a backup's index", Priority.BACKGROUND), Map.entry("c", Priority.BATCH));
        for (var call : calls) {
            others.add(runOnItsOwn(() -> {
                try (var t = g.enter(call.getValue(), call.getKey())) {
                    order.add(call.getKey());
                    assertEquals(call.getValue(), t.priority());
                }
            }));
            awaitQueued(g, others.size());
        }
        assertEquals(List.of(Priority.BATCH, Priority.BATCH, Priority.BACKGROUND, Priority.BACKGROUND), g.queued());
        var s = g.stats();
        assertEquals(2, s.batchWaiting());
        assertEquals(2, s.backgroundWaiting());
        first.close();
        CompletableFuture.allOf(others.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("b", "c", "an index", "a backup's index"), order);
        assertEquals(3, g.stats().batchTurns());
        assertEquals(2, g.stats().backgroundTurns());
    }

    /**
     * A background call holds the batch turn, and the gate's stats say so: as batch work's, under background's own
     * names.
     */
    @Test
    void aBackgroundCallHoldsTheBatchTurn() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var index = closed(g.enter(Priority.BACKGROUND, "an index"));
        var s = g.stats();
        assertEquals("background", s.state());
        assertTrue(s.backgroundRunning());
        assertFalse(s.batchRunning());
        assertSame(index, g.batchTurn());
        var chat = g.enter(Priority.INTERACTIVE, "a chat");
        var resumed = yieldingAt(index, () -> false);
        awaitParked(g);
        s = g.stats();
        assertEquals("interactive", s.state());
        assertTrue(s.backgroundParked());
        assertFalse(s.batchParked());
        chat.close();
        resumed.get(5, TimeUnit.SECONDS);
        assertEquals(1, g.stats().yields());
    }

    /**
     * Background work has no bound: past maxPark while interactive work runs, it runs no step, as a batch call would;
     * it stays parked until the interactive work is done (#975).
     */
    @Test
    void aBackgroundCallTakesNoMaxParkStep() throws Exception {
        GpuGate g = gate(Duration.ofMillis(100));
        var index = closed(g.enter(Priority.BACKGROUND, "an index"));
        var chat = g.enter(Priority.INTERACTIVE, "a long chat");
        var resumed = yieldingAt(index, () -> false);
        awaitParked(g);
        Thread.sleep(800);
        assertFalse(resumed.isDone(), "parked for eight maxParks");
        assertEquals("interactive", g.stats().state());
        chat.close();
        long took = resumed.get(5, TimeUnit.SECONDS);
        assertTrue(took >= TimeUnit.MILLISECONDS.toNanos(800), took / 1e6 + " ms");
        assertEquals(0, g.stats().maxParkSteps());
        assertEquals(0, index.job().maxParkSteps());
    }

    /** Nor at its start: a background call entering while interactive work runs waits it out, maxPark or not. */
    @Test
    void aBackgroundCallParkedAtItsStartTakesNoMaxParkStep() throws Exception {
        GpuGate g = gate(Duration.ofMillis(100));
        var chat = g.enter(Priority.INTERACTIVE, "a long chat");
        var entered = supplyOnItsOwn(() -> g.enter(Priority.BACKGROUND, "an index"));
        awaitParked(g);
        Thread.sleep(500);
        assertFalse(entered.isDone(), "started past maxPark");
        chat.close();
        closed(entered.get(5, TimeUnit.SECONDS));
        assertEquals(0, g.stats().maxParkSteps());
    }

    /**
     * A background call parks at its next step for a batch call waiting, as for live or interactive work, and hands it
     * the batch turn; it takes the turn back once the batch call is done (#975). This replaces the rule that a
     * background call wasn't parked for batch work, under which the batch call waited for the whole background call.
     */
    @Test
    void aBackgroundCallParksAtItsNextStepForABatchCallWaiting() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var index = closed(g.enter(Priority.BACKGROUND, "an index"));
        var image = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "an image"));
        awaitQueued(g, 1);
        var resumed = yieldingAt(index, () -> false);
        var t = image.get(5, TimeUnit.SECONDS);
        assertSame(t, g.batchTurn());
        var s = g.stats();
        assertEquals("batch", s.state());
        assertTrue(s.batchRunning() && s.backgroundParked() && !s.backgroundRunning(), s.toString());
        Thread.sleep(100);
        assertFalse(resumed.isDone(), "the index ran beside the image");
        t.close();
        resumed.get(5, TimeUnit.SECONDS);
        assertSame(index, g.batchTurn());
        assertEquals("background", g.stats().state());
        assertEquals(1, index.job().yields());
        assertEquals(1, g.stats().backgroundTurns(), "the same turn, taken back");
    }

    /**
     * A background call parked for interactive work hands the batch turn to a batch call that comes meanwhile, at
     * once: the batch call doesn't wait for the background call, only for the interactive work, as any batch call does,
     * and runs first once that is done; the background call goes on after it (#975).
     */
    @Test
    void aParkedBackgroundCallHandsTheBatchTurnToABatchCall() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var index = closed(g.enter(Priority.BACKGROUND, "an index"));
        var chat = g.enter(Priority.INTERACTIVE, "a chat");
        var resumed = yieldingAt(index, () -> false);
        awaitParked(g);
        var image = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "an image"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!g.stats().batchParked()) {   // it took the turn, and parks at its start for the chat
            assertTrue(System.nanoTime() < deadline, "never took the turn: " + g.stats());
            Thread.sleep(5);
        }
        assertTrue(g.stats().backgroundParked() && !g.stats().backgroundRunning(), g.stats().toString());
        chat.close();
        var t = image.get(5, TimeUnit.SECONDS);
        assertSame(t, g.batchTurn());
        assertFalse(resumed.isDone(), "the index ran beside the image");
        t.close();
        resumed.get(5, TimeUnit.SECONDS);
        assertSame(index, g.batchTurn());
    }

    /** A batch call nested in a background one shares its turn, and so its class: it waits for no one, itself least. */
    @Test
    void aBatchCallNestedInABackgroundOneSharesItsTurn() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        try (var index = g.enter(Priority.BACKGROUND, "an index");
             var nested = g.enter(Priority.BATCH, "its thumbnail")) {
            assertEquals(Priority.BACKGROUND, nested.priority());
            assertSame(index, g.batchTurn());
            assertEquals(1, g.stats().backgroundTurns());
            assertEquals(0, g.stats().batchTurns());
        }
    }

    /** A batch call waiting for the batch turn gives up when told to stop, and leaves the queue. */
    @Test
    void aBatchCallWaitingItsTurnCanBeStopped() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var first = closed(g.enter(Priority.BATCH, "a"));
        var stop = new AtomicBoolean();
        var waiting = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "b", stop::get));
        Thread.sleep(200);
        stop.set(true);
        var e = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, e.getCause());
        assertEquals(0, g.stats().batchWaiting());
        first.close();
        try (var next = g.enter(Priority.BATCH, "c")) { assertTrue(g.stats().batchRunning()); }
    }

    /**
     * A stop check that throws while a batch call waits for the batch turn counts as a stop, as it does parked at its
     * start: the call gives up as a cancel and leaves the queue, so the next call isn't held behind it.
     */
    @Test
    void aStopCheckThatThrowsInTheQueueGivesUp() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var first = closed(g.enter(Priority.BATCH, "a"));
        var failing = new AtomicBoolean();
        var waiting = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "b", () -> {
            if (failing.get()) throw new IllegalStateException("the check failed");
            return false;
        }));
        awaitQueued(g, 1);
        failing.set(true);
        var e = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, e.getCause());
        assertEquals(0, g.stats().batchWaiting());
        first.close();
        try (var next = g.enter(Priority.BATCH, "c")) { assertTrue(g.stats().batchRunning()); }
    }

    /**
     * A batch call interrupted while it waits for the batch turn gives up as a cancel, keeps its interrupt, and leaves
     * the queue, so the next call isn't held behind it.
     */
    @Test
    void anInterruptedBatchCallWaitingItsTurnGivesUp() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var first = closed(g.enter(Priority.BATCH, "a"));
        var outcome = new CompletableFuture<Throwable>();
        var interrupted = new AtomicBoolean();
        Thread waiter = Thread.ofPlatform().start(() -> {
            try { g.enter(Priority.BATCH, "b").close(); outcome.complete(null); }
            catch (Throwable t) { interrupted.set(Thread.currentThread().isInterrupted()); outcome.complete(t); }
        });
        awaitQueued(g, 1);
        waiter.interrupt();
        assertInstanceOf(CancellationException.class, outcome.get(5, TimeUnit.SECONDS));
        assertTrue(interrupted.get(), "the interrupt kept");
        assertEquals(0, g.stats().batchWaiting());
        first.close();
        try (var next = g.enter(Priority.BATCH, "c")) { assertTrue(g.stats().batchRunning()); }
    }

    /** A batch call doesn't start while higher work runs: its start is a yield point too. */
    @Test
    void aBatchCallStartsParkedWhileHigherWorkRuns() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var live = g.enter(Priority.LIVE, "a decode");
        var started = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "an image"));
        Thread.sleep(300);
        assertFalse(started.isDone());
        live.close();
        var batch = closed(started.get(5, TimeUnit.SECONDS));
        assertTrue(batch.waited().toMillis() >= 300, batch.waited().toString());
    }

    /**
     * A batch call stopped while parked at its start gives up as a cancel and gives its turn back, as one stopped while
     * it waits for the batch turn does: its engine hasn't started, so a stop of the model (a provider's close) can't
     * reach it, and it would otherwise run whole once the live work is done.
     */
    @Test
    void aBatchCallStoppedWhileParkedAtItsStartGivesUp() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var live = closed(g.enter(Priority.LIVE, "a decode"));
        var stop = new AtomicBoolean();
        var started = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "an image", stop::get));
        awaitParked(g);
        stop.set(true);
        var e = assertThrows(ExecutionException.class, () -> started.get(5, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, e.getCause());
        assertFalse(g.stats().batchRunning(), "its turn given back");
        live.close();
    }

    /**
     * A batch call interrupted while parked at its start gives up as one interrupted in the queue does, keeps its
     * interrupt, and gives its turn back, rather than run whole beside the live work.
     */
    @Test
    void anInterruptedBatchCallParkedAtItsStartGivesUp() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var live = closed(g.enter(Priority.LIVE, "a decode"));
        var outcome = new CompletableFuture<Throwable>();
        var interrupted = new AtomicBoolean();
        Thread waiter = Thread.ofPlatform().start(() -> {
            try { g.enter(Priority.BATCH, "an image").close(); outcome.complete(null); }
            catch (Throwable t) { interrupted.set(Thread.currentThread().isInterrupted()); outcome.complete(t); }
        });
        awaitParked(g);
        waiter.interrupt();
        assertInstanceOf(CancellationException.class, outcome.get(5, TimeUnit.SECONDS));
        assertTrue(interrupted.get(), "the interrupt kept");
        assertFalse(g.stats().batchRunning(), "its turn given back");
        live.close();
    }

    /**
     * A batch call nested in another call on the same thread shares its turn: it doesn't wait for the batch turn its own
     * call holds, nor for the live call it is part of. A live call nested in a batch one is a live call of its own.
     */
    @Test
    void aNestedBatchCallSharesItsCallersTurn() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        runOnItsOwn(() -> {
            try (var outer = g.enter(Priority.BATCH, "a clip"); var inner = g.enter(Priority.BATCH, "its upscale")) {
                assertEquals(1, g.stats().batchTurns());
                try (var live = g.enter(Priority.LIVE, "a decode")) { assertEquals(1, g.stats().liveRunning()); }
                try (var again = g.enter(Priority.BATCH, "after it")) { assertEquals(1, g.stats().batchTurns(), "the outer's again"); }
            }
            try (var speech = g.enter(Priority.LIVE, "speech"); var image = g.enter(Priority.BATCH, "drawn for it")) {
                assertEquals(Priority.LIVE, image.priority(), "nested in live work: never parks behind itself");
            }
        }).get(5, TimeUnit.SECONDS);
        assertFalse(g.stats().batchRunning());
        assertEquals(1, g.stats().batchTurns());
    }

    /** A turn closed on another thread than the one that entered it isn't shared by that thread's next call. */
    @Test
    void aTurnClosedElsewhereIsNotSharedByTheNextCall() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var t = g.enter(Priority.BATCH, "a");
        runOnItsOwn(t::close).get(5, TimeUnit.SECONDS);
        try (var next = g.enter(Priority.BATCH, "b")) {
            assertEquals(2, g.stats().batchTurns(), "a turn of its own");
        }
    }

    /**
     * A background call parked at its start that handed the batch turn over, closed from another thread meanwhile (a
     * cancel), gives up once the park is over rather than start without a turn; the batch call keeps the turn (#975).
     */
    @Test
    void aBackgroundCallHandedOverAtItsStartAndClosedGivesUp() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var chat = g.enter(Priority.INTERACTIVE, "a chat");
        var index = supplyOnItsOwn(() -> g.enter(Priority.BACKGROUND, "an index"));
        awaitParked(g);
        var turn = g.batchTurn();
        var image = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "an image"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!g.stats().batchParked()) {   // it took the turn, and parks at its start for the chat
            assertTrue(System.nanoTime() < deadline, "never took the turn: " + g.stats());
            Thread.sleep(5);
        }
        assertEquals(GpuGate.State.HANDED_OVER, turn.state());
        runOnItsOwn(turn::close).get(5, TimeUnit.SECONDS);
        assertFalse(g.stats().backgroundParked(), g.stats().toString());
        chat.close();
        var e = assertThrows(ExecutionException.class, () -> index.get(5, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, e.getCause());
        var t = closed(image.get(5, TimeUnit.SECONDS));
        assertSame(t, g.batchTurn());
        assertEquals(0, turn.job().yieldPoints(), "no step ran");
    }

    /**
     * A call entering on the thread of a background call winding down (stopped while it had handed the batch turn to
     * a batch call) doesn't share its turn, which holds no batch turn: it waits for one of its own, as after a close,
     * rather than start new GPU work beside the batch call (#975).
     */
    @Test
    void aCallInAWindingDownOneTakesATurnOfItsOwn() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var index = closed(g.enter(Priority.BACKGROUND, "an index"));
        var image = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "an image"));
        awaitQueued(g, 1);
        index.yieldPoint(() -> true);   // on this thread, its model's: handed over, and stopped at once
        var t = closed(image.get(5, TimeUnit.SECONDS));
        assertSame(t, g.batchTurn());
        assertThrows(CancellationException.class, () -> g.enter(Priority.BATCH, "its thumbnail", () -> true),
                "it shared a turn that holds no batch turn");
        assertSame(t, g.batchTurn());
        t.close();
        try (var next = g.enter(Priority.BATCH, "its thumbnail")) {
            assertSame(next, g.batchTurn(), "a turn of its own");
        }
    }

    // ---- bound to a model's thread ----

    /** A call's checkpoint with no turn bound returns at once, even while live work has the process's GPU. */
    @Test
    void aCheckpointWithNoTurnIsNothing() throws Exception {
        var m = closed(new ModelThread("free", () -> {}));
        try (var live = GpuGate.of("0").enter(Priority.LIVE, "a decode")) {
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
        var batch = g.enter(Priority.BATCH, "an image");
        m.bindTurn(batch);
        var live2 = g.enter(Priority.LIVE, "the next decode");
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
        var batch = closed(g.enter(Priority.BATCH, "an image"));
        m.bindTurn(batch);
        try (var live = g.enter(Priority.LIVE, "a decode")) {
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
        var batch = closed(g.enter(Priority.BATCH, "an image"));
        m.bindTurn(batch);
        try (var live = g.enter(Priority.LIVE, "a decode")) {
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
        var batch = closed(g.enter(Priority.BATCH, "a song"));
        m.bindTurn(batch);
        try (var live = g.enter(Priority.LIVE, "a decode")) {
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
        var index = closed(g.enter(Priority.BACKGROUND, "an index"));
        m.bindTurn(index);
        var image = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "an image"));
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
        assertEquals(GpuGate.State.HANDED_OVER, index.state());
        modelThread.get(5, TimeUnit.SECONDS).interrupt();
        assertTrue(indexed.get(5, TimeUnit.SECONDS), "the call stopped, as for a stop");
        assertTrue(cancelled.get(), "its engine asked to cancel");
        assertEquals(List.of(1), steps, "a step ran beside the image");
        assertTrue(interrupted.get(), "the interrupt kept");
        assertEquals(GpuGate.State.WINDING_DOWN, index.state());
        assertSame(t, g.batchTurn());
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
        var batch = closed(g.enter(Priority.BATCH, "an image"));
        drawing.bindTurn(batch);
        var firstLive = g.enter(Priority.LIVE, "the first decode");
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
                    try (var live = g.enter(Priority.LIVE, "a decode")) {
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

    // ---- counting yields (#949) ----

    /** Captures what the gate logs, at every level, while it runs. */
    static List<String> logged(Runnable r) {
        var said = new CopyOnWriteArrayList<String>();
        var log = java.util.logging.Logger.getLogger(GpuGate.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord rec) {
                if (rec.getMessage().startsWith("GPU counted:")) said.add(rec.getLevel() + " " + rec.getMessage());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        var level = log.getLevel();
        log.setLevel(java.util.logging.Level.ALL);
        log.addHandler(h);
        try { r.run(); }
        finally {
            log.removeHandler(h);
            log.setLevel(level);
        }
        return said;
    }

    /**
     * A batch call counts its yield points, and the ones it parked at, with its longest park. Each yield is logged at
     * DEBUG with its step, and the call's summary at INFO when its turn closes, as the gate's last
     * job.
     */
    @Test
    void aCallCountsItsYieldsAndSaysThemWhenDone() {
        GpuGate g = new GpuGate("counted", LINGER, Duration.ZERO);
        var said = logged(() -> {
            try (var batch = g.enter(Priority.BATCH, "IMAGE:a test's")) {
                step(batch);
                try (var live = g.enter(Priority.LIVE, "a decode")) {
                    var resumed = yieldingAt(batch, () -> false);
                    awaitParked(g);
                    live.close();
                    resumed.get(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                step(batch);
                var job = batch.job();
                assertEquals(3, job.yieldPoints());
                assertEquals(1, job.yields());
                assertTrue(job.longestPark().toMillis() >= LINGER.toMillis() - 5, job.toString());
                assertEquals(job.waited(), job.longestPark(), "its one park");
                assertNull(g.stats().lastJob(), "not done");
            }
        });
        var last = g.stats().lastJob();
        assertNotNull(last);
        assertEquals(1, g.stats().yields());
        assertEquals(1, g.stats().parks());
        assertEquals(2, said.size(), said.toString());
        assertTrue(said.get(0).matches(
                "FINE GPU counted: IMAGE:a test's yielded at step 2 for live work, waited \\d+ ms"), said.get(0));
        assertEquals("INFO GPU counted: " + last.summary(), said.get(1));
    }

    /** The yield points of a call nested in another on its thread are the outer call's: they are its steps. */
    @Test
    void aNestedCallsYieldPointsAreItsOuterCalls() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        runOnItsOwn(() -> {
            try (var outer = g.enter(Priority.BATCH, "a clip")) {
                outer.yieldPoint(() -> false);
                try (var inner = g.enter(Priority.BATCH, "its upscale")) {
                    inner.yieldPoint(() -> false);
                    inner.yieldPoint(() -> false);
                    assertEquals(outer.job(), inner.job());
                }
                assertEquals(3, outer.job().yieldPoints());
            }
        }).get(5, TimeUnit.SECONDS);
        assertEquals("a clip", g.stats().lastJob().what(), "the outer's, closed once");
        assertEquals(3, g.stats().lastJob().yieldPoints());
    }

    /**
     * A park at a call's start isn't a yield: no step of it has run. It counts in the call's wait and longest park, and
     * the summary of a call that never yielded is only at DEBUG.
     */
    @Test
    void theParkAtACallsStartIsNoYield() throws Exception {
        GpuGate g = new GpuGate("counted", LINGER, Duration.ZERO);
        var said = logged(() -> {
            try {
                var live = g.enter(Priority.LIVE, "a decode");
                var started = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "IMAGE:a test's"));
                awaitParked(g);
                live.close();
                try (var batch = started.get(5, TimeUnit.SECONDS)) {
                    var job = batch.job();
                    assertEquals(0, job.yieldPoints());
                    assertEquals(0, job.yields());
                    assertTrue(job.longestPark().compareTo(Duration.ZERO) > 0, job.toString());
                    assertEquals(batch.waited(), job.waited());
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertEquals(1, g.stats().parks());
        assertEquals(0, g.stats().yields());
        assertEquals(List.of("FINE GPU counted: " + g.stats().lastJob().summary()), said);
    }

    /** A call that gave up waiting for the batch turn ran no job: the last job is still the one before. */
    @Test
    void aCallThatGaveUpWaitingIsNoJob() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var first = g.enter(Priority.BATCH, "a");
        var stop = new AtomicBoolean();
        var waiting = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "b", stop::get));
        awaitQueued(g, 1);
        stop.set(true);
        assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
        assertNull(g.stats().lastJob());
        first.close();
        assertEquals("a", g.stats().lastJob().what());
    }

    /**
     * A yield point after the turn closed, as when a cancel closes it from another thread while the engine winds down,
     * isn't one of the job's steps: the job, and the gate's last job, stay as they were at the close.
     */
    @Test
    void aYieldPointAfterTheCloseIsNotCounted() {
        GpuGate g = gate(Duration.ZERO);
        var batch = g.enter(Priority.BATCH, "an image");
        batch.yieldPoint(() -> false);
        batch.close();
        batch.yieldPoint(() -> false);
        assertEquals(1, batch.job().yieldPoints());
        assertEquals(batch.job(), g.stats().lastJob());
    }

    /**
     * A turn closed from another thread while its call is parked at a yield point (its engine still winding down): its
     * job is summed at the close, the park so far in it, and the rest of the park doesn't change it after.
     */
    @Test
    void aTurnClosedWhileParkedKeepsItsJob() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var batch = g.enter(Priority.BATCH, "an image");
        try (var live = g.enter(Priority.LIVE, "a decode")) {
            var resumed = yieldingAt(batch, () -> false);
            awaitParked(g);
            Thread.sleep(20);
            batch.close();
            var atClose = g.stats().lastJob();
            assertEquals(1, atClose.yields());
            assertTrue(atClose.longestPark().toMillis() >= 20, atClose.toString());
            assertEquals(atClose.waited(), atClose.longestPark(), "its one park");
            live.close();
            resumed.get(5, TimeUnit.SECONDS);
            assertEquals(atClose, batch.job());
            assertEquals(atClose, g.stats().lastJob());
        }
    }

    /** The summary says the figures, in seconds to a tenth, one of a kind singular. */
    @Test
    void aJobsSummary() {
        assertEquals("IMAGE:flux2-klein: 16 yield points, yielded 5×, waited 3.2 s (longest park 1.1 s), 0 maxPark "
                + "steps", new GpuGate.Job("IMAGE:flux2-klein", 16, 5, Duration.ofMillis(3210), Duration.ofMillis(1090),
                0).summary());
        assertEquals("VIDEO:ltx: 1 yield point, yielded 1×, waited 61.0 s (longest park 61.0 s), 1 maxPark step",
                new GpuGate.Job("VIDEO:ltx", 1, 1, Duration.ofSeconds(61), Duration.ofSeconds(61), 1).summary());
    }

    /** A park of a second or more is logged at INFO, with the step it parked after, as a slow render's reason. */
    @Test
    void aLongParkIsLoggedWithItsStep() {
        GpuGate g = new GpuGate("counted", Duration.ZERO, Duration.ZERO);
        var said = logged(() -> {
            try (var batch = g.enter(Priority.BATCH, "IMAGE:a test's")) {
                step(batch);
                var live = g.enter(Priority.LIVE, "a decode");
                var resumed = yieldingAt(batch, () -> false);
                awaitParked(g);
                Thread.sleep(1100);
                live.close();
                resumed.get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertEquals(2, said.size(), said.toString());
        assertTrue(said.get(0).matches("INFO GPU counted: IMAGE:a test's parked \\d+\\.\\d s at step 2 for live work"),
                said.get(0));
    }

    /** A long park at a call's start is logged at INFO too, with no step: none of the call's has run. */
    @Test
    void aLongParkAtTheStartIsLoggedWithNoStep() {
        GpuGate g = new GpuGate("counted", Duration.ZERO, Duration.ZERO);
        var said = logged(() -> {
            try {
                var live = g.enter(Priority.LIVE, "a decode");
                var started = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "IMAGE:a test's"));
                awaitParked(g);
                Thread.sleep(1100);
                live.close();
                started.get(5, TimeUnit.SECONDS).close();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertEquals(2, said.size(), said.toString());
        assertTrue(said.get(0).matches("INFO GPU counted: IMAGE:a test's parked \\d+\\.\\d s for live work"),
                said.get(0));
        assertEquals("FINE GPU counted: " + g.stats().lastJob().summary(), said.get(1), "it never yielded");
    }

    /**
     * A call stopped while parked at a yield point counts that yield, and its turn's close still gives its summary as
     * the last job.
     */
    @Test
    void aCallStoppedAtAYieldPointCountsIt() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var stop = new AtomicBoolean();
        try (var batch = g.enter(Priority.BATCH, "an image"); var live = g.enter(Priority.LIVE, "a decode")) {
            var resumed = yieldingAt(batch, stop::get);
            awaitParked(g);
            stop.set(true);
            batch.wake();
            resumed.get(5, TimeUnit.SECONDS);
            assertEquals(1, batch.job().yields());
        }
        assertEquals(1, g.stats().lastJob().yieldPoints());
        assertEquals(1, g.stats().lastJob().yields());
        assertEquals(1, g.stats().yields());
    }

    /**
     * A log handler that throws costs the line, not the call: a yield point never throws (it is an engine's upcall,
     * which would fail the call), and a turn's close still gives the turn back.
     */
    @Test
    void aThrowingLogHandlerCostsOnlyTheLine() throws Exception {
        GpuGate g = new GpuGate("throwing", Duration.ZERO, Duration.ZERO);
        var log = java.util.logging.Logger.getLogger(GpuGate.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord rec) {
                if (rec.getMessage().startsWith("GPU throwing:")) throw new IllegalStateException("a broken handler");
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        var level = log.getLevel();
        log.setLevel(java.util.logging.Level.ALL);
        log.addHandler(h);
        try {
            var batch = g.enter(Priority.BATCH, "an image");
            try (var live = g.enter(Priority.LIVE, "a decode")) {
                var resumed = yieldingAt(batch, () -> false);
                awaitParked(g);
                live.close();
                resumed.get(5, TimeUnit.SECONDS);   // its DEBUG line threw, and it returned all the same
            }
            assertDoesNotThrow(batch::close);       // its summary at INFO threw too
            assertEquals("idle", g.stats().state());
            assertEquals(1, g.stats().lastJob().yields());
        } finally {
            log.removeHandler(h);
            log.setLevel(level);
        }
    }

    /**
     * A park's line is logged outside the gate: a log handler that is slow (here, stuck) while it writes it doesn't hold
     * up a live call entering the gate meanwhile, which is the latency the yields are there to remove.
     */
    @Test
    void aSlowLogHandlerDoesNotHoldUpLiveWork() throws Exception {
        GpuGate g = new GpuGate("blocking", Duration.ZERO, Duration.ZERO);
        var log = java.util.logging.Logger.getLogger(GpuGate.class.getName());
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord rec) {
                if (!rec.getMessage().startsWith("GPU blocking: an image yielded")) return;
                writing.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        var level = log.getLevel();
        log.setLevel(java.util.logging.Level.ALL);
        log.addHandler(h);
        try (var batch = g.enter(Priority.BATCH, "an image")) {
            var live = g.enter(Priority.LIVE, "a decode");
            var resumed = yieldingAt(batch, () -> false);
            awaitParked(g);
            live.close();
            assertTrue(writing.await(5, TimeUnit.SECONDS), "the yield's line never came");
            // the next decode enters and is done while the yield's line is still being written
            runOnItsOwn(() -> g.enter(Priority.LIVE, "the next decode").close()).get(5, TimeUnit.SECONDS);
            release.countDown();
            resumed.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            log.removeHandler(h);
            log.setLevel(level);
        }
    }

    /**
     * A turn closed from another thread while parked, whose engine stays parked until its stop, doesn't take the parked
     * state with it when that park ends: the next call, parked at its start meanwhile, is still parked, and /health says
     * so (#982).
     */
    @Test
    void aClosedTurnsParkEndingLeavesTheNextCallParked() throws Exception {
        GpuGate g = new GpuGate("test", Duration.ofSeconds(30), Duration.ZERO);   // a linger that keeps both parked
        var first = g.enter(Priority.BATCH, "an image");
        var live = g.enter(Priority.LIVE, "a decode");
        var firstStop = new AtomicBoolean();
        var firstResumed = yieldingAt(first, firstStop::get);
        awaitParked(g);
        first.close();   // from another thread than the parked one, as a cancel does
        var nextStop = new AtomicBoolean();
        var next = supplyOnItsOwn(() -> g.enter(Priority.BATCH, "the next image", nextStop::get));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (g.batchTurn() == null || !g.stats().batchParked()) {
            assertTrue(System.nanoTime() < deadline, "the next call never parked: " + g.stats());
            Thread.sleep(5);
        }
        live.close();
        firstStop.set(true);
        first.wake();
        firstResumed.get(5, TimeUnit.SECONDS);   // the closed turn's park is over
        assertTrue(g.stats().batchParked(), "the next call is still parked: " + g.stats());
        assertEquals("batch parked", g.stats().state());
        nextStop.set(true);
        g.batchTurn().wake();
        var e = assertThrows(ExecutionException.class, () -> next.get(5, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, e.getCause());
    }

    /**
     * A linger or maxPark that isn't a number of milliseconds, 0 or more, falls back to the default, with a warning,
     * rather than making {@link GpuGate#of}, and with it every engine call, throw.
     */
    @Test
    void aBadLingerOrMaxParkFallsBackToTheDefault() {
        Duration d = GpuGate.DEFAULT_LINGER;
        assertEquals(d, GpuGate.millis("fornax.gpu.lingerMs", null, d));
        assertEquals(d, GpuGate.millis("fornax.gpu.lingerMs", " ", d));
        assertEquals(d, GpuGate.millis("fornax.gpu.lingerMs", "-1", d));
        assertEquals(d, GpuGate.millis("fornax.gpu.lingerMs", "300ms", d));
        assertEquals(Duration.ZERO, GpuGate.millis("fornax.gpu.maxParkMs", "0", d));
        assertEquals(Duration.ofMillis(250), GpuGate.millis("fornax.gpu.lingerMs", " 250 ", d));
    }
}
