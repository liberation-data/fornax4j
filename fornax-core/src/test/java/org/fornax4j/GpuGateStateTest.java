package org.fornax4j;

import org.fornax4j.GpuGate.Priority;
import org.fornax4j.GpuGate.State;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The GPU gate's turn as a state machine ({@link State}): each move of its table, driven on a real gate, with what it
 * counts and says; and random interleavings of everything that moves turns, after which the gate's books must still
 * add up.
 */
class GpuGateStateTest {
    static final Duration MAX_PARK = Duration.ofMillis(50);

    // ---- the table ----

    /** The moves are the ones {@link State}'s table lists, and no others. */
    @Test
    void theMovesAreTheTables() {
        assertEquals(Map.of(
                State.NEW, EnumSet.of(State.QUEUED, State.PARKED_AT_START, State.RUNNING, State.CLOSED),
                State.QUEUED, EnumSet.of(State.PARKED_AT_START, State.RUNNING, State.CLOSED),
                State.PARKED_AT_START, EnumSet.of(State.RUNNING, State.CLOSED),
                State.RUNNING, EnumSet.of(State.RUNNING, State.PARKED, State.CLOSED),
                State.PARKED, EnumSet.of(State.PARKED, State.RUNNING, State.CLOSED),
                State.CLOSED, EnumSet.noneOf(State.class)), GpuGate.MOVES);
        assertEquals(Map.of(
                State.NEW, EnumSet.of(State.RUNNING, State.CLOSED),
                State.QUEUED, EnumSet.noneOf(State.class),
                State.PARKED_AT_START, EnumSet.noneOf(State.class),
                State.RUNNING, EnumSet.of(State.CLOSED),
                State.PARKED, EnumSet.noneOf(State.class),
                State.CLOSED, EnumSet.noneOf(State.class)), GpuGate.HIGHER_MOVES);
    }

    /**
     * A gate for one row, with what it logs once the row's turn is where the row starts ({@link #at}), and what to
     * give back after: turns, and threads parked at a yield point.
     */
    static final class Rig implements AutoCloseable {
        final String device;
        final GpuGate g;
        final List<String> said = new CopyOnWriteArrayList<>();
        final List<GpuGate.Turn> after = new ArrayList<>();
        final List<CompletableFuture<?>> background = new ArrayList<>();
        final AtomicBoolean ending = new AtomicBoolean();
        private volatile boolean listening;
        private final java.util.logging.Logger log = java.util.logging.Logger.getLogger(GpuGate.class.getName());
        private final java.util.logging.Level level = log.getLevel();
        private final boolean parents = log.getUseParentHandlers();
        private final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                if (listening && r.getMessage().startsWith("GPU " + device + ":"))
                    said.add(r.getLevel() + " " + r.getMessage().substring(("GPU " + device + ": ").length()));
            }
            @Override public void flush() {}
            @Override public void close() {}
        };

        Rig(String device, Duration maxPark) {
            this.device = device;
            this.g = new GpuGate(device, Duration.ZERO, maxPark);
            log.setLevel(java.util.logging.Level.ALL);
            log.setUseParentHandlers(false);
            log.addHandler(handler);
        }

        /** The row's turn is in {@code from} (unseen for a turn not given out: null), so its event comes next. */
        void at(State from, GpuGate.Turn t) {
            if (t != null) assertEquals(from, t.state(), "where the row starts");
            listening = true;
        }

        /** Listens from here, for a turn still to enter. */
        void listen() { listening = true; }

        GpuGate.Turn later(GpuGate.Turn t) {
            after.add(t);
            return t;
        }

        /** The turn's yield point, on a thread of its own; it gives up once the row is done. */
        Parked yielding(GpuGate.Turn t, BooleanSupplier stop) {
            var done = new CompletableFuture<Boolean>();
            Thread th = Thread.ofPlatform().start(() -> {
                t.yieldPoint(() -> ending.get() || stop.getAsBoolean());
                done.complete(Thread.currentThread().isInterrupted());
            });
            background.add(done);
            return new Parked(th, done);
        }

        /** A batch call entering on a thread of its own, as {@link #yielding} for its park at its start. */
        CompletableFuture<GpuGate.Turn> entering(String what, BooleanSupplier stop) {
            var f = CompletableFuture.supplyAsync(() -> g.enter(Priority.BATCH, what,
                    () -> ending.get() || stop.getAsBoolean()));
            background.add(f);
            return f;
        }

        void until(BooleanSupplier done, String what) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!done.getAsBoolean()) {
                assertTrue(System.nanoTime() < deadline, what + ": " + g.stats());
                Thread.sleep(1);
            }
        }

        /** The batch turn, once it is parked (at its start or a yield point). */
        GpuGate.Turn parked() throws InterruptedException {
            until(() -> g.stats().batchParked(), "never parked");
            return g.batchTurn();
        }

        /** Gives everything back, and waits for the threads parked or entering to be done. */
        @Override public void close() throws ExecutionException, TimeoutException {
            listening = false;
            ending.set(true);
            try {
                for (GpuGate.Turn t : after.reversed()) t.close();
                var t = g.batchTurn();
                if (t != null) t.wake();
                for (var f : background) {
                    try {
                        var got = f.get(10, TimeUnit.SECONDS);
                        if (got instanceof GpuGate.Turn turn) turn.close();
                    } catch (ExecutionException e) {
                        if (!(e.getCause() instanceof CancellationException)) throw e;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("interrupted while giving back", e);
                    }
                }
            } finally {
                log.removeHandler(handler);
                log.setLevel(level);
                log.setUseParentHandlers(parents);
            }
        }
    }

    record Parked(Thread thread, CompletableFuture<Boolean> done) {
        void await() throws Exception { done.get(10, TimeUnit.SECONDS); }
    }

    /** What a row's event does: brings its turn to the row's start ({@link Rig#at}), makes the event, gives the turn. */
    interface Event { GpuGate.Turn on(Rig r) throws Exception; }

    /**
     * A row of {@link State}'s table: from where, by what, to where, and the gate's and the turn's figures and the
     * lines said, as {@link #figures} puts them. Lines are patterns, at JUL's levels (DEBUG is FINE).
     */
    record Row(State from, String by, State to, String figures, List<String> lines, Duration maxPark, Event event) {
        String name() { return from + " -- " + by + " --> " + to; }
    }

    static Row row(State from, String by, State to, String figures, List<String> lines, Event e) {
        return new Row(from, by, to, figures, lines, Duration.ZERO, e);
    }

    static Row maxParkRow(State from, String by, State to, String figures, List<String> lines, Event e) {
        return new Row(from, by, to, figures, lines, MAX_PARK, e);
    }

    /** The figures a row checks, in one line: the gate's, then the turn's job's, then whose the last job is. */
    static String figures(GpuGate g, GpuGate.Turn t) {
        var s = g.stats();
        var j = t == null ? null : t.job();
        String last = s.lastJob() == null ? "none" : s.lastJob().equals(j) ? "its" : "another";
        return "live=" + s.liveRunning() + " interactive=" + s.interactiveRunning() + " batchTurns=" + s.batchTurns()
                + " waiting=" + s.batchWaiting() + " parks=" + s.parks() + " yields=" + s.yields() + " maxParkSteps="
                + s.maxParkSteps() + (j == null ? "" : " | points=" + j.yieldPoints() + " yielded=" + j.yields()
                + " steps=" + j.maxParkSteps()) + " | lastJob=" + last;
    }

    static final String YIELDED = "FINE an image yielded at step 1 for live work, waited \\d+ ms";
    static final String SUMMARY = "(FINE|INFO) an image: .*";

    static List<Row> rows() {
        return List.of(
                row(State.NEW, "enter, live", State.RUNNING,
                        "live=1 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.listen();
                            return r.later(r.g.enter(Priority.LIVE, "a decode"));
                        }),
                row(State.NEW, "enter, interactive", State.RUNNING,
                        "live=0 interactive=1 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.listen();
                            return r.later(r.g.enter(Priority.INTERACTIVE, "a chat"));
                        }),
                row(State.NEW, "enter, batch, the turn free", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.listen();
                            return r.later(r.g.enter(Priority.BATCH, "an image"));
                        }),
                row(State.NEW, "enter, batch, higher work pending", State.PARKED_AT_START,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            r.listen();
                            r.entering("an image", () -> false);
                            return r.parked();
                        }),
                row(State.NEW, "enter, batch, the turn held", State.QUEUED,
                        "live=0 interactive=0 batchTurns=1 waiting=1 parks=0 yields=0 maxParkSteps=0 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(Priority.BATCH, "another"));
                            r.listen();
                            r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            return null;
                        }),
                row(State.QUEUED, "the turn freed", State.RUNNING,
                        "live=0 interactive=0 batchTurns=2 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=another",
                        List.of("FINE another: .*"), r -> {
                            var first = r.g.enter(Priority.BATCH, "another");
                            var next = r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            r.at(State.QUEUED, null);
                            first.close();
                            var t = next.get(10, TimeUnit.SECONDS);
                            assertTrue(t.waited().compareTo(Duration.ZERO) > 0, "its time in the queue");
                            return t;
                        }),
                row(State.QUEUED, "the turn freed, higher work pending", State.PARKED_AT_START,
                        "live=1 interactive=0 batchTurns=2 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=another",
                        List.of("FINE another: .*"), r -> {
                            var first = r.g.enter(Priority.BATCH, "another");
                            r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            r.at(State.QUEUED, null);
                            first.close();
                            r.until(() -> r.g.batchTurn() != null && r.g.batchTurn() != first, "never took the turn");
                            return r.parked();
                        }),
                row(State.QUEUED, "a stop", State.CLOSED,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(Priority.BATCH, "another"));
                            var stop = new AtomicBoolean();
                            var next = r.entering("an image", stop::get);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            r.at(State.QUEUED, null);
                            stop.set(true);
                            var e = assertThrows(ExecutionException.class, () -> next.get(10, TimeUnit.SECONDS));
                            assertInstanceOf(CancellationException.class, e.getCause());
                            return null;
                        }),
                row(State.PARKED_AT_START, "higher work done", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var live = r.g.enter(Priority.LIVE, "a decode");
                            var next = r.entering("an image", () -> false);
                            r.at(State.PARKED_AT_START, r.parked());
                            live.close();
                            return next.get(10, TimeUnit.SECONDS);
                        }),
                maxParkRow(State.PARKED_AT_START, "maxPark passed, no live call", State.RUNNING,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=1"
                                + " | points=0 yielded=0 steps=1 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(Priority.INTERACTIVE, "a chat"));
                            var next = r.entering("an image", () -> false);
                            r.at(State.PARKED_AT_START, r.parked());
                            return next.get(10, TimeUnit.SECONDS);
                        }),
                row(State.PARKED_AT_START, "a stop (and enter gives up)", State.CLOSED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=its",
                        List.of(SUMMARY), r -> {
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            var stop = new AtomicBoolean();
                            var next = r.entering("an image", stop::get);
                            var t = r.parked();
                            r.at(State.PARKED_AT_START, t);
                            stop.set(true);
                            t.wake();
                            var e = assertThrows(ExecutionException.class, () -> next.get(10, TimeUnit.SECONDS));
                            assertInstanceOf(CancellationException.class, e.getCause());
                            return t;
                        }),
                row(State.PARKED_AT_START, "an interrupt (and enter gives up)", State.CLOSED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=its",
                        List.of(SUMMARY), r -> {
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            var outcome = new CompletableFuture<Throwable>();
                            Thread th = Thread.ofPlatform().start(() -> {
                                try { r.g.enter(Priority.BATCH, "an image").close(); outcome.complete(null); }
                                catch (Throwable e) { outcome.complete(e); }
                            });
                            var t = r.parked();
                            r.at(State.PARKED_AT_START, t);
                            th.interrupt();
                            assertInstanceOf(CancellationException.class, outcome.get(10, TimeUnit.SECONDS));
                            return t;
                        }),
                row(State.PARKED_AT_START, "a close from another thread (and enter gives up)", State.CLOSED,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=its",
                        List.of(SUMMARY), r -> {
                            var live = r.g.enter(Priority.LIVE, "a decode");
                            var next = r.entering("an image", () -> false);
                            var t = r.parked();
                            r.at(State.PARKED_AT_START, t);
                            t.close();
                            live.close();   // its park ends: it gives up rather than start without the turn
                            var e = assertThrows(ExecutionException.class, () -> next.get(10, TimeUnit.SECONDS));
                            assertInstanceOf(CancellationException.class, e.getCause());
                            return t;
                        }),
                row(State.RUNNING, "a yield point, nothing higher", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=1 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            r.at(State.RUNNING, t);
                            t.yieldPoint(() -> false);
                            return t;
                        }),
                row(State.RUNNING, "a yield point, higher work pending", State.PARKED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            r.at(State.RUNNING, t);
                            r.yielding(t, () -> false);
                            assertSame(t, r.parked());
                            return t;
                        }),
                row(State.PARKED, "a yield point from another thread of the call", State.PARKED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=2 yielded=1 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            var stop = new AtomicBoolean();
                            var second = r.yielding(t, stop::get);
                            r.until(() -> t.job().yieldPoints() == 2, "the second never came");
                            stop.set(true);   // its stop ends its own wait only, not the park
                            t.wake();
                            second.await();
                            return t;
                        }),
                row(State.PARKED, "an interrupt of another thread of the call", State.PARKED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=2 yielded=1 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            var second = r.yielding(t, () -> false);
                            r.until(() -> t.job().yieldPoints() == 2, "the second never came");
                            second.thread().interrupt();   // ends its own wait only, not the park
                            assertTrue(second.done().get(10, TimeUnit.SECONDS), "the interrupt kept");
                            return t;
                        }),
                row(State.PARKED, "an interrupt of the thread that parked, another waiting", State.PARKED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=2 yielded=1 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            var first = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            var second = r.yielding(t, () -> false);
                            r.until(() -> t.job().yieldPoints() == 2, "the second never came");
                            first.thread().interrupt();   // ends its own wait only: the other still waits
                            assertTrue(first.done().get(10, TimeUnit.SECONDS), "the interrupt kept");
                            Thread.sleep(50);
                            assertFalse(second.done().isDone(), "the other thread ran a step while live work runs");
                            return t;
                        }),
                row(State.PARKED, "higher work done", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(YIELDED), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            var live = r.g.enter(Priority.LIVE, "a decode");
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            live.close();
                            p.await();
                            return t;
                        }),
                maxParkRow(State.PARKED, "maxPark passed, no live call", State.RUNNING,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=1"
                                + " | points=1 yielded=1 steps=1 | lastJob=none",
                        List.of("FINE an image yielded at step 1 for interactive work, waited \\d+ ms"), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            r.later(r.g.enter(Priority.INTERACTIVE, "a chat"));
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            p.await();
                            return t;
                        }),
                row(State.PARKED, "a stop", State.RUNNING,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(YIELDED), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            var stop = new AtomicBoolean();
                            var p = r.yielding(t, stop::get);
                            r.at(State.PARKED, r.parked());
                            stop.set(true);
                            t.wake();
                            p.await();
                            return t;
                        }),
                row(State.PARKED, "an interrupt", State.RUNNING,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(YIELDED), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            p.thread().interrupt();
                            assertTrue(p.done().get(10, TimeUnit.SECONDS), "the interrupt kept");
                            return t;
                        }),
                row(State.PARKED, "a close from another thread", State.CLOSED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=its",
                        List.of(YIELDED, "INFO an image: 1 yield point, yielded 1×, .*"), r -> {
                            var t = r.g.enter(Priority.BATCH, "an image");
                            r.later(r.g.enter(Priority.LIVE, "a decode"));
                            r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            t.close();
                            assertFalse(r.g.stats().batchParked(), "the closed turn's park isn't the gate's");
                            return t;
                        }),
                row(State.RUNNING, "close, batch", State.CLOSED,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=1 yielded=0 steps=0 | lastJob=its",
                        List.of("FINE an image: 1 yield point, yielded 0×, waited 0.0 s \\(longest park 0.0 s\\), "
                                + "0 maxPark steps"),
                        r -> {
                            var t = r.g.enter(Priority.BATCH, "an image");
                            t.yieldPoint(() -> false);
                            r.at(State.RUNNING, t);
                            t.close();
                            return t;
                        }),
                row(State.RUNNING, "close, live", State.CLOSED,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.g.enter(Priority.LIVE, "a decode");
                            r.at(State.RUNNING, t);
                            t.close();
                            return t;
                        }),
                row(State.RUNNING, "close, interactive", State.CLOSED,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.g.enter(Priority.INTERACTIVE, "a chat");
                            r.at(State.RUNNING, t);
                            t.close();
                            return t;
                        }),
                row(State.RUNNING, "a yield point of a live call: no move", State.RUNNING,
                        "live=1 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(Priority.LIVE, "a decode"));
                            r.at(State.RUNNING, t);
                            t.yieldPoint(() -> false);
                            return t;
                        }),
                row(State.RUNNING, "a nested call's yield point and close: its outer's, and no move", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=1 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                            var nested = r.g.enter(Priority.BATCH, "its upscale");
                            r.at(State.RUNNING, nested);
                            nested.yieldPoint(() -> false);
                            nested.close();
                            assertEquals(State.RUNNING, t.state());
                            return nested;
                        }),
                row(State.CLOSED, "close again, and a yield point: no move", State.CLOSED,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=its",
                        List.of(), r -> {
                            var t = r.g.enter(Priority.BATCH, "an image");
                            t.close();
                            r.at(State.CLOSED, t);
                            t.close();
                            t.yieldPoint(() -> false);
                            return t;
                        }));
    }

    /** Each move of the table, as its row says: the state it ends in, the figures, and the lines said. */
    @TestFactory
    Stream<DynamicTest> eachMoveOfTheTable() {
        var n = new AtomicLong();
        return rows().stream().map(row -> DynamicTest.dynamicTest(row.name(), () -> {
            try (var r = new Rig("row-" + n.incrementAndGet(), row.maxPark())) {
                var t = row.event().on(r);
                if (t != null) assertEquals(row.to(), t.state());
                assertEquals(row.figures(), figures(r.g, t));
                var said = List.copyOf(r.said);
                assertEquals(row.lines().size(), said.size(), said.toString());
                for (int i = 0; i < said.size(); i++)
                    assertTrue(said.get(i).matches(row.lines().get(i)), said.get(i) + " isn't " + row.lines().get(i));
            }
        }));
    }

    /**
     * A thread whose wait in a park is over, but which hasn't run again yet, waits in no park: so a stop of the one
     * thread waiting in the next park ends that park, rather than leave the turn parked with no one waiting in it while
     * its engine steps. The other thread's lag is the machine's, so this runs the race many times.
     */
    @Test
    void aStopEndsTheNextParkWhileAThreadOfTheLastOneLags() throws Exception {
        int raced = 0;
        for (int i = 0; i < 100; i++) {
            var stop = new AtomicBoolean();
            Thread a = null, b = null;
            try (var r = new Rig("lag-" + i, Duration.ofMillis(20))) {
                var t = r.later(r.g.enter(Priority.BATCH, "an image"));
                r.later(r.g.enter(Priority.INTERACTIVE, "a chat"));   // a maxPark step ends each park; the next parks
                var first = new CompletableFuture<State>();
                a = Thread.ofPlatform().start(() -> {
                    t.yieldPoint(stop::get);
                    stop.set(true);
                    t.yieldPoint(stop::get);   // parks again, and its stop ends that park: it is the only thread in it
                    first.complete(t.state());
                });
                r.parked();
                b = Thread.ofPlatform().start(() -> t.yieldPoint(() -> false));   // waits in the same park
                r.until(() -> t.job().yieldPoints() == 2, "the second never came");
                if (t.job().yields() != 1) continue;   // it came after the park: a park of its own, not this race
                raced++;
                assertEquals(State.RUNNING, first.get(10, TimeUnit.SECONDS), "run " + i + ": " + r.g.stats());
            } finally {
                stop.set(true);
                if (a != null) a.join(10_000);
                if (b != null) b.join(10_000);
            }
        }
        assertTrue(raced >= 50, "the second thread joined the park in only " + raced + " of 100 runs");
    }

    // ---- random interleavings ----

    /** The first seed and how many runs: to rerun a failing one alone, set FIRST_SEED to its seed and RUNS to 1. */
    static final long FIRST_SEED = 949;
    static final int RUNS = 1200;
    /** What a job's summary line says, after the device. */
    static final Pattern SUMMARY_LINE = Pattern.compile(".+: (\\d+) yield points?, yielded (\\d+)×, waited [0-9.]+ s "
            + "\\(longest park [0-9.]+ s\\), (\\d+) maxPark steps?");

    /** What one run's gate logged, by its device; the handler throws or dawdles on some lines, as the run's seed says. */
    static final Map<String, Book> BOOKS = new ConcurrentHashMap<>();

    static final class Book {
        final List<String> lines = Collections.synchronizedList(new ArrayList<>());
        final List<String> errors = Collections.synchronizedList(new ArrayList<>());
        private final Random r;

        Book(long seed) { this.r = new Random(seed); }

        /** Keeps the line, then, as the seed says, throws, keeps the thread busy a while, or does neither. */
        void publish(java.util.logging.LogRecord rec) {
            lines.add(rec.getMessage());
            if (rec.getLevel().intValue() >= java.util.logging.Level.SEVERE.intValue()) errors.add(rec.getMessage());
            int what;
            synchronized (r) { what = r.nextInt(8); }
            if (what == 0) throw new IllegalStateException("a broken handler");
            if (what == 1) {   // busy rather than asleep, as a slow handler writing the line is
                long until = System.nanoTime() + TimeUnit.MICROSECONDS.toNanos(100);
                while (System.nanoTime() < until) Thread.onSpinWait();
            }
        }
    }

    /**
     * Random interleavings of everything that moves a turn: batch calls entering, waiting, parking, stepping and
     * closing, from their own thread or another (a cancel, while the engine winds down), nested calls, stops, and live
     * and interactive work coming and going, while the log handler throws or dawdles. After each run the books must add
     * up: the gate's totals are the sums of the jobs said at their closes, each turn closed once, the last job is the
     * last call's, nothing is left parked, and nothing escaped a yield point. Each run's script comes from its seed, so
     * a failure names its seed and reruns the same calls; the threads' timing is the machine's, so a rerun may need a
     * few tries to interleave the same way.
     */
    @Test
    void randomInterleavingsKeepTheBooks() throws Exception {
        var log = java.util.logging.Logger.getLogger(GpuGate.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord rec) {
                String m = rec.getMessage();
                if (!m.startsWith("GPU prop-")) return;
                var book = BOOKS.get(m.substring(4, m.indexOf(':')));
                if (book != null) book.publish(rec);
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        var level = log.getLevel();
        boolean parents = log.getUseParentHandlers();
        log.setLevel(java.util.logging.Level.ALL);
        log.setUseParentHandlers(false);   // thousands of summaries: not for the console
        log.addHandler(h);
        long t0 = System.nanoTime();
        try {
            for (long seed = FIRST_SEED; seed < FIRST_SEED + RUNS; seed++) {
                try {
                    run(seed);
                } catch (Throwable e) {
                    throw new AssertionError("seed " + seed + " (set FIRST_SEED = " + seed + " and RUNS = 1 to rerun it): "
                            + e.getMessage(), e);
                } finally {
                    BOOKS.remove("prop-" + seed);
                }
            }
        } finally {
            log.removeHandler(h);
            log.setLevel(level);
            log.setUseParentHandlers(parents);
        }
        System.out.printf("GpuGateStateTest: %d random interleavings in %.1f s%n", RUNS, (System.nanoTime() - t0) / 1e9);
    }

    static void run(long seed) throws Exception {
        var r = new Random(seed);
        String device = "prop-" + seed;
        var book = new Book(r.nextLong());
        BOOKS.put(device, book);
        Duration linger = r.nextBoolean() ? Duration.ZERO : Duration.ofMillis(1);
        Duration maxPark = switch (r.nextInt(3)) {
            case 0 -> Duration.ZERO;
            case 1 -> Duration.ofMillis(2);
            default -> Duration.ofMillis(5);
        };
        GpuGate g = new GpuGate(device, linger, maxPark);
        var escaped = new CopyOnWriteArrayList<Throwable>();
        var turns = new CopyOnWriteArrayList<GpuGate.Turn>();          // every turn given out
        var ownTurns = new CopyOnWriteArrayList<GpuGate.Turn>();       // those known to hold a batch turn of their own
        var liveEnters = new AtomicLong();
        var interactiveEnters = new AtomicLong();
        int batchWorkers = 1 + r.nextInt(3), higherWorkers = 1 + r.nextInt(3);
        var go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < batchWorkers; w++) {
            var script = new Random(r.nextLong());
            int worker = w;
            threads.add(Thread.ofPlatform().unstarted(() -> {
                try {
                    go.await();
                    batchWorker(g, worker, script, turns, ownTurns, liveEnters, escaped);
                } catch (Throwable e) {
                    escaped.add(e);
                }
            }));
        }
        for (int w = 0; w < higherWorkers; w++) {
            var script = new Random(r.nextLong());
            threads.add(Thread.ofPlatform().unstarted(() -> {
                try {
                    go.await();
                    for (int k = 0, n = 5 + script.nextInt(16); k < n; k++) {
                        boolean live = script.nextBoolean();
                        (live ? liveEnters : interactiveEnters).incrementAndGet();
                        try (var t = g.enter(live ? Priority.LIVE : Priority.INTERACTIVE, "higher")) {
                            turns.add(t);
                            busy(script.nextInt(200));
                        }
                        if (script.nextBoolean()) Thread.yield();
                    }
                } catch (Throwable e) {
                    escaped.add(e);
                }
            }));
        }
        threads.forEach(Thread::start);
        go.countDown();
        for (Thread th : threads) {
            th.join(10_000);
            assertFalse(th.isAlive(), "a thread left waiting: " + g.stats() + "\n" + stack(th));
        }

        assertEquals(List.of(), escaped, "escaped");
        var s = g.stats();
        assertEquals("idle", s.state(), s.toString());
        assertFalse(s.batchParked(), s.toString());
        assertEquals(0, s.batchWaiting(), s.toString());
        assertEquals(liveEnters.get(), s.liveTurns());
        assertEquals(interactiveEnters.get(), s.interactiveTurns());
        for (var t : turns) assertEquals(State.CLOSED, t.state(), t.toString());

        // the gate's totals are the sums of the jobs said at their closes, one for each batch turn
        List<String> summaries = new ArrayList<>();
        long yields = 0, maxParkSteps = 0;
        synchronized (book.lines) {
            for (String line : book.lines) {
                Matcher m = SUMMARY_LINE.matcher(line);
                if (!m.matches()) continue;
                summaries.add(line.substring(("GPU " + device + ": ").length()));
                yields += Long.parseLong(m.group(2));
                maxParkSteps += Long.parseLong(m.group(3));
            }
        }
        assertEquals(List.of(), book.errors, "a move the table doesn't have");
        assertEquals(s.batchTurns(), summaries.size(), "a job said for each batch turn, once: " + summaries);
        assertEquals(s.yields(), yields, "yields");
        assertEquals(s.maxParkSteps(), maxParkSteps, "maxPark steps");
        assertTrue(s.parks() >= s.yields() && s.parks() <= s.yields() + s.batchTurns(),
                "parks: each a yield, or one at a call's start: " + s);
        assertTrue(s.maxParkSteps() <= s.parks() && s.longestPark().compareTo(s.parked()) <= 0,
                "a maxPark step ends a park; the longest park is one of them: " + s);
        for (var t : ownTurns) {   // a job's own figures fit together, and within the gate's
            var j = t.job();
            assertTrue(j.yields() <= j.yieldPoints() && j.maxParkSteps() <= j.yields() + 1
                    && j.longestPark().compareTo(j.waited()) <= 0 && j.longestPark().compareTo(s.longestPark()) <= 0,
                    j + " in " + s);
        }
        var unclaimed = new ArrayList<>(summaries);
        for (var t : ownTurns)
            assertTrue(unclaimed.remove(t.job().summary()), t.job() + " not said at its close, or changed after");
        if (s.lastJob() != null) assertTrue(summaries.contains(s.lastJob().summary()), s.lastJob().toString());

        // the last job is the last batch call's to close
        var last = g.enter(Priority.BATCH, "the last");
        last.yieldPoint(() -> false);
        last.close();
        assertEquals(last.job(), g.stats().lastJob());
    }

    /**
     * One batch worker's script: jobs, some entered already stopped (so they give up queued, or parked at their start,
     * or just after taking the turn), each holding the device's batch turn alone once entered, stepping a few times,
     * some with a second thread of the call stepping beside it (interrupted at some step), with nested calls and live calls of its own between
     * steps, stopped at some step, and closed by itself or, mid-run, by a canceller on another thread.
     */
    static void batchWorker(GpuGate g, int worker, Random script, List<GpuGate.Turn> turns,
                            List<GpuGate.Turn> ownTurns, AtomicLong liveEnters, List<Throwable> escaped)
            throws InterruptedException {
        for (int j = 0, jobs = 1 + script.nextInt(4); j < jobs; j++) {
            var stop = new AtomicBoolean(script.nextInt(5) == 0);
            GpuGate.Turn t;
            try {
                t = g.enter(Priority.BATCH, "job-" + worker + "-" + j, stop::get);
            } catch (CancellationException e) {
                continue;   // gave up at its start
            }
            turns.add(t);
            ownTurns.add(t);   // a fresh turn: this thread held none open
            if (g.batchTurn() != t || t.state() != State.RUNNING)   // one batch call per device at a time
                escaped.add(new AssertionError(t + " entered as " + t.state() + " beside " + g.batchTurn()));
            int steps = 1 + script.nextInt(6);
            int cancelAt = script.nextInt(3) == 0 ? script.nextInt(steps) : -1;
            Thread canceller = null;
            Thread second = null;   // another thread of the call, at yield points of its own (it parks with the first)
            if (script.nextInt(3) == 0) {
                var shared = t;
                int points = 1 + script.nextInt(4);
                int interruptAt = script.nextInt(4) == 0 ? script.nextInt(points) : -1;
                second = Thread.ofPlatform().start(() -> {
                    for (int k = 0; k < points; k++) {
                        if (k == interruptAt) Thread.currentThread().interrupt();   // its yield points return at once
                        try { shared.yieldPoint(stop::get); } catch (Throwable e) { escaped.add(e); }
                    }
                });
            }
            for (int k = 0; k < steps; k++) {
                if (k == cancelAt) {
                    var closeIt = t;
                    boolean stopIt = script.nextBoolean();
                    canceller = Thread.ofPlatform().start(() -> {
                        if (stopIt) stop.set(true);
                        closeIt.wake();
                        try { closeIt.close(); } catch (Throwable e) { escaped.add(e); }
                    });
                }
                switch (script.nextInt(6)) {
                    case 0 -> {   // a nested batch call: shares the turn, or, if a cancel closed it, takes one of its own
                        try (var nested = g.enter(Priority.BATCH, "nested-" + worker + "-" + j)) {
                            turns.add(nested);
                            nested.yieldPoint(stop::get);
                        } catch (CancellationException e) {
                            // gave up at its start
                        }
                    }
                    case 1 -> {   // a live call of its own, made and done between two steps
                        liveEnters.incrementAndGet();
                        var live = g.enter(Priority.LIVE, "its decode");
                        turns.add(live);
                        live.close();
                    }
                    default -> {}
                }
                try {
                    t.yieldPoint(stop::get);
                } catch (Throwable e) {
                    escaped.add(e);
                }
                if (script.nextInt(10) == 0) stop.set(true);
            }
            try {
                t.close();
                if (script.nextBoolean()) t.close();
            } catch (Throwable e) {
                escaped.add(e);
            }
            if (canceller != null) canceller.join();
            if (second != null) second.join();
        }
    }

    /** Holds the thread busy, as a decode holds the GPU, for about this many microseconds. */
    static void busy(int micros) {
        long until = System.nanoTime() + TimeUnit.MICROSECONDS.toNanos(micros);
        while (System.nanoTime() < until) Thread.onSpinWait();
    }

    static String stack(Thread th) {
        var b = new StringBuilder(th.getName()).append(' ').append(th.getState());
        for (var e : th.getStackTrace()) b.append("\n  at ").append(e);
        return b.toString();
    }
}
