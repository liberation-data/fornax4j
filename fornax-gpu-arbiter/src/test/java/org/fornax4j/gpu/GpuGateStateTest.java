package org.fornax4j.gpu;

import org.fornax4j.gpu.GpuGate.State;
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
import java.util.Set;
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
                State.READING, EnumSet.noneOf(State.class),
                State.RUNNING, EnumSet.of(State.RUNNING, State.PARKED, State.CLOSED),
                State.PARKED, EnumSet.of(State.RUNNING, State.CLOSED),
                State.HANDED_OVER, EnumSet.noneOf(State.class),
                State.WINDING_DOWN, EnumSet.noneOf(State.class),
                State.CLOSED, EnumSet.noneOf(State.class)), GpuGate.MOVES);
        // a background turn makes a batch turn's moves, and hands the batch turn to batch work and back
        assertEquals(Map.of(
                State.NEW, EnumSet.of(State.QUEUED, State.PARKED_AT_START, State.RUNNING, State.CLOSED),
                State.QUEUED, EnumSet.of(State.PARKED_AT_START, State.RUNNING, State.CLOSED),
                State.PARKED_AT_START, EnumSet.of(State.RUNNING, State.HANDED_OVER, State.CLOSED),
                State.READING, EnumSet.noneOf(State.class),
                State.RUNNING, EnumSet.of(State.RUNNING, State.PARKED, State.HANDED_OVER, State.CLOSED),
                State.PARKED, EnumSet.of(State.RUNNING, State.HANDED_OVER, State.CLOSED),
                State.HANDED_OVER, EnumSet.of(State.RUNNING, State.WINDING_DOWN, State.CLOSED),
                State.WINDING_DOWN, EnumSet.of(State.WINDING_DOWN, State.CLOSED),
                State.CLOSED, EnumSet.noneOf(State.class)), GpuGate.BACKGROUND_MOVES);
        for (State from : State.values()) {   // all a batch turn's, and more
            assertTrue(GpuGate.BACKGROUND_MOVES.get(from).containsAll(GpuGate.MOVES.get(from)), from.name());
        }
        assertEquals(Map.of(
                State.NEW, EnumSet.of(State.RUNNING, State.CLOSED),
                State.QUEUED, EnumSet.noneOf(State.class),
                State.PARKED_AT_START, EnumSet.noneOf(State.class),
                State.READING, EnumSet.noneOf(State.class),
                State.RUNNING, EnumSet.of(State.CLOSED),
                State.PARKED, EnumSet.noneOf(State.class),
                State.HANDED_OVER, EnumSet.noneOf(State.class),
                State.WINDING_DOWN, EnumSet.noneOf(State.class),
                State.CLOSED, EnumSet.noneOf(State.class)), GpuGate.LIVE_MOVES);
        // an interactive turn reads its input before its first output (#1097), and may end there
        assertEquals(Map.of(
                State.NEW, EnumSet.of(State.READING, State.CLOSED),
                State.QUEUED, EnumSet.noneOf(State.class),
                State.PARKED_AT_START, EnumSet.noneOf(State.class),
                State.READING, EnumSet.of(State.RUNNING, State.CLOSED),
                State.RUNNING, EnumSet.of(State.CLOSED),
                State.PARKED, EnumSet.noneOf(State.class),
                State.HANDED_OVER, EnumSet.noneOf(State.class),
                State.WINDING_DOWN, EnumSet.noneOf(State.class),
                State.CLOSED, EnumSet.noneOf(State.class)), GpuGate.INTERACTIVE_MOVES);
        assertSame(GpuGate.MOVES, GpuGate.moves(WorkClass.BATCH));
        assertSame(GpuGate.BACKGROUND_MOVES, GpuGate.moves(WorkClass.BACKGROUND));
        assertSame(GpuGate.LIVE_MOVES, GpuGate.moves(WorkClass.LIVE));
        assertSame(GpuGate.INTERACTIVE_MOVES, GpuGate.moves(WorkClass.INTERACTIVE));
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
        private final AtomicLong threads = new AtomicLong();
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

        Rig(String device, Duration maxPark) { this(device, maxPark, GpuGate.DEFAULT_STARVE_WINDOW); }

        Rig(String device, Duration maxPark, Duration starveWindow) {
            this.device = device;
            this.g = new GpuGate(device, Duration.ZERO, maxPark, starveWindow);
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

        /**
         * The turn's yield point, on a thread of its own, {@code yielding-1}, {@code yielding-2} and so on in the rig;
         * it gives up once the row is done.
         */
        Parked yielding(GpuGate.Turn t, BooleanSupplier stop) {
            var done = new CompletableFuture<Boolean>();
            Thread th = Thread.ofPlatform().name("yielding-" + threads.incrementAndGet()).start(() -> {
                t.yieldPoint(() -> ending.get() || stop.getAsBoolean());
                done.complete(Thread.currentThread().isInterrupted());
            });
            background.add(done);
            return new Parked(th, done);
        }

        /** A batch call entering on a thread of its own, as {@link #yielding} for its park at its start. */
        CompletableFuture<GpuGate.Turn> entering(String what, BooleanSupplier stop) {
            return entering(WorkClass.BATCH, what, stop);
        }

        /** A call of this class entering on a thread of its own: batch or background, which may wait. */
        CompletableFuture<GpuGate.Turn> entering(WorkClass priority, String what, BooleanSupplier stop) {
            var f = GpuGateTest.supplyOnItsOwn(() -> g.enter(priority, what,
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

        /** The batch turn, batch or background, once it is parked (at its start or a yield point). */
        GpuGate.Turn parked() throws InterruptedException {
            until(() -> g.stats().batchParked() || g.stats().backgroundParked(), "never parked");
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
    record Row(State from, String by, State to, String figures, List<String> lines, Duration maxPark,
               Duration starveWindow, Event event) {
        String name() { return from + " -- " + by + " --> " + to; }
    }

    static Row row(State from, String by, State to, String figures, List<String> lines, Event e) {
        return new Row(from, by, to, figures, lines, Duration.ZERO, GpuGate.DEFAULT_STARVE_WINDOW, e);
    }

    static Row maxParkRow(State from, String by, State to, String figures, List<String> lines, Event e) {
        return new Row(from, by, to, figures, lines, MAX_PARK, GpuGate.DEFAULT_STARVE_WINDOW, e);
    }

    /** A row on a gate whose starvation window is {@link #STARVE_WINDOW}, and no maxPark. */
    static Row starvedRow(State from, String by, State to, String figures, List<String> lines, Event e) {
        return new Row(from, by, to, figures, lines, Duration.ZERO, STARVE_WINDOW, e);
    }

    /** A starved row's window: a call parked more than half of it, 200 ms, is starved. */
    static final Duration STARVE_WINDOW = Duration.ofMillis(400);
    /** The line a park that ends starved says, for interactive work, after {@code at} (" at step 1", or none). */
    static String starvedLine(String at) {
        return "INFO an image parked 0\\.\\d s" + at + " for interactive work; starved, parked 0\\.\\d s of the last"
                + " 0\\.4 s, it runs its next step";
    }

    /** The line a park that ends starved after it was held for an interactive call's first output says. */
    static final String HELD_LINE = "INFO an image parked 0\\.\\d s at step 1 for interactive work; starved, parked"
            + " 0\\.\\d s of the last 0\\.4 s, held 0\\.\\d s for interactive work before its first output, it runs"
            + " its next step";

    /** An interactive turn past its first output ({@link GpuGate.Turn#firstOutput}): it holds no starved step. */
    static GpuGate.Turn streaming(GpuGate.Turn t) {
        t.firstOutput();
        return t;
    }

    /**
     * The figures a row checks, in one line: the gate's, then the turn's job's, then whose the last job is, then, once
     * a background call came, background's own (so the rows with none say nothing of it).
     */
    static String figures(GpuGate g, GpuGate.Turn t) {
        var s = g.stats();
        var j = t == null ? null : t.job();
        String last = s.lastJob() == null ? "none" : s.lastJob().equals(j) ? "its" : "another";
        return "live=" + s.liveRunning() + " interactive=" + s.interactiveRunning() + " batchTurns=" + s.batchTurns()
                + " waiting=" + s.batchWaiting() + " parks=" + s.parks() + " yields=" + s.yields() + " maxParkSteps="
                + s.maxParkSteps() + (j == null ? "" : " | points=" + j.yieldPoints() + " yielded=" + j.yields()
                + " steps=" + j.maxParkSteps()) + " | lastJob=" + last
                + (s.backgroundTurns() == 0 && s.backgroundWaiting() == 0 ? ""
                        : " | background turns=" + s.backgroundTurns() + " waiting=" + s.backgroundWaiting()
                        + " queue=" + g.queued());
    }

    static final String YIELDED = "FINE an image yielded at step 1 for live work, waited \\d+ ms";
    static final String SUMMARY = "(FINE|INFO) an image: .*";

    /** The line a foreign thread's yield point says, once per turn: the rig's {@code yielding-n} threads by number. */
    static String foreign(int thread, int model) {
        return "WARNING an image: a yield point from thread yielding-" + thread + ", not its model's thread yielding-"
                + model + "; it waits for a park to end but doesn't count";
    }

    static List<Row> rows() {
        return List.of(
                row(State.NEW, "enter, live", State.RUNNING,
                        "live=1 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.listen();
                            return r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                        }),
                row(State.NEW, "enter, interactive: before its first output", State.READING,
                        "live=0 interactive=1 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.listen();
                            var t = r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            assertEquals(1, r.g.stats().interactiveReading());
                            return t;
                        }),
                row(State.READING, "its first output, said twice", State.RUNNING,
                        "live=0 interactive=1 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            r.at(State.READING, t);
                            t.firstOutput();
                            t.firstOutput();   // again: no move
                            assertEquals(0, r.g.stats().interactiveReading());
                            return t;
                        }),
                row(State.READING, "close: stopped or failed before its first output", State.CLOSED,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.g.enter(WorkClass.INTERACTIVE, "a chat");
                            r.at(State.READING, t);
                            t.close();
                            t.firstOutput();   // after its close: no move
                            assertEquals(0, r.g.stats().interactiveReading());
                            return t;
                        }),
                row(State.RUNNING, "a first output of a live or a batch call: no move", State.RUNNING,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            var live = r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            r.at(State.RUNNING, t);
                            live.firstOutput();
                            t.firstOutput();
                            assertEquals(State.RUNNING, live.state());
                            assertEquals(0, r.g.stats().interactiveReading());
                            return t;
                        }),
                row(State.NEW, "enter, batch, the turn free", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.listen();
                            return r.later(r.g.enter(WorkClass.BATCH, "an image"));
                        }),
                row(State.NEW, "enter, batch, higher work pending", State.PARKED_AT_START,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            r.listen();
                            r.entering("an image", () -> false);
                            return r.parked();
                        }),
                row(State.NEW, "enter, batch, the turn held", State.QUEUED,
                        "live=0 interactive=0 batchTurns=1 waiting=1 parks=0 yields=0 maxParkSteps=0 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.BATCH, "another"));
                            r.listen();
                            r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            return null;
                        }),
                row(State.QUEUED, "the turn freed", State.RUNNING,
                        "live=0 interactive=0 batchTurns=2 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=another",
                        List.of("FINE another: .*"), r -> {
                            var first = r.g.enter(WorkClass.BATCH, "another");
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
                            var first = r.g.enter(WorkClass.BATCH, "another");
                            r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            r.at(State.QUEUED, null);
                            first.close();
                            r.until(() -> r.g.batchTurn() != null && r.g.batchTurn() != first, "never took the turn");
                            return r.parked();
                        }),
                row(State.QUEUED, "a stop", State.CLOSED,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.BATCH, "another"));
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
                            var live = r.g.enter(WorkClass.LIVE, "a decode");
                            var next = r.entering("an image", () -> false);
                            r.at(State.PARKED_AT_START, r.parked());
                            live.close();
                            return next.get(10, TimeUnit.SECONDS);
                        }),
                maxParkRow(State.PARKED_AT_START, "maxPark passed, no live call", State.RUNNING,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=1"
                                + " | points=0 yielded=0 steps=1 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            var next = r.entering("an image", () -> false);
                            r.at(State.PARKED_AT_START, r.parked());
                            return next.get(10, TimeUnit.SECONDS);
                        }),
                starvedRow(State.PARKED_AT_START, "the call starved, no live call", State.RUNNING,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(starvedLine("")), r -> {
                            r.later(streaming(r.g.enter(WorkClass.INTERACTIVE, "a chat")));
                            var next = r.entering("an image", () -> false);
                            r.at(State.PARKED_AT_START, r.parked());
                            var t = next.get(10, TimeUnit.SECONDS);
                            assertEquals(1, t.job().starvedSteps(), t.job().toString());
                            assertEquals(1, r.g.stats().starvedSteps());
                            return t;
                        }),
                starvedRow(State.PARKED_AT_START, "starved, a live call running: it parks on",
                        State.PARKED_AT_START,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            r.entering("an image", () -> false);
                            var t = r.parked();
                            r.at(State.PARKED_AT_START, t);
                            Thread.sleep(400);   // starved at 200 ms, but live work goes first
                            assertEquals(0, r.g.stats().starvedSteps());
                            return t;
                        }),
                row(State.PARKED_AT_START, "a stop (and enter gives up)", State.CLOSED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=its",
                        List.of(SUMMARY), r -> {
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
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
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            var outcome = new CompletableFuture<Throwable>();
                            Thread th = Thread.ofPlatform().start(() -> {
                                try { r.g.enter(WorkClass.BATCH, "an image").close(); outcome.complete(null); }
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
                            var live = r.g.enter(WorkClass.LIVE, "a decode");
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
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.at(State.RUNNING, t);
                            t.yieldPoint(() -> false);
                            return t;
                        }),
                row(State.RUNNING, "a yield point, higher work pending", State.PARKED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            r.at(State.RUNNING, t);
                            r.yielding(t, () -> false);
                            assertSame(t, r.parked());
                            return t;
                        }),
                row(State.RUNNING, "a yield point from a foreign thread, twice: no move", State.RUNNING,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=1 yielded=0 steps=0 | lastJob=none",
                        List.of(foreign(2, 1)), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.yielding(t, () -> false).await();   // yielding-1, its model's thread
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            r.at(State.RUNNING, t);
                            // yielding-2: it doesn't park, though live work runs, and its second says nothing more
                            var twice = new CompletableFuture<Void>();
                            Thread.ofPlatform().name("yielding-2").start(() -> {
                                t.yieldPoint(() -> false);
                                t.yieldPoint(() -> false);
                                twice.complete(null);
                            });
                            twice.get(10, TimeUnit.SECONDS);
                            return t;
                        }),
                row(State.PARKED, "a yield point from a foreign thread, twice, and its stop: no move", State.PARKED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(foreign(2, 1)), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            var model = r.yielding(t, () -> false);   // yielding-1, its model's thread, parks
                            r.at(State.PARKED, r.parked());
                            var stop = new AtomicBoolean();
                            var first = new CountDownLatch(1);
                            var twice = new CompletableFuture<Void>();
                            Thread.ofPlatform().name("yielding-2").start(() -> {
                                t.yieldPoint(stop::get);   // waits for the park to end, without joining it
                                first.countDown();
                                t.yieldPoint(stop::get);   // stopped: returns at once, and says nothing more
                                twice.complete(null);
                            });
                            r.until(() -> r.said.size() == 1, "the foreign yield point never said so");
                            assertFalse(first.await(50, TimeUnit.MILLISECONDS), "it ran a step while live work runs");
                            stop.set(true);   // its stop ends its own wait only, not the park
                            t.wake();
                            twice.get(10, TimeUnit.SECONDS);
                            Thread.sleep(50);
                            assertFalse(model.done().isDone(), "the model's thread ran a step while live work runs");
                            return t;
                        }),
                row(State.PARKED, "an interrupt of a foreign thread: no move", State.PARKED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(foreign(2, 1)), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            var model = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            var other = r.yielding(t, () -> false);
                            r.until(() -> r.said.size() == 1, "the foreign yield point never said so");
                            other.thread().interrupt();   // ends its own wait only, not the park
                            assertTrue(other.done().get(10, TimeUnit.SECONDS), "the interrupt kept");
                            Thread.sleep(50);
                            assertFalse(model.done().isDone(), "the model's thread ran a step while live work runs");
                            return t;
                        }),
                row(State.PARKED, "a stop of its model's thread, a foreign one waiting", State.RUNNING,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(foreign(2, 1), YIELDED), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            var stop = new AtomicBoolean();
                            var model = r.yielding(t, stop::get);
                            r.at(State.PARKED, r.parked());
                            var other = r.yielding(t, () -> false);
                            r.until(() -> r.said.size() == 1, "the foreign yield point never said so");
                            stop.set(true);   // the park's own thread: its stop ends the park
                            t.wake();
                            model.await();
                            other.await();   // its wait ends with the park
                            return t;
                        }),
                row(State.PARKED, "an interrupt of its model's thread, a foreign one waiting", State.RUNNING,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(foreign(2, 1), YIELDED), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            var model = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            var other = r.yielding(t, () -> false);
                            r.until(() -> r.said.size() == 1, "the foreign yield point never said so");
                            model.thread().interrupt();
                            assertTrue(model.done().get(10, TimeUnit.SECONDS), "the interrupt kept");
                            assertFalse(other.done().get(10, TimeUnit.SECONDS), "its wait ends with the park");
                            return t;
                        }),
                row(State.PARKED, "a close from another thread, a foreign one waiting", State.CLOSED,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=its",
                        List.of(foreign(2, 1), YIELDED, "INFO an image: 1 yield point, yielded 1×, .*"), r -> {
                            var t = r.g.enter(WorkClass.BATCH, "an image");
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            var model = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            var other = r.yielding(t, () -> false);
                            r.until(() -> r.said.size() == 1, "the foreign yield point never said so");
                            t.close();
                            assertFalse(other.done().get(10, TimeUnit.SECONDS), "its wait ends with the close");
                            Thread.sleep(50);
                            assertFalse(model.done().isDone(), "the model's thread waits on, as live work runs");
                            return t;
                        }),
                row(State.PARKED, "higher work done", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(YIELDED), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            var live = r.g.enter(WorkClass.LIVE, "a decode");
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
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            p.await();
                            return t;
                        }),
                starvedRow(State.PARKED, "the call starved, no live call", State.RUNNING,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(starvedLine(" at step 1")), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(streaming(r.g.enter(WorkClass.INTERACTIVE, "a chat")));
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            p.await();
                            assertEquals(1, t.job().starvedSteps(), t.job().toString());
                            assertEquals(1, r.g.stats().starvedSteps());
                            return t;
                        }),
                starvedRow(State.PARKED, "starved, an interactive call before its first output: it parks on",
                        State.PARKED,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a cold chat"));
                            r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            r.until(t::heldForFirstOutput, "never starved");   // starved at 200 ms, held for the chat
                            Thread.sleep(200);
                            assertEquals(0, r.g.stats().starvedSteps());
                            return t;
                        }),
                starvedRow(State.PARKED, "held for an interactive call's first output, which comes", State.RUNNING,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(HELD_LINE), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            var chat = r.later(r.g.enter(WorkClass.INTERACTIVE, "a cold chat"));
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            r.until(t::heldForFirstOutput, "never starved");
                            chat.firstOutput();
                            p.await();
                            assertEquals(1, t.job().starvedSteps(), t.job().toString());
                            return t;
                        }),
                starvedRow(State.PARKED, "held for an interactive call that ends before its first output",
                        State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(HELD_LINE), r -> {
                            // a second chat, streaming, holds the park on past the first one's close
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            var chat = r.g.enter(WorkClass.INTERACTIVE, "a cold chat");
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            r.until(t::heldForFirstOutput, "never starved");
                            var other = streaming(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            chat.close();   // stopped or failed before its first output
                            p.await();
                            other.close();
                            assertEquals(1, t.job().starvedSteps(), t.job().toString());
                            return t;
                        }),
                row(State.PARKED, "a stop", State.RUNNING,
                        "live=1 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none",
                        List.of(YIELDED), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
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
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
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
                            var t = r.g.enter(WorkClass.BATCH, "an image");
                            r.later(r.g.enter(WorkClass.LIVE, "a decode"));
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
                            var t = r.g.enter(WorkClass.BATCH, "an image");
                            t.yieldPoint(() -> false);
                            r.at(State.RUNNING, t);
                            t.close();
                            return t;
                        }),
                row(State.RUNNING, "close, live", State.CLOSED,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.g.enter(WorkClass.LIVE, "a decode");
                            r.at(State.RUNNING, t);
                            t.close();
                            return t;
                        }),
                row(State.RUNNING, "close, interactive", State.CLOSED,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = streaming(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            r.at(State.RUNNING, t);
                            t.close();
                            return t;
                        }),
                row(State.RUNNING, "a yield point of a live call: no move", State.RUNNING,
                        "live=1 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.LIVE, "a decode"));
                            r.at(State.RUNNING, t);
                            t.yieldPoint(() -> false);
                            return t;
                        }),
                row(State.RUNNING, "a nested call's yield point and close: its outer's, and no move", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=1 yielded=0 steps=0 | lastJob=none",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BATCH, "an image"));
                            var nested = r.g.enter(WorkClass.BATCH, "its upscale");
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
                            var t = r.g.enter(WorkClass.BATCH, "an image");
                            t.close();
                            r.at(State.CLOSED, t);
                            t.close();
                            t.yieldPoint(() -> false);
                            return t;
                        }),

                // ---- background (#975): a batch turn's moves, but queued after batch calls, and no maxPark ----

                row(State.NEW, "enter, background, the turn free", State.RUNNING,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            r.listen();
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            assertEquals("background", r.g.stats().state());
                            return t;
                        }),
                row(State.NEW, "enter, background, higher work pending", State.PARKED_AT_START,
                        "live=0 interactive=1 batchTurns=0 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            r.listen();
                            r.entering(WorkClass.BACKGROUND, "an index", () -> false);
                            return r.parked();
                        }),
                row(State.NEW, "enter, background, a batch call waiting: behind it", State.QUEUED,
                        "live=0 interactive=0 batchTurns=1 waiting=1 parks=0 yields=0 maxParkSteps=0 | lastJob=none"
                                + " | background turns=0 waiting=1 queue=[BATCH, BACKGROUND]",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.BATCH, "another"));
                            r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            r.listen();
                            r.entering(WorkClass.BACKGROUND, "an index", () -> false);
                            r.until(() -> r.g.stats().backgroundWaiting() == 1, "never queued");
                            return null;
                        }),
                row(State.NEW, "enter, batch, a background call waiting: ahead of it", State.QUEUED,
                        "live=0 interactive=0 batchTurns=1 waiting=1 parks=0 yields=0 maxParkSteps=0 | lastJob=none"
                                + " | background turns=0 waiting=1 queue=[BATCH, BACKGROUND]",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.BATCH, "another"));
                            r.entering(WorkClass.BACKGROUND, "an index", () -> false);
                            r.until(() -> r.g.stats().backgroundWaiting() == 1, "never queued");
                            r.listen();
                            r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            return null;
                        }),
                row(State.QUEUED, "the turn freed, a batch call queued after it: no move", State.QUEUED,
                        "live=0 interactive=0 batchTurns=2 waiting=0 parks=0 yields=0 maxParkSteps=0 | lastJob=another"
                                + " | background turns=0 waiting=1 queue=[BACKGROUND]",
                        List.of("FINE another: .*"), r -> {
                            var first = r.g.enter(WorkClass.BATCH, "another");
                            r.entering(WorkClass.BACKGROUND, "an index", () -> false);
                            r.until(() -> r.g.stats().backgroundWaiting() == 1, "never queued");
                            var image = r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            r.at(State.QUEUED, null);
                            first.close();
                            var t = image.get(10, TimeUnit.SECONDS);   // the batch call took the turn, not the index
                            assertSame(t, r.g.batchTurn());
                            assertEquals(State.RUNNING, t.state());
                            return null;
                        }),
                row(State.QUEUED, "the turn freed, background, first in the queue", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=another"
                                + " | background turns=1 waiting=0 queue=[]",
                        List.of("FINE another: .*"), r -> {
                            var first = r.g.enter(WorkClass.BATCH, "another");
                            var next = r.entering(WorkClass.BACKGROUND, "an index", () -> false);
                            r.until(() -> r.g.stats().backgroundWaiting() == 1, "never queued");
                            r.at(State.QUEUED, null);
                            first.close();
                            return next.get(10, TimeUnit.SECONDS);
                        }),
                row(State.PARKED_AT_START, "higher work done, background", State.RUNNING,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            var chat = r.g.enter(WorkClass.INTERACTIVE, "a chat");
                            var next = r.entering(WorkClass.BACKGROUND, "an index", () -> false);
                            r.at(State.PARKED_AT_START, r.parked());
                            chat.close();
                            return next.get(10, TimeUnit.SECONDS);
                        }),
                maxParkRow(State.PARKED_AT_START, "maxPark passed, background: no move", State.PARKED_AT_START,
                        "live=0 interactive=1 batchTurns=0 waiting=0 parks=1 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            var next = r.entering(WorkClass.BACKGROUND, "an index", () -> false);
                            var t = r.parked();
                            r.at(State.PARKED_AT_START, t);
                            Thread.sleep(MAX_PARK.toMillis() * 6);
                            assertFalse(next.isDone(), "started past maxPark");
                            return t;
                        }),
                row(State.RUNNING, "a yield point, background, a batch call waiting: it hands the turn over",
                        State.HANDED_OVER,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var image = r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            r.at(State.RUNNING, t);
                            var p = r.yielding(t, () -> false);
                            assertSame(image.get(10, TimeUnit.SECONDS), r.g.batchTurn(), "the batch call has it");
                            assertHandedOver(r.g, "batch");
                            assertFalse(p.done().isDone(), "the index ran on");
                            return t;
                        }),
                row(State.PARKED, "a batch call queued, background: it hands the turn over", State.HANDED_OVER,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=2 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            r.entering("an image", () -> false);   // parks at its start, for the chat
                            r.until(() -> r.g.stats().batchParked(), "the batch call never took the turn");
                            assertHandedOver(r.g, "interactive");
                            return t;
                        }),
                row(State.PARKED_AT_START, "a batch call queued, background: it hands the turn over",
                        State.HANDED_OVER,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=2 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            var next = r.entering(WorkClass.BACKGROUND, "an index", () -> false);
                            var t = r.parked();
                            r.at(State.PARKED_AT_START, t);
                            r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchParked(), "the batch call never took the turn");
                            assertHandedOver(r.g, "interactive");
                            assertFalse(next.isDone(), "the index started");
                            return t;
                        }),
                row(State.HANDED_OVER, "the batch call done, nothing higher: it takes the turn back", State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=another | background turns=1 waiting=0"
                                + " queue=[]",
                        List.of(SUMMARY, "FINE an index yielded at step 1 for batch work, waited \\d+ ms"), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var p = handedOver(r, t, () -> false);
                            r.at(State.HANDED_OVER, t);
                            // the gate held over the close, so its summary is said before the index wakes to its line
                            synchronized (r.g) { r.g.batchTurn().close(); }
                            p.await();
                            assertSame(t, r.g.batchTurn());
                            assertEquals("background", r.g.stats().state());
                            assertTrue(r.g.stats().backgroundRunning());
                            return t;
                        }),
                row(State.HANDED_OVER, "the batch call done, interactive work running: no move", State.HANDED_OVER,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=another | background turns=1 waiting=1"
                                + " queue=[BACKGROUND]",
                        List.of(SUMMARY), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var p = handedOver(r, t, () -> false);
                            var image = r.g.batchTurn();
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            var other = r.entering(WorkClass.BACKGROUND, "another index", () -> false);
                            r.until(() -> r.g.stats().backgroundWaiting() == 1, "never queued");
                            r.at(State.HANDED_OVER, t);
                            image.close();
                            Thread.sleep(50);
                            assertNull(r.g.batchTurn(), "the turn is free, but no one may take it");
                            assertFalse(p.done().isDone() || other.isDone(), "ran past interactive work");
                            assertEquals("interactive", r.g.stats().state());
                            assertTrue(r.g.stats().backgroundParked());
                            return t;
                        }),
                row(State.HANDED_OVER, "higher work done: it takes the turn back, ahead of a background call waiting",
                        State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=another | background turns=1 waiting=1"
                                + " queue=[BACKGROUND]",
                        // batch work held its park, then interactive work too: the line names both, in that order
                        List.of("FINE an index yielded at step 1 for batch and interactive work, waited \\d+ "
                                + "ms"), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var p = handedOver(r, t, () -> false);
                            var image = r.g.batchTurn();
                            var chat = r.g.enter(WorkClass.INTERACTIVE, "a chat");
                            r.entering(WorkClass.BACKGROUND, "another index", () -> false);
                            r.until(() -> r.g.stats().backgroundWaiting() == 1, "never queued");
                            image.close();
                            r.at(State.HANDED_OVER, t);
                            chat.close();
                            p.await();
                            assertSame(t, r.g.batchTurn());
                            return t;
                        }),
                row(State.HANDED_OVER, "live work came and went: it takes the turn back, its park for both",
                        State.RUNNING,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=another | background turns=1 waiting=0"
                                + " queue=[]",
                        List.of("FINE an index yielded at step 1 for batch and live work, waited \\d+ ms"), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var p = handedOver(r, t, () -> false);
                            var image = r.g.batchTurn();
                            var live = r.g.enter(WorkClass.LIVE, "a decode");
                            image.close();
                            r.at(State.HANDED_OVER, t);
                            live.close();
                            p.await();
                            assertSame(t, r.g.batchTurn());
                            return t;
                        }),
                row(State.NEW, "enter, background, the turn free but a handed-over call to take it back: behind it",
                        State.QUEUED,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0 | lastJob=another"
                                + " | background turns=1 waiting=1 queue=[BACKGROUND]",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            handedOver(r, t, () -> false);
                            var image = r.g.batchTurn();
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            image.close();
                            assertNull(r.g.batchTurn(), "the turn is free");
                            r.listen();
                            var other = r.entering(WorkClass.BACKGROUND, "another index", () -> false);
                            r.until(() -> r.g.stats().backgroundWaiting() == 1, "never queued");
                            assertNull(r.g.batchTurn(), "taken past the handed-over call");
                            assertFalse(other.isDone());
                            return null;
                        }),
                row(State.WINDING_DOWN, "the batch call done: a background call waiting takes the turn, no move",
                        State.WINDING_DOWN,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=another | background turns=2 waiting=0"
                                + " queue=[]",
                        List.of(SUMMARY), r -> {
                            var t = r.later(windingDown(r));
                            var image = r.g.batchTurn();
                            var other = r.entering(WorkClass.BACKGROUND, "another index", () -> false);
                            r.until(() -> r.g.stats().backgroundWaiting() == 1, "never queued");
                            r.at(State.WINDING_DOWN, t);
                            image.close();
                            // it took the turn while the winding-down call, which holds none, isn't closed yet
                            assertSame(other.get(10, TimeUnit.SECONDS), r.g.batchTurn());
                            return t;
                        }),
                row(State.HANDED_OVER, "a stop", State.WINDING_DOWN,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of("FINE an index yielded at step 1 for batch work, waited \\d+ ms"), r -> {
                            var stop = new AtomicBoolean();
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var p = handedOver(r, t, stop::get);
                            var image = r.g.batchTurn();
                            r.at(State.HANDED_OVER, t);
                            stop.set(true);
                            t.wake();
                            p.await();
                            assertSame(image, r.g.batchTurn(), "the batch call keeps the turn");
                            assertWindingDown(r.g);
                            return t;
                        }),
                row(State.HANDED_OVER, "an interrupt", State.WINDING_DOWN,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of("FINE an index yielded at step 1 for batch work, waited \\d+ ms"), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var p = handedOver(r, t, () -> false);
                            r.at(State.HANDED_OVER, t);
                            p.thread().interrupt();
                            assertTrue(p.done().get(10, TimeUnit.SECONDS), "the interrupt kept");
                            assertWindingDown(r.g);
                            return t;
                        }),
                row(State.HANDED_OVER, "a close from another thread", State.CLOSED,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=its | background turns=1 waiting=0 queue=[]",
                        List.of("FINE an index yielded at step 1 for batch work, waited \\d+ ms",
                                "INFO an index: 1 yield point, yielded 1×, .*"), r -> {
                            var t = r.g.enter(WorkClass.BACKGROUND, "an index");
                            var p = handedOver(r, t, () -> false);
                            var image = r.g.batchTurn();
                            r.at(State.HANDED_OVER, t);
                            t.close();
                            p.await();
                            assertSame(image, r.g.batchTurn(), "the batch call keeps the turn");
                            assertFalse(r.g.stats().backgroundParked() || r.g.stats().backgroundRunning());
                            return t;
                        }),
                row(State.HANDED_OVER, "a stop, at its start (and enter gives up)", State.CLOSED,
                        "live=0 interactive=1 batchTurns=1 waiting=0 parks=2 yields=0 maxParkSteps=0"
                                + " | points=0 yielded=0 steps=0 | lastJob=its | background turns=1 waiting=0 queue=[]",
                        List.of("FINE an index: 0 yield points, .*"), r -> {
                            var stop = new AtomicBoolean();
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            var next = r.entering(WorkClass.BACKGROUND, "an index", stop::get);
                            var t = r.parked();
                            r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchParked(), "the batch call never took the turn");
                            r.at(State.HANDED_OVER, t);
                            stop.set(true);
                            t.wake();
                            var e = assertThrows(ExecutionException.class, () -> next.get(10, TimeUnit.SECONDS));
                            assertInstanceOf(CancellationException.class, e.getCause());
                            return t;
                        }),
                row(State.WINDING_DOWN, "a yield point: counted, and no park", State.WINDING_DOWN,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=2 yielded=1 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            var t = r.later(windingDown(r));
                            r.at(State.WINDING_DOWN, t);
                            t.yieldPoint(() -> false);   // a batch call holds the turn and waits for none: no park
                            return t;
                        }),
                row(State.WINDING_DOWN, "close", State.CLOSED,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=its | background turns=1 waiting=0 queue=[]",
                        List.of("INFO an index: 1 yield point, yielded 1×, .*"), r -> {
                            var t = windingDown(r);
                            var image = r.g.batchTurn();
                            r.at(State.WINDING_DOWN, t);
                            t.close();
                            assertSame(image, r.g.batchTurn(), "it held no turn to free");
                            return t;
                        }),
                row(State.RUNNING, "a yield point, background, higher work pending", State.PARKED,
                        "live=0 interactive=1 batchTurns=0 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            r.at(State.RUNNING, t);
                            r.yielding(t, () -> false);
                            assertSame(t, r.parked());
                            assertEquals("interactive", r.g.stats().state());
                            return t;
                        }),
                maxParkRow(State.PARKED, "maxPark passed, background: no move", State.PARKED,
                        "live=0 interactive=1 batchTurns=0 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            r.later(r.g.enter(WorkClass.INTERACTIVE, "a chat"));
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            Thread.sleep(MAX_PARK.toMillis() * 6);
                            assertFalse(p.done().isDone(), "ran a step past maxPark");
                            return t;
                        }),
                row(State.PARKED, "higher work done, background", State.RUNNING,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=1 yields=1 maxParkSteps=0"
                                + " | points=1 yielded=1 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of("FINE an index yielded at step 1 for interactive work, waited \\d+ ms"), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var chat = r.g.enter(WorkClass.INTERACTIVE, "a chat");
                            var p = r.yielding(t, () -> false);
                            r.at(State.PARKED, r.parked());
                            chat.close();
                            p.await();
                            return t;
                        }),
                row(State.RUNNING, "close, background, a batch call waiting: it takes the turn", State.CLOSED,
                        "live=0 interactive=0 batchTurns=1 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=1 yielded=0 steps=0 | lastJob=its | background turns=1 waiting=0 queue=[]",
                        List.of("FINE an index: 1 yield point, yielded 0×, waited 0.0 s \\(longest park 0.0 s\\), "
                                + "0 maxPark steps"),
                        r -> {
                            var t = r.g.enter(WorkClass.BACKGROUND, "an index");
                            t.yieldPoint(() -> false);
                            var image = r.entering("an image", () -> false);
                            r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
                            r.at(State.RUNNING, t);
                            t.close();
                            assertSame(image.get(10, TimeUnit.SECONDS), r.g.batchTurn());
                            return t;
                        }),
                row(State.RUNNING, "a nested batch call in a background one: its outer's, and no move", State.RUNNING,
                        "live=0 interactive=0 batchTurns=0 waiting=0 parks=0 yields=0 maxParkSteps=0"
                                + " | points=1 yielded=0 steps=0 | lastJob=none | background turns=1 waiting=0 queue=[]",
                        List.of(), r -> {
                            var t = r.later(r.g.enter(WorkClass.BACKGROUND, "an index"));
                            var nested = r.g.enter(WorkClass.BATCH, "its thumbnail");
                            assertEquals(WorkClass.BACKGROUND, nested.priority(), "the outer's class");
                            r.at(State.RUNNING, nested);
                            nested.yieldPoint(() -> false);
                            nested.close();
                            assertEquals(State.RUNNING, t.state());
                            return nested;
                        }));
    }

    /**
     * Brings a running background turn to HANDED_OVER at a yield point on a thread of its own, a batch call taking the
     * batch turn: the yielding thread, parked.
     */
    static Parked handedOver(Rig r, GpuGate.Turn t, BooleanSupplier stop) throws Exception {
        var image = r.entering("an image", () -> false);
        r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
        var p = r.yielding(t, stop);
        assertSame(image.get(10, TimeUnit.SECONDS), r.g.batchTurn(), "the batch call has it");
        assertEquals(State.HANDED_OVER, t.state());
        return p;
    }

    /**
     * A background turn stopped at a yield point on this thread, its model's, a batch call waiting: handed over and
     * then winding down at once, the batch call holding the batch turn.
     */
    static GpuGate.Turn windingDown(Rig r) throws Exception {
        var t = r.g.enter(WorkClass.BACKGROUND, "an index");
        var image = r.entering("an image", () -> false);
        r.until(() -> r.g.stats().batchWaiting() == 1, "never queued");
        t.yieldPoint(() -> true);
        assertSame(image.get(10, TimeUnit.SECONDS), r.g.batchTurn(), "the batch call has it");
        assertEquals(State.WINDING_DOWN, t.state());
        return t;
    }

    /** A background call handed over is counted as background parked, holding no turn; a batch call holds it. */
    static void assertHandedOver(GpuGate g, String state) {
        var s = g.stats();
        assertTrue(s.backgroundParked() && !s.backgroundRunning() && s.batchRunning(), s.toString());
        assertEquals(state, s.state());
    }

    /** A background call winding down is counted nowhere: neither holding the batch turn nor parked. */
    static void assertWindingDown(GpuGate g) {
        var s = g.stats();
        assertFalse(s.backgroundParked() || s.backgroundRunning(), s.toString());
        assertTrue(s.batchRunning(), s.toString());
    }

    /** Each move of the table, as its row says: the state it ends in, the figures, and the lines said. */
    @TestFactory
    Stream<DynamicTest> eachMoveOfTheTable() {
        var n = new AtomicLong();
        return rows().stream().map(row -> DynamicTest.dynamicTest(row.name(), () -> {
            try (var r = new Rig("row-" + n.incrementAndGet(), row.maxPark(), row.starveWindow())) {
                var t = row.event().on(r);
                if (t != null) assertEquals(row.to(), t.state());
                // the state as the gate's clients see it (fornax-core's ModelThread.checkpoint)
                if (t != null) assertEquals(row.to() == State.WINDING_DOWN, t.windingDown(), "windingDown()");
                assertEquals(row.figures(), figures(r.g, t));
                var said = List.copyOf(r.said);
                assertEquals(row.lines().size(), said.size(), said.toString());
                for (int i = 0; i < said.size(); i++)
                    assertTrue(said.get(i).matches(row.lines().get(i)), said.get(i) + " isn't " + row.lines().get(i));
            }
        }));
    }

    // ---- random interleavings ----

    /** The first seed and how many runs: to rerun a failing one alone, set FIRST_SEED to its seed and RUNS to 1. */
    static final long FIRST_SEED = 949;
    static final int RUNS = 1200;
    /** What a job's summary line says, after the device. */
    static final Pattern SUMMARY_LINE = Pattern.compile(".+: (\\d+) yield points?, yielded (\\d+)×, waited [0-9.]+ s "
            + "\\(longest park [0-9.]+ s\\), (\\d+) maxPark steps?(?:, (\\d+) starved steps?)?");

    /** What one run's gate logged, by its device; the handler throws or dawdles on some lines, as the run's seed says. */
    static final Map<String, Book> BOOKS = new ConcurrentHashMap<>();

    static final class Book {
        final List<String> lines = Collections.synchronizedList(new ArrayList<>());
        final List<String> errors = Collections.synchronizedList(new ArrayList<>());
        final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        private final Random r;

        Book(long seed) { this.r = new Random(seed); }

        /** Keeps the line, then, as the seed says, throws, keeps the thread busy a while, or does neither. */
        void publish(java.util.logging.LogRecord rec) {
            lines.add(rec.getMessage());
            if (rec.getLevel().intValue() >= java.util.logging.Level.SEVERE.intValue()) errors.add(rec.getMessage());
            else if (rec.getLevel() == java.util.logging.Level.WARNING) warnings.add(rec.getMessage());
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
     * Random interleavings of everything that moves a turn: batch and background calls entering, waiting, parking,
     * stepping and closing, from their own thread or another (a cancel, while the engine winds down), nested calls,
     * stops, and live and interactive work coming and going, while the log handler throws or dawdles. After each run the
     * books must add up: the gate's totals are the sums of the jobs said at their closes, each turn closed once, the
     * last job is the last call's, a call no cancel closed counts each of its yield points once, no background call
     * took a maxPark or starved step, nothing is left parked, and nothing escaped a yield point. Throughout, the queue
     * for the batch turn has every batch call before every background one, so a batch call runs before a background call
     * queued, whenever each came; at most one call runs with the batch turn, its holder; a background call handed
     * over is never beside a background holder; and a background call no stop or cancel reached never runs a step
     * while a batch call waits for the turn or live or interactive work runs. The scripts keep the rule that a turn's
     * yield points come from its model's thread only, as {@code ModelThread.checkpoint} (fornax-core) does, which each run checks: so
     * no line warns of a foreign one. Each run's script comes from its seed, so
     * a failure names its seed and reruns the same calls; the threads' timing is the machine's, so a rerun may need a
     * few tries to interleave the same way.
     */
    @Test
    void randomInterleavingsKeepTheBooks() throws Exception {
        long starved = interleavings(FIRST_SEED, RUNS, false);
        if (RUNS > 100) assertTrue(starved > 0, "no run starved a call, so none tried the bound's moves");
    }

    /** The first seed and how many runs of {@link #randomInterleavingsBesideThreeOverlappingInteractiveCallers}. */
    static final long OVERLAP_FIRST_SEED = 50_000;
    static final int OVERLAP_RUNS = 300;

    /**
     * The random interleavings, with their higher work three interactive callers whose calls overlap throughout (#1045's
     * long chats beside an image job): each opens its next call before it closes the one before, so interactive work
     * runs on the device from the start of the run until its batch calls are all done, and the linger never lapses.
     * One of them makes a short live call now and then, beside its interactive one, and the batch workers make live
     * calls of their own between steps. maxPark is zero, so only the starvation bound lets a parked batch call go on:
     * every run still ends (a batch call left parked for ever would hold its worker, and the run, past its 10 s), each
     * caller makes its calls, entering at once, and the books add up as in every run. Batch calls only, as background
     * work has no bound and would wait out the callers; and a cancel from another thread stops the call as it closes
     * it, as fornax-core's cancel does, since a call's park closed under it waits for higher work to end or a stop.
     */
    @Test
    void randomInterleavingsBesideThreeOverlappingInteractiveCallers() throws Exception {
        long starved = interleavings(OVERLAP_FIRST_SEED, OVERLAP_RUNS, true);
        assertTrue(starved > 0, "no run starved a call, so none tried the bound's moves");
    }

    /**
     * Runs {@code runs} random interleavings from {@code firstSeed}, its log lines kept in each run's book, not the
     * console: the starved steps they ran.
     */
    static long interleavings(long firstSeed, int runs, boolean overlapping) throws Exception {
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
        long t0 = System.nanoTime(), starved = 0;
        String rerun = overlapping ? "OVERLAP_FIRST_SEED" : "FIRST_SEED";
        try {
            for (long seed = firstSeed; seed < firstSeed + runs; seed++) {
                try {
                    starved += run(seed, overlapping);
                } catch (Throwable e) {
                    throw new AssertionError("seed " + seed + " (set " + rerun + " = " + seed + " and its runs to 1 to "
                            + "rerun it): " + e.getMessage(), e);
                } finally {
                    BOOKS.remove("prop-" + seed);
                }
            }
        } finally {
            log.removeHandler(h);
            log.setLevel(level);
            log.setUseParentHandlers(parents);
        }
        System.out.printf("GpuGateStateTest: %d random interleavings%s in %.1f s, %d starved steps%n", runs,
                overlapping ? " beside three overlapping interactive callers" : "", (System.nanoTime() - t0) / 1e9,
                starved);
        return starved;
    }

    /**
     * A run that breaks the rule: half its calls have a second thread stepping beside their model's, while live and
     * interactive work comes and goes. Each of those turns says one WARN line, naming both threads, however many
     * foreign yield points it had; each counts only its model's thread's yield points; and the gate's books still add
     * up.
     */
    @Test
    void aRunBreakingTheRuleWarnsOncePerOffendingTurn() throws Exception {
        var stopHigher = new AtomicBoolean();
        Thread higher = null;
        try (var r = new Rig("broken", Duration.ofMillis(2))) {
            r.listen();
            higher = Thread.ofPlatform().start(() -> {
                for (int i = 0; !stopHigher.get(); i++) {
                    try (var h = r.g.enter(i % 2 == 0 ? WorkClass.LIVE : WorkClass.INTERACTIVE, "higher")) {
                        busy(300);
                    }
                    busy(100);
                }
            });
            String model = Thread.currentThread().getName();
            List<String> expected = new ArrayList<>();
            long yields = 0;
            for (int j = 0; j < 20; j++) {
                var t = r.g.enter(WorkClass.BATCH, "job-" + j);
                t.yieldPoint(() -> false);   // the first: this thread is its model's
                Thread second = null;
                if (j % 2 == 0) {
                    expected.add("WARNING job-" + j + ": a yield point from thread second-" + j
                            + ", not its model's thread " + model + "; it waits for a park to end but doesn't count");
                    second = Thread.ofPlatform().name("second-" + j).start(() -> {
                        for (int k = 0; k < 3; k++) t.yieldPoint(() -> false);
                    });
                }
                for (int k = 0; k < 4; k++) t.yieldPoint(() -> false);
                if (second != null) {
                    second.join(10_000);
                    assertFalse(second.isAlive(), "the foreign thread left waiting: " + stack(second));
                }
                var job = t.job();
                t.close();
                assertEquals(5, job.yieldPoints(), "only its model's thread's yield points count: " + job);
                yields += job.yields();
            }
            assertEquals(expected, r.said.stream().filter(l -> l.startsWith("WARNING")).toList());
            assertEquals(yields, r.g.stats().yields(), r.g.stats().toString());
            assertEquals(20, r.g.stats().batchTurns());
        } finally {
            stopHigher.set(true);
            if (higher != null) higher.join(10_000);
        }
    }

    /**
     * One run, its books checked; the starved steps it ran. Overlapping, its higher work is three interactive callers
     * whose calls overlap until its batch calls are done (see {@link #randomInterleavingsBesideThreeOverlappingInteractiveCallers}).
     */
    static long run(long seed, boolean overlapping) throws Exception {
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
        // a call parked more than half of it is starved: so some runs' calls are, and some never
        Duration starveWindow = switch (r.nextInt(3)) {
            case 0 -> Duration.ZERO;
            case 1 -> Duration.ofMillis(4);
            default -> GpuGate.DEFAULT_STARVE_WINDOW;
        };
        if (overlapping) {   // only the starvation bound lets a parked batch call go on, its window short or longer
            maxPark = Duration.ZERO;
            starveWindow = r.nextBoolean() ? Duration.ofMillis(4) : Duration.ofMillis(20);
        }
        // how long a starved step waits for interactive calls before their first output: off, or short, as a run's
        // calls are microseconds long, not a prompt's seconds (#1097)
        Duration ceiling = switch (r.nextInt(3)) {
            case 0 -> Duration.ZERO;
            case 1 -> Duration.ofMillis(1);
            default -> Duration.ofMillis(5);
        };
        GpuGate g = new GpuGate(device, linger, maxPark, starveWindow, ceiling, System::nanoTime);
        var escaped = new CopyOnWriteArrayList<Throwable>();
        var turns = new CopyOnWriteArrayList<GpuGate.Turn>();          // every turn given out
        var ownTurns = new CopyOnWriteArrayList<GpuGate.Turn>();       // those known to hold a batch turn of their own
        var liveEnters = new AtomicLong();
        var interactiveEnters = new AtomicLong();
        var yieldThreads = new ConcurrentHashMap<GpuGate.Turn, Set<Thread>>();   // each turn's yield points' threads
        int batchWorkers = 1 + r.nextInt(3), higherWorkers = overlapping ? 3 : 1 + r.nextInt(3);
        var go = new CountDownLatch(1);
        var batchDone = new CountDownLatch(batchWorkers);   // the overlapping callers' work runs until it is down
        var callersCalls = new AtomicLong[higherWorkers];
        var worstEnter = new AtomicLong();                   // the longest an overlapping caller took to enter
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < batchWorkers; w++) {
            var script = new Random(r.nextLong());
            int worker = w;
            threads.add(Thread.ofPlatform().unstarted(() -> {
                try {
                    go.await();
                    batchWorker(g, worker, script, turns, ownTurns, liveEnters, yieldThreads, escaped, overlapping);
                } catch (Throwable e) {
                    escaped.add(e);
                } finally {
                    batchDone.countDown();
                }
            }));
        }
        for (int w = 0; w < higherWorkers; w++) {
            var script = new Random(r.nextLong());
            var calls = callersCalls[w] = new AtomicLong();
            boolean livesToo = w == 0;
            if (overlapping) {
                threads.add(Thread.ofPlatform().unstarted(() -> {
                    try {
                        go.await();
                        // hand over hand: the next call opened before the last one closes, so this caller's work
                        // never stops until the batch calls are done
                        interactiveEnters.incrementAndGet();
                        var t = g.enter(WorkClass.INTERACTIVE, "a chat");
                        turns.add(t);
                        while (batchDone.getCount() > 0) {
                            readThenStream(t, script);
                            if (livesToo && script.nextInt(10) == 0) {   // a short live call, now and then
                                liveEnters.incrementAndGet();
                                try (var live = g.enter(WorkClass.LIVE, "a voice turn")) {
                                    turns.add(live);
                                    busy(script.nextInt(100));
                                }
                            }
                            interactiveEnters.incrementAndGet();
                            long t0 = System.nanoTime();
                            var next = g.enter(WorkClass.INTERACTIVE, "a chat");
                            worstEnter.accumulateAndGet(System.nanoTime() - t0, Math::max);
                            turns.add(next);
                            t.close();
                            calls.incrementAndGet();
                            t = next;
                        }
                        t.close();
                        calls.incrementAndGet();
                    } catch (Throwable e) {
                        escaped.add(e);
                    }
                }));
                continue;
            }
            threads.add(Thread.ofPlatform().unstarted(() -> {
                try {
                    go.await();
                    for (int k = 0, n = 5 + script.nextInt(16); k < n; k++) {
                        boolean live = script.nextBoolean();
                        (live ? liveEnters : interactiveEnters).incrementAndGet();
                        try (var t = g.enter(live ? WorkClass.LIVE : WorkClass.INTERACTIVE, "higher")) {
                            turns.add(t);
                            readThenStream(t, script);
                        }
                        if (script.nextBoolean()) Thread.yield();
                    }
                } catch (Throwable e) {
                    escaped.add(e);
                }
            }));
        }
        // the gate looked at while the workers run, its lock held so that it holds still: no batch call behind a
        // background one in the queue; at most one call running with the batch turn, and that one its holder; and a
        // background call handed over beside a batch call holding the turn or none, never a background one
        var running = new AtomicBoolean(true);
        Thread sampler = Thread.ofPlatform().unstarted(() -> {
            while (running.get()) {
                synchronized (g) {
                    var q = g.queued();
                    int firstBackground = q.indexOf(WorkClass.BACKGROUND);
                    if (firstBackground >= 0 && q.lastIndexOf(WorkClass.BATCH) > firstBackground)
                        escaped.add(new AssertionError("a batch call queued behind a background one: " + q));
                    var st = g.stats();
                    if (st.interactiveReading() < 0 || st.interactiveReading() > st.interactiveRunning())
                        escaped.add(new AssertionError("reading isn't some of the interactive calls running: " + st));
                    var holder = g.batchTurn();
                    var runningTurns = ownTurns.stream().filter(t -> t.state() == State.RUNNING).toList();
                    if (runningTurns.size() > 1 || runningTurns.size() == 1 && runningTurns.getFirst() != holder)
                        escaped.add(new AssertionError(runningTurns + " running, the batch turn " + holder + "'s"));
                    if (holder != null && holder.priority() == WorkClass.BACKGROUND
                            && ownTurns.stream().anyMatch(t -> t.state() == State.HANDED_OVER))
                        escaped.add(new AssertionError("a background call handed over beside " + holder));
                }
                java.util.concurrent.locks.LockSupport.parkNanos(20_000);
            }
        });
        sampler.start();
        threads.forEach(Thread::start);
        go.countDown();
        try {
            for (Thread th : threads) {
                th.join(10_000);
                assertFalse(th.isAlive(), "a thread left waiting: " + g.stats() + "\n" + stack(th));
            }
        } finally {
            running.set(false);
            sampler.join(10_000);
            while (batchDone.getCount() > 0) batchDone.countDown();   // a run failed: its callers stop too
        }

        assertEquals(List.of(), escaped, "escaped");
        var s = g.stats();
        assertEquals("idle", s.state(), s.toString());
        assertEquals(0, s.interactiveReading(), s.toString());
        assertFalse(s.batchParked() || s.backgroundParked(), s.toString());
        assertEquals(0, s.batchWaiting() + s.backgroundWaiting(), s.toString());
        assertEquals(liveEnters.get(), s.liveTurns());
        assertEquals(interactiveEnters.get(), s.interactiveTurns());
        for (var t : turns) assertEquals(State.CLOSED, t.state(), t.toString());

        // the gate's totals are the sums of the jobs said at their closes, one for each batch turn
        List<String> summaries = new ArrayList<>();
        long yields = 0, maxParkSteps = 0, starvedSteps = 0;
        synchronized (book.lines) {
            for (String line : book.lines) {
                Matcher m = SUMMARY_LINE.matcher(line);
                if (!m.matches()) continue;
                summaries.add(line.substring(("GPU " + device + ": ").length()));
                yields += Long.parseLong(m.group(2));
                maxParkSteps += Long.parseLong(m.group(3));
                if (m.group(4) != null) starvedSteps += Long.parseLong(m.group(4));
            }
        }
        assertEquals(List.of(), book.errors, "a move the table doesn't have");
        yieldThreads.forEach((t, on) -> assertEquals(1, on.size(), t + "'s yield points came from " + on));
        assertEquals(List.of(), book.warnings, "a foreign yield point in a run that keeps the rule");
        assertEquals(s.batchTurns() + s.backgroundTurns(), summaries.size(),
                "a job said for each batch or background turn, once: " + summaries);
        assertEquals(s.yields(), yields, "yields");
        assertEquals(s.maxParkSteps(), maxParkSteps, "maxPark steps");
        assertEquals(s.starvedSteps(), starvedSteps, "starved steps");
        if (starveWindow.isZero()) assertEquals(0, s.starvedSteps(), "no bound, no starved step");
        if (overlapping) {
            assertEquals(0, s.maxParkSteps(), "no maxPark: " + s);
            for (int w = 0; w < higherWorkers; w++)
                assertTrue(callersCalls[w].get() > 0, "caller " + w + " made no call: " + s);
            // never held up: the gate's lock its only wait, wide for a loaded machine's scheduling
            assertTrue(worstEnter.get() < TimeUnit.MILLISECONDS.toNanos(250),
                    "an interactive caller waited " + worstEnter.get() / 1e6 + " ms to enter");
        }
        assertTrue(s.parks() >= s.yields() && s.parks() <= s.yields() + s.batchTurns() + s.backgroundTurns(),
                "parks: each a yield, or one at a call's start: " + s);
        assertTrue(s.maxParkSteps() + s.starvedSteps() <= s.parks() && s.longestPark().compareTo(s.parked()) <= 0,
                "a maxPark or starved step ends a park; the longest park is one of them: " + s);
        for (var t : ownTurns) {   // a job's own figures fit together, and within the gate's
            var j = t.job();
            assertTrue(j.yields() <= j.yieldPoints() && j.maxParkSteps() + j.starvedSteps() <= j.yields() + 1
                    && j.longestPark().compareTo(j.waited()) <= 0 && j.longestPark().compareTo(s.longestPark()) <= 0,
                    j + " in " + s);
        }
        // background work has no bound: none of its calls ran a step for maxPark; each one that started had a turn
        var backgrounds = ownTurns.stream().filter(t -> t.priority() == WorkClass.BACKGROUND).toList();
        for (var t : backgrounds) {
            assertEquals(0, t.job().maxParkSteps(), t.job().toString());
            assertEquals(0, t.job().starvedSteps(), t.job().toString());
        }
        assertTrue(s.backgroundTurns() >= backgrounds.size(), backgrounds.size() + " background calls ran in " + s);
        var unclaimed = new ArrayList<>(summaries);
        for (var t : ownTurns)
            assertTrue(unclaimed.remove(t.job().summary()), t.job() + " not said at its close, or changed after");
        if (s.lastJob() != null) assertTrue(summaries.contains(s.lastJob().summary()), s.lastJob().toString());

        // the last job is the last batch call's to close
        var last = g.enter(WorkClass.BATCH, "the last");
        last.yieldPoint(() -> false);
        last.close();
        assertEquals(last.job(), g.stats().lastJob());
        return s.starvedSteps();
    }

    /**
     * One batch worker's script: jobs, batch or background, some entered already stopped (so they give up queued, or
     * parked at their start, or just after taking the turn), each holding the device's batch turn alone once entered,
     * stepping a few times on the worker's thread, its model's, with nested calls and live calls of its own between
     * steps, stopped at some step, and closed by itself or, mid-run, by a canceller on another thread, which never
     * steps.
     */
    static void batchWorker(GpuGate g, int worker, Random script, List<GpuGate.Turn> turns,
                            List<GpuGate.Turn> ownTurns, AtomicLong liveEnters,
                            Map<GpuGate.Turn, Set<Thread>> yieldThreads, List<Throwable> escaped,
                            boolean batchOnly)
            throws InterruptedException {
        for (int j = 0, jobs = 1 + script.nextInt(4); j < jobs; j++) {
            var stop = new AtomicBoolean(script.nextInt(5) == 0);
            WorkClass priority = script.nextInt(3) == 0 && !batchOnly ? WorkClass.BACKGROUND : WorkClass.BATCH;
            GpuGate.Turn t;
            try {
                t = g.enter(priority, "job-" + worker + "-" + j, stop::get);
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
            int stepped = 0;   // its yield points, its nested calls' too: all counted while no cancel closes it
            for (int k = 0; k < steps; k++) {
                if (k == cancelAt) {
                    var closeIt = t;
                    // beside overlapping callers, as fornax-core's cancel: higher work never ends to free a park
                    // closed under its call without a stop
                    boolean stopIt = script.nextBoolean() || batchOnly;
                    canceller = Thread.ofPlatform().start(() -> {
                        if (stopIt) stop.set(true);
                        closeIt.wake();
                        try { closeIt.close(); } catch (Throwable e) { escaped.add(e); }
                    });
                }
                switch (script.nextInt(6)) {
                    case 0 -> {   // a nested batch call: shares the turn and its class, or, if a cancel closed it or it
                                  // winds down without the batch turn, takes one of its own
                        boolean shares = t.state() != State.WINDING_DOWN;   // only this thread moves it from there
                        try (var nested = g.enter(WorkClass.BATCH, "nested-" + worker + "-" + j)) {
                            turns.add(nested);
                            step(nested, stop::get, yieldThreads);
                            if (shares) stepped++;
                        } catch (CancellationException e) {
                            // gave up at its start
                        }
                    }
                    case 1 -> {   // a live call of its own, made and done between two steps
                        liveEnters.incrementAndGet();
                        var live = g.enter(WorkClass.LIVE, "its decode");
                        turns.add(live);
                        live.close();
                    }
                    default -> {}
                }
                try {
                    // the gate held from the step's move to the check (a park lets it go while it waits), so nothing
                    // enters between: a background call no stop or cancel reached goes on only while no batch call
                    // waits and no higher work runs
                    synchronized (g) {
                        step(t, stop::get, yieldThreads);
                        if (t.priority() == WorkClass.BACKGROUND && canceller == null && !stop.get()
                                && t.state() == State.RUNNING) {
                            var s = g.stats();
                            if (g.queued().contains(WorkClass.BATCH) || s.liveRunning() + s.interactiveRunning() > 0)
                                escaped.add(new AssertionError(t + " ran a step while higher work waited: " + s));
                        }
                    }
                    stepped++;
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
            else if (t.job().yieldPoints() != stepped)   // none lost, none doubled, a stopped one's too
                escaped.add(new AssertionError(t.job() + " for " + stepped + " yield points"));
        }
    }

    /** The turn's yield point, on this thread, which it notes as one of the turn's yield points' threads. */
    static void step(GpuGate.Turn t, BooleanSupplier stop, Map<GpuGate.Turn, Set<Thread>> yieldThreads) {
        yieldThreads.computeIfAbsent(t, x -> ConcurrentHashMap.newKeySet()).add(Thread.currentThread());
        t.yieldPoint(stop);
    }

    /**
     * A higher call's work, up to 200 µs: an interactive one says its first output at its start, part-way through or
     * never (ended before it, or a call whose output comes whole), as the script says.
     */
    static void readThenStream(GpuGate.Turn t, Random script) {
        int at = script.nextInt(3);   // 0: at once, 1: part-way, 2: never
        if (at == 0) t.firstOutput();
        busy(script.nextInt(100));
        if (at == 1) t.firstOutput();
        busy(script.nextInt(100));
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
