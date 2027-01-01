package org.fornax4j;

import org.fornax4j.gpu.GpuGate;
import org.fornax4j.gpu.WorkClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What #949 promises live work beside a long batch job, on a stand-in GPU: a live decode waits for at most the step
 * running when it comes, never for the next one; and the batch job, held off by live work that never lets up, still
 * advances a step per maxPark plus one step. A render is a {@link ModelThread} call with a batch turn bound, whose
 * steps each hold the device and then checkpoint, as stable-diffusion.cpp's do; a live stream enters a live turn for
 * each decode, as a live transcription does, and then holds the device for it.
 */
class YieldLatencyTest {
    static final Duration STEP = Duration.ofMillis(50), DECODE = Duration.ofMillis(8), PERIOD = Duration.ofMillis(25);
    /** For a loaded machine's scheduling: a sleep that overshoots, a thread woken late. */
    static final Duration SLACK = Duration.ofMillis(100);
    /**
     * A decode's time, as against the steps it waited for, which is the promise and is counted: a machine loaded by
     * other jobs can wake a thread late, so its time is only bounded loosely.
     */
    static final Duration LATE = Duration.ofMillis(500);
    final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable c : closing.reversed()) c.close();
    }

    <T extends AutoCloseable> T closed(T c) {
        closing.add(c);
        return c;
    }

    /**
     * A GPU that runs one thing at a time, in the order asked: a step or a decode holds it for its whole time, as a
     * graph does, and what comes meanwhile waits its turn. It keeps what ran when, to check nothing overlapped.
     */
    static final class FakeDevice {
        record Held(String what, long from, long to) {}
        private final ReentrantLock lock = new ReentrantLock(true);
        final List<Held> held = new CopyOnWriteArrayList<>();

        void run(String what, Duration d) {
            lock.lock();
            try {
                long from = System.nanoTime();
                for (long left = d.toNanos(); left > 0; left = d.toNanos() - (System.nanoTime() - from))
                    LockSupport.parkNanos(left);   // a park may end early
                held.add(new Held(what, from, System.nanoTime()));
            } finally {
                lock.unlock();
            }
        }

        /** The decodes, in the order they ran. */
        List<Held> decodes() { return held.stream().filter(h -> h.what.equals("decode")).toList(); }

        /** The steps that ran for some of the time from {@code from} to {@code to}, whole or in part. */
        long stepsDuring(long from, long to) {
            return held.stream().filter(h -> h.what.equals("step") && h.to > from && h.from < to).count();
        }

        /** What ran as {@code what}, in the order it ran. */
        List<Held> of(String what) { return held.stream().filter(h -> h.what.equals(what)).toList(); }

        /** The steps that started at or after {@code from} and ended by {@code to}. */
        long steps(long from, long to) {
            return held.stream().filter(h -> h.what.equals("step") && h.from >= from && h.to <= to).count();
        }

        void assertNothingOverlapped() {
            var sorted = held.stream().sorted(java.util.Comparator.comparingLong(Held::from)).toList();
            for (int i = 1; i < sorted.size(); i++)
                assertTrue(sorted.get(i).from >= sorted.get(i - 1).to,
                        sorted.get(i - 1) + " overlaps " + sorted.get(i));
        }
    }

    /** A render of {@code steps} steps on its model's thread, its batch turn bound, each step checkpointing after. */
    static java.util.concurrent.CompletableFuture<Integer> render(ModelThread m, FakeDevice gpu, int steps) {
        return render(m, gpu, steps, "step");
    }

    /** {@link #render}, its steps held on the device as {@code what}, to tell two jobs' steps apart. */
    static java.util.concurrent.CompletableFuture<Integer> render(ModelThread m, FakeDevice gpu, int steps,
                                                                  String what) {
        return m.submit(call -> {
            int done = 0;
            for (int i = 0; i < steps && !call.stopRequested(); i++) {
                gpu.run(what, STEP);
                done++;
                call.checkpoint();
            }
            return done;
        });
    }

    /**
     * Live decodes, one every {@code period} from its last request (at once if that is past) until {@code stop}, each
     * its own live turn holding the device for a decode; each one's latency, request to done, is added to
     * {@code latencies}, and the time it held its live turn to {@code turns}. {@code started} counts down once the first
     * decode holds its turn.
     */
    static Thread liveStream(GpuGate g, FakeDevice gpu, Duration period, AtomicBoolean stop, List<Long> latencies,
                             List<Long> turns, CountDownLatch started) {
        return Thread.ofPlatform().name("live-stream").start(() -> {
            while (!stop.get()) {
                long asked = System.nanoTime();
                var live = g.enter(WorkClass.LIVE, "a decode");
                try {
                    turns.add(System.nanoTime());
                    started.countDown();
                    gpu.run("decode", DECODE);
                } finally {
                    live.close();
                }
                latencies.add(System.nanoTime() - asked);
                long next = asked + period.toNanos() - System.nanoTime();
                if (next > 0) LockSupport.parkNanos(next);
            }
        });
    }

    /**
     * A decode coming while a step runs waits for that step and no other: at the step's end the render yields, as a
     * live call is running, and goes on once the decode is done and the linger past. So each decode's latency is at
     * most a step and a decode; the render still finishes, and its turn counts the yields it made.
     */
    @Test
    void aLiveDecodeWaitsForAtMostOneStep() throws Exception {
        var said = new CopyOnWriteArrayList<String>();
        var log = java.util.logging.Logger.getLogger(GpuGate.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                if (r.getMessage().startsWith("GPU latency:")) said.add(r.getLevel() + " " + r.getMessage());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(h);
        try {
            // a linger shorter than the gap between decodes, so the render runs a step between them
            GpuGate g = new GpuGate("latency", Duration.ofMillis(5), Duration.ofSeconds(30));
            var gpu = new FakeDevice();
            var m = closed(new ModelThread("drawing", () -> {}));
            var batch = g.enter(WorkClass.BATCH, "IMAGE:a test's");
            m.bindTurn(batch);
            var stop = new AtomicBoolean();
            var latencies = new CopyOnWriteArrayList<Long>();
            var turns = new CopyOnWriteArrayList<Long>();
            var started = new CountDownLatch(1);
            Thread stream = liveStream(g, gpu, PERIOD, stop, latencies, turns, started);
            assertTrue(started.await(10, TimeUnit.SECONDS));
            int done;
            try {
                done = render(m, gpu, 40).get(60, TimeUnit.SECONDS);
            } finally {
                stop.set(true);
                stream.join(10_000);
            }
            m.bindTurn(null);
            var job = batch.job();
            batch.close();

            assertEquals(40, done, "the render finished");
            assertTrue(latencies.size() >= 40, "decodes all through the render: " + latencies.size());
            // the promise, counted rather than timed: from its live turn to its start on the device, a decode waits
            // for one step at most, the one running then (or one whose yield point had passed just before)
            var decodes = gpu.decodes();
            assertEquals(turns.size(), decodes.size());
            for (int i = 0; i < decodes.size(); i++)
                assertTrue(gpu.stepsDuring(turns.get(i), decodes.get(i).from()) <= 1,
                        "decode " + i + " waited for more than one step: " + gpu.held);
            long bound = STEP.toNanos() + DECODE.toNanos() + LATE.toNanos();
            for (long l : latencies)
                assertTrue(l <= bound, "a decode took " + l / 1e6 + " ms, more than a step and a decode (" + bound / 1e6
                        + " ms with slack): " + latencies.stream().map(x -> x / 1_000_000).toList());
            gpu.assertNothingOverlapped();

            assertEquals(40, job.yieldPoints());
            assertTrue(job.yields() >= 20, "yielded at most steps' ends, as a decode came during most steps: " + job);
            assertTrue(job.waited().compareTo(Duration.ZERO) > 0 && job.longestPark().compareTo(job.waited()) <= 0,
                    job.toString());
            assertEquals(0, job.maxParkSteps());
            var s = g.stats();
            assertEquals(job, s.lastJob(), "the gate's last job, once its turn closed");
            assertEquals(job.yields(), s.yields());
            assertEquals(job.yields(), s.parks(), "no park at its start: no live work then");
            assertEquals(List.of("INFO GPU latency: " + job.summary()), said, "its summary, at INFO as it yielded");
            assertTrue(job.summary().startsWith(
                    "IMAGE:a test's: 40 yield points, yielded " + job.yields() + "×, waited "), job.summary());
        } finally {
            log.removeHandler(h);
        }
    }

    /**
     * maxPark is batch work's bound: under live work that never lets the linger lapse, a render still advances a step
     * each maxPark plus a step, and each such step waits for a moment with no live call running.
     */
    @Test
    void aRenderHeldOffByLiveWorkStillAdvancesAStepPerMaxPark() throws Exception {
        Duration maxPark = Duration.ofMillis(300), linger = Duration.ofMillis(100), window = Duration.ofMillis(2400);
        GpuGate g = new GpuGate("bound", linger, maxPark);
        var gpu = new FakeDevice();
        var m = closed(new ModelThread("drawing", () -> {}));
        var batch = closed(g.enter(WorkClass.BATCH, "IMAGE:a test's"));
        m.bindTurn(batch);
        var stop = new AtomicBoolean();
        var started = new CountDownLatch(1);
        // a decode each DECODE + 5 ms: the gap between two is far inside the linger, so the render never goes on for it
        Thread stream = liveStream(g, gpu, DECODE.plusMillis(5), stop, new CopyOnWriteArrayList<>(),
                new CopyOnWriteArrayList<>(), started);
        assertTrue(started.await(10, TimeUnit.SECONDS));
        long from = System.nanoTime();
        var rendered = render(m, gpu, 20);
        try {
            LockSupport.parkNanos(window.toNanos());
        } finally {
            stop.set(true);
            stream.join(10_000);
        }
        long to = System.nanoTime();
        assertEquals(20, rendered.get(30, TimeUnit.SECONDS), "finished once the live work was done");
        m.bindTurn(null);

        // the first step ran before the render's first yield point, at once; each after it took a maxPark
        long expected = window.toNanos() / (maxPark.toNanos() + STEP.toNanos() + SLACK.toNanos());
        long advanced = gpu.steps(from, to);
        assertTrue(advanced >= expected, advanced + " steps in " + window.toMillis() + " ms of live work, fewer than "
                + expected + ": " + batch.job());
        assertTrue(advanced < 20, "held off: " + advanced + " steps");
        assertTrue(batch.job().maxParkSteps() >= expected - 1, batch.job().toString());
        assertEquals(batch.job().maxParkSteps(), g.stats().maxParkSteps());
        gpu.assertNothingOverlapped();
    }

    /**
     * A batch call queued behind a background call that live work keeps parked waits for no step of it (#975): the
     * background call hands it the batch turn at once, the batch call runs as batch work does under live work (a step
     * per maxPark), and the background call, parked throughout, goes on only once the batch call is done and the live
     * work gone. Without the hand-over the batch call would wait for as long as the live work went on.
     */
    @Test
    void aBatchCallQueuedBehindAParkedBackgroundCallRunsWithinOneStep() throws Exception {
        Duration maxPark = Duration.ofMillis(150), linger = Duration.ofMillis(100);
        GpuGate g = new GpuGate("handover", linger, maxPark);
        var gpu = new FakeDevice();
        var indexing = closed(new ModelThread("indexing", () -> {}));
        var drawing = closed(new ModelThread("drawing", () -> {}));
        var index = closed(g.enter(WorkClass.BACKGROUND, "EMBEDDING:an index"));
        indexing.bindTurn(index);
        var stop = new AtomicBoolean();
        var started = new CountDownLatch(1);
        // a decode each DECODE + 5 ms: the gap between two is far inside the linger, so the index never goes on for it
        Thread stream = liveStream(g, gpu, DECODE.plusMillis(5), stop, new CopyOnWriteArrayList<>(),
                new CopyOnWriteArrayList<>(), started);
        int indexed, drawn;
        long asked, drawnAt;
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            var indexRun = render(indexing, gpu, 10, "index step");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!g.stats().backgroundParked()) {   // its first step ran, and it parked for the live work
                assertTrue(System.nanoTime() < deadline, "never parked: " + g.stats());
                Thread.sleep(1);
            }
            asked = System.nanoTime();
            // on a thread of its own, as this one holds the index's turn, which a call entering here would share; it
            // gets the turn at once, parked at its start for the live work
            var image = org.fornax4j.gpu.GpuGateTesting.supplyOnItsOwn(() -> g.enter(WorkClass.BATCH,
                    "IMAGE:a test's")).get(10, TimeUnit.SECONDS);
            try {
                drawing.bindTurn(image);
                drawn = render(drawing, gpu, 3).get(30, TimeUnit.SECONDS);
                drawing.bindTurn(null);
                var s = g.stats();
                assertTrue(s.backgroundParked() && !s.backgroundRunning(), "the index still parked: " + s);
            } finally {
                image.close();
            }
            drawnAt = System.nanoTime();
            assertFalse(indexRun.isDone(), "the index ran while live work went on");
            stop.set(true);
            stream.join(10_000);
            indexed = indexRun.get(30, TimeUnit.SECONDS);
        } finally {
            stop.set(true);
            stream.join(10_000);
            indexing.bindTurn(null);
        }

        assertEquals(3, drawn);
        assertEquals(10, indexed, "the index finished once the batch call and the live work were done");
        var indexSteps = gpu.of("index step");
        var steps = gpu.of("step");
        // the promise: the batch call waited for no step of the index, only for the live work, as any batch call does
        assertEquals(1, indexSteps.stream().filter(h -> h.from() < asked).count(), "one index step before it asked");
        long firstStep = steps.getFirst().from();
        assertEquals(0, indexSteps.stream().filter(h -> h.to() > asked && h.from() < firstStep).count(),
                "an index step between the batch call's ask and its first step: " + gpu.held);
        assertTrue(firstStep - asked <= maxPark.plus(STEP).plus(LATE).toNanos(),
                "its first step " + (firstStep - asked) / 1e6 + " ms after it asked: a maxPark, as batch work's bound");
        // the index went on only after the batch call was done and the live work gone
        long lastDecode = gpu.decodes().getLast().to();
        for (var h : indexSteps.subList(1, indexSteps.size()))
            assertTrue(h.from() >= drawnAt && h.from() >= lastDecode, h + " ran before the batch call or the live work"
                    + " was done: " + gpu.held);
        gpu.assertNothingOverlapped();
        var job = index.job();
        assertEquals(10, job.yieldPoints());
        assertEquals(0, job.maxParkSteps(), "background work has no maxPark step");
        assertEquals(1, g.stats().backgroundTurns(), "the same turn, handed over and taken back");
        assertEquals(1, g.stats().batchTurns());
    }
}
