package org.fornax4j;

import org.fornax4j.api.LoadReport;
import org.fornax4j.internal.LoadEstimate;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** A pool's churn counts and load times (#733), and what a load is told it unloaded to make room. */
class ModelPoolChurnTest {

    static final class Fake implements AutoCloseable {
        @Override public void close() {}
    }

    /** A loader that takes at least {@code millis}, so that its load time is something to measure. */
    static java.util.function.Supplier<Fake> taking(long millis) {
        return () -> {
            try { Thread.sleep(millis); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
            return new Fake();
        };
    }

    /** What each load of the pool is told as it begins. */
    static ModelPool.Lease<Fake> acquire(ModelPool pool, String key, long size, List<ModelPool.Loading> told,
                                         java.util.function.Supplier<Fake> loader) {
        return pool.acquire(key, size, 1, ModelPool.Admission.ON_DEMAND, null, false, null, told::add, loader);
    }

    static ModelPool.Entry entry(ModelPool pool, String key) {
        return pool.entries().stream().filter(e -> e.key().equals(key)).findFirst().orElseThrow();
    }

    @Test
    void aLoadThatEvictsIsToldExactlyWhatItUnloadedAndOneThatDoesntIsToldNone() {
        List<ModelPool.Loading> told = new ArrayList<>();
        try (var pool = new ModelPool(100, null)) {
            acquire(pool, "a", 40, told, Fake::new).close();
            acquire(pool, "b", 40, told, Fake::new).close();
            assertEquals(2, told.size());
            assertEquals(List.of(), told.get(0).unloaded(), "there was room: nothing unloaded");
            assertEquals(List.of(), told.get(1).unloaded());
            acquire(pool, "a", 40, told, Fake::new).close();
            assertEquals(2, told.size(), "a lease of a model loaded already loads nothing, and is told nothing");

            acquire(pool, "c", 70, told, Fake::new).close();   // needs 70: b (least recently used), then a
            ModelPool.Loading c = told.get(2);
            assertEquals("c", c.key());
            assertEquals(70, c.bytes());
            assertEquals(List.of("b", "a"), c.unloaded().stream().map(ModelPool.Unloaded::key).toList(),
                    "the models unloaded for it, in the order unloaded, and no more");
            assertEquals(List.of(40L, 40L), c.unloaded().stream().map(ModelPool.Unloaded::bytes).toList());
            assertNotNull(c.unloaded().getFirst().lastLoad(), "each with how long it took to load");

            acquire(pool, "d", 30, told, Fake::new).close();   // 70 + 30 fits: nothing unloaded
            assertEquals(List.of(), told.get(3).unloaded());
        }
    }

    @Test
    void aPinUnloadsNothingAndIsToldSo() {
        List<ModelPool.Loading> told = new ArrayList<>();
        try (var pool = new ModelPool(100, null)) {
            pool.acquire("a", 10, Fake::new).close();
            assertTrue(pool.pin("p", 20, 1, null, false, told::add, Fake::new));
            assertEquals(1, told.size());
            assertEquals("p", told.getFirst().key());
            assertEquals(List.of(), told.getFirst().unloaded());
        }
    }

    @Test
    void theExpectedLoadIsTheModelsOwnOnceTimedElseTheEstimateFromItsSize() {
        List<ModelPool.Loading> told = new ArrayList<>();
        long size = 2_000_000_000L;
        try (var pool = new ModelPool(Long.MAX_VALUE / 4, null)) {
            acquire(pool, "a", size, told, taking(60)).close();
            ModelPool.Loading first = told.getFirst();
            assertFalse(first.measured(), "never loaded: nothing of its own to go by");
            assertEquals(LoadEstimate.of(size), first.expectedLoad(), "the estimate from its size");
            assertEquals(Duration.ofMillis(1000), LoadEstimate.of(size), "0.4 s and 0.3 s a GB");

            Duration took = entry(pool, "a").churn().lastLoad();
            assertNotNull(took);
            assertTrue(took.compareTo(Duration.ofMillis(60)) >= 0, "timed: " + took);

            assertTrue(pool.unload("a"));
            acquire(pool, "a", size, told, Fake::new).close();
            ModelPool.Loading again = told.get(1);
            assertTrue(again.measured());
            assertEquals(took, again.expectedLoad(), "its own last load's time");
        }
    }

    @Test
    void theExpectedLoadIsTheMedianOfTheRecentLoads() {
        var five = List.of(Duration.ofSeconds(9), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3),
                Duration.ofSeconds(30));
        assertEquals(Duration.ofSeconds(3), new ModelPool.Churn(5, 4, 0, 0, 4, five).expectedLoad(),
                "one slow load (a cold page cache) doesn't decide it");
        assertEquals(Duration.ofSeconds(1), new ModelPool.Churn(2, 1, 0, 0, 1,
                List.of(Duration.ofSeconds(4), Duration.ofSeconds(1))).expectedLoad(), "of two, the shorter");
        assertNull(ModelPool.Churn.NONE.expectedLoad());
        assertNull(ModelPool.Churn.NONE.lastLoad());
    }

    @Test
    void keepsOnlyTheLastFewLoadTimes() {
        try (var pool = new ModelPool(100, null)) {
            for (int i = 0; i < ModelPool.Churn.RECENT_LOADS + 3; i++) {
                pool.acquire("a", 10, Fake::new).close();
                assertTrue(pool.unload("a"));
            }
            ModelPool.Churn c = entry(pool, "a").churn();
            assertEquals(ModelPool.Churn.RECENT_LOADS + 3, c.loads());
            assertEquals(ModelPool.Churn.RECENT_LOADS, c.recentLoads().size());
        }
    }

    @Test
    void countsLoadsUnloadsAndReloadsPerModel() {
        try (var pool = new ModelPool(100, null)) {
            pool.acquire("a", 60, Fake::new).close();
            ModelPool.Churn a = entry(pool, "a").churn();
            assertEquals(1, a.loads());
            assertEquals(0, a.reloads(), "its first load is no reload");
            assertEquals(0, a.unloads());

            assertTrue(pool.unload("a"));
            a = entry(pool, "a").churn();
            assertEquals(1, a.unloadsAsked());
            assertEquals(1, a.unloads());

            pool.acquire("a", 60, Fake::new).close();
            a = entry(pool, "a").churn();
            assertEquals(2, a.loads());
            assertEquals(1, a.reloads(), "loaded again after its unload");

            pool.acquire("b", 60, Fake::new).close();   // a goes, for room
            a = entry(pool, "a").churn();
            assertEquals(1, a.unloadsForRoom());
            assertEquals(2, a.unloads());
            ModelPool.Churn b = entry(pool, "b").churn();
            assertEquals(1, b.loads());
            assertEquals(0, b.unloads());

            pool.acquire("a", 60, Fake::new).close();   // and b for it
            assertEquals(2, entry(pool, "a").churn().reloads());
            assertEquals(1, entry(pool, "b").churn().unloadsForRoom());

            pool.unloadAll();
            assertEquals(2, entry(pool, "a").churn().unloadsAsked(), "an unloadAll is asked for too");
            assertTrue(pool.entries().stream().noneMatch(ModelPool.Entry::loaded));
        }
    }

    @Test
    void aFailedLoadIsNoLoad() {
        try (var pool = new ModelPool(100, null)) {
            assertThrows(IllegalStateException.class, () -> pool.acquire("a", 10, () -> {
                throw new IllegalStateException("a load that fails, on purpose");
            }));
            assertEquals(0, entry(pool, "a").churn().loads());
            pool.acquire("a", 10, Fake::new).close();
            assertEquals(1, entry(pool, "a").churn().loads());
            assertEquals(0, entry(pool, "a").churn().reloads(), "its first load that loaded");
        }
    }

    @Test
    void anIdleUnloadIsCountedApart() throws Exception {
        try (var pool = new ModelPool(100, Duration.ofMillis(1))) {
            pool.acquire("a", 10, Fake::new).close();
            long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (entry(pool, "a").loaded() && System.nanoTime() < until) Thread.sleep(20);
            ModelPool.Churn a = entry(pool, "a").churn();
            assertEquals(1, a.unloadsIdle(), "the reaper's");
            assertEquals(0, a.unloadsForRoom());
            assertEquals(0, a.unloadsAsked());
        }
    }

    @Test
    void closingThePoolIsNoUnload() {
        var pool = new ModelPool(100, null);
        pool.acquire("a", 10, Fake::new).close();
        pool.close();
        assertEquals(0, entry(pool, "a").churn().unloads());
    }

    @Test
    void aListenerThatThrowsFailsTheLoadAndGivesItsRoomBack() {
        var loaded = new AtomicInteger();
        try (var pool = new ModelPool(100, null)) {
            assertThrows(IllegalStateException.class, () -> pool.acquire("a", 60, 1, ModelPool.Admission.ON_DEMAND, null,
                    false, null, l -> { throw new IllegalStateException("a listener's failure, on purpose"); },
                    () -> { loaded.incrementAndGet(); return new Fake(); }));
            assertEquals(0, loaded.get(), "its loader never ran");
            assertEquals(0, pool.loadedBytes());
            assertTrue(pool.room("b", 100).fits(), "its reservation given back: the whole budget is free");
            assertEquals(0, entry(pool, "a").churn().loads(), "no load counted");
            pool.acquire("b", 100, Fake::new).close();   // the whole budget: a's reservation was given back
        }
    }

    /**
     * Nothing from a request is kept: the churn and a load's report are counts, sizes, times and the models' own names,
     * and the pool's entry nothing more of them.
     */
    @Test
    void nothingFromARequestIsKept() {
        Set<Class<?>> allowed = Set.of(long.class, boolean.class, Duration.class, List.class);
        for (Class<?> r : List.of(ModelPool.Churn.class, ModelPool.Unloaded.class, ModelPool.Loading.class,
                LoadReport.class, LoadReport.Unloaded.class)) {
            for (RecordComponent c : r.getRecordComponents()) {
                boolean name = c.getType() == String.class && Set.of("key", "model").contains(c.getName());
                boolean expected = c.getType() == LoadReport.Expected.class;
                assertTrue(allowed.contains(c.getType()) || name || expected, r.getSimpleName() + "." + c.getName());
            }
        }
    }
}
