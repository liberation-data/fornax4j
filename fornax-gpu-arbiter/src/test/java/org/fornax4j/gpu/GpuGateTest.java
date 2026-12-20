package org.fornax4j.gpu;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** The GPU gate with stand-in engines: threads that "compute" by waiting, each turn's yield points on a thread of its own. */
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

    static void awaitParked(GpuGate g) throws InterruptedException { GpuGateTesting.awaitParked(g); }

    /** Live and interactive work enter at once, whatever runs: batch work never holds them up. */
    @Test
    void onlyBatchWorkEverWaits() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var batch = g.enter(WorkClass.BATCH, "an image");
        var f = supplyOnItsOwn(() -> {
            try (var live = g.enter(WorkClass.LIVE, "a decode"); var chat = g.enter(WorkClass.INTERACTIVE, "a chat");
                 var live2 = g.enter(WorkClass.LIVE, "another decode")) {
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
        assertEquals(new GpuGate.Stats("test", "idle", 0, 0, 0, false, false, 0, false, false, 0, 2, 1, 1, 0, 0, 0,
                Duration.ZERO, Duration.ZERO, 0, 0,
                new GpuGate.Job("an image", 0, 0, Duration.ZERO, Duration.ZERO, 0, 0)),
                g.stats());
        // 0.4.5's constructors still compile, the figures added since 0 (#1045, #1097)
        assertEquals(g.stats(), new GpuGate.Stats("test", "idle", 0, 0, false, false, 0, false, false, 0, 2, 1, 1, 0,
                0, 0, Duration.ZERO, Duration.ZERO, 0,
                new GpuGate.Job("an image", 0, 0, Duration.ZERO, Duration.ZERO, 0)));
    }

    @Test
    void aBatchCallAloneNeverParks() {
        GpuGate g = gate(Duration.ZERO);
        try (var batch = g.enter(WorkClass.BATCH, "an image")) {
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
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        var live = g.enter(WorkClass.LIVE, "a decode");
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        assertEquals("live", g.stats().state());
        Thread.sleep(300);
        assertFalse(resumed.isDone(), "parked while live work runs");
        var again = g.enter(WorkClass.LIVE, "the next decode");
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

    /** A live turn held for {@code ms} on a thread of its own, entered by the time this returns. */
    void liveFor(GpuGate g, long ms) throws Exception {
        var entered = new CompletableFuture<Void>();
        runOnItsOwn(() -> {
            try (var live = g.enter(WorkClass.LIVE, "a decode")) {
                entered.complete(null);
                Thread.sleep(ms);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        entered.get(5, TimeUnit.SECONDS);
    }

    /**
     * A call's job counts its own parks, at its start and at its steps, and the time in them, apart from its wait for
     * the batch turn, which {@code waited} has as well: what a server's request line says of it (#1086). A call that
     * never parked has none.
     */
    @Test
    void aJobCountsItsParksAndTheirTimeApartFromItsWaitForTheBatchTurn() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        try (var alone = g.enter(WorkClass.BATCH, "alone")) {
            step(alone);
            step(alone);
            assertEquals(0, alone.job().parks());
            assertEquals(Duration.ZERO, alone.job().parked());
        }

        var first = g.enter(WorkClass.BATCH, "first");
        var second = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "second"));
        awaitQueued(g, 1);
        Thread.sleep(200);                 // waits for the batch turn: no park
        liveFor(g, 100);
        first.close();                     // it takes the turn, and parks at its start for the live call
        var batch = closed(second.get(5, TimeUnit.SECONDS));
        liveFor(g, 100);
        step(batch);                       // and at its step
        step(batch);                       // no park
        liveFor(g, 100);
        step(batch);                       // and at this one

        var job = batch.job();
        assertEquals(3, job.parks(), job.toString());
        assertEquals(2, job.yields(), "two of them at its steps");
        long floor = (100 + LINGER.toMillis()) / 2;   // a live call's time left, then the linger: loosely
        assertTrue(job.parked().toMillis() >= 3 * floor, job.toString());
        assertTrue(job.waited().minus(job.parked()).toMillis() >= 150, "its wait for the batch turn isn't a park: " + job);
        batch.close();
        assertEquals(job.parks(), batch.job().parks(), "kept once closed");
        assertEquals(job.parked(), batch.job().parked());
    }

    /** Interactive work parks batch work as live work does. */
    @Test
    void batchParksForInteractiveWorkToo() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var batch = closed(g.enter(WorkClass.BATCH, "a song"));
        var chat = g.enter(WorkClass.INTERACTIVE, "a chat");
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
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        try (var chat = g.enter(WorkClass.INTERACTIVE, "a long chat")) {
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
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        var chat = closed(g.enter(WorkClass.INTERACTIVE, "a chat"));
        var live = g.enter(WorkClass.LIVE, "dictation");
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        Thread.sleep(1000);
        assertFalse(resumed.isDone(), "parked past maxPark while live work runs");
        live.close();
        long took = resumed.get(5, TimeUnit.SECONDS);
        assertEquals(1, g.stats().maxParkSteps(), "let go for maxPark, though interactive work runs and in the linger");
        assertTrue(took >= TimeUnit.MILLISECONDS.toNanos(1000));
    }

    // ---- the starvation bound (#1045) ----

    /** The starvation window of the bound's tests: a call parked more than half of it, 500 ms, is starved. */
    static final Duration WINDOW = Duration.ofSeconds(1);

    /** A gate with this linger and starvation window, its maxPark a minute: out of the way of the tests below. */
    static GpuGate starving(String device, Duration linger, Duration window) {
        return new GpuGate(device, linger, Duration.ofSeconds(60), window);
    }

    /**
     * Steady higher work, as back-to-back chat completions or decodes make it: a call of this class for {@code busy},
     * the next {@code gap} after it, far inside the linger, so batch work never goes on for the linger, until stopped.
     * An interactive call streams from the start, past its first output ({@link GpuGate.Turn#firstOutput}): a long
     * completion, most of whose time is its answer's, as #1045's were.
     */
    static CompletableFuture<Void> steady(GpuGate g, WorkClass priority, Duration busy, Duration gap,
                                          AtomicBoolean stop) {
        return runOnItsOwn(() -> {
            try {
                while (!stop.get()) {
                    try (var t = g.enter(priority, "steady")) {
                        t.firstOutput();   // nothing for a live call
                        Thread.sleep(busy);
                    }
                    Thread.sleep(gap);
                }
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
    }

    /** A batch call's job once done, and how long it took from entering the gate. */
    record Ran(GpuGate.Job job, long nanos) {}

    /** A batch call of {@code steps} steps of {@code step} each, on a thread of its own, a yield point after each. */
    static CompletableFuture<Ran> batchJob(GpuGate g, int steps, Duration step) {
        return supplyOnItsOwn(() -> {
            long t0 = System.nanoTime();
            var batch = g.enter(WorkClass.BATCH, "IMAGE:a starved one");
            try (batch) {
                for (int i = 0; i < steps; i++) {
                    Thread.sleep(step);
                    batch.yieldPoint(() -> false);
                }
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return new Ran(batch.job(), System.nanoTime() - t0);
        });
    }

    /**
     * Under steady live work that never lets the linger lapse, a batch call still finishes, in bounded time: starved,
     * its steps go in the gaps between live calls, and it gets about half the device's time, where maxPark alone gave
     * it one step a minute (#1045).
     */
    @Test
    void aBatchCallStarvedByLiveWorkStillFinishes() throws Exception {
        assertAStarvedCallFinishes(WorkClass.LIVE);
    }

    /** The same under steady interactive work: a park for it counts as for live work, and it doesn't hold a step. */
    @Test
    void aBatchCallStarvedByInteractiveWorkStillFinishes() throws Exception {
        assertAStarvedCallFinishes(WorkClass.INTERACTIVE);
    }

    /**
     * The stated bound, with R the call's run time alone (steps × step) and W the window: in any window its parks take
     * at most W/2, plus the higher call running when that half came due, and a little for the threads to wake; so it
     * ends within 2R + W, and a margin for that, rather than in steps × maxPark.
     */
    void assertAStarvedCallFinishes(WorkClass higher) throws Exception {
        GpuGate g = starving("test", LINGER, WINDOW);
        Duration busy = Duration.ofMillis(30), gap = Duration.ofMillis(20), step = Duration.ofMillis(50);
        int steps = 10;
        // a thread's wake, and a step's or a call's sleep running over, on a loaded test machine: wide, as every
        // bound below is still far under a step per maxPark, a minute
        long wake = TimeUnit.MILLISECONDS.toNanos(200);
        var stop = new AtomicBoolean();
        var load = steady(g, higher, busy, gap, stop);
        try {
            Thread.sleep(100);   // the load under way: the call parks at its start
            Ran ran = batchJob(g, steps, step).get(30, TimeUnit.SECONDS);
            var job = ran.job();
            long run = steps * step.toNanos(), window = WINDOW.toNanos(), parked = job.waited().toNanos();
            long share = (ran.nanos() / window + 1) * (window / 2 + busy.toNanos() + wake);
            assertTrue(parked <= share, "parked " + parked / 1e6 + " ms in " + ran.nanos() / 1e6
                    + " ms, more than half of each window and a call: " + job);
            long bound = 2 * run + window + steps * (busy.toNanos() + wake);
            assertTrue(ran.nanos() <= bound, "took " + ran.nanos() / 1e6 + " ms, over " + bound / 1e6 + " ms: " + job);
            assertTrue(job.starvedSteps() > 0, job.toString());
            assertTrue(job.starvedSteps() <= job.yields() + 1, "a step at most per park: " + job);
            assertEquals(0, job.maxParkSteps(), "the starvation bound, not maxPark: " + job);
            assertEquals(job.starvedSteps(), g.stats().starvedSteps());
            assertTrue(job.longestPark().toNanos() <= window / 2 + busy.toNanos() + wake, job.toString());
            // its parks, at its start and its steps: each starved step ended one (#1086)
            assertTrue(job.parks() - job.yields() <= 1 && job.parks() >= job.yields(), "at its steps, and its start: " + job);
            assertTrue(job.parks() >= job.starvedSteps(), job.toString());
            assertEquals(job.waited(), job.parked(), "alone in the batch queue, all of its wait was parked: " + job);
        } finally {
            stop.set(true);
            load.get(5, TimeUnit.SECONDS);
        }
    }

    /** One of several interactive callers: its calls done, and the longest it took to enter one. */
    record Caller(AtomicLong calls, AtomicLong worstEnter) {
        Caller() { this(new AtomicLong(), new AtomicLong()); }
    }

    /**
     * Several interactive callers at once, as several long chats sent with no priority are (#1045's case, with
     * gpt-oss-20b chats beside an image): each caller's calls back to back, {@code gap} apart, far inside the linger,
     * and the callers' starts staggered, so their calls overlap and the device is never free of interactive work. Each
     * call streams from its start ({@link GpuGate.Turn#firstOutput}), as a long completion does for most of its time.
     */
    static List<CompletableFuture<Void>> overlapping(GpuGate g, List<Caller> callers, Duration busy, Duration gap,
                                                     Duration stagger, AtomicBoolean stop) {
        List<CompletableFuture<Void>> running = new ArrayList<>();
        for (int i = 0; i < callers.size(); i++) {
            var c = callers.get(i);
            long offset = i * stagger.toMillis();
            running.add(runOnItsOwn(() -> {
                try {
                    Thread.sleep(offset);
                    while (!stop.get()) {
                        long t0 = System.nanoTime();
                        try (var t = g.enter(WorkClass.INTERACTIVE, "a chat")) {
                            c.worstEnter().accumulateAndGet(System.nanoTime() - t0, Math::max);
                            t.firstOutput();   // a long completion streaming, past its prompt's read
                            Thread.sleep(busy);
                        }
                        c.calls().incrementAndGet();
                        Thread.sleep(gap);
                    }
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }));
        }
        return running;
    }

    /**
     * Four interactive callers whose calls overlap throughout (#1045's case: long chats beside an image job), and a
     * live call that comes mid-way: the batch call still finishes within the documented bound, about twice its time
     * alone plus one window (plus the live call, which holds its step), by starved steps; maxPark plays no part; the
     * interactive callers are never held up by it, each going on with its calls, entering at once; and the live call
     * enters at once and goes first, the batch call running no step while it runs.
     */
    @Test
    void aBatchCallFinishesBesideSeveralOverlappingInteractiveCallers() throws Exception {
        GpuGate g = starving("test", LINGER, WINDOW);
        // each caller's calls 150 ms, 30 ms apart, the four 45 ms apart: three or four running at any time, and no gap
        // anywhere near the linger, 200 ms
        Duration busy = Duration.ofMillis(150), gap = Duration.ofMillis(30), stagger = Duration.ofMillis(45);
        Duration step = Duration.ofMillis(50), liveHold = Duration.ofMillis(400);
        int steps = 20;
        long entering = TimeUnit.MILLISECONDS.toNanos(250);   // a loaded machine's scheduling, as elsewhere here
        List<Caller> callers = List.of(new Caller(), new Caller(), new Caller(), new Caller());
        var stop = new AtomicBoolean();
        var load = overlapping(g, callers, busy, gap, stagger, stop);
        var turn = new AtomicReference<GpuGate.Turn>();
        try {
            Thread.sleep(300);   // all four under way: the call parks at its start
            long[] before = callers.stream().mapToLong(c -> c.calls().get()).toArray();
            var job = supplyOnItsOwn(() -> {
                long t0 = System.nanoTime(), stepping = 0;
                var batch = g.enter(WorkClass.BATCH, "IMAGE:beside chats");
                turn.set(batch);
                try (batch) {
                    for (int i = 0; i < steps; i++) {
                        long s0 = System.nanoTime();
                        Thread.sleep(step);
                        stepping += System.nanoTime() - s0;   // its time alone, as this machine runs it now
                        batch.yieldPoint(() -> false);
                    }
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return new long[] {System.nanoTime() - t0, stepping};
            });

            // a live call mid-way, once the call is past its first starved spell: it enters at once and goes first
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (turn.get() == null || turn.get().job().yieldPoints() < 5) {
                assertTrue(System.nanoTime() < deadline, "never got to step 5: " + g.stats());
                Thread.sleep(5);
            }
            long t0 = System.nanoTime();
            var live = g.enter(WorkClass.LIVE, "a voice turn");
            long liveEnter = System.nanoTime() - t0;
            try {
                awaitParked(g);   // its step under way when the live call came runs beside it; at the boundary it parks
                long at = turn.get().job().yieldPoints();
                Thread.sleep(liveHold.minus(Duration.ofMillis(100)));
                assertTrue(g.stats().batchParked(), "parked while the live call runs: " + g.stats());
                assertEquals(at, turn.get().job().yieldPoints(), "no step while a live call runs, starved or not");
            } finally {
                live.close();
            }
            assertTrue(liveEnter < entering, "the live call waited " + liveEnter / 1e6 + " ms to enter");

            long[] took = job.get(30, TimeUnit.SECONDS);
            var done = turn.get().job();
            long ran = took[0], run = took[1], window = WINDOW.toNanos();
            // the documented bound, 2R + W, the live call's hold on top, and a second for the threads' wakes
            long bound = 2 * run + window + liveHold.toNanos() + TimeUnit.SECONDS.toNanos(1);
            assertTrue(ran <= bound, "took " + ran / 1e6 + " ms, over " + bound / 1e6 + " ms (" + run / 1e6
                    + " ms alone): " + done);
            assertTrue(done.starvedSteps() > 0, done.toString());
            assertEquals(0, done.maxParkSteps(), "the starvation bound, not maxPark: " + done);
            assertEquals(done.starvedSteps(), g.stats().starvedSteps());
            assertEquals(steps, done.yieldPoints(), done.toString());

            // nor are the interactive callers held up: each went on with its calls throughout, entering at once
            for (int i = 0; i < callers.size(); i++) {
                var c = callers.get(i);
                long calls = c.calls().get() - before[i];
                assertTrue(calls >= ran / (busy.plus(gap).toNanos() * 2), "caller " + i + " made " + calls
                        + " calls in " + ran / 1e6 + " ms");
                assertTrue(c.worstEnter().get() < entering, "caller " + i + " waited " + c.worstEnter().get() / 1e6
                        + " ms to enter");
            }
        } finally {
            stop.set(true);
            for (var f : load) f.get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Live work goes first at a starved call's step boundary, and runs beside its step rather than behind it: a live
     * call running when the step comes due holds it until done (then it goes at once, not after the linger); one that
     * comes while the step runs enters at once, the gate's own lock its only wait, and both run on the device.
     */
    @Test
    void liveWorkGoesFirstAtAStarvedStepAndBesideIt() throws Exception {
        long linger = TimeUnit.SECONDS.toNanos(1);
        GpuGate g = starving("test", Duration.ofNanos(linger), Duration.ofMillis(400));   // starved at 200 ms parked
        var batch = closed(g.enter(WorkClass.BATCH, "IMAGE:klein"));
        step(batch);
        var live = g.enter(WorkClass.LIVE, "a voice turn");
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        Thread.sleep(500);
        assertFalse(resumed.isDone(), "starved, but a live call runs at its step boundary, and goes first");
        long closedAt = System.nanoTime();
        live.close();
        resumed.get(5, TimeUnit.SECONDS);
        long after = System.nanoTime() - closedAt;
        assertTrue(after < linger / 2, "went on " + after / 1e6 + " ms after the live call, not after the linger");
        assertEquals(1, g.stats().starvedSteps());

        // its step runs now: live calls that come meanwhile enter at once, beside it
        long worst = 0;
        for (int i = 0; i < 100; i++) {
            long t0 = System.nanoTime();
            var next = g.enter(WorkClass.LIVE, "the next voice turn");
            worst = Math.max(worst, System.nanoTime() - t0);
            var s = g.stats();
            assertTrue(s.batchRunning() && !s.batchParked() && s.liveRunning() == 1, "both on the device: " + s);
            next.close();
        }
        // a live call held behind the step would wait for ever, as the step ends only at the next yield point below:
        // so the bound is only for a loaded machine's scheduling, and wide
        assertTrue(worst < TimeUnit.MILLISECONDS.toNanos(250), "a live call waited " + worst / 1e6 + " ms to enter");

        // and at its next step boundary, a live call running goes first again
        var turn = g.enter(WorkClass.LIVE, "a voice turn");
        var again = yieldingAt(batch, () -> false);
        awaitParked(g);
        Thread.sleep(200);
        assertFalse(again.isDone(), "a live call at the boundary goes first, starved or not");
        closedAt = System.nanoTime();
        turn.close();
        again.get(5, TimeUnit.SECONDS);
        after = System.nanoTime() - closedAt;
        assertTrue(after < linger / 2, "still starved: went on " + after / 1e6 + " ms after the live call");
        assertEquals(2, batch.job().starvedSteps());
        assertEquals(0, batch.job().maxParkSteps());
    }

    /**
     * No change for a call that isn't starved: an occasional live call parks it until the linger after it, as ever, and
     * the bound never kicks in.
     */
    @Test
    void anOccasionalLiveCallParksABatchCallAsBefore() throws Exception {
        // starved only at 2 s parked, far over this park's 300 ms, so a slow machine doesn't starve it
        GpuGate g = starving("test", LINGER, Duration.ofSeconds(4));
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        step(batch);
        var live = g.enter(WorkClass.LIVE, "a decode");
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        Thread.sleep(100);
        long closedAt = System.nanoTime();
        live.close();
        resumed.get(5, TimeUnit.SECONDS);
        long after = System.nanoTime() - closedAt;
        assertTrue(after >= LINGER.toNanos() - TimeUnit.MILLISECONDS.toNanos(5), "went on " + after / 1e6
                + " ms after the live call, inside the linger");
        for (int i = 0; i < 5; i++) step(batch);
        var job = batch.job();
        assertEquals(1, job.yields());
        assertEquals(0, job.starvedSteps(), job.toString());
        assertEquals(0, g.stats().starvedSteps());
    }

    /**
     * The window slides: once a starved spell's parks have left it, the call parks as before, an occasional live call
     * holding it until the linger after it, rather than staying starved for the rest of its life.
     */
    @Test
    void aStarvedSpellLeavesTheWindow() throws Exception {
        GpuGate g = starving("test", LINGER, WINDOW);   // starved at 500 ms parked
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        step(batch);
        var chat = g.enter(WorkClass.INTERACTIVE, "a long chat");
        chat.firstOutput();   // streaming: it doesn't hold a starved step
        yieldingAt(batch, () -> false).get(5, TimeUnit.SECONDS);   // starved at half the window
        chat.close();
        assertEquals(1, batch.job().starvedSteps(), batch.job().toString());

        Thread.sleep(WINDOW.toMillis() + 200);   // running free, its park out of the window
        var live = g.enter(WorkClass.LIVE, "a decode");
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        Thread.sleep(50);
        long closedAt = System.nanoTime();
        live.close();
        resumed.get(5, TimeUnit.SECONDS);
        long after = System.nanoTime() - closedAt;
        assertTrue(after >= LINGER.toNanos() - TimeUnit.MILLISECONDS.toNanos(5), "went on " + after / 1e6
                + " ms after the live call, inside the linger: still starved");
        assertEquals(1, batch.job().starvedSteps(), batch.job().toString());
    }

    /**
     * Background work has no bound: a background call kept parked by interactive work for four windows runs no step,
     * where a batch call would have run one at half a window.
     */
    @Test
    void aBackgroundCallIsNeverStarved() throws Exception {
        GpuGate g = starving("test", LINGER, Duration.ofMillis(200));
        var index = closed(g.enter(WorkClass.BACKGROUND, "an index"));
        step(index);
        var chat = g.enter(WorkClass.INTERACTIVE, "a long chat");
        chat.firstOutput();   // streaming, so not what holds it
        var resumed = yieldingAt(index, () -> false);
        awaitParked(g);
        Thread.sleep(800);
        assertFalse(resumed.isDone(), "background work stays parked for as long as higher work runs");
        chat.close();
        resumed.get(5, TimeUnit.SECONDS);
        assertEquals(0, index.job().starvedSteps());
        assertEquals(0, g.stats().starvedSteps());
    }

    /** A window of zero turns the bound off: a batch call parked for four of what would be windows runs no step. */
    @Test
    void aZeroWindowTurnsTheBoundOff() throws Exception {
        GpuGate g = starving("test", LINGER, Duration.ZERO);
        var batch = closed(g.enter(WorkClass.BATCH, "an image"));
        step(batch);
        var chat = g.enter(WorkClass.INTERACTIVE, "a long chat");
        chat.firstOutput();   // streaming, so not what holds it
        var resumed = yieldingAt(batch, () -> false);
        awaitParked(g);
        Thread.sleep(800);
        assertFalse(resumed.isDone(), "no bound but maxPark, a minute");
        chat.close();
        resumed.get(5, TimeUnit.SECONDS);
        assertEquals(0, batch.job().starvedSteps());
    }

    // ---- before an interactive call's first output (#1097) ----

    /** A clock a test moves on by hand: the gate's time, in nanoseconds. */
    static final class FakeClock implements java.util.function.LongSupplier {
        final AtomicLong nanos = new AtomicLong(System.nanoTime());

        @Override public long getAsLong() { return nanos.get(); }

        /** Moves it on, and wakes the gate's waiters to look at it. */
        void advance(GpuGate g, Duration d) {
            nanos.addAndGet(d.toNanos());
            synchronized (g) { g.notifyAll(); }
        }
    }

    /**
     * A gate on a fake clock, with the default window and {@link GpuGate#FIRST_OUTPUT_CEILING}, its linger and maxPark
     * zero: higher work running is all that parks a call, and only the starvation bound ends a park while it runs.
     */
    static GpuGate onFakeTime(String device, FakeClock clock) {
        return new GpuGate(device, Duration.ZERO, Duration.ZERO, GpuGate.DEFAULT_STARVE_WINDOW,
                GpuGate.FIRST_OUTPUT_CEILING, clock);
    }

    /** Waits until the batch call is held, starved, for an interactive call's first output, failing after 10 s. */
    static void awaitHeld(GpuGate.Turn batch) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!batch.heldForFirstOutput()) {
            assertTrue(System.nanoTime() < deadline, "never held for a first output: " + batch.job());
            Thread.sleep(5);
        }
    }

    /** Long enough for a parked thread to look at the clock again (it does within 100 ms) and not move. */
    static final long SETTLE_MS = 300;

    /**
     * One cold chat beside a picture: starved, the picture's step waits while the chat reads its prompt, and runs as
     * soon as the chat's first token comes. After that it is as in #1045: the next park, still starved, ends at once
     * though the chat runs on.
     */
    @Test
    void aStarvedStepWaitsForAColdChatsFirstToken() throws Exception {
        var clock = new FakeClock();
        GpuGate g = onFakeTime("counted", clock);
        var said = logged(() -> {
            try {
                var batch = closed(g.enter(WorkClass.BATCH, "IMAGE:klein"));
                step(batch);
                var chat = g.enter(WorkClass.INTERACTIVE, "a cold chat");
                assertEquals(1, g.stats().interactiveReading(), "reading until its first output");
                var resumed = yieldingAt(batch, () -> false);
                awaitParked(g);
                clock.advance(g, Duration.ofSeconds(31));   // starved: parked 31 s of the last 60
                awaitHeld(batch);
                clock.advance(g, Duration.ofSeconds(30));   // held 30 s, under the ceiling
                Thread.sleep(SETTLE_MS);
                assertFalse(resumed.isDone(), "no starved step while the chat reads its prompt");
                assertEquals(0, g.stats().starvedSteps());

                chat.firstOutput();   // its first token
                resumed.get(5, TimeUnit.SECONDS);
                assertEquals(1, batch.job().starvedSteps(), batch.job().toString());
                var s = g.stats();
                assertEquals(1, s.interactiveRunning(), "the chat streams on: " + s);
                assertEquals(0, s.interactiveReading(), s.toString());

                // after its first token, as #1045's bound: starved still, its next park ends at once
                yieldingAt(batch, () -> false).get(5, TimeUnit.SECONDS);
                assertEquals(2, batch.job().starvedSteps(), batch.job().toString());
                assertFalse(batch.heldForFirstOutput());
                chat.close();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertTrue(said.stream().anyMatch(l -> l.matches("INFO GPU counted: IMAGE:klein parked 61\\.0 s at step 2 for"
                + " interactive work; starved, parked 60\\.0 s of the last 60\\.0 s, held 30\\.0 s for interactive work"
                + " before its first output, it runs its next step")), said.toString());
    }

    /**
     * Cold chats that overlap so that one is always reading its prompt (the next comes before the last one's first
     * token) can't starve a picture: one step runs at {@link GpuGate#FIRST_OUTPUT_CEILING} past the moment it would
     * have run, and only one; the next waits again, up to the ceiling.
     */
    @Test
    void overlappingColdChatsLetAStepGoAtTheCeiling() throws Exception {
        var clock = new FakeClock();
        GpuGate g = onFakeTime("counted", clock);
        List<GpuGate.Turn> chats = new ArrayList<>();
        var said = logged(() -> {
            try {
                var batch = closed(g.enter(WorkClass.BATCH, "IMAGE:klein"));
                step(batch);
                chats.add(g.enter(WorkClass.INTERACTIVE, "chat 0"));
                var resumed = yieldingAt(batch, () -> false);
                awaitParked(g);
                clock.advance(g, Duration.ofSeconds(31));
                awaitHeld(batch);   // from here, the ceiling: 60 s
                // hand over hand: the next chat comes while the last one reads, which then streams, and ends later
                for (int i = 1; i <= 3; i++) {
                    chats.add(g.enter(WorkClass.INTERACTIVE, "chat " + i));
                    chats.get(i - 1).firstOutput();
                    if (i >= 2) chats.get(i - 2).close();
                    clock.advance(g, Duration.ofSeconds(i < 3 ? 20 : 19));
                    assertTrue(g.stats().interactiveReading() >= 1, "always one reading: " + g.stats());
                }
                Thread.sleep(SETTLE_MS);   // 59 s held
                assertFalse(resumed.isDone(), "held under the ceiling");
                assertEquals(0, g.stats().starvedSteps());
                clock.advance(g, Duration.ofSeconds(1));   // the ceiling
                resumed.get(5, TimeUnit.SECONDS);
                assertEquals(1, batch.job().starvedSteps(), batch.job().toString());

                // one step only: the next parks, starved, and is held again, for up to the ceiling again
                var again = yieldingAt(batch, () -> false);
                awaitHeld(batch);
                clock.advance(g, Duration.ofSeconds(59));
                chats.add(g.enter(WorkClass.INTERACTIVE, "chat 4"));
                chats.get(3).firstOutput();
                chats.get(2).close();
                Thread.sleep(SETTLE_MS);
                assertFalse(again.isDone(), "the next step waits again");
                assertEquals(1, g.stats().starvedSteps());
                clock.advance(g, Duration.ofSeconds(1));
                again.get(5, TimeUnit.SECONDS);
                assertEquals(2, batch.job().starvedSteps(), batch.job().toString());
                assertEquals(0, batch.job().maxParkSteps(), batch.job().toString());
            } catch (Exception e) {
                throw new AssertionError(e);
            } finally {
                chats.forEach(GpuGate.Turn::close);
            }
        });
        String held = ", held 60.0 s for interactive work before its first output, it runs its next step";
        assertEquals(2, said.stream().filter(l -> l.contains(held)).count(), said.toString());
    }

    /**
     * #1045's case, a long completion streaming beside a picture, is as before: the chat reads its prompt, then
     * streams, and the picture's park, starved later, ends at once, never held.
     */
    @Test
    void aLongCompletionStreamingHoldsNoStarvedStep() throws Exception {
        var clock = new FakeClock();
        GpuGate g = onFakeTime("fake", clock);
        var batch = closed(g.enter(WorkClass.BATCH, "IMAGE:klein"));
        step(batch);
        try (var chat = g.enter(WorkClass.INTERACTIVE, "a long completion")) {
            var resumed = yieldingAt(batch, () -> false);
            awaitParked(g);
            clock.advance(g, Duration.ofSeconds(5));
            chat.firstOutput();   // its prompt read in 5 s; it streams for minutes
            clock.advance(g, Duration.ofSeconds(25));
            Thread.sleep(SETTLE_MS);
            assertFalse(resumed.isDone(), "parked 30 s: not starved yet");
            clock.advance(g, Duration.ofSeconds(1));
            resumed.get(5, TimeUnit.SECONDS);
            for (int i = 0; i < 5; i++) yieldingAt(batch, () -> false).get(5, TimeUnit.SECONDS);   // each at once
            assertEquals(6, batch.job().starvedSteps(), batch.job().toString());
            assertFalse(batch.heldForFirstOutput());
        }
    }

    /**
     * Live work still goes first: held at the ceiling, a starved step still waits for a live call running, and goes
     * once it is done.
     */
    @Test
    void theCeilingLetsNoStepPastLiveWork() throws Exception {
        var clock = new FakeClock();
        GpuGate g = onFakeTime("fake", clock);
        var batch = closed(g.enter(WorkClass.BATCH, "IMAGE:klein"));
        step(batch);
        try (var chat = g.enter(WorkClass.INTERACTIVE, "a cold chat")) {
            var resumed = yieldingAt(batch, () -> false);
            awaitParked(g);
            clock.advance(g, Duration.ofSeconds(31));
            awaitHeld(batch);
            var live = g.enter(WorkClass.LIVE, "a voice turn");
            clock.advance(g, Duration.ofSeconds(61));   // past the ceiling
            Thread.sleep(SETTLE_MS);
            assertFalse(resumed.isDone(), "a live call running goes first, past the ceiling too");
            live.close();
            resumed.get(5, TimeUnit.SECONDS);
            assertEquals(1, batch.job().starvedSteps(), batch.job().toString());
        }
    }

    /** A background call is never starved, so never held either: an interactive call reading changes nothing. */
    @Test
    void aBackgroundCallIsNeverHeldForAFirstOutput() throws Exception {
        var clock = new FakeClock();
        GpuGate g = onFakeTime("fake", clock);
        var index = closed(g.enter(WorkClass.BACKGROUND, "an index"));
        step(index);
        var chat = g.enter(WorkClass.INTERACTIVE, "a cold chat");
        var resumed = yieldingAt(index, () -> false);
        awaitParked(g);
        clock.advance(g, Duration.ofSeconds(200));
        Thread.sleep(SETTLE_MS);
        assertFalse(resumed.isDone(), "parked while interactive work runs");
        assertFalse(index.heldForFirstOutput());
        chat.firstOutput();
        Thread.sleep(SETTLE_MS);
        assertFalse(resumed.isDone(), "parked while interactive work runs, streaming or not");
        chat.close();
        resumed.get(5, TimeUnit.SECONDS);
        assertEquals(0, index.job().starvedSteps());
    }

    /** One batch call per device: the others wait, in the order they came, for its turn before they start. */
    @Test
    void oneBatchCallAtATimeInArrivalOrder() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var order = new CopyOnWriteArrayList<String>();
        var first = g.enter(WorkClass.BATCH, "a");
        List<CompletableFuture<Void>> others = new ArrayList<>();
        for (String name : List.of("b", "c")) {
            others.add(runOnItsOwn(() -> {
                try (var t = g.enter(WorkClass.BATCH, name)) {
                    order.add(name);
                    assertEquals(WorkClass.BATCH, t.priority());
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

    /** Runs a call on a thread of its own ({@link GpuGateTesting#CALLS}). */
    static <T> CompletableFuture<T> supplyOnItsOwn(java.util.function.Supplier<T> call) {
        return GpuGateTesting.supplyOnItsOwn(call);
    }

    /** Runs a call on a thread of its own ({@link GpuGateTesting#CALLS}). */
    static CompletableFuture<Void> runOnItsOwn(Runnable call) { return GpuGateTesting.runOnItsOwn(call); }

    /** Waits until the gate's queue for the batch turn holds this many calls. */
    static void awaitQueued(GpuGate g, int n) throws InterruptedException { GpuGateTesting.awaitQueued(g, n); }

    /**
     * Background calls wait for the batch turn after every batch call waiting, whenever those came; each class in
     * arrival order (#975).
     */
    @Test
    void backgroundCallsGetTheBatchTurnAfterTheBatchCallsWaiting() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var order = new CopyOnWriteArrayList<String>();
        var first = g.enter(WorkClass.BATCH, "a");
        List<CompletableFuture<Void>> others = new ArrayList<>();
        var calls = List.of(Map.entry("an index", WorkClass.BACKGROUND), Map.entry("b", WorkClass.BATCH),
                Map.entry("a backup's index", WorkClass.BACKGROUND), Map.entry("c", WorkClass.BATCH));
        for (var call : calls) {
            others.add(runOnItsOwn(() -> {
                try (var t = g.enter(call.getValue(), call.getKey())) {
                    order.add(call.getKey());
                    assertEquals(call.getValue(), t.priority());
                }
            }));
            awaitQueued(g, others.size());
        }
        assertEquals(List.of(WorkClass.BATCH, WorkClass.BATCH, WorkClass.BACKGROUND, WorkClass.BACKGROUND), g.queued());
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
        var index = closed(g.enter(WorkClass.BACKGROUND, "an index"));
        var s = g.stats();
        assertEquals("background", s.state());
        assertTrue(s.backgroundRunning());
        assertFalse(s.batchRunning());
        assertSame(index, g.batchTurn());
        var chat = g.enter(WorkClass.INTERACTIVE, "a chat");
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
        var index = closed(g.enter(WorkClass.BACKGROUND, "an index"));
        var chat = g.enter(WorkClass.INTERACTIVE, "a long chat");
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
        var chat = g.enter(WorkClass.INTERACTIVE, "a long chat");
        var entered = supplyOnItsOwn(() -> g.enter(WorkClass.BACKGROUND, "an index"));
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
        var index = closed(g.enter(WorkClass.BACKGROUND, "an index"));
        var image = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "an image"));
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
        var index = closed(g.enter(WorkClass.BACKGROUND, "an index"));
        var chat = g.enter(WorkClass.INTERACTIVE, "a chat");
        var resumed = yieldingAt(index, () -> false);
        awaitParked(g);
        var image = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "an image"));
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
        try (var index = g.enter(WorkClass.BACKGROUND, "an index");
             var nested = g.enter(WorkClass.BATCH, "its thumbnail")) {
            assertEquals(WorkClass.BACKGROUND, nested.priority());
            assertSame(index, g.batchTurn());
            assertEquals(1, g.stats().backgroundTurns());
            assertEquals(0, g.stats().batchTurns());
        }
    }

    /** A batch call waiting for the batch turn gives up when told to stop, and leaves the queue. */
    @Test
    void aBatchCallWaitingItsTurnCanBeStopped() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var first = closed(g.enter(WorkClass.BATCH, "a"));
        var stop = new AtomicBoolean();
        var waiting = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "b", stop::get));
        Thread.sleep(200);
        stop.set(true);
        var e = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, e.getCause());
        assertEquals(0, g.stats().batchWaiting());
        first.close();
        try (var next = g.enter(WorkClass.BATCH, "c")) { assertTrue(g.stats().batchRunning()); }
    }

    /**
     * A stop check that throws while a batch call waits for the batch turn counts as a stop, as it does parked at its
     * start: the call gives up as a cancel and leaves the queue, so the next call isn't held behind it.
     */
    @Test
    void aStopCheckThatThrowsInTheQueueGivesUp() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var first = closed(g.enter(WorkClass.BATCH, "a"));
        var failing = new AtomicBoolean();
        var waiting = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "b", () -> {
            if (failing.get()) throw new IllegalStateException("the check failed");
            return false;
        }));
        awaitQueued(g, 1);
        failing.set(true);
        var e = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, e.getCause());
        assertEquals(0, g.stats().batchWaiting());
        first.close();
        try (var next = g.enter(WorkClass.BATCH, "c")) { assertTrue(g.stats().batchRunning()); }
    }

    /**
     * A batch call interrupted while it waits for the batch turn gives up as a cancel, keeps its interrupt, and leaves
     * the queue, so the next call isn't held behind it.
     */
    @Test
    void anInterruptedBatchCallWaitingItsTurnGivesUp() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var first = closed(g.enter(WorkClass.BATCH, "a"));
        var outcome = new CompletableFuture<Throwable>();
        var interrupted = new AtomicBoolean();
        Thread waiter = Thread.ofPlatform().start(() -> {
            try { g.enter(WorkClass.BATCH, "b").close(); outcome.complete(null); }
            catch (Throwable t) { interrupted.set(Thread.currentThread().isInterrupted()); outcome.complete(t); }
        });
        awaitQueued(g, 1);
        waiter.interrupt();
        assertInstanceOf(CancellationException.class, outcome.get(5, TimeUnit.SECONDS));
        assertTrue(interrupted.get(), "the interrupt kept");
        assertEquals(0, g.stats().batchWaiting());
        first.close();
        try (var next = g.enter(WorkClass.BATCH, "c")) { assertTrue(g.stats().batchRunning()); }
    }

    /** A batch call doesn't start while higher work runs: its start is a yield point too. */
    @Test
    void aBatchCallStartsParkedWhileHigherWorkRuns() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var live = g.enter(WorkClass.LIVE, "a decode");
        var started = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "an image"));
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
        var live = closed(g.enter(WorkClass.LIVE, "a decode"));
        var stop = new AtomicBoolean();
        var started = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "an image", stop::get));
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
        var live = closed(g.enter(WorkClass.LIVE, "a decode"));
        var outcome = new CompletableFuture<Throwable>();
        var interrupted = new AtomicBoolean();
        Thread waiter = Thread.ofPlatform().start(() -> {
            try { g.enter(WorkClass.BATCH, "an image").close(); outcome.complete(null); }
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
            try (var outer = g.enter(WorkClass.BATCH, "a clip"); var inner = g.enter(WorkClass.BATCH, "its upscale")) {
                assertEquals(1, g.stats().batchTurns());
                try (var live = g.enter(WorkClass.LIVE, "a decode")) { assertEquals(1, g.stats().liveRunning()); }
                try (var again = g.enter(WorkClass.BATCH, "after it")) { assertEquals(1, g.stats().batchTurns(), "the outer's again"); }
            }
            try (var speech = g.enter(WorkClass.LIVE, "speech"); var image = g.enter(WorkClass.BATCH, "drawn for it")) {
                assertEquals(WorkClass.LIVE, image.priority(), "nested in live work: never parks behind itself");
            }
        }).get(5, TimeUnit.SECONDS);
        assertFalse(g.stats().batchRunning());
        assertEquals(1, g.stats().batchTurns());
    }

    /** A turn closed on another thread than the one that entered it isn't shared by that thread's next call. */
    @Test
    void aTurnClosedElsewhereIsNotSharedByTheNextCall() throws Exception {
        GpuGate g = gate(Duration.ZERO);
        var t = g.enter(WorkClass.BATCH, "a");
        runOnItsOwn(t::close).get(5, TimeUnit.SECONDS);
        try (var next = g.enter(WorkClass.BATCH, "b")) {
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
        var chat = g.enter(WorkClass.INTERACTIVE, "a chat");
        var index = supplyOnItsOwn(() -> g.enter(WorkClass.BACKGROUND, "an index"));
        awaitParked(g);
        var turn = g.batchTurn();
        var image = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "an image"));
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
        var index = closed(g.enter(WorkClass.BACKGROUND, "an index"));
        var image = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "an image"));
        awaitQueued(g, 1);
        index.yieldPoint(() -> true);   // on this thread, its model's: handed over, and stopped at once
        var t = closed(image.get(5, TimeUnit.SECONDS));
        assertSame(t, g.batchTurn());
        assertThrows(CancellationException.class, () -> g.enter(WorkClass.BATCH, "its thumbnail", () -> true),
                "it shared a turn that holds no batch turn");
        assertSame(t, g.batchTurn());
        t.close();
        try (var next = g.enter(WorkClass.BATCH, "its thumbnail")) {
            assertSame(next, g.batchTurn(), "a turn of its own");
        }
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
            try (var batch = g.enter(WorkClass.BATCH, "IMAGE:a test's")) {
                step(batch);
                try (var live = g.enter(WorkClass.LIVE, "a decode")) {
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
            try (var outer = g.enter(WorkClass.BATCH, "a clip")) {
                outer.yieldPoint(() -> false);
                try (var inner = g.enter(WorkClass.BATCH, "its upscale")) {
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
                var live = g.enter(WorkClass.LIVE, "a decode");
                var started = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "IMAGE:a test's"));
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
        var first = g.enter(WorkClass.BATCH, "a");
        var stop = new AtomicBoolean();
        var waiting = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "b", stop::get));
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
        var batch = g.enter(WorkClass.BATCH, "an image");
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
        var batch = g.enter(WorkClass.BATCH, "an image");
        try (var live = g.enter(WorkClass.LIVE, "a decode")) {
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
                0, 0).summary());
        assertEquals("VIDEO:ltx: 1 yield point, yielded 1×, waited 61.0 s (longest park 61.0 s), 1 maxPark step",
                new GpuGate.Job("VIDEO:ltx", 1, 1, Duration.ofSeconds(61), Duration.ofSeconds(61), 1, 0).summary());
        assertEquals("IMAGE:flux2-klein: 20 yield points, yielded 19×, waited 310.4 s (longest park 30.2 s), 0 maxPark "
                + "steps, 18 starved steps", new GpuGate.Job("IMAGE:flux2-klein", 20, 19, Duration.ofMillis(310_400),
                Duration.ofMillis(30_200), 0, 18).summary());
        assertEquals("a song: 3 yield points, yielded 1×, waited 30.1 s (longest park 30.1 s), 0 maxPark steps, "
                + "1 starved step", new GpuGate.Job("a song", 3, 1, Duration.ofMillis(30_100),
                Duration.ofMillis(30_100), 0, 1).summary());
    }

    /** A park of a second or more is logged at INFO, with the step it parked after, as a slow render's reason. */
    @Test
    void aLongParkIsLoggedWithItsStep() {
        GpuGate g = new GpuGate("counted", Duration.ZERO, Duration.ZERO);
        var said = logged(() -> {
            try (var batch = g.enter(WorkClass.BATCH, "IMAGE:a test's")) {
                step(batch);
                var live = g.enter(WorkClass.LIVE, "a decode");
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

    /**
     * A starved step is said at INFO with the call's share of the window, the first of a starved spell; the rest of the
     * spell at DEBUG, as they may come a step each; and the call's summary counts them.
     */
    @Test
    void aStarvedStepIsLoggedAndCounted() {
        GpuGate g = starving("counted", LINGER, Duration.ofSeconds(1));
        var said = logged(() -> {
            try (var batch = g.enter(WorkClass.BATCH, "IMAGE:a test's")) {
                step(batch);
                try (var chat = g.enter(WorkClass.INTERACTIVE, "a long chat")) {
                    chat.firstOutput();
                    step(batch);   // starved at 500 ms: an interactive call streaming doesn't hold its step
                    step(batch);   // parked again, still in the spell
                }
            }
        });
        assertEquals(3, said.size(), said.toString());
        assertTrue(said.get(0).matches("INFO GPU counted: IMAGE:a test's parked 0\\.\\d s at step 2 for interactive "
                + "work; starved, parked 0\\.\\d s of the last 1\\.0 s, it runs its next step"), said.get(0));
        assertTrue(said.get(1).matches("FINE GPU counted: IMAGE:a test's parked 0\\.\\d s at step 3 for interactive "
                + "work; starved, .*"), said.get(1));
        var job = g.stats().lastJob();
        assertEquals(2, job.starvedSteps(), job.toString());
        assertEquals(2, g.stats().starvedSteps());
        assertEquals("INFO GPU counted: " + job.summary(), said.get(2));
        assertTrue(job.summary().endsWith(", 0 maxPark steps, 2 starved steps"), job.summary());
    }

    /**
     * A park's line names every class that held it, in the order they came, not only the highest: a park for a long
     * chat that a live decode joined for a moment is for both, not "for live work" as if live work held it throughout
     * (#1045, where a minute's park for interactive work read as one for live work).
     */
    @Test
    void aParkNamesEveryClassThatHeldIt() {
        GpuGate g = new GpuGate("counted", LINGER, Duration.ZERO);
        var said = logged(() -> {
            try (var batch = g.enter(WorkClass.BATCH, "IMAGE:a test's")) {
                step(batch);
                var chat = g.enter(WorkClass.INTERACTIVE, "a long chat");
                var resumed = yieldingAt(batch, () -> false);
                awaitParked(g);
                g.enter(WorkClass.LIVE, "a decode").close();
                chat.close();
                resumed.get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertTrue(said.get(0).matches(
                "FINE GPU counted: IMAGE:a test's yielded at step 2 for interactive and live work, waited \\d+ ms"),
                said.toString());
    }

    /**
     * A park that starts in the linger after a turn closed is for that turn's class: one starting 50 ms after a live
     * decode is for live work, not "interactive" as it was when the linger was taken to be interactive work's.
     */
    @Test
    void aParkInTheLingerIsForTheClassThatJustClosed() {
        for (var higher : List.of(WorkClass.LIVE, WorkClass.INTERACTIVE)) {
            // a linger long enough that a slow machine's step still comes in it, and short enough that the park is
            // said at DEBUG, under a second
            GpuGate g = new GpuGate("counted", Duration.ofMillis(800), Duration.ZERO);
            var said = logged(() -> {
                try (var batch = g.enter(WorkClass.BATCH, "IMAGE:a test's")) {
                    step(batch);
                    g.enter(higher, "a call").close();
                    Thread.sleep(50);   // in the linger
                    step(batch);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            String name = higher.name().toLowerCase(java.util.Locale.ROOT);
            assertTrue(said.get(0).matches("FINE GPU counted: IMAGE:a test's yielded at step 2 for " + name
                    + " work, waited \\d+ ms"), said.toString());
        }
    }

    /** A long park at a call's start is logged at INFO too, with no step: none of the call's has run. */
    @Test
    void aLongParkAtTheStartIsLoggedWithNoStep() {
        GpuGate g = new GpuGate("counted", Duration.ZERO, Duration.ZERO);
        var said = logged(() -> {
            try {
                var live = g.enter(WorkClass.LIVE, "a decode");
                var started = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "IMAGE:a test's"));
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
        try (var batch = g.enter(WorkClass.BATCH, "an image"); var live = g.enter(WorkClass.LIVE, "a decode")) {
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
            var batch = g.enter(WorkClass.BATCH, "an image");
            try (var live = g.enter(WorkClass.LIVE, "a decode")) {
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
        try (var batch = g.enter(WorkClass.BATCH, "an image")) {
            var live = g.enter(WorkClass.LIVE, "a decode");
            var resumed = yieldingAt(batch, () -> false);
            awaitParked(g);
            live.close();
            assertTrue(writing.await(5, TimeUnit.SECONDS), "the yield's line never came");
            // the next decode enters and is done while the yield's line is still being written
            runOnItsOwn(() -> g.enter(WorkClass.LIVE, "the next decode").close()).get(5, TimeUnit.SECONDS);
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
        var first = g.enter(WorkClass.BATCH, "an image");
        var live = g.enter(WorkClass.LIVE, "a decode");
        var firstStop = new AtomicBoolean();
        var firstResumed = yieldingAt(first, firstStop::get);
        awaitParked(g);
        first.close();   // from another thread than the parked one, as a cancel does
        var nextStop = new AtomicBoolean();
        var next = supplyOnItsOwn(() -> g.enter(WorkClass.BATCH, "the next image", nextStop::get));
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
