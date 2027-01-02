package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.fornax4j.internal.LoadProgress;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ModelPoolTest {

    static final class Fake implements AutoCloseable {
        final String name;
        final List<String> log;
        boolean closed;

        Fake(String name, List<String> log) { this.name = name; this.log = log; log.add("load " + name); }

        @Override public void close() { closed = true; log.add("close " + name); }
    }

    @Test
    void keepsModelLoadedBetweenLeases() {
        List<String> log = new ArrayList<>();
        try (var pool = new ModelPool(100, null)) {
            Fake first, second;
            try (var l = pool.acquire("a", 10, () -> new Fake("a", log))) { first = l.model(); }
            try (var l = pool.acquire("a", 10, () -> new Fake("a", log))) { second = l.model(); }
            assertSame(first, second);
            assertEquals(List.of("load a"), log);
            assertEquals(10, pool.loadedBytes());
        }
        assertEquals(List.of("load a", "close a"), log);
    }

    /**
     * Its listener is told after each load and each unload, an eviction's included, for a host to read the devices'
     * free memory again (#1280); not of a lease of a model already loaded, nor as the pool closes.
     */
    @Test
    void tellsItsListenerOfEachLoadAndUnload() {
        List<String> log = new ArrayList<>();
        var told = new AtomicInteger();
        var pool = new ModelPool(100, null);
        pool.onChange(told::incrementAndGet);
        pool.acquire("a", 60, () -> new Fake("a", log)).close();
        assertEquals(1, told.get(), "a's load");
        pool.acquire("a", 60, () -> new Fake("a", log)).close();
        assertEquals(1, told.get(), "loaded already");
        pool.acquire("b", 60, () -> new Fake("b", log)).close();
        assertEquals(3, told.get(), "a evicted, then b's load");
        assertTrue(pool.unload("b"));
        assertEquals(4, told.get(), "b's unload");
        pool.acquire("c", 10, () -> new Fake("c", log)).close();
        assertEquals(5, told.get());
        pool.close();
        assertEquals(List.of("load a", "close a", "load b", "close b", "load c", "close c"), log);
        assertEquals(5, told.get(), "not as it closes");
    }

    /**
     * Each listener added is told, in order, one that throws doesn't keep the rest from being told, and closing a
     * registration removes it alone, the same listener added twice being two registrations; closing one twice is
     * closing it once.
     */
    @Test
    void eachListenerIsToldUntilItsRegistrationIsClosed() {
        List<String> log = new ArrayList<>();
        List<String> told = new ArrayList<>();
        Runnable twice = () -> told.add("twice");
        try (var pool = new ModelPool(100, null)) {
            var a = pool.onChange(() -> told.add("first"));
            pool.onChange(() -> { throw new IllegalStateException("a listener's failure, on purpose"); });
            var b1 = pool.onChange(twice);
            pool.onChange(twice);
            pool.acquire("a", 10, () -> new Fake("a", log)).close();
            assertEquals(List.of("first", "twice", "twice"), told,
                    "in the order added; added twice, told twice; the failing one before them kept nothing from them");
            a.close();
            b1.close();
            b1.close();
            pool.acquire("b", 10, () -> new Fake("b", log)).close();
            assertEquals(List.of("first", "twice", "twice", "twice"), told,
                    "closed: not told; its other registration is still told");
        }
    }

    @Test
    void evictsLeastRecentlyUsedIdleModelToFitBudget() {
        List<String> log = new ArrayList<>();
        try (var pool = new ModelPool(100, null)) {
            pool.acquire("a", 40, () -> new Fake("a", log)).close();
            pool.acquire("b", 40, () -> new Fake("b", log)).close();
            pool.acquire("a", 40, () -> new Fake("a", log)).close();  // a is now more recent than b
            pool.acquire("c", 40, () -> new Fake("c", log)).close();  // needs room: b goes
            assertEquals(List.of("load a", "load b", "close b", "load c"), log);
            assertEquals(80, pool.loadedBytes());
        }
    }

    @Test
    void neverEvictsAModelInUse() {
        List<String> log = new ArrayList<>();
        try (var pool = roomy(50)) {
            try (var held = pool.acquire("a", 40, () -> new Fake("a", log))) {
                pool.acquire("b", 40, () -> new Fake("b", log)).close();  // over budget, but a is busy, and the floor holds
                assertFalse(held.model().closed);
                assertEquals(80, pool.loadedBytes());
            }
        }
    }

    @Test
    void oneUserAtATime() throws Exception {
        try (var pool = new ModelPool(100, null)) {
            var lease = pool.acquire("a", 1, () -> new Fake("a", new ArrayList<>()));
            var acquired = new CountDownLatch(1);
            Thread t = Thread.ofPlatform().start(() -> {
                try (var l = pool.acquire("a", 1, () -> { throw new AssertionError("reloaded"); })) { acquired.countDown(); }
            });
            try {
                assertFalse(acquired.await(200, TimeUnit.MILLISECONDS), "second user got in while the first held it");
            } finally {
                lease.close();   // even on failure: the pool can't close while it is held
            }
            assertTrue(acquired.await(5, TimeUnit.SECONDS));
            t.join();
        }
    }

    @Test
    void unloadsIdleModelsAfterTimeout() throws Exception {
        List<String> log = new ArrayList<>();
        try (var pool = new ModelPool(100, Duration.ofSeconds(1))) {
            pool.acquire("a", 10, () -> new Fake("a", log)).close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (pool.loadedBytes() > 0 && System.nanoTime() < deadline) Thread.sleep(50);
            assertEquals(0, pool.loadedBytes());
            assertEquals(List.of("load a", "close a"), log);
        }
    }

    @Test
    void failedLoadReleasesTheSlot() {
        AtomicInteger loads = new AtomicInteger();
        try (var pool = new ModelPool(100, null)) {
            assertThrows(IllegalStateException.class, () -> pool.acquire("a", 1, () -> {
                loads.incrementAndGet();
                throw new IllegalStateException("bad weights");
            }));
            try (var l = pool.acquire("a", 1, () -> { loads.incrementAndGet(); return new Fake("a", new ArrayList<>()); })) {
                assertNotNull(l.model());
            }
            assertEquals(2, loads.get());
        }
    }

    /** Two different models loading at once: the second counts the first's size, and so makes room for both (#68). */
    @Test
    void aModelBeingLoadedCountsAgainstTheBudget() throws Exception {
        List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
        try (var pool = new ModelPool(100, null)) {
            pool.acquire("idle", 40, () -> new Fake("idle", log)).close();
            var bLoading = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            Thread b = Thread.ofPlatform().start(() -> {
                try (var l = pool.acquire("b", 40, () -> {
                    bLoading.countDown();
                    released(release);
                    return new Fake("b", log);
                })) { assertNotNull(l.model()); }
            });
            try {
                assertTrue(bLoading.await(10, TimeUnit.SECONDS));
                // b's 40 is on its way: 40 idle + 40 b + 40 c is over 100, so the idle model goes before c loads
                try (var c = pool.acquire("c", 40, () -> new Fake("c", log))) {
                    assertNotNull(c.model());
                    assertTrue(log.contains("close idle"), log.toString());
                }
            } finally {
                release.countDown();   // even on failure: the pool can't close while b holds its slot
                b.join(10_000);
            }
            assertEquals(80, pool.loadedBytes());
        }
    }

    @Test
    void aFailedLoadGivesBackItsReservation() {
        List<String> log = new ArrayList<>();
        try (var pool = new ModelPool(100, null)) {
            pool.acquire("idle", 40, () -> new Fake("idle", log)).close();
            assertThrows(IllegalStateException.class, () -> pool.acquire("broken", 50, () -> { throw new IllegalStateException("no"); }));
            // nothing held for the failed load: 40 idle + 60 fits
            pool.acquire("c", 60, () -> new Fake("c", log)).close();
            assertEquals(List.of("load idle", "load c"), log);
            assertEquals(100, pool.loadedBytes());
        }
    }

    /** A loader that borrows another model (budgetLock isn't held while a loader runs), which counts the outer load. */
    @Test
    void aLoaderCanBorrowAnotherModel() {
        List<String> log = new ArrayList<>();
        try (var pool = new ModelPool(100, null)) {
            pool.acquire("idle", 40, () -> new Fake("idle", log)).close();
            try (var outer = pool.acquire("outer", 40, () -> {
                // outer's 40 is on its way: 40 idle + 40 outer + 40 inner is over 100, so the idle model goes
                try (var inner = pool.acquire("inner", 40, () -> new Fake("inner", log))) { assertNotNull(inner.model()); }
                return new Fake("outer", log);
            })) {
                assertNotNull(outer.model());
            }
            assertEquals(List.of("load idle", "close idle", "load inner", "load outer"), log);
            assertEquals(80, pool.loadedBytes());
        }
    }

    // ---- concurrency: a model several requests use at once (a language model with slots) ----
    // (a timeout each: a lease a failed assertion leaves open would make the pool's close wait for ever)

    @Test @org.junit.jupiter.api.Timeout(20)
    void aModelWithConcurrencyHasThatManyUsersAtOnceAndLoadsOnce() throws Exception {
        List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicInteger loads = new AtomicInteger();
        try (var pool = new ModelPool(100, null)) {
            CountDownLatch held = new CountDownLatch(3), release = new CountDownLatch(1);
            List<Thread> users = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                users.add(Thread.ofPlatform().start(() -> {
                    try (var l = pool.acquire("a", 10, 3, () -> { loads.incrementAndGet(); sleep(50); return new Fake("a", log); })) {
                        assertFalse(l.model().closed);
                        held.countDown();
                        released(release);
                    }
                }));
            }
            assertTrue(held.await(5, TimeUnit.SECONDS), "three users at once");
            assertEquals(1, loads.get(), "the first lease loaded it; the others waited for that load");
            assertTrue(pool.entries().getFirst().inUse());
            var fourth = Thread.ofPlatform().start(() -> pool.acquire("a", 10, 3, () -> new Fake("a", log)).close());
            fourth.join(200);
            assertTrue(fourth.isAlive(), "a fourth waits for one of the three");
            release.countDown();
            fourth.join(5000);
            for (Thread t : users) t.join(5000);
            assertFalse(pool.entries().getFirst().inUse());
        }
        assertEquals(List.of("load a", "close a"), log);
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void aModelWithAnyUserLeftIsNeverEvictedOrUnloadedUnderIt() throws Exception {
        List<String> log = new ArrayList<>();
        try (var pool = roomy(50)) {
            try (var one = pool.acquire("a", 40, 2, () -> new Fake("a", log))) {   // closed again below: that is fine
                Fake a = one.model();
                pool.acquire("a", 40, 2, () -> new Fake("a", log)).close();   // the other user has gone; one remains
                pool.acquire("b", 40, () -> new Fake("b", log)).close();       // over budget, but a is still in use
                assertFalse(one.model().closed);
                pool.unloadAll();
                assertFalse(one.model().closed, "unloadAll skips it while one user remains");
                var unloading = Thread.ofPlatform().start(() -> pool.unload("a"));
                unloading.join(200);
                assertTrue(unloading.isAlive(), "unload waits for every user");
                one.close();
                unloading.join(5000);
                assertTrue(a.closed);
            }
        }
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void theIdleReaperLeavesAModelWithAUserLeftAndUnloadsItOnceAllAreDone() throws Exception {
        List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
        try (var pool = new ModelPool(100, Duration.ofSeconds(1))) {
            try (var one = pool.acquire("a", 10, 2, () -> new Fake("a", log))) {
                Thread.sleep(2500);   // past the timeout, with the reaper running every second
                assertFalse(one.model().closed, "one of its two users still holds it");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (pool.loadedBytes() > 0 && System.nanoTime() < deadline) Thread.sleep(50);
            assertEquals(List.of("load a", "close a"), log);
        }
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void aKeyKeepsItsConcurrency() {
        try (var pool = new ModelPool(100, null)) {
            pool.acquire("a", 10, 2, () -> new Fake("a", new ArrayList<>())).close();
            assertThrows(IllegalArgumentException.class, () -> pool.acquire("a", 10, () -> new Fake("a", new ArrayList<>())).close());
            assertThrows(IllegalArgumentException.class, () -> pool.acquire("b", 10, 0, () -> new Fake("b", new ArrayList<>())).close());
        }
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void aConcurrentModelsLoadStillReservesItsRoom() throws Exception {
        // #71's reservation, with concurrency: while a's load runs, b's load counts a's size and evicts what it must
        List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
        try (var pool = new ModelPool(100, null)) {
            pool.acquire("old", 40, () -> new Fake("old", log)).close();
            CountDownLatch loading = new CountDownLatch(1), finish = new CountDownLatch(1);
            var a = Thread.ofPlatform().start(() -> pool.acquire("a", 40, 4, () -> {
                loading.countDown();
                released(finish);
                return new Fake("a", log);
            }).close());
            assertTrue(loading.await(5, TimeUnit.SECONDS));
            pool.acquire("b", 40, () -> new Fake("b", log)).close();   // 40 old + 40 a (reserved) + 40 b > 100: old goes
            finish.countDown();
            a.join(5000);
            assertTrue(log.contains("close old"), log.toString());
            assertEquals(80, pool.loadedBytes());
        }
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void aFailedLoadLetsTheLeaseWaitingOnItLoadAndGivesBackItsRoom() throws Exception {
        List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
        try (var pool = new ModelPool(100, null)) {
            CountDownLatch loading = new CountDownLatch(1), fail = new CountDownLatch(1);
            var first = Thread.ofPlatform().start(() -> assertThrows(IllegalStateException.class, () -> pool.acquire("a", 10, 2, () -> {
                loading.countDown();
                released(fail);
                throw new IllegalStateException("no such file");
            })));
            assertTrue(loading.await(5, TimeUnit.SECONDS));
            Fake[] got = new Fake[1];
            var second = Thread.ofPlatform().start(() -> {
                try (var l = pool.acquire("a", 10, 2, () -> new Fake("a", log))) { got[0] = l.model(); }
            });
            second.join(200);
            assertTrue(second.isAlive(), "the second waits for the first's load");
            fail.countDown();
            first.join(5000);
            second.join(5000);
            assertNotNull(got[0], "the first's load failed, so the second loaded it");
            assertEquals(10, pool.loadedBytes());
            pool.acquire("b", 90, () -> new Fake("b", log)).close();   // 10 + 90 fit: the failed load's reservation is gone
            assertFalse(got[0].closed, log.toString());
            assertFalse(first.isAlive() || second.isAlive());
        }
    }

    /** A load shows as loading, with what the engine wrote of its progress, then as loaded; one with none as NaN. */
    @Test
    void aLoadIsListedAsLoadingWithItsEnginesProgressThenLoaded() throws Exception {
        List<String> log = new ArrayList<>();
        var reported = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var pool = new ModelPool(100, null)) {
            var loader = new Thread(() -> {
                try (var l = pool.acquire("a", 10, () -> {
                    // as an engine's native load does: it writes the fraction to the float it was given
                    LoadProgress.current().orElseThrow().fraction().set(java.lang.foreign.ValueLayout.JAVA_FLOAT, 0, 0.25f);
                    reported.countDown();
                    released(finish);
                    return new Fake("a", log);
                })) { }
            });
            loader.start();
            assertTrue(reported.await(10, TimeUnit.SECONDS));
            var loading = pool.entries().getFirst();
            assertTrue(loading.loading());
            assertFalse(loading.loaded());
            assertEquals(0.25, loading.loadFraction(), 1e-6);
            finish.countDown();
            loader.join(10_000);
            var loaded = pool.entries().getFirst();
            assertTrue(loaded.loaded());
            assertFalse(loaded.loading());
            assertTrue(Double.isNaN(loaded.loadFraction()));
            assertTrue(LoadProgress.current().isEmpty(), "only the loading thread had it");

            var started = new CountDownLatch(1);
            var done = new CountDownLatch(1);
            var silent = new Thread(() -> {
                try (var l = pool.acquire("b", 10, () -> {
                    started.countDown();   // an engine that says nothing of its progress
                    released(done);
                    return new Fake("b", log);
                })) { }
            });
            silent.start();
            assertTrue(started.await(10, TimeUnit.SECONDS));
            var b = pool.entries().stream().filter(e -> e.key().equals("b")).findFirst().orElseThrow();
            assertTrue(b.loading());
            assertTrue(Double.isNaN(b.loadFraction()));
            done.countDown();
            silent.join(10_000);
        }
    }

    /** A load that fails is no longer listed as loading. */
    @Test
    void aFailedLoadIsntLeftLoading() {
        try (var pool = new ModelPool(100, null)) {
            assertThrows(IllegalStateException.class, () -> pool.acquire("a", 10, () -> { throw new IllegalStateException("bad file"); }));
            assertTrue(pool.entries().stream().noneMatch(ModelPool.Entry::loading));
        }
    }

    // ---- pins, admission and the free-memory floor (#397) ----

    /** A machine whose free memory a test sets as it goes; null when it can't be read. */
    static final class Machine implements SystemReader {
        volatile Long free;
        volatile Memory.Trust trust = Memory.Trust.FIRM;
        /** Readings to give, one per read, before {@link #free} is read again. */
        final java.util.Queue<Long> next = new java.util.concurrent.ConcurrentLinkedQueue<>();

        Machine(Long free) { this.free = free; }

        @Override public java.util.Optional<Reading> read() {
            Long n = next.poll();
            Long f = n != null ? n : free;
            return f == null ? java.util.Optional.empty() : java.util.Optional.of(new Reading(new Memory.Room(f, 1L << 40)));
        }

        @Override public java.util.OptionalLong installed() { return java.util.OptionalLong.of(1L << 40); }

        @Override public Memory.Trust trust() { return trust; }
    }

    /** A pool on that machine, whose floor is 500 bytes, and whose pinned models may take {@code pinCap}. */
    static ModelPool on(Machine machine, long budget, long pinCap, Duration idleTimeout) {
        return new ModelPool(budget, idleTimeout, 500, pinCap, new MemoryReader(machine, GpuReader.UNKNOWN), new Stranded());
    }

    static ModelPool on(Machine machine, long budget) { return on(machine, budget, budget, null); }

    @Test
    void idleUnpinnedModelsMakeRoomOldestFirstAndAPinnedOneNever() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(1000L), 100)) {
            assertTrue(pool.pin("pinned", 40, () -> new Fake("pinned", log)));
            pool.acquire("b", 30, () -> new Fake("b", log)).close();
            pool.acquire("c", 30, () -> new Fake("c", log)).close();
            pool.acquire("b", 30, () -> new Fake("b", log)).close();   // c is now the one used longest ago
            pool.acquire("d", 30, () -> new Fake("d", log)).close();   // pinned is older still, but stays
            assertEquals(List.of("load pinned", "load b", "load c", "close c", "load d"), log);
        }
    }

    @Test
    void aPinnedIdleModelIsNeverEvictedEvenWhenThatMeansRefusing() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(550L), 100)) {   // a's 50 leaves the floor; b's 60 wouldn't
            pool.pin("a", 50, () -> new Fake("a", log));
            var e = assertThrows(NoRoomException.class, () -> pool.acquire("b", 60, () -> new Fake("b", log)).close());
            assertEquals(List.of("load a"), log, "a stays, and b isn't loaded");
            assertEquals(List.of(new NoRoomException.Holder("a", 50, true, false)), e.holders());
            assertTrue(e.getMessage().contains("a (pinned, "), e.getMessage());
        }
    }

    @Test
    void overTheBudgetGoesAheadWhileTheFloorHolds() {
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100)) {
            try (var held = pool.acquire("a", 80, () -> new Fake("a", new ArrayList<>()))) {
                pool.acquire("b", 40, () -> new Fake("b", new ArrayList<>())).close();   // 1000 - 40 leaves the 500
                assertEquals(120, pool.loadedBytes());
                assertFalse(held.model().closed);
            }
        }
    }

    /** Refused, it says what it needs, what is free and which models hold the rest, pinned ones too; nothing is unloaded. */
    @Test
    void overTheBudgetIsRefusedWhenTheFloorWouldBreakNamingTheHolders() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100)) {
            pool.pin("p", 10, () -> new Fake("p", log));
            pool.acquire("idle", 20, () -> new Fake("idle", log)).close();
            try (var held = pool.acquire("a", 70, () -> new Fake("a", log))) {
                machine.free = 515L;   // with them loaded: each load keeps the floor, so they loaded with more free
                // 100 held, 20 of it idle: even with idle gone, 80 + 40 is over the budget, and 515 + 20 - 40 < 500
                var e = assertThrows(NoRoomException.class, () -> pool.acquire("b", 40, () -> new Fake("b", log)).close());
                assertEquals(List.of("load p", "load idle", "load a"), log, "idle isn't unloaded for a load refused");
                assertEquals(40, e.needed());
                assertEquals(20, e.available(), "what idle holds counts as free: a request's load would unload it");
                assertEquals(100, e.budget());
                assertEquals(500, e.floor());
                assertEquals(List.of(new NoRoomException.Holder("a", 70, false, true), new NoRoomException.Holder("p", 10, true, false)),
                        e.holders());
                machine.free = 600L;   // 600 + 20 - 40 keeps the floor: idle goes, and b goes over the budget
                pool.acquire("b", 40, () -> new Fake("b", log)).close();
                assertEquals(List.of("load p", "load idle", "load a", "close idle", "load b"), log);
                assertFalse(held.model().closed);
            }
        }
    }

    @Test
    void aRefusalSaysWhatIsNeededFreeAndHeldInWords() {
        long g = 1L << 30;
        var machine = new Machine(40 * g);
        try (var pool = new ModelPool(24 * g, null, 16 * g, 12 * g, new MemoryReader(machine, GpuReader.UNKNOWN), new Stranded())) {
            pool.pin("llama-8b", 9 * g, () -> new Fake("llama-8b", new ArrayList<>()));
            try (var flux = pool.acquire("flux2", 9 * g, () -> new Fake("flux2", new ArrayList<>()))) {
                machine.free = 20 * g;   // with flux2 loaded, which kept the floor as it loaded
                var e = assertThrows(NoRoomException.class, () -> pool.acquire("qwen3-30b", (long) (19.2 * g), () -> new Fake("q", new ArrayList<>())).close());
                assertEquals("qwen3-30b needs 19.2 GB; 6 GB of the 24 GB budget is free: llama-8b (pinned, 9 GB), flux2 (in use, 9 GB)"
                        + " hold it. Going over the budget would leave 0.8 GB of the machine's memory free, under the 16 GB kept"
                        + " for the rest of it", e.getMessage());
                assertFalse(flux.model().closed);
            }
        }
    }

    /** Where free memory can't be read, the floor can't be known to hold: a load fails safe, within the budget only. */
    @Test
    void unreadableFreeMemoryKeepsARequestsLoadWithinTheBudget() {
        try (var pool = on(new Machine(null), 100)) {
            try (var held = pool.acquire("a", 80, () -> new Fake("a", new ArrayList<>()))) {
                var e = assertThrows(NoRoomException.class, () -> pool.acquire("b", 40, () -> new Fake("b", new ArrayList<>())).close());
                assertTrue(e.getMessage().endsWith("The machine's free memory can't be read, so the pool doesn't go over its budget"),
                        e.getMessage());
                pool.acquire("c", 20, () -> new Fake("c", new ArrayList<>())).close();   // within it, as ever
                assertFalse(held.model().closed);
            }
        }
    }

    /**
     * A pin makes room as a request's load does (#733): idle unpinned models are unloaded for it, least recently used
     * first, and its load is told which; it stays within the pin cap, in which no unload makes room; and one that can't
     * fit even with every idle model gone is refused naming the models in use that hold the budget, nothing unloaded.
     */
    @Test
    void aPinMakesRoomAsARequestDoesWithinThePinCap() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100, 50, null)) {
            pool.acquire("old", 40, () -> new Fake("old", log)).close();
            pool.acquire("new", 40, () -> new Fake("new", log)).close();
            List<ModelPool.Loading> told = new ArrayList<>();
            assertTrue(pool.pin("b", 50, 1, null, false, told::add, () -> new Fake("b", log)));
            assertEquals(List.of("load old", "load new", "close old", "load b"), log, "old, the least recently used, went");
            assertEquals(List.of("old"), told.getFirst().unloaded().stream().map(ModelPool.Unloaded::key).toList(),
                    "the pin's load is told what it unloaded");

            var capped = assertThrows(NoRoomException.class, () -> pool.pin("c", 10, () -> new Fake("c", log)));
            assertEquals(50, capped.pinCapBytes(), "the pin cap's refusal: no unload makes room in it");
            assertEquals(4, log.size(), "nothing unloaded for it, nor loaded: " + log);

            pool.unpin("b");
            machine.free = 520L;   // over the budget, the floor of 500 wouldn't hold
            try (var b = pool.acquire("b", 50, () -> new Fake("b", log));
                 var n = pool.acquire("new", 40, () -> new Fake("new", log))) {
                var e = assertThrows(NoRoomException.class, () -> pool.pin("d", 50, () -> new Fake("d", log)));
                assertEquals(java.util.Set.of("b", "new"), e.holders().stream().map(NoRoomException.Holder::id)
                        .collect(java.util.stream.Collectors.toSet()), "the models in use, which stay");
                assertTrue(e.getMessage().contains("kept for the rest of it"), e.getMessage());
                assertEquals(4, log.size(), "nothing unloaded for it: " + log);
            }
            assertTrue(pool.entries().stream().noneMatch(ModelPool.Entry::pinned), pool.entries().toString());
        }
    }

    /**
     * A model that takes its size of the machine's free memory as it loads and gives it back as it closes, as a real
     * one does: so that the free memory read after an unload is what that unload gave back.
     */
    static final class Resident implements AutoCloseable {
        final Machine machine;
        final long size;

        final String name;
        final List<String> log;

        Resident(Machine machine, String name, long size, List<String> log) {
            this.machine = machine;
            this.size = size;
            this.name = name;
            this.log = log;
            machine.free -= size;
            log.add("load " + name);
        }

        @Override public void close() { machine.free += size; log.add("close " + name); }
    }

    /**
     * Every load keeps the machine's free-memory floor, within the budget too (#733, "A: every load holds the floor"):
     * a request's load, a pin and a request's own memory alike. Here 40 of a 100 budget is free for each, but would
     * leave 480 of the machine's memory free, under the floor of 500, and there is no idle model to unload: each is
     * refused, naming the floor, and nothing is loaded. {@link ModelPool#room} says the same before. With 540 free,
     * they fit.
     */
    @Test
    void everyLoadKeepsTheFloorWithinTheBudget() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(520L);
        try (var pool = on(machine, 100)) {
            var room = pool.room("a", 40);
            assertEquals(100, room.freeBytes(), "within the budget");
            assertFalse(room.fits(), "the floor wouldn't hold: " + room);
            assertFalse(room.pinFits(), room.toString());

            var load = assertThrows(NoRoomException.class, () -> pool.acquire("a", 40, () -> new Fake("a", log)).close());
            assertTrue(load.getMessage().contains("kept for the rest of it"), load.getMessage());
            assertEquals(500, load.floor());
            var pin = assertThrows(NoRoomException.class, () -> pool.pin("a", 40, () -> new Fake("a", log)));
            assertTrue(pin.getMessage().contains("kept for the rest of it"), pin.getMessage());
            var hold = assertThrows(NoRoomException.class, () -> pool.hold("a working", 40));
            assertTrue(hold.getMessage().contains("kept for the rest of it"), hold.getMessage());
            assertEquals(List.of(), log, "nothing loaded for a load refused");
            assertEquals(0, pool.workingBytes());

            machine.free = 540L;
            assertTrue(pool.room("a", 40).fits());
            pool.acquire("a", 40, () -> new Fake("a", log)).close();
            assertEquals(List.of("load a"), log);
        }
    }

    /**
     * One memory state for {@link #oneRuleAdmitsEveryLoad}, on a pool whose floor is 500 and whose pin cap is its
     * budget: what the machine has free with its models loaded ({@code free}, null where it can't be read), an idle
     * model and one in use (0 for none), failed models' kept memory, and what is asked for; a request's hold taken
     * before it ({@code held}, 0 for none), and whether its request has taken that memory from {@code free} and said so
     * ({@link ModelPool.Hold#allocated}). {@code admitted} is the rule's answer for every path that may unload idle
     * models; {@code existing} a hold where models load only when told to, which unloads nothing and stays within the
     * budget.
     */
    record State(String name, Long free, long budget, long idle, long inUse, long kept, long need, boolean admitted,
                 boolean existing, Memory.Trust trust, long held, boolean allocated) {
        State(String name, Long free, long budget, long idle, long inUse, long kept, long need, boolean admitted,
              boolean existing) {
            this(name, free, budget, idle, inUse, kept, need, admitted, existing, Memory.Trust.FIRM, 0, false);
        }

        State(String name, Long free, long budget, long idle, long inUse, long kept, long need, boolean admitted,
              boolean existing, Memory.Trust trust) {
            this(name, free, budget, idle, inUse, kept, need, admitted, existing, trust, 0, false);
        }

        State(String name, Long free, long budget, long idle, long inUse, long kept, long need, boolean admitted,
              boolean existing, long held, boolean allocated) {
            this(name, free, budget, idle, inUse, kept, need, admitted, existing, Memory.Trust.FIRM, held, allocated);
        }
    }

    static final List<State> STATES = List.of(
            new State("fits", 10_000L, 100, 0, 0, 0, 50, true, true),
            new State("within the budget, under the floor", 520L, 100, 0, 0, 0, 40, false, false),
            new State("within the budget, the floor kept once idle goes", 480L, 100, 60, 0, 0, 30, true, false),
            new State("over the budget beside one in use, the floor holds", 10_000L, 100, 0, 70, 0, 50, true, false),
            new State("over the budget beside one in use, the floor breaks", 520L, 100, 0, 70, 0, 50, false, false),
            new State("over the budget until idle goes, the floor holds", 10_000L, 100, 70, 0, 0, 50, true, false),
            new State("over the budget even with idle gone, the floor holds", 10_000L, 100, 30, 50, 0, 60, true, false),
            new State("the floor breaks even with idle gone", 400L, 100, 60, 0, 0, 30, false, false),
            new State("unreadable, within the budget", null, 100, 0, 30, 0, 50, true, true),
            new State("unreadable, within the budget once idle goes", null, 100, 70, 0, 0, 50, true, false),
            new State("unreadable, over the budget beside one in use", null, 100, 0, 70, 0, 50, false, false),
            new State("kept memory, within the budget", 10_000L, 100, 0, 30, 20, 40, true, true),
            new State("kept memory, over the budget", 10_000L, 100, 0, 50, 20, 40, false, false),
            new State("kept memory, within the budget once idle goes", 10_000L, 100, 50, 0, 20, 40, true, false),
            // a reading that may be low (a Mac's) holds only a load over the budget to the floor (#1440)
            new State("may read low, within the budget, under the floor", 520L, 100, 0, 0, 0, 40, true, true,
                    Memory.Trust.MAY_READ_LOW),
            new State("may read low, within the budget beside one in use, under the floor", 520L, 100, 0, 30, 0, 40,
                    true, true, Memory.Trust.MAY_READ_LOW),
            new State("may read low, within the budget once idle goes, under the floor", 400L, 100, 60, 0, 0, 50, true,
                    false, Memory.Trust.MAY_READ_LOW),
            new State("may read low, over the budget beside one in use, the floor breaks", 520L, 100, 0, 70, 0, 50,
                    false, false, Memory.Trust.MAY_READ_LOW),
            new State("may read low, over the budget beside one in use, the floor holds", 10_000L, 100, 0, 70, 0, 50,
                    true, false, Memory.Trust.MAY_READ_LOW),
            // a request's hold of 80 taken first (#1428): before its request allocates, it counts against the floor
            new State("a hold not yet allocated, the floor holds", 10_000L, 1000, 0, 0, 0, 80, true, true, 80, false),
            new State("a hold not yet allocated, the floor breaks", 600L, 1000, 0, 0, 0, 80, false, false, 80, false),
            new State("a hold allocated, the floor kept", 600L, 1000, 0, 0, 0, 20, true, true, 80, true),
            new State("a hold allocated, the floor breaks", 600L, 1000, 0, 0, 0, 30, false, false, 80, true));

    static final List<String> PATHS = List.of("room", "room pin", "acquire", "pin", "hold", "hold existing");

    /**
     * One rule admits every load (#733): a load is let in when, with the idle unpinned models it may unload counted as
     * gone, the machine keeps its floor (on a reading that may be low, only over the budget), and it goes over the
     * budget only where free memory can be read and no failed model keeps memory. The same state is let in or refused alike by a request's load, a pin, a request's own memory
     * and {@link ModelPool#room}; a hold that unloads nothing ({@link ModelPool.Admission#EXISTING}) answers as the
     * table says.
     */
    @Test
    void oneRuleAdmitsEveryLoad() {
        List<String> wrong = new ArrayList<>();
        for (State s : STATES)
            for (String path : PATHS) {
                boolean want = path.equals("hold existing") ? s.existing() : s.admitted();
                boolean got = admitted(s, path);
                if (got != want) wrong.add(s.name() + " / " + path + ": " + (got ? "let in" : "refused"));
            }
        assertEquals(List.of(), wrong);
    }

    private static boolean admitted(State s, String path) {
        var machine = new Machine(s.free() == null ? null : 1_000_000L);   // the state's free once its models are in
        var stranded = new Stranded();
        if (s.kept() > 0) stranded.add("dead", () -> {}, s.kept());
        List<String> log = new ArrayList<>();
        java.util.function.BiFunction<String, Long, AutoCloseable> model = (name, size) ->
                s.free() == null ? new Fake(name, log) : new Resident(machine, name, size, log);
        try (var pool = new ModelPool(s.budget(), null, 500, s.budget(), new MemoryReader(machine, GpuReader.UNKNOWN),
                stranded)) {
            if (s.idle() > 0) pool.acquire("idle", s.idle(), () -> model.apply("idle", s.idle())).close();
            var busy = s.inUse() > 0 ? pool.acquire("busy", s.inUse(), () -> model.apply("busy", s.inUse())) : null;
            if (s.free() != null) machine.free = s.free();
            machine.trust = s.trust();
            ModelPool.Hold held = s.held() > 0 ? pool.hold("y working", s.held()) : null;
            if (held != null && s.allocated()) {
                if (s.free() != null) machine.free = s.free() - s.held();   // its request took its memory
                held.allocated();
            }
            try {
                switch (path) {
                    case "room" -> { return pool.room("x", s.need()).fits(); }
                    case "room pin" -> { return pool.room("x", s.need()).pinFits(); }
                    case "acquire" -> pool.acquire("x", s.need(), () -> model.apply("x", s.need())).close();
                    case "pin" -> pool.pin("x", s.need(), () -> model.apply("x", s.need()));
                    case "hold" -> pool.hold("x working", s.need()).close();
                    case "hold existing" -> pool.hold("x working", s.need(), ModelPool.Admission.EXISTING).close();
                    default -> throw new IllegalArgumentException(path);
                }
                return true;
            } catch (NoRoomException | ModelFailedException e) {
                return false;
            } finally {
                if (held != null) held.close();
                if (busy != null) busy.close();
            }
        }
    }

    /**
     * A refusal for the floor on a reading that may be low ({@link Memory.Trust#MAY_READ_LOW}, a Mac's) says so: such a
     * reading holds only a load over the budget to the floor (#1440), and there the load is refused all the same (#733),
     * but its reader learns that more may be free than it read. A firm reading's says nothing of it. A load, a pin and a
     * request's own memory alike; one where models load only when told to never goes over the budget, so the floor
     * doesn't refuse it on such a reading.
     */
    @Test
    void aFloorRefusalOnAReadingThatMayReadLowSaysSo() {
        var machine = new Machine(520L);
        machine.trust = Memory.Trust.MAY_READ_LOW;
        List<String> log = new ArrayList<>();
        try (var pool = on(machine, 100, 1000, null)) {   // 140 is over the budget, and 520 - 140 under the floor
            List<NoRoomException> refused = List.of(
                    assertThrows(NoRoomException.class, () -> pool.acquire("a", 140, () -> new Fake("a", log)).close()),
                    assertThrows(NoRoomException.class, () -> pool.pin("a", 140, () -> new Fake("a", log))),
                    assertThrows(NoRoomException.class, () -> pool.hold("a working", 140)));
            for (var e : refused) {
                assertTrue(e.getMessage().contains("Going over the budget would leave"), e.getMessage());
                assertTrue(e.getMessage().contains("kept for the rest of it"), e.getMessage());
                assertTrue(e.getMessage().contains("may read low on macOS"), e.getMessage());
            }
            pool.hold("a working", 40, ModelPool.Admission.EXISTING).close();   // within the budget: let in
            machine.trust = Memory.Trust.FIRM;
            var firm = assertThrows(NoRoomException.class, () -> pool.acquire("a", 140, () -> new Fake("a", log)).close());
            assertFalse(firm.getMessage().contains("macOS"), firm.getMessage());
            var within = assertThrows(NoRoomException.class, () -> pool.acquire("a", 40, () -> new Fake("a", log)).close());
            assertTrue(within.getMessage().contains("It fits in the budget, but would leave"), within.getMessage());
            assertFalse(within.getMessage().contains("macOS"), within.getMessage());
            assertEquals(List.of(), log);
        }
    }

    /**
     * The warning of a load let in under the floor within the budget is said once per load, and only for such a load
     * (#1440): not on a firm reading, which refuses it, nor for a load that keeps the floor. A load that unloads an idle
     * model to fit the budget is warned of once, after the unload, and so is a hold that unloads nothing
     * ({@link ModelPool.Admission#EXISTING}).
     */
    @Test
    void theWarningOfALoadUnderTheFloorIsSaidOncePerLoadAndOnlyForOne() {
        var machine = new Machine(520L);
        List<String> log = new ArrayList<>();
        var said = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var logger = java.util.logging.Logger.getLogger(ModelPool.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                if (r.getMessage().contains(" is let in: ")) said.add(r.getMessage().split(" ")[0]);
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(h);
        try (var pool = on(machine, 100)) {   // floor 500
            assertThrows(NoRoomException.class, () -> pool.acquire("firm", 40, () -> new Fake("firm", log)).close());
            machine.trust = Memory.Trust.MAY_READ_LOW;
            machine.free = 10_000L;
            pool.acquire("a", 40, () -> new Fake("a", log)).close();   // 10 000 - 40 keeps the floor
            machine.free = 520L;
            pool.acquire("b", 50, () -> new Fake("b", log)).close();   // 40 + 50 within the budget, 520 - 50 under the floor
            pool.acquire("c", 30, () -> new Fake("c", log)).close();   // 90 + 30 over it: a goes, then under the floor
            machine.free = 510L;
            pool.hold("w", 20, ModelPool.Admission.EXISTING).close();   // 80 + 20 within it, 510 - 20 under the floor
            assertEquals(List.of("load a", "load b", "close a", "load c"), log);
            assertEquals(List.of("b", "c", "w"), said);
        } finally {
            logger.removeHandler(h);
        }
    }

    /**
     * The warning of a load let in under the floor within the budget goes by the reading the load was let in on, not
     * one taken after it (#1440): a load whose reading kept the floor isn't warned of because the next reading wouldn't.
     * A request's load and a hold that unloads nothing ({@link ModelPool.Admission#EXISTING}) alike.
     */
    @Test
    void theWarningOfALoadUnderTheFloorGoesByTheReadingItWasLetInOn() {
        var machine = new Machine(520L);
        machine.trust = Memory.Trust.MAY_READ_LOW;
        List<String> log = new ArrayList<>();
        var said = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var logger = java.util.logging.Logger.getLogger(ModelPool.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                if (r.getMessage().contains(" is let in: ")) said.add(r.getMessage().split(" ")[0]);
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(h);
        try (var pool = on(machine, 100)) {   // floor 500
            machine.next.add(10_000L);   // the load's own reading keeps the floor; any after it, 520, wouldn't
            pool.acquire("a", 40, () -> new Fake("a", log)).close();
            machine.next.add(10_000L);
            pool.hold("w", 30, ModelPool.Admission.EXISTING).close();   // 40 + 30 within the budget, 520 - 30 under the floor
            assertEquals(List.of("load a"), log);
            assertEquals(List.of(), said);
        } finally {
            logger.removeHandler(h);
        }
    }

    /**
     * Within the budget, a reading that may be low ({@link Memory.Trust#MAY_READ_LOW}, a Mac's) doesn't hold a load to
     * the floor (#1440): on a 32 GB Mac, with 11.2 GB read free, a 3.5 GB model that fits in the 21.3 GB budget would
     * leave 7.7 GB, under the 8 GB floor, and is let in, with one warning that names it, the free memory read and the
     * floor. No idle model is unloaded for the floor, and {@link ModelPool#room} agrees.
     */
    @Test
    void withinTheBudgetAReadingThatMayReadLowWarnsAndLetsTheLoadIn() {
        long g = 1L << 30;
        var machine = new Machine(20 * g);
        machine.trust = Memory.Trust.MAY_READ_LOW;
        List<String> log = new ArrayList<>();
        var said = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var logger = java.util.logging.Logger.getLogger(ModelPool.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                if (r.getMessage().contains("qwen3-4b")) said.add(r.getLevel() + " " + r.getMessage());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(h);
        try (var pool = new ModelPool(213 * g / 10, null, 8 * g, 213 * g / 10, new MemoryReader(machine, GpuReader.UNKNOWN),
                new Stranded())) {
            pool.acquire("embed", 6 * g / 10, () -> new Fake("embed", log)).close();   // idle
            machine.free = 112 * g / 10;
            assertTrue(pool.room("qwen3-4b", 35 * g / 10).fits(), "within the budget, on a reading that may be low");

            List<ModelPool.Loading> told = new ArrayList<>();
            pool.acquire("qwen3-4b", 35 * g / 10, 1, ModelPool.Admission.ON_DEMAND, null, false, null, told::add,
                    () -> new Fake("qwen3-4b", log)).close();
            assertEquals(List.of("load embed", "load qwen3-4b"), log, "embed isn't unloaded for the floor");
            assertEquals(List.of(), told.getFirst().unloaded());
            assertEquals(1, said.size(), said.toString());
            String w = said.getFirst();
            assertTrue(w.startsWith("WARNING "), w);
            assertTrue(w.contains("11.2 GB") && w.contains("8 GB floor") && w.contains("may read low on macOS"), w);
        } finally {
            logger.removeHandler(h);
        }
    }

    // ---- macOS's memory pressure (#1441) ----

    /** A 32 GB Mac's sysctls, as {@link MacMemory} reads them, which a test changes as it goes: 85% free, no pressure. */
    static java.util.Map<String, Long> mac32() {
        var sysctl = new java.util.concurrent.ConcurrentHashMap<String, Long>();
        sysctl.put("hw.memsize", 32L << 30);
        sysctl.put("kern.memorystatus_level", 85L);
        sysctl.put("kern.memorystatus_vm_pressure_level", 1L);
        return sysctl;
    }

    /** A pool on a Mac with those sysctls: the 32 GB Mac's defaults, a 21.3 GB budget and pin cap, an 8 GB floor. */
    static ModelPool onAMac(java.util.Map<String, Long> sysctl) {
        long g = 1L << 30;
        return new ModelPool(213 * g / 10, null, 8 * g, 213 * g / 10,
                new MemoryReader(new MacMemory(sysctl::get), GpuReader.UNIFIED), new Stranded());
    }

    /**
     * While macOS says its memory is under pressure ({@code kern.memorystatus_vm_pressure_level} 2, warning, or 4,
     * critical), no load is let in, though the level reads plenty free: a request's load, an explicit one, a pin, a
     * request's own memory and a hold that unloads nothing alike, within the budget or over it. The refusal says why, no
     * idle model is unloaded for it, and {@link ModelPool#room} agrees. Once the pressure is back to normal (1), the load
     * is let in.
     */
    @Test
    void aMacUnderMemoryPressureRefusesEveryLoad() {
        long g = 1L << 30;
        var sysctl = mac32();
        sysctl.put("kern.memorystatus_level", 95L);   // 30.4 GB free: a 22 GB load over the budget keeps the floor
        List<String> log = new ArrayList<>();
        try (var pool = onAMac(sysctl)) {
            pool.acquire("embed", 6 * g / 10, () -> new Fake("embed", log)).close();   // idle
            for (long level : List.of(2L, 4L)) {
                sysctl.put("kern.memorystatus_vm_pressure_level", level);
                String said = level == 2 ? "warning" : "critical";
                assertFalse(pool.room("qwen3-4b", 35 * g / 10).fits(), "under " + said + " pressure");
                List<NoRoomException> refused = List.of(
                        assertThrows(NoRoomException.class, () -> pool.acquire("qwen3-4b", 35 * g / 10,
                                () -> new Fake("qwen3-4b", log)).close()),
                        assertThrows(NoRoomException.class, () -> pool.acquire("big", 22 * g,
                                () -> new Fake("big", log)).close()),   // over the budget
                        assertThrows(NoRoomException.class, () -> pool.pin("qwen3-4b", 35 * g / 10,
                                () -> new Fake("qwen3-4b", log))),
                        assertThrows(NoRoomException.class, () -> pool.hold("qwen3-4b working", g)),
                        assertThrows(NoRoomException.class, () -> pool.hold("qwen3-4b working", g,
                                ModelPool.Admission.EXISTING)));
                for (var e : refused) {
                    assertTrue(e.getMessage().contains("macOS says its memory is under " + said + " pressure"),
                            e.getMessage());
                }
            }
            assertEquals(List.of("load embed"), log, "nothing is loaded, and embed isn't unloaded for the pressure");

            sysctl.put("kern.memorystatus_vm_pressure_level", 1L);
            assertTrue(pool.room("qwen3-4b", 35 * g / 10).fits());
            assertTrue(pool.room("big", 22 * g).fits(), "over the budget, keeping the floor");
            pool.acquire("qwen3-4b", 35 * g / 10, () -> new Fake("qwen3-4b", log)).close();
            assertEquals(List.of("load embed", "load qwen3-4b"), log);
        }
    }

    /** Pressure that rises while models are unloaded for a load stops the unloading: the load is refused anyway. */
    @Test
    void pressureRisingWhileModelsAreUnloadedStopsTheUnloading() {
        long g = 1L << 30;
        var sysctl = mac32();
        List<String> log = new ArrayList<>();
        java.util.function.Function<String, AutoCloseable> presses = name -> {
            var model = new Fake(name, log);
            return () -> {
                model.close();
                sysctl.put("kern.memorystatus_vm_pressure_level", 2L);
            };
        };
        try (var pool = onAMac(sysctl)) {
            pool.acquire("a", 10 * g, () -> presses.apply("a")).close();
            pool.acquire("b", 10 * g, () -> presses.apply("b")).close();
            var e = assertThrows(NoRoomException.class,
                    () -> pool.acquire("big", 20 * g, () -> new Fake("big", log)).close());
            assertTrue(e.getMessage().contains("under warning pressure"), e.getMessage());
            assertEquals(List.of("load a", "load b", "close a"), log);
        }
    }

    /**
     * A Mac without memory pressure lets in a load within the budget that the level's free figure would refuse for the
     * floor (#1440), read through its sysctls: 30% of 32 GB reads 9.6 GB free, and a 3.5 GB model would leave 6.1 GB,
     * under the 8 GB floor. Where the pressure can't be read, loads go by the rest of the rule, as before.
     */
    @Test
    void aMacWithoutPressureLetsInWhatTheLevelWouldRefuse() {
        long g = 1L << 30;
        var sysctl = mac32();
        sysctl.put("kern.memorystatus_level", 30L);
        List<String> log = new ArrayList<>();
        try (var pool = onAMac(sysctl)) {
            pool.acquire("qwen3-4b", 35 * g / 10, () -> new Fake("qwen3-4b", log)).close();
            sysctl.remove("kern.memorystatus_vm_pressure_level");
            pool.acquire("embed", 6 * g / 10, () -> new Fake("embed", log)).close();
            assertEquals(List.of("load qwen3-4b", "load embed"), log);
        }
    }

    /**
     * To keep the floor, a load unloads idle unpinned models, least recently used first, as few as keep it, within the
     * budget too, and is told which; one in use never goes: with nothing idle, it is refused, nothing unloaded. A pin
     * makes room so too. {@link ModelPool#room} agrees with each: it fits where the load is let in, and not where it is
     * refused.
     */
    @Test
    void idleModelsAreUnloadedToKeepTheFloor() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(600L);
        try (var pool = on(machine, 1000)) {
            pool.acquire("old", 30, () -> new Resident(machine, "old", 30, log)).close();
            pool.acquire("new", 30, () -> new Resident(machine, "new", 30, log)).close();   // 540 free
            assertTrue(pool.room("b", 60).fits(), "540 - 60 is under the floor, but old's 30 back keeps it");

            List<ModelPool.Loading> told = new ArrayList<>();
            pool.acquire("b", 60, 1, ModelPool.Admission.ON_DEMAND, null, false, null, told::add,
                    () -> new Resident(machine, "b", 60, log)).close();
            assertEquals(List.of("load old", "load new", "close old", "load b"), log,
                    "old, used longest ago, went; new, enough without it, stayed");
            assertEquals(List.of("old"), told.getFirst().unloaded().stream().map(ModelPool.Unloaded::key).toList());
            assertEquals(510L, machine.free);

            try (var b = pool.acquire("b", 60, () -> new Resident(machine, "b", 60, log));
                 var n = pool.acquire("new", 30, () -> new Resident(machine, "new", 30, log))) {
                assertFalse(pool.room("c", 20).fits(), "only models in use, which stay");
                var e = assertThrows(NoRoomException.class, () -> pool.acquire("c", 20, () -> new Resident(machine, "c", 20, log)).close());
                assertTrue(e.getMessage().contains("kept for the rest of it"), e.getMessage());
                var p = assertThrows(NoRoomException.class, () -> pool.pin("c", 20, () -> new Resident(machine, "c", 20, log)));
                assertTrue(p.getMessage().contains("kept for the rest of it"), p.getMessage());
                assertEquals(4, log.size(), "nothing unloaded or loaded for them: " + log);
            }

            pool.acquire("b", 60, () -> new Resident(machine, "b", 60, log)).close();   // new is now the older
            assertTrue(pool.room("c", 60).pinFits(), "new and b, idle again, would both go");
            assertTrue(pool.pin("c", 60, () -> new Resident(machine, "c", 60, log)));
            assertEquals(List.of("load old", "load new", "close old", "load b", "close new", "close b", "load c"), log,
                    "both went for the pin, least recently used first");
            assertEquals(540L, machine.free);
        }
    }

    /**
     * A model's size is an estimate, and unloading one may give the machine back less than it: the load then unloads the
     * next idle model too, least recently used first, rather than be refused while one is left that would keep the
     * floor. Here old, counted at 30, holds only 10 of the machine's memory: with it gone, c's 80 would still leave 490,
     * under the floor of 500; with new gone too, 520.
     */
    @Test
    void anUnloadThatGivesBackLessThanItsSizeUnloadsTheNext() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(600L);
        try (var pool = on(machine, 1000)) {
            pool.acquire("old", 30, () -> new Resident(machine, "old", 10, log)).close();
            pool.acquire("new", 30, () -> new Resident(machine, "new", 30, log)).close();   // 560 free
            pool.acquire("c", 80, () -> new Resident(machine, "c", 80, log)).close();
            assertEquals(List.of("load old", "load new", "close old", "close new", "load c"), log);
            assertEquals(520L, machine.free);
        }
    }

    @Test
    void pinnedModelsStayUnderThePinCap() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(1000L), 100, 50, null)) {
            assertTrue(pool.pin("a", 30, () -> new Fake("a", log)));
            var e = assertThrows(NoRoomException.class, () -> pool.pin("b", 30, () -> new Fake("b", log)));
            assertTrue(e.getMessage().startsWith("b can't be pinned: it needs "), e.getMessage());
            assertTrue(e.getMessage().contains(" pin cap is free: a (pinned, "), e.getMessage());
            assertEquals(20, e.available());
            assertEquals(50, e.pinCapBytes(), "the pin cap's refusal says the cap");
            assertEquals(List.of("load a"), log, "b isn't loaded for a pin refused");
            pool.acquire("c", 30, () -> new Fake("c", log)).close();
            assertThrows(NoRoomException.class, () -> pool.pin("c", 30, () -> new Fake("c", log)));
            var c = pool.entries().stream().filter(x -> x.key().equals("c")).findFirst().orElseThrow();
            assertTrue(c.loaded() && !c.pinned(), "a loaded model refused a pin stays loaded, unpinned");
            assertTrue(pool.pin("d", 20, () -> new Fake("d", log)), "what fits under the cap is pinned");
        }
    }

    /**
     * {@link ModelPool#room} weighs a pin as {@link ModelPool#pin} does: within the budget and the floor, and within the
     * pin cap beside the other pinned models, a model's own pin counted as free. Where it says a pin fits, the pin is
     * let in; where it says the pin cap is exceeded, the pin is refused, saying the cap.
     */
    @Test
    void roomWeighsAPinAgainstThePinCapAsThePinDoes() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(1000L), 100, 50, null)) {
            assertEquals(new ModelPool.Room(100, 100, true, 50, 0, true), pool.room("a", 30));
            var over = pool.room("a", 60);   // within the budget, over the pin cap
            assertTrue(over.fits());
            assertFalse(over.inPinCap());
            assertFalse(over.pinFits());
            assertEquals(50, assertThrows(NoRoomException.class, () -> pool.pin("a", 60, () -> new Fake("a", log)))
                    .pinCapBytes());
            assertFalse(pool.room("a", 120).pinFits(), "over the budget: no pin either");

            assertTrue(pool.pin("a", 30, () -> new Fake("a", log)));
            assertEquals(new ModelPool.Room(100, 100, true, 50, 0, true), pool.room("a", 30),
                    "its own memory and pin count as free");
            var b = pool.room("b", 30);
            assertEquals(new ModelPool.Room(100, 70, true, 50, 30, false), b, "a's pin holds 30 of the cap");
            assertEquals(50, assertThrows(NoRoomException.class, () -> pool.pin("b", 30, () -> new Fake("b", log)))
                    .pinCapBytes());
            assertTrue(pool.room("b", 20).pinFits());
            assertTrue(pool.pin("b", 20, () -> new Fake("b", log)));
            assertEquals(List.of("load a", "load b"), log);
        }
    }

    /**
     * {@link ModelPool#room} weighs a load as the load is let in (#733): the idle unpinned models it would unload count
     * as free, the models in use and the pinned ones don't, and past what that leaves it fits only while going over the
     * budget keeps the machine's floor.
     */
    @Test
    void roomCountsTheIdleModelsALoadWouldUnloadAsFree() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100, 50, null)) {
            pool.acquire("idle", 60, () -> new Resident(machine, "idle", 60, log)).close();
            machine.free = 520L;   // idle loaded: over the budget, the floor of 500 wouldn't hold for 50
            assertEquals(new ModelPool.Room(100, 100, true, 50, 0, true), pool.room("b", 50), "idle's 60 counted free");
            try (var inUse = pool.acquire("idle", 60, () -> new Resident(machine, "idle", 60, log))) {
                var r = pool.room("b", 50);
                assertEquals(40, r.freeBytes(), "in use: not free");
                assertFalse(r.fits(), "and going over the budget would break the floor");
                assertThrows(NoRoomException.class, () -> pool.acquire("b", 50, () -> new Fake("b", log)));
            }
            pool.acquire("b", 50, () -> new Fake("b", log)).close();
            assertEquals(List.of("load idle", "close idle", "load b"), log, "the load does as room said");
        }
    }

    /**
     * {@link ModelPool#room} and {@link ModelPool#pin} agree at the pin cap's edges (#539): a size that fills the cap
     * exactly is let in; one over both the cap and the budget (a load of which would be let in, the floor kept) is
     * refused for the cap first, as an estimate's
     * {@code pinReason} says; one so large that it and what is pinned overflow a long is over the cap, not in it; and a
     * pin cap of 0 lets no pin of any size in.
     */
    @Test
    void roomAndPinAgreeAtThePinCapsEdges() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(1000L), 100, 50, null)) {
            assertTrue(pool.room("a", 50).pinFits(), "exactly the cap");
            var both = pool.room("a", 120);
            assertFalse(both.inPinCap());
            assertTrue(both.fits(), "over the budget, the floor kept: let in as a load is");
            assertFalse(both.pinFits());
            assertEquals(50, assertThrows(NoRoomException.class, () -> pool.pin("a", 120, () -> new Fake("a", log)))
                    .pinCapBytes(), "the cap's refusal comes first");

            assertTrue(pool.pin("b", 10, () -> new Fake("b", log)));
            assertFalse(pool.room("a", Long.MAX_VALUE).inPinCap(), "10 pinned beside it overflows a long");
            assertEquals(50, assertThrows(NoRoomException.class,
                    () -> pool.pin("a", Long.MAX_VALUE, () -> new Fake("a", log))).pinCapBytes());
            assertTrue(pool.room("a", 40).pinFits(), "the rest of the cap exactly");
            assertTrue(pool.pin("a", 40, () -> new Fake("a", log)));
            assertEquals(List.of("load b", "load a"), log);
        }
        try (var pool = on(new Machine(1000L), 100, 0, null)) {
            var r = pool.room("a", 1);
            assertTrue(r.fits());
            assertFalse(r.inPinCap());
            assertEquals(0, assertThrows(NoRoomException.class, () -> pool.pin("a", 1, () -> new Fake("a", log)))
                    .pinCapBytes(), "a pin cap of 0 still says it");
        }
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void theIdleReaperLeavesPinnedModels() throws Exception {
        List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
        try (var pool = on(new Machine(1000L), 100, 100, Duration.ofSeconds(1))) {
            pool.pin("pinned", 10, () -> new Fake("pinned", log));
            pool.acquire("idle", 10, () -> new Fake("idle", log)).close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!log.contains("close idle") && System.nanoTime() < deadline) Thread.sleep(50);
            Thread.sleep(1500);   // another round of the reaper, to be sure
            assertEquals(List.of("load pinned", "load idle", "close idle"), log);
            assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals("pinned") && e.loaded() && e.pinned()));
        }
    }

    @Test
    void unpinMakesTheModelEvictableAgain() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100)) {
            pool.pin("a", 60, () -> new Resident(machine, "a", 60, log));
            machine.free = 540L;   // a loaded: b can't go over the budget, the floor kept, so it waits for a to be let go
            assertThrows(NoRoomException.class, () -> pool.acquire("b", 50, () -> new Fake("b", log)).close());
            assertTrue(pool.unpin("a"));
            assertFalse(pool.unpin("a"), "unpinned already");
            assertFalse(pool.unpin("never"), "nothing there");
            assertTrue(pool.entries().getFirst().loaded(), "unpinning doesn't unload it");
            pool.acquire("b", 50, () -> new Fake("b", log)).close();
            assertEquals(List.of("load a", "close a", "load b"), log);
        }
    }

    @Test
    void unloadingAPinnedModelUnpinsIt() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100)) {
            pool.pin("a", 60, () -> new Fake("a", log));
            assertTrue(pool.unload("a"));
            assertFalse(pool.entries().getFirst().pinned());
            pool.acquire("a", 60, () -> new Resident(machine, "a", 60, log)).close();   // loaded again on request: not pinned
            machine.free = 540L;   // a loaded: so b makes room rather than go over the budget, the floor kept
            pool.acquire("b", 50, () -> new Fake("b", log)).close();
            assertEquals(List.of("load a", "close a", "load a", "close a", "load b"), log);
        }
    }

    /** An unload whose close throws has still let the model go: it isn't pinned again when a request loads it. */
    @Test
    void anUnloadWhoseCloseThrowsStillUnpins() {
        try (var pool = on(new Machine(1000L), 100)) {
            pool.pin("a", 10, () -> () -> { throw new IllegalStateException("its close failed"); });
            assertThrows(IllegalStateException.class, () -> pool.unload("a"));
            assertFalse(pool.entries().getFirst().pinned(), "unload");
            pool.pin("b", 10, () -> () -> { throw new IllegalStateException("its close failed"); });
            assertThrows(IllegalStateException.class, () -> pool.unloadAll(true));
            assertTrue(pool.entries().stream().noneMatch(ModelPool.Entry::pinned), pool.entries().toString());
        }
    }

    /** A pin is absolute: "unload everything" leaves the pinned models, loaded and pinned, and unloads the rest. */
    @Test
    void unloadAllKeepsPinnedModels() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(1000L), 100)) {
            pool.pin("a", 10, () -> new Fake("a", log));
            pool.acquire("b", 10, () -> new Fake("b", log)).close();
            pool.unloadAll();
            assertEquals(List.of("load a", "load b", "close b"), log);
            var a = pool.entries().getFirst();
            assertTrue(a.loaded() && a.pinned(), a.toString());
            assertEquals(10, pool.loadedBytes());
        }
    }

    @Test
    void unloadAllIncludingPinnedUnloadsAndUnpinsThemToo() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(1000L), 100)) {
            pool.pin("a", 10, () -> new Fake("a", log));
            pool.acquire("b", 10, () -> new Fake("b", log)).close();
            pool.unloadAll(true);
            assertEquals(List.of("load a", "load b", "close a", "close b"), log);
            assertTrue(pool.entries().stream().noneMatch(e -> e.loaded() || e.pinned()), pool.entries().toString());
            assertEquals(0, pool.loadedBytes());
        }
    }

    /** Either way, a model in use is left as it is: unloadAll doesn't wait for it. */
    @Test
    void unloadAllLeavesAModelInUseEitherWay() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(1000L), 100)) {
            try (var held = pool.acquire("a", 10, () -> new Fake("a", log))) {
                pool.unloadAll();
                pool.unloadAll(true);
                assertFalse(held.model().closed);
            }
            assertEquals(List.of("load a"), log);
        }
    }

    /** A budget the floor can't guard is allowed, with a warning; one it can, or on a machine that can't be read, isn't. */
    @Test
    void aBudgetOverTheMachineLessTheFloorIsWarnedOf() {
        long g = 1L << 30;
        var said = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var log = java.util.logging.Logger.getLogger(ModelPool.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { said.add(r.getLevel() + " " + r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(h);
        ModelPool.warned.clear();   // another test's pool may have warned of the same budget and floor
        try {
            var machine = MadeUp.unified(new Memory.Room(100 * g, 121 * g));
            new ModelPool(105 * g, null, 16 * g, 0, machine, new Stranded()).close();   // 105 = 121 - 16: the floor holds
            new ModelPool(1000 * g, null, 16 * g, 0, new MemoryReader(SystemReader.UNKNOWN, GpuReader.UNKNOWN),
                    new Stranded()).close();
            assertEquals(List.of(), said);
            new ModelPool(120 * g, null, 16 * g, 0, machine, new Stranded()).close();
            assertEquals(List.of("WARNING the 120 GB budget is over this machine's 121 GB less the 16 GB floor: the floor"
                    + " refuses loads before the budget is full"), said);
            said.clear();
            long budget = ModelPool.DEFAULT_BUDGET_BYTES;   // 24 GiB
            var thirtyTwo = MadeUp.unified(new Memory.Room(20 * g, 32 * g));
            var sixteen = MadeUp.unified(new Memory.Room(10 * g, 16 * g));
            // the default budget with the default floor: 24 = 32 - 8 holds; 16 - 4 doesn't
            new ModelPool(budget, null, ModelPool.defaultFloorBytes(thirtyTwo), 0, thirtyTwo, new Stranded()).close();
            assertEquals(List.of(), said);
            new ModelPool(budget, null, ModelPool.defaultFloorBytes(sixteen), 0, sixteen, new Stranded()).close();
            assertEquals(List.of("WARNING the 24 GB budget is over this machine's 16 GB less the 4 GB floor: the floor"
                    + " refuses loads before the budget is full"), said);
            said.clear();
            // in a 16 GB container on a 64 GB host, the limit is what the budget is held against, and what the warning names (#644)
            var container = new MemoryReader(new MadeUp.Ram(new Memory.Room(60 * g, 64 * g), new Memory.Room(10 * g, 16 * g),
                    Memory.Trust.FIRM), GpuReader.UNKNOWN);
            new ModelPool(20 * g, null, ModelPool.defaultFloorBytes(container), 0, container, new Stranded()).close();
            assertEquals(List.of("WARNING the 20 GB budget is over this process's 16 GB memory limit (of the machine's 64 GB) less"
                    + " the 4 GB floor: the floor refuses loads before the budget is full"), said);
            said.clear();
            // on a reading that may be low (a Mac's), the floor refuses only a load over the budget (#1440): within such
            // a budget, nothing keeps the floor, and the warning says so rather than that the floor refuses loads
            var mac = new MemoryReader(new MadeUp.Ram(new Memory.Room(20 * g, 32 * g), Memory.Trust.MAY_READ_LOW),
                    GpuReader.UNIFIED);
            new ModelPool(30 * g, null, 8 * g, 0, mac, new Stranded()).close();   // 30 > 32 - 8
            assertEquals(List.of("WARNING the 30 GB budget is over this machine's 32 GB less the 8 GB floor: on macOS the"
                    + " floor refuses only a load over the budget, so a load within it may leave the machine less than"
                    + " the floor free"), said);
        } finally {
            log.removeHandler(h);
        }
    }

    /**
     * {@code Fornax.open()} makes a pool each time: the same budget and floor are warned of once in the process, not on
     * every open, while a different budget is warned of in its turn.
     */
    @Test
    void theSameBudgetAndFloorAreWarnedOfOncePerProcess() {
        long g = 1L << 30;
        var said = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var log = java.util.logging.Logger.getLogger(ModelPool.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { said.add(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(h);
        ModelPool.warned.clear();
        try {
            var machine = MadeUp.unified(new Memory.Room(10 * g, 16 * g));
            new ModelPool(24 * g, null, 4 * g, 0, machine, new Stranded()).close();
            new ModelPool(24 * g, null, 4 * g, 0, machine, new Stranded()).close();
            assertEquals(1, said.size(), said.toString());
            new ModelPool(20 * g, null, 4 * g, 0, machine, new Stranded()).close();
            assertEquals(2, said.size(), said.toString());
            assertTrue(said.get(1).startsWith("the 20 GB budget"), said.toString());
        } finally {
            log.removeHandler(h);
        }
    }

    @Test
    void pinningIsIdempotent() {
        AtomicInteger loads = new AtomicInteger();
        try (var pool = on(new Machine(1000L), 100, 30, null)) {
            assertTrue(pool.pin("a", 30, () -> { loads.incrementAndGet(); return new Fake("a", new ArrayList<>()); }));
            assertFalse(pool.pin("a", 30, () -> { loads.incrementAndGet(); return new Fake("a", new ArrayList<>()); }),
                    "pinned already, and counted once against the cap");
            assertEquals(1, loads.get());
            assertTrue(pool.entries().getFirst().pinned());
        }
    }

    @Test
    void aFailedPinsLoadLeavesNothingPinned() {
        try (var pool = on(new Machine(1000L), 100)) {
            assertThrows(IllegalStateException.class, () -> pool.pin("a", 30, () -> { throw new IllegalStateException("bad file"); }));
            assertFalse(pool.entries().getFirst().pinned());
        }
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void existingLendsOnlyALoadedModelEvenToARequestQueuedBehindAnUnload() throws Exception {
        try (var pool = on(new Machine(1000L), 100)) {
            assertThrows(NotLoadedException.class, () -> pool.acquire("a", 10, 1, ModelPool.Admission.EXISTING,
                    () -> { throw new AssertionError("loaded"); }).close());
            var lease = pool.acquire("a", 10, () -> new Fake("a", new ArrayList<>()));
            Fake a = lease.model();
            lease.close();
            try (var again = pool.acquire("a", 10, 1, ModelPool.Admission.EXISTING, () -> { throw new AssertionError("loaded"); })) {
                assertSame(a, again.model());
            }
            var held = pool.acquire("a", 10, () -> new Fake("a", new ArrayList<>()));
            var unloading = Thread.ofPlatform().start(() -> pool.unload("a"));
            while (unloading.getState() != Thread.State.WAITING) Thread.sleep(10);   // queued for every lease
            Throwable[] got = new Throwable[1];
            var request = Thread.ofPlatform().start(() -> {
                try { pool.acquire("a", 10, 1, ModelPool.Admission.EXISTING, () -> { throw new AssertionError("loaded"); }).close(); }
                catch (Throwable t) { got[0] = t; }
            });
            while (request.getState() != Thread.State.WAITING) Thread.sleep(10);   // queued behind the unload
            held.close();
            unloading.join(5000);
            request.join(5000);
            var e = assertInstanceOf(NotLoadedException.class, got[0]);
            assertEquals("a", e.key());
            assertEquals(10, e.sizeBytes());
            assertTrue(a.closed);
        }
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void aPinWhileTheModelLoadsWaitsForTheLoadAndPinsIt() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        try (var pool = on(new Machine(1000L), 100)) {
            CountDownLatch loading = new CountDownLatch(1), finish = new CountDownLatch(1);
            var request = Thread.ofPlatform().start(() -> pool.acquire("a", 30, () -> {
                loads.incrementAndGet();
                loading.countDown();
                // bounded: close() waits for a load under way, so a failed assertion mustn't leave it waiting for ever
                try { finish.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
                return new Fake("a", new ArrayList<>());
            }).close());
            assertTrue(loading.await(5, TimeUnit.SECONDS));
            boolean[] pinned = new boolean[1];
            var pin = Thread.ofPlatform().start(() -> pinned[0] = pool.pin("a", 30, () -> {
                loads.incrementAndGet();
                return new Fake("a", new ArrayList<>());
            }));
            pin.join(200);
            assertTrue(pin.isAlive(), "the pin waits for the load under way");
            finish.countDown();
            pin.join(5000);
            request.join(5000);
            assertTrue(pinned[0]);
            assertEquals(1, loads.get(), "loaded once");
            var e = pool.entries().getFirst();
            assertTrue(e.loaded() && e.pinned());
        }
    }

    /**
     * The decision before unloading counts what unloading idle models would free; once they are unloaded, the memory
     * then free decides. An unload that gives back less than counted is refused there, the idle models already gone.
     */
    @Test
    void aLoadOverTheBudgetIsCheckedAgainOnTheMemoryFreeOnceIdleModelsAreUnloaded() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100)) {   // closing a model frees nothing on this machine
            pool.acquire("idle", 20, () -> new Fake("idle", log)).close();
            try (var held = pool.acquire("a", 70, () -> new Fake("a", log))) {
                machine.free = 520L;   // with idle and a loaded
                // 520 + 20 - 40 keeps the 500 floor, so idle is unloaded; then 520 - 40 doesn't
                var e = assertThrows(NoRoomException.class, () -> pool.acquire("b", 40, () -> new Fake("b", log)).close());
                assertEquals(List.of("load idle", "load a", "close idle"), log);
                assertEquals(30, e.available());
                assertEquals(List.of(new NoRoomException.Holder("a", 70, false, true)), e.holders());
                assertFalse(held.model().closed);
            }
        }
    }

    /** Free memory that can't be read once idle models are unloaded keeps the load within the budget, as before them. */
    @Test
    void aLoadOverTheBudgetIsRefusedWhereFreeMemoryCantBeReadOnceIdleModelsAreUnloaded() {
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100)) {
            pool.acquire("idle", 20, () -> () -> machine.free = null).close();   // unloading it, the reading goes
            try (var held = pool.acquire("a", 70, () -> new Fake("a", new ArrayList<>()))) {
                var e = assertThrows(NoRoomException.class, () -> pool.acquire("b", 40, () -> new Fake("b", new ArrayList<>())).close());
                assertTrue(e.getMessage().endsWith("The machine's free memory can't be read, so the pool doesn't go over its budget"),
                        e.getMessage());
                assertEquals(70, pool.loadedBytes(), "idle was unloaded before the check");
                assertFalse(held.model().closed);
            }
        }
    }

    /**
     * A load under way hasn't taken all its memory yet, so the machine's free memory doesn't show it: the floor is held
     * against what is free less that load's reservation, and once it has loaded, against what is free as read.
     */
    @Test @org.junit.jupiter.api.Timeout(20)
    void theFloorCountsALoadUnderWay() throws Exception {
        try (var pool = on(new Machine(600L), 100)) {
            CountDownLatch loading = new CountDownLatch(1), finish = new CountDownLatch(1);
            var request = Thread.ofPlatform().start(() -> pool.acquire("a", 40, () -> {
                loading.countDown();
                // bounded: close() waits for a load under way, so a failed assertion mustn't leave it waiting for ever
                try { finish.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
                return new Fake("a", new ArrayList<>());
            }).close());
            assertTrue(loading.await(5, TimeUnit.SECONDS));
            // 40 reserved + 70 is over the budget, and 600 - 40 - 70 is under the 500 floor
            // closed if it loads, so a wrong answer fails the test rather than leaving close() waiting on its lease
            var e = assertThrows(NoRoomException.class,
                    () -> pool.acquire("b", 70, () -> new Fake("b", new ArrayList<>())).close());
            assertEquals(List.of(new NoRoomException.Holder("a", 40, false, true)), e.holders(), "named by its reservation");
            finish.countDown();
            request.join(5000);
            // a held, so it isn't evicted to make room: b goes over the budget as 600 - 70 keeps the floor
            try (var held = pool.acquire("a", 40, () -> { throw new AssertionError("loaded again"); })) {
                pool.acquire("b", 70, () -> new Fake("b", new ArrayList<>())).close();
                assertEquals(110, pool.loadedBytes());
                assertNotNull(held.model(), "a is lent, held through the load");
            }
        }
    }

    @Test
    void aNegativeFloorOrPinCapIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new ModelPool(100, null, -1, 50));
        assertThrows(IllegalArgumentException.class, () -> new ModelPool(100, null, 0, -1));
    }

    /** A model that was pinned has been idle only since it was let go, not since it was last used while pinned. */
    @Test
    void unpinStartsTheIdleClock() {
        try (var pool = on(new Machine(1000L), 100)) {
            pool.pin("a", 10, () -> new Fake("a", new ArrayList<>()));
            sleep(20);
            java.time.Instant unpinning = java.time.Instant.now();
            assertTrue(pool.unpin("a"));
            assertFalse(pool.entries().getFirst().lastUsed().isBefore(unpinning));
        }
    }

    /** Pinning a loaded model only marks it: it doesn't wait for the request using it. */
    @Test @org.junit.jupiter.api.Timeout(20)
    void pinningALoadedModelInUseDoesntWaitForItsUser() {
        try (var pool = on(new Machine(1000L), 100);
             var held = pool.acquire("a", 10, () -> new Fake("a", new ArrayList<>()))) {
            assertTrue(pool.pin("a", 10, () -> { throw new AssertionError("loaded"); }));
            var e = pool.entries().getFirst();
            assertTrue(e.pinned() && e.inUse());
            assertFalse(held.model().closed);
        }
    }

    /**
     * The default floor is an eighth of the machine and at least 16 GiB, as heavy-lock reserves, but at most a quarter,
     * so that a laptop can still load; 16 GiB where the machine can't be read.
     */
    @Test
    void theDefaultFloorIsAnEighthOfTheMachineAtLeast16GiBAndAtMostAQuarter() {
        long g = 1L << 30;
        assertEquals(4 * g, ModelPool.defaultFloorBytes(MadeUp.unified(new Memory.Room(10 * g, 16 * g))));
        assertEquals(8 * g, ModelPool.defaultFloorBytes(MadeUp.unified(new Memory.Room(10 * g, 32 * g))));
        assertEquals(16 * g, ModelPool.defaultFloorBytes(MadeUp.unified(new Memory.Room(10 * g, 64 * g))));
        assertEquals(16 * g, ModelPool.defaultFloorBytes(MadeUp.unified(new Memory.Room(10 * g, 128 * g))));
        assertEquals(32 * g, ModelPool.defaultFloorBytes(MadeUp.unified(new Memory.Room(10 * g, 256 * g))));
        assertEquals(16 * g, ModelPool.defaultFloorBytes(new MemoryReader(SystemReader.UNKNOWN, GpuReader.UNKNOWN)));
    }

    // ---- a request's own memory (#460) ----

    /** A hold counts in the budget while it is held: a load after it makes room for both, and closing it gives it back. */
    @Test
    void aHoldCountsInTheBudgetUntilItIsClosed() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(10_000L), 100)) {   // the floor kept throughout: the budget alone decides
            pool.acquire("a", 40, () -> new Fake("a", log)).close();
            pool.acquire("b", 40, () -> new Fake("b", log)).close();
            ModelPool.Hold held = pool.hold("c:x separating 9 s of audio", 50);   // a, the least recent, is unloaded for it
            assertEquals(List.of("load a", "load b", "close a"), log);
            assertEquals(50, pool.workingBytes());
            pool.acquire("d", 40, () -> new Fake("d", log)).close();   // b goes too: the hold stays
            assertEquals(List.of("load a", "load b", "close a", "close b", "load d"), log);
            held.close();
            held.close();   // again: nothing more is given back
            assertEquals(0, pool.workingBytes());
            pool.acquire("e", 60, () -> new Fake("e", log)).close();   // fits beside d now, without unloading it
            assertEquals(List.of("load a", "load b", "close a", "close b", "load d", "load e"), log);
            try (var none = pool.hold("c:x", 0)) { assertEquals(0, pool.workingBytes()); }
        }
    }

    /**
     * A hold counts against the machine's floor until its request has taken its memory (#1428). With 600 free and a
     * floor of 500, a hold of 80 is let in (520 left); a load of 80 before the request has its memory would leave 440
     * once both have theirs, under the floor, so it is refused, nothing loaded, and {@link ModelPool#room} agrees.
     * Closing the hold gives it back: the load is let in then.
     */
    @Test
    void aHoldCountsAgainstTheFloorUntilItsRequestHasAllocated() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(600L);
        try (var pool = on(machine, 1000)) {
            ModelPool.Hold held = pool.hold("STEMS:x separating 9 s of audio", 80);
            NoRoomException e = assertThrows(NoRoomException.class, () -> pool.acquire("a", 80, () -> new Fake("a", log)).close());
            assertTrue(e.getMessage().contains("It fits in the budget, but would leave"), e.getMessage());
            assertFalse(pool.room("a", 80).fits());
            assertEquals(List.of(), log);
            held.close();
            pool.acquire("a", 80, () -> new Fake("a", log)).close();
            assertEquals(List.of("load a"), log);
        }
    }

    /**
     * Once its request has taken its memory ({@link ModelPool.Hold#allocated}), a hold counts in the budget only, not
     * against the floor a second time (#1428): the machine's free memory shows it then. With 700 free and a hold of 150
     * whose request has taken it (550 free), a load of 50 that leaves 500 is refused while the hold still counts, and
     * let in once it is said to be allocated. Saying so again, or once the hold is closed, gives nothing more back.
     */
    @Test
    void aHoldNoLongerCountsAgainstTheFloorOnceItsRequestHasAllocated() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(700L);
        try (var pool = on(machine, 1000)) {
            ModelPool.Hold held = pool.hold("STEMS:x separating 9 s of audio", 150);
            machine.free = 550L;   // the request took its memory
            assertThrows(NoRoomException.class, () -> pool.acquire("a", 50, () -> new Fake("a", log)).close());
            held.allocated();
            held.allocated();   // again: nothing more is given back
            assertTrue(pool.room("a", 50).fits());
            pool.acquire("a", 50, () -> new Fake("a", log)).close();
            assertEquals(List.of("load a"), log);
            assertEquals(150, pool.workingBytes(), "still in the budget");
            // a, idle, counts as free for another load: 550 + 50 less the load, the hold counted once, in the reading
            assertTrue(pool.room("b", 100).fits());
            assertFalse(pool.room("b", 101).fits());
            held.close();
            held.allocated();   // once closed: nothing
            assertEquals(0, pool.workingBytes());
            machine.free = 700L;   // the request gave its memory back
            assertTrue(pool.room("b", 250).fits());
            assertFalse(pool.room("b", 251).fits(), "nothing given back twice");
        }
    }

    /**
     * A hold refused, as a request's load would hold it or where models load only when told to, counts nothing against
     * the floor after (#1428): with 600 free and a floor of 500, a hold of 150 is refused, and a load of 100 that leaves
     * exactly 500 is still let in.
     */
    @Test
    void aHoldRefusedCountsNothingAgainstTheFloor() {
        try (var pool = on(new Machine(600L), 1000)) {
            assertThrows(NoRoomException.class, () -> pool.hold("STEMS:x separating 9 s of audio", 150));
            assertThrows(NoRoomException.class,
                    () -> pool.hold("STEMS:x separating 9 s of audio", 150, ModelPool.Admission.EXISTING));
            assertEquals(0, pool.workingBytes());
            assertTrue(pool.room("a", 100).fits());
            assertFalse(pool.room("a", 101).fits());
        }
    }

    /**
     * A hold that doesn't fit, with the models in use and going over the budget breaking the floor, is refused as a
     * load would be, naming what it is for; models in use aren't unloaded for it, and nothing is held.
     */
    @Test
    void aHoldThatDoesntFitIsRefusedNamingItsWork() {
        List<String> log = new ArrayList<>();
        var machine = new Machine(1000L);
        try (var pool = on(machine, 100); var a = pool.acquire("a", 80, () -> new Fake("a", log))) {
            machine.free = 400L;   // a loaded, which kept the floor as it loaded
            NoRoomException e = assertThrows(NoRoomException.class, () -> pool.hold("STEMS:htdemucs separating 900 s of audio", 50));
            assertTrue(e.getMessage().startsWith("STEMS:htdemucs separating 900 s of audio needs"), e.getMessage());
            assertTrue(e.told().getMessage().startsWith("htdemucs separating 900 s of audio needs"), e.told().getMessage());
            assertEquals(List.of("load a"), log);
            assertEquals(0, pool.workingBytes());
            machine.free = 10_000L;   // the floor holds past the budget: let in, as a load would be
            try (var held = pool.hold("STEMS:htdemucs separating 900 s of audio", 50)) { assertEquals(50, pool.workingBytes()); }
        }
    }

    /**
     * A hold where models load only when told to ({@link ModelPool.Admission#EXISTING}: a host whose requests load
     * nothing) unloads nothing for it: one that would fit only with an idle model gone is refused, saying nothing is
     * unloaded for it, and the model stays loaded; one within the budget as things are is let in.
     */
    @Test
    void aHoldWhereModelsLoadOnlyWhenToldUnloadsNothing() {
        List<String> log = new ArrayList<>();
        try (var pool = on(new Machine(10_000L), 100)) {
            pool.acquire("a", 60, () -> new Fake("a", log)).close();
            NoRoomException e = assertThrows(NoRoomException.class,
                    () -> pool.hold("STEMS:x separating 9 s of audio", 50, ModelPool.Admission.EXISTING));
            assertTrue(e.getMessage().contains("Nothing is unloaded to make room for a request's own memory"), e.getMessage());
            assertEquals(List.of("load a"), log, "a, idle, still loaded");
            assertEquals(0, pool.workingBytes());
            try (var held = pool.hold("STEMS:x separating 9 s of audio", 40, ModelPool.Admission.EXISTING)) {
                assertEquals(40, pool.workingBytes());
            }
            assertEquals(List.of("load a"), log);
        }
    }

    /**
     * A load refused while requests hold memory of their own says so beside the models holding the rest: else the
     * models it names add up to less than the budget's used part, and unloading them wouldn't free enough.
     */
    @Test
    void aRefusalNamesWhatRequestsHold() {
        List<String> log = new ArrayList<>();
        long g = 1L << 30;
        // free memory unread: nothing goes over the budget
        try (var pool = on(new Machine(null), 10 * g); var held = pool.hold("STEMS:x separating 900 s of audio", 6 * g)) {
            var a = pool.acquire("a", 2 * g, () -> new Fake("a", log));
            NoRoomException e = assertThrows(NoRoomException.class, () -> pool.acquire("b", 4 * g, () -> new Fake("b", log)));
            assertTrue(e.getMessage().startsWith("b needs 4 GB; 2 GB of the 10 GB budget is free: a (in use, 2 GB) holds"
                    + " it, and requests running hold 6 GB of their own. The machine's"), e.getMessage());
            a.close();
            pool.unload("a");
            e = assertThrows(NoRoomException.class, () -> pool.acquire("b", 6 * g, () -> new Fake("b", log)));
            assertTrue(e.getMessage().startsWith("b needs 6 GB; 4 GB of the 10 GB budget is free: requests running hold"
                    + " 6 GB of their own. The machine's"), e.getMessage());
        }
    }

    /** A pool with this budget on a machine with plenty free, so that going over the budget is up to the floor alone. */
    static ModelPool roomy(long budget) { return new ModelPool(budget, null, 0, budget / 2, MadeUp.roomy(), new Stranded()); }

    /**
     * A bounded close gives up on a load past its time and names it, unloading the idle models meanwhile; the model that
     * load gives is unloaded once it ends, off the caller's thread. Closing again does nothing.
     */
    @Test @org.junit.jupiter.api.Timeout(20)
    void aBoundedCloseNamesALoadStuckPastItAndUnloadsItOnceItEnds() throws Exception {
        List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        var pool = roomy(100);
        pool.acquire("idle", 10, () -> new Fake("idle", log)).close();
        CountDownLatch loading = new CountDownLatch(1), finish = new CountDownLatch(1), closedStuck = new CountDownLatch(1);
        var request = Thread.ofPlatform().start(() -> pool.acquire("stuck", 30, () -> {
            loading.countDown();
            // bounded, so a failed assertion can't leave it waiting for ever
            try { finish.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
            log.add("load stuck");
            return (AutoCloseable) () -> { log.add("close stuck"); closedStuck.countDown(); };
        }).close());
        assertTrue(loading.await(10, TimeUnit.SECONDS));

        List<ModelPool.Entry> stuck = pool.close(Duration.ofMillis(50));
        assertEquals(List.of("stuck"), stuck.stream().map(ModelPool.Entry::key).toList());
        assertTrue(stuck.getFirst().loading());
        assertEquals(List.of("load idle", "close idle"), log, "the idle model is unloaded all the same");
        assertEquals(List.of(), pool.close(Duration.ofMillis(50)), "closed already");
        pool.close();   // returns at once too: it doesn't wait for the load again

        finish.countDown();
        request.join(10_000);
        assertTrue(closedStuck.await(10, TimeUnit.SECONDS), "unloaded once its load ended");
        assertEquals(List.of("load idle", "close idle", "load stuck", "close stuck"), log);
    }

    /**
     * Each model a bounded close leaves is unloaded once its own call ends, not after a load stuck before it; and an
     * interrupted caller doesn't wait at all, still unloading the idle models and keeping its interrupt.
     */
    @Test @org.junit.jupiter.api.Timeout(20)
    void aBoundedCloseUnloadsEachModelLeftOnceItsOwnCallEndsAndAnInterruptEndsItsWait() throws Exception {
        List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        var pool = roomy(100);
        CountDownLatch loading = new CountDownLatch(1), finish = new CountDownLatch(1), closedHeld = new CountDownLatch(1);
        var request = Thread.ofPlatform().start(() -> pool.acquire("stuck", 30, () -> {   // first in the pool's order
            loading.countDown();
            try { finish.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
            return new Fake("stuck", log);
        }).close());
        assertTrue(loading.await(10, TimeUnit.SECONDS));
        var held = pool.acquire("held", 10, () -> (AutoCloseable) () -> { log.add("close held"); closedHeld.countDown(); });
        pool.acquire("idle", 10, () -> new Fake("idle", log)).close();

        long t0 = System.nanoTime();
        Thread.currentThread().interrupt();
        List<ModelPool.Entry> stuck = pool.close(Duration.ofSeconds(10));
        assertTrue(Thread.interrupted(), "the interrupt is kept");
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "an interrupt ends the wait");
        assertEquals(List.of("stuck", "held"), stuck.stream().map(ModelPool.Entry::key).toList());
        assertTrue(log.contains("close idle"), log::toString);

        held.close();
        assertTrue(closedHeld.await(10, TimeUnit.SECONDS), "unloaded with the stuck load still under way");
        finish.countDown();
        request.join(10_000);
        for (int i = 0; i < 1000 && !log.contains("close stuck"); i++) sleep(10);
        assertTrue(log.contains("close stuck"), log::toString);
    }

    /** A model whose close fails doesn't keep the rest loaded, bounded close or not: the failure is thrown after. */
    @Test
    void aModelWhoseCloseFailsDoesntKeepTheRestLoaded() {
        for (boolean bounded : new boolean[] {false, true}) {
            List<String> log = new ArrayList<>();
            var pool = roomy(100);
            pool.acquire("bad", 10, () -> (AutoCloseable) () -> { throw new java.io.IOException("device gone"); }).close();
            pool.acquire("good", 10, () -> new Fake("good", log)).close();
            var e = assertThrows(IllegalStateException.class,
                    () -> { if (bounded) pool.close(Duration.ZERO); else pool.close(); });
            assertEquals("closing bad failed", e.getMessage());
            assertEquals(List.of("load good", "close good"), log, bounded ? "bounded" : "unbounded");
        }
    }

    /** A bounded close with nothing under way unloads everything and names nothing. */
    @Test
    void aBoundedCloseWithNothingUnderWayUnloadsEverything() {
        List<String> log = new ArrayList<>();
        var pool = roomy(100);
        pool.acquire("a", 10, () -> new Fake("a", log)).close();
        assertEquals(List.of(), pool.close(Duration.ZERO));
        assertEquals(List.of("load a", "close a"), log);
        assertThrows(IllegalStateException.class, () -> pool.acquire("a", 10, () -> new Fake("a", log)));
    }

    /** The library's close, without a bound, still waits for a load under way, and unloads what it gives. */
    @Test @org.junit.jupiter.api.Timeout(20)
    void closeWithoutABoundWaitsForALoadUnderWay() throws Exception {
        List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        var pool = roomy(100);
        CountDownLatch loading = new CountDownLatch(1), finish = new CountDownLatch(1);
        var request = Thread.ofPlatform().start(() -> pool.acquire("a", 30, () -> {
            loading.countDown();
            try { finish.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
            return new Fake("a", log);
        }).close());
        assertTrue(loading.await(10, TimeUnit.SECONDS));
        CountDownLatch closed = new CountDownLatch(1);
        var closing = Thread.ofPlatform().start(() -> { pool.close(); closed.countDown(); });
        while (closing.getState() != Thread.State.WAITING) Thread.onSpinWait();   // queued for the load's lease
        assertEquals(1, closed.getCount(), "returned while the load was under way");
        finish.countDown();
        assertTrue(closed.await(10, TimeUnit.SECONDS));
        request.join(10_000);
        assertEquals(List.of("load a", "close a"), log);
    }

    // ---- variants ----

    /**
     * A lease that must have the model as one variant is refused for a model loaded as another, which is kept; one
     * that needn't is lent it as it is, and its entry says the variant it was loaded as.
     */
    @Test
    void aLeaseForAnotherVariantIsRefusedOnlyWhenItMustMatch() {
        List<String> log = new ArrayList<>();
        try (var pool = roomy(100)) {
            pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "x", true, () -> new Fake("a", log)).close();
            assertEquals("x", pool.entries().getFirst().variant());
            var e = assertThrows(VariantMismatchException.class,
                    () -> pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "y", true, () -> new Fake("a", log)).close());
            assertEquals("x", e.held());
            pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "y", false, () -> new Fake("a", log)).close();
            pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "x", true, () -> new Fake("a", log)).close();
            assertEquals(List.of("load a"), log, "loaded once, as x");
            assertEquals("x", pool.entries().getFirst().variant());
            pool.unload("a");
            assertNull(pool.entries().getFirst().variant(), "unloaded: none");
            pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "y", true, () -> new Fake("a", log)).close();
            assertEquals("y", pool.entries().getFirst().variant(), "loaded again as y");
        }
    }

    /**
     * A lease told when it waits its turn: not for a model free when asked, once for one in use, before it waits, and
     * a listener that throws fails the lease with nothing held, so the model stays free for the next.
     */
    @Test
    void aLeaseThatWaitsItsTurnIsToldOnceBeforeItWaits() throws Exception {
        List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var pool = roomy(100)) {
            AtomicInteger told = new AtomicInteger();
            pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, null, false, told::incrementAndGet,
                    () -> new Fake("a", log)).close();
            assertEquals(0, told.get(), "free: not told");

            var held = pool.acquire("a", 10, () -> new Fake("a", log));
            CountDownLatch waiting = new CountDownLatch(1);
            var second = java.util.concurrent.CompletableFuture.runAsync(() -> pool.acquire("a", 10, 1,
                    ModelPool.Admission.ON_DEMAND, null, false, () -> { told.incrementAndGet(); waiting.countDown(); },
                    () -> new Fake("a", log)).close());
            assertTrue(waiting.await(10, TimeUnit.SECONDS), "told while the first holds it");
            assertFalse(second.isDone(), "and still waiting");
            held.close();
            second.get(10, TimeUnit.SECONDS);
            assertEquals(1, told.get(), "once");

            var again = pool.acquire("a", 10, () -> new Fake("a", log));
            var refused = java.util.concurrent.CompletableFuture.runAsync(() -> pool.acquire("a", 10, 1,
                    ModelPool.Admission.ON_DEMAND, null, false, () -> { throw new IllegalStateException("no queue"); },
                    () -> new Fake("a", log)).close());
            var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> refused.get(10, TimeUnit.SECONDS));
            assertEquals("no queue", e.getCause().getMessage());
            again.close();
            pool.acquire("a", 10, () -> new Fake("a", log)).close();   // free: the refused lease held nothing
            assertEquals(List.of("load a"), log);
        }
    }

    /**
     * A lease told when it waits keeps the line's order: with a turn free but an unload queued for every turn, it is
     * told it waits and goes after the unload, not past it. One with an interrupt pending isn't told, waits its turn all
     * the same, and keeps the interrupt.
     */
    @Test @org.junit.jupiter.api.Timeout(20)
    void aLeaseToldWhenItWaitsKeepsTheLinesOrderAndAnInterrupt() throws Exception {
        List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var pool = roomy(100)) {
            AtomicInteger told = new AtomicInteger();
            Thread unloading, after;
            var held = pool.acquire("a", 10, 2, () -> new Fake("a", log));
            try {
                unloading = Thread.ofPlatform().start(() -> pool.unload("a"));
                while (unloading.getState() != Thread.State.WAITING) Thread.sleep(10);   // for both turns, one free
                after = Thread.ofPlatform().start(() -> pool.acquire("a", 10, 2, ModelPool.Admission.ON_DEMAND, null,
                        false, told::incrementAndGet, () -> new Fake("a", log)).close());
                while (after.getState() != Thread.State.WAITING && after.isAlive()) Thread.sleep(10);
                assertTrue(after.isAlive(), "queued behind the unload, not past it: " + log);
                assertEquals(1, told.get(), "told it waits");
            } finally { held.close(); }   // on a failure too, or the pool's close would wait for it
            unloading.join(5000);
            after.join(5000);
            assertEquals(List.of("load a", "close a", "load a"), log, "the unload, then the lease that waited for it");

            boolean[] interrupted = new boolean[1];
            Thread interruptedLease;
            var b = pool.acquire("b", 10, () -> new Fake("b", log));
            try {
                interruptedLease = Thread.ofPlatform().start(() -> {
                    Thread.currentThread().interrupt();
                    pool.acquire("b", 10, 1, ModelPool.Admission.ON_DEMAND, null, false, told::incrementAndGet,
                            () -> new Fake("b", log)).close();
                    interrupted[0] = Thread.currentThread().isInterrupted();
                });
                while (interruptedLease.getState() != Thread.State.WAITING && interruptedLease.isAlive())
                    Thread.sleep(10);
                assertTrue(interruptedLease.isAlive(), "waits its turn");
                assertEquals(1, told.get(), "not told: the interrupt isn't the lease's");
            } finally { b.close(); }
            interruptedLease.join(5000);
            assertTrue(interrupted[0], "the interrupt kept");
        }
    }

    /** A pin for another variant of a loaded model is refused before it pins it: the model is kept as it was, unpinned. */
    @Test
    void aPinForAnotherVariantIsRefusedBeforeItPins() {
        List<String> log = new ArrayList<>();
        try (var pool = roomy(100)) {
            pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "x", false, () -> new Fake("a", log)).close();
            assertThrows(VariantMismatchException.class, () -> pool.pin("a", 10, 1, "y", true, () -> new Fake("a", log)));
            assertFalse(pool.entries().getFirst().pinned());
            assertTrue(pool.pin("a", 10, 1, "y", false, () -> new Fake("a", log)), "not bound to match: pinned as it is");
            assertFalse(pool.pin("a", 10, 1, "x", true, () -> new Fake("a", log)));
            assertEquals(List.of("load a"), log);
        }
    }

    /** Finding a loaded model without a lease refuses another variant when it must match, and touches nothing else. */
    @Test
    void touchIfLoadedRefusesAnotherVariantWhenItMustMatch() {
        List<String> log = new ArrayList<>();
        try (var pool = roomy(100)) {
            assertFalse(pool.touchIfLoaded("a", "y", true), "not loaded: nothing to refuse");
            pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "x", false, () -> new Fake("a", log)).close();
            assertEquals("x", assertThrows(VariantMismatchException.class, () -> pool.touchIfLoaded("a", "y", true)).held());
            assertTrue(pool.touchIfLoaded("a", "y", false));
            assertTrue(pool.touchIfLoaded("a", "x", true));
        }
    }

    /**
     * The variant is the slot's from before its loader runs, so a lease asking for another while it loads is refused
     * once it waits its turn; a load that fails leaves none, and the next loads as its own.
     */
    @Test @org.junit.jupiter.api.Timeout(20)
    void theVariantHoldsFromTheLoadsStartAndGoesWithAFailedLoad() throws Exception {
        List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var pool = roomy(100)) {
            var loading = new CountDownLatch(1);
            var go = new CountDownLatch(1);
            var first = java.util.concurrent.CompletableFuture.runAsync(() ->
                    pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "x", true, () -> {
                        loading.countDown();
                        try { go.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
                        return new Fake("a", log);
                    }).close());
            assertTrue(loading.await(10, TimeUnit.SECONDS));
            ModelPool.Entry e = pool.entries().getFirst();
            assertTrue(e.loading());
            assertEquals("x", e.variant(), "while it loads");
            var second = java.util.concurrent.CompletableFuture.runAsync(() ->
                    pool.acquire("a", 10, 1, ModelPool.Admission.ON_DEMAND, "y", true, () -> new Fake("a", log)).close());
            go.countDown();
            first.get(10, TimeUnit.SECONDS);
            var refused = assertThrows(java.util.concurrent.ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
            assertInstanceOf(VariantMismatchException.class, refused.getCause());
            assertEquals(List.of("load a"), log);

            assertThrows(IllegalStateException.class, () -> pool.acquire("b", 10, 1, ModelPool.Admission.ON_DEMAND, "x",
                    true, () -> { throw new IllegalStateException("no"); }));
            assertNull(pool.entries().stream().filter(x -> x.key().equals("b")).findFirst().orElseThrow().variant(),
                    "a failed load leaves no variant");
            pool.acquire("b", 10, 1, ModelPool.Admission.ON_DEMAND, "y", true, () -> new Fake("b", log)).close();
            assertEquals("y", pool.entries().stream().filter(x -> x.key().equals("b")).findFirst().orElseThrow().variant());
        }
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { throw new RuntimeException(e); }
    }

    /**
     * Waits, as a load or a lease held open by a test does, for the test to count {@code latch} down; at most 10 s, then
     * throws. A test that fails before its count-down then still ends with its own failure: the load fails or the lease
     * closes, where an unbounded wait would hold {@code pool.close()} (which can't be interrupted) and hang the run.
     */
    static void released(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the test never counted its latch down");
        } catch (InterruptedException e) { throw new RuntimeException(e); }
    }
}
