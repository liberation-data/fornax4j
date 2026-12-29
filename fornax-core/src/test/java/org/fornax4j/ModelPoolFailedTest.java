package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A model that has failed is never lent again: it is closed, and the next acquire loads it anew. What its close gives back
 * is given back to the budget; what its close keeps is counted, once, until the process ends. A lost device stops every
 * load, and says so once per acquire, without trying.
 */
@Timeout(20)
class ModelPoolFailedTest {
    /** The backend's own message for a lost device (patch 0025), as a model's failure passes it on. */
    static final String LOST = "the model failed (rc=17): ggml_vulkan: the GPU device was lost; restart the application"
            + " (an isolation worker restarts itself)";

    static class Fake implements FailableModel {
        volatile String failure;
        /** Whether its close keeps its memory: its free fails part-way, as on a lost device. */
        final boolean keeps;
        volatile boolean kept;
        final CountDownLatch closed = new CountDownLatch(1);

        Fake() { this(false); }
        Fake(boolean keeps) { this.keeps = keeps; }

        @Override public boolean failed() { return failure != null; }
        @Override public String failure() { return failure; }
        @Override public boolean keepsMemory() { return kept; }
        @Override public void close() {
            if (keeps) kept = true;
            closed.countDown();
        }
        /** One model equal to every other, which the count must not be fooled by. */
        @Override public boolean equals(Object o) { return o instanceof Fake; }
        @Override public int hashCode() { return 1; }
    }

    private final Stranded stranded = new Stranded();
    private final AtomicInteger loads = new AtomicInteger();

    private Fake use(ModelPool pool, String key, long size) { return use(pool, key, size, false); }

    private Fake use(ModelPool pool, String key, long size, boolean keeps) {
        try (var l = pool.acquire(key, size, () -> { loads.incrementAndGet(); return new Fake(keeps); })) { return l.model(); }
    }

    private Fake fail(ModelPool pool, String key, long size) { return fail(pool, key, size, false); }

    /** A model of key that has failed, with a close that keeps its memory or not. */
    private Fake fail(ModelPool pool, String key, long size, boolean keeps) {
        Fake f = use(pool, key, size, keeps);
        f.failure = "the model failed (rc=17): a computation in this model failed part-way";
        return f;
    }

    /** Waits for the closes of retired models, which run off the caller's thread, to have returned. */
    private static void settled(ModelPool pool) throws InterruptedException {
        for (int i = 0; i < 200 && pool.closingBytes() != 0; i++) Thread.sleep(25);
        assertEquals(0, pool.closingBytes());
    }

    private static void refused(String part, org.junit.jupiter.api.function.Executable call) {
        var e = assertThrows(ModelFailedException.class, call);
        assertTrue(e.getMessage().contains(part), e.getMessage());
    }

    /** A failed model's close, which runs off the caller's thread while others hold it, tells the pool's listener (#1280). */
    @Test void aFailedModelsCloseTellsTheListener() throws Exception {
        try (var pool = new ModelPool(1000, null, stranded)) {
            var told = new AtomicInteger();
            pool.onChange(told::incrementAndGet);
            Fake a = use(pool, "a", 100);
            assertEquals(1, told.get(), "its load");
            try (var held = pool.acquire("a", 100, Fake::new)) {
                a.failure = "the model failed (rc=17): it failed";
                use(pool, "b", 100);   // retires a, closed on its own thread as it is held
                assertTrue(a.closed.await(5, TimeUnit.SECONDS));
                settled(pool);
            }
            for (int i = 0; i < 200 && told.get() < 3; i++) Thread.sleep(25);
            assertEquals(3, told.get(), "a's load, b's load and a's close");
        }
    }

    /** A listener that throws is logged, and the load it was told of is lent all the same. */
    @Test void aListenerThatThrowsDoesntFailTheLoad() {
        try (var pool = new ModelPool(1000, null, stranded)) {
            pool.onChange(() -> { throw new IllegalStateException("a listener's failure, on purpose"); });
            assertNotNull(use(pool, "a", 100));
            assertTrue(pool.unload("a"));
        }
    }

    // ---- a close that frees ----

    @Test void aFailedModelIsEvictedAndLoadedAnewAsOftenAsItFails() throws Exception {
        try (var pool = new ModelPool(1000, null, stranded)) {
            Fake last = use(pool, "a", 100);
            for (int i = 0; i < 6; i++) {   // freed each time, so no bound applies
                last.failure = "the model failed (rc=17): it failed";
                Fake next = use(pool, "a", 100);
                assertNotSame(last, next, "never lent again");
                assertTrue(last.closed.await(5, TimeUnit.SECONDS), "closed, which frees it");
                assertFalse(next.failed());
                last = next;
            }
            settled(pool);
            assertEquals(7, loads.get());
            assertEquals(0, stranded.bytes(), "nothing was kept");
            assertEquals(100, pool.loadedBytes(), "the failed ones' sizes are given back");
            assertSame(last, use(pool, "a", 100), "a healthy one is lent as ever");
        }
    }

    /** A pinned model that fails keeps its pin, and its place under the pin cap until a request loads it again. */
    @Test void aFailedPinnedModelKeepsItsPinAndItsPlaceUnderThePinCap() throws Exception {
        try (var pool = new ModelPool(1000, null, 0, 500, MadeUp.roomy(), stranded)) {
            assertTrue(pool.pin("a", 300, Fake::new));
            Fake a = fail(pool, "a", 300);
            use(pool, "b", 100);   // b's load retires a
            settled(pool);
            assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals("a") && !e.loaded() && e.pinned()));
            assertThrows(NoRoomException.class, () -> pool.pin("c", 300, Fake::new), "300 of a's and 300 over the 500 cap");
            assertNotSame(a, use(pool, "a", 300), "loaded anew on request");
            assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals("a") && e.loaded() && e.pinned()));
        }
    }

    /**
     * A pinned model that failed, loaded again larger (with a larger context, say), is held to the pin cap at its new
     * size: it is still pinned, and would otherwise take the pinned models past the cap. At its old size it loads.
     */
    @Test void aFailedPinnedModelLoadedAgainLargerIsHeldToThePinCap() throws Exception {
        try (var pool = new ModelPool(1000, null, 0, 500, MadeUp.roomy(), stranded)) {
            assertTrue(pool.pin("a", 300, Fake::new));
            fail(pool, "a", 300);
            assertThrows(NoRoomException.class, () -> use(pool, "a", 600), "600 pinned over the 500 cap");
            assertThrows(NoRoomException.class, () -> pool.pin("a", 600, Fake::new), "nor as a pin");
            assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals("a") && !e.loaded() && e.pinned()),
                    "kept pinned, to load again");
            use(pool, "a", 300);
            assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals("a") && e.loaded() && e.pinned()));
        }
    }

    /**
     * A pinned model that failed, whose load again fails too, still says what it was pinned as: the next load is again
     * of that variant (its context, to its owner), not whatever a load without one would give it.
     */
    @Test void aFailedPinnedModelWhoseReloadFailsKeepsItsVariant() throws Exception {
        try (var pool = new ModelPool(1000, null, 0, 500, MadeUp.roomy(), stranded)) {
            assertTrue(pool.pin("a", 300, 1, "4096", false, Fake::new));
            fail(pool, "a", 300);
            assertThrows(IllegalStateException.class, () -> pool.acquire("a", 300, 1, ModelPool.Admission.ON_DEMAND, "4096",
                    false, () -> { throw new IllegalStateException("the engine failed to load it"); }));
            assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals("a") && !e.loaded() && e.pinned()
                    && "4096".equals(e.variant())), "still pinned as 4096: " + pool.entries());
        }
    }

    /** Pinning a model that has failed doesn't just mark it: it is closed, loaded anew, and that one is pinned. */
    @Test void pinningAFailedModelLoadsItAnew() throws Exception {
        try (var pool = new ModelPool(1000, null, 0, 500, MadeUp.roomy(), stranded)) {
            Fake a = fail(pool, "a", 300);
            assertTrue(pool.pin("a", 300, () -> { loads.incrementAndGet(); return new Fake(); }));
            assertTrue(a.closed.await(5, TimeUnit.SECONDS), "the failed one is closed");
            Fake again = use(pool, "a", 300);
            assertNotSame(a, again, "never lent again");
            again.failure = "the model failed (rc=17): it failed again";
            assertFalse(pool.pin("a", 300, () -> { loads.incrementAndGet(); return new Fake(); }), "pinned already");
            assertNotSame(again, use(pool, "a", 300), "but loaded anew all the same");
            assertEquals(3, loads.get());
            assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals("a") && e.loaded() && e.pinned()));
            settled(pool);
            assertEquals(300, pool.loadedBytes());
        }
    }

    /**
     * An explicit load's fast path ({@link LocalRuntime#load}) finds only a model loaded and well: one not pooled, or one
     * that has failed, isn't "loaded", so the load leases it, and a failed one is loaded anew, as a pin's fast path does.
     */
    @Test void touchIfLoadedFindsOnlyAModelLoadedAndWell() throws Exception {
        try (var pool = new ModelPool(1000, null, stranded)) {
            assertFalse(pool.touchIfLoaded("a"), "not pooled");
            Fake a = use(pool, "a", 300);
            assertTrue(pool.touchIfLoaded("a"));
            a.failure = "the model failed (rc=17): a computation in this model failed part-way";
            assertFalse(pool.touchIfLoaded("a"), "failed: never lent again, so not loaded");
            assertNotSame(a, use(pool, "a", 300), "the lease it falls back to loads it anew");
            assertTrue(pool.touchIfLoaded("a"));
            assertEquals(2, loads.get());
        }
    }

    @Test void aFreeingCloseGivesBackItsAccounting() throws Exception {
        try (var pool = new ModelPool(1000, null, 0, 500, MadeUp.roomy(), stranded)) {
            fail(pool, "a", 600);
            Fake b = use(pool, "b", 900);   // a is retired (another key's load meets it), and b is loaded beside nothing
            settled(pool);
            assertEquals(900, pool.loadedBytes());
            assertEquals(0, stranded.bytes());
            assertEquals(1, b.closed.getCount(), "the failed one's size wasn't held against b's load once it was freed");
        }
    }

    /** A close that throws has still returned: its size is given back, and its key loads anew. */
    @Test void aCloseThatThrowsGivesBackItsAccountingToo() throws Exception {
        final class Throwing extends Fake {
            @Override public void close() { super.close(); throw new IllegalStateException("its close failed"); }
        }
        try (var pool = new ModelPool(1000, null, stranded)) {
            Fake a;
            try (var l = pool.acquire("a", 600, Throwing::new)) { a = l.model(); }
            a.failure = "the model failed (rc=17): it failed";
            Fake b = use(pool, "b", 300);
            settled(pool);
            assertEquals(300, pool.loadedBytes());
            assertEquals(0, stranded.bytes());
            assertNotSame(a, use(pool, "a", 600), "a is loaded anew");
            assertEquals(1, b.closed.getCount());
        }
    }

    /** Until its close has returned, it may hold all it held: a load meanwhile makes room for it as for any other. */
    @Test void whileItsCloseRunsItsSizeIsStillHeld() throws Exception {
        var go = new CountDownLatch(1);
        final class Slow extends Fake {
            @Override public void close() {
                try { go.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                super.close();
            }
        }
        try (var pool = new ModelPool(1000, null, 0, 500, MadeUp.roomy(), stranded)) {
            Fake idle = use(pool, "c", 300);
            Slow a;
            try (var l = pool.<Slow>acquire("a", 600, Slow::new)) { a = l.model(); }
            a.failure = "the model failed (rc=17): it failed";
            try {
                use(pool, "b", 600);   // meets a, whose close runs on its own thread: 300 + 600 closing + 600 is over, so c goes
                assertEquals(600, pool.closingBytes());
                assertTrue(idle.closed.await(5, TimeUnit.SECONDS), "room was made for what is still held");
            } finally { go.countDown(); }
            settled(pool);
            assertEquals(600, pool.loadedBytes());
            assertEquals(0, stranded.bytes());
        }
    }

    /** With no other lease on it, its close runs before its replacement loads, so that what it frees is free for that. */
    @Test void itsOwnReplacementLoadsOnceItsCloseHasReturned() throws Exception {
        final class Closing extends Fake {
            volatile boolean closedFirst;
            @Override public void close() { closedFirst = loads.get() == 1; super.close(); }
        }
        try (var pool = new ModelPool(1000, null, stranded)) {
            Closing a;
            try (var l = pool.<Closing>acquire("a", 600, () -> { loads.incrementAndGet(); return new Closing(); })) { a = l.model(); }
            a.failure = "the model failed (rc=17): it failed";
            use(pool, "a", 600);
            assertTrue(a.closedFirst);
            assertEquals(0, pool.closingBytes());
        }
    }

    @Test void aHealthyFailableModelIsClosedAsAnyOther() throws Exception {
        Fake a;
        try (var pool = new ModelPool(1000, null, stranded)) { a = use(pool, "a", 100); }
        assertTrue(a.closed.await(5, TimeUnit.SECONDS));
        assertEquals(0, stranded.bytes());
    }

    @Test void aFailedOneIsMetByUnloadEvictionIdlenessAndCloseToo() throws Exception {
        var pool = new ModelPool(1000, null, stranded);
        Fake a = fail(pool, "a", 1, true);
        assertTrue(pool.unload("a"), "it was loaded");
        assertFalse(pool.unload("a"));
        assertTrue(a.closed.await(5, TimeUnit.SECONDS));
        assertEquals(1, stranded.bytes(), "closed on the unloading thread, which counts what it kept at once");
        Fake b = fail(pool, "b", 2, true);
        pool.unloadAll();
        assertTrue(b.closed.await(5, TimeUnit.SECONDS));
        assertEquals(3, stranded.bytes());
        Fake c = fail(pool, "c", 4);   // this one's close frees it
        pool.close();
        assertTrue(c.closed.await(5, TimeUnit.SECONDS));
        assertEquals(3, stranded.bytes());
        try (var idle = new ModelPool(1000, Duration.ofMillis(1), stranded)) {
            fail(idle, "d", 8, true);
            for (int i = 0; i < 100 && stranded.bytes() != 11; i++) Thread.sleep(50);
            assertEquals(11, stranded.bytes());
        }
    }

    /** An unload and another key's load that meet the same failed model at once: one of them closes it, once. */
    @Test void aFailedModelRetiredFromTwoSidesIsClosedOnce() throws Exception {
        var unloading = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var closes = new AtomicInteger();
        final class Racy extends Fake {
            @Override public boolean failed() {
                if (failure != null && Thread.currentThread().getName().equals("unloader")) {
                    unloading.countDown();   // the unload has read the slot's model, and asks whether it failed
                    try { go.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                }
                return super.failed();
            }
            @Override public void close() { closes.incrementAndGet(); super.close(); }
        }
        try (var pool = new ModelPool(1000, null, stranded)) {
            Racy a;
            try (var l = pool.<Racy>acquire("a", 100, Racy::new)) { a = l.model(); }
            a.failure = "the model failed (rc=17): it failed";
            var unloader = Thread.ofPlatform().name("unloader").start(() -> pool.unload("a"));
            assertTrue(unloading.await(5, TimeUnit.SECONDS));
            use(pool, "b", 100);   // meets a first, and retires it on a thread of its own
            go.countDown();
            unloader.join();
            settled(pool);
            assertEquals(1, closes.get(), "closed once, by whichever retired it");
            assertEquals(100, pool.loadedBytes());
        }
    }

    @Test void anotherLeaseOnItGoesOnWithoutHoldingUpItsReplacement() throws Exception {
        try (var pool = new ModelPool(1000, null, stranded)) {
            Fake old;
            try (var held = pool.<Fake>acquire("a", 100, 2, Fake::new)) {
                old = held.model();
                old.failure = "the model failed (rc=17): it failed";
                try (var l = pool.<Fake>acquire("a", 100, 2, Fake::new)) {
                    assertNotSame(held.model(), l.model());
                    assertFalse(l.model().failed());
                }
            }
            assertTrue(old.closed.await(5, TimeUnit.SECONDS));
            settled(pool);
            assertEquals(0, stranded.bytes());
            assertEquals(100, pool.loadedBytes());
        }
    }

    /**
     * Its close waits for the calls in progress, so another key's load mustn't wait for it, nor its own while another lease
     * on it is out: those calls may be waiting for the one that acquires.
     */
    @Test void aCloseThatWaitsHoldsUpNobody() throws Exception {
        var go = new CountDownLatch(1);
        final class Slow implements FailableModel {
            @Override public boolean failed() { return true; }
            @Override public void close() { try { go.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); } }
        }
        try (var pool = new ModelPool(1000, null, stranded)) {
            try {
                pool.<FailableModel>acquire("a", 1, Slow::new).close();
                use(pool, "b", 1);
                try (var held = pool.<FailableModel>acquire("c", 1, 2, Slow::new)) {
                    try (var l = pool.<FailableModel>acquire("c", 1, 2, Slow::new)) { assertNotSame(held.model(), l.model()); }
                }
            } finally { go.countDown(); }
        }
    }

    /** Another key's load retires a failed model without its permits: a lease taken meanwhile is of some model, not none. */
    @Test void aLeaseIsNeverOfNothing() throws Exception {
        try (var pool = new ModelPool(1L << 40, null, stranded)) {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            var other = Thread.ofPlatform().start(() -> { for (int i = 0; System.nanoTime() < until; i++) { use(pool, "b", 1); pool.unload("b"); } });
            int failures = 0;
            var lender = Thread.ofPlatform().start(() -> {
                while (System.nanoTime() < until) {
                    try (var l = pool.<Fake>acquire("a", 1, 2, Fake::new)) { if (l.model() != null) l.model().failure = "failed"; }
                }
            });
            while (System.nanoTime() < until) {
                try (var l = pool.<Fake>acquire("a", 1, 2, Fake::new)) { if (l.model() == null) failures++; }
            }
            other.join();
            lender.join();
            assertEquals(0, failures);
        }
    }

    @Test void whatAWorkerHeldIsNotStranded() throws Exception {
        final class Remote implements FailableModel {
            final CountDownLatch closed = new CountDownLatch(1);
            volatile boolean failed;
            @Override public boolean failed() { return failed; }
            @Override public void close() { closed.countDown(); }
        }
        try (var pool = new ModelPool(100, null, stranded)) {
            for (int i = 0; i < 6; i++) {
                Remote m;
                try (var l = pool.acquire("a", 80, Remote::new)) { m = l.model(); }
                m.failed = true;
                try (var l = pool.acquire("a", 80, Remote::new)) { assertNotSame(m, l.model()); }
                assertTrue(m.closed.await(5, TimeUnit.SECONDS));
            }
            settled(pool);
            assertEquals(0, stranded.bytes());
        }
    }

    // ---- a close that keeps: the memory lasts until the process ends, so what it can cost is bounded ----

    @Test void oneWhoseCloseKeepsItIsLoadedAnewOnceThenRefused() throws Exception {
        try (var pool = new ModelPool(1000, null, stranded)) {
            Fake first = fail(pool, "a", 100, true), second = use(pool, "a", 100, true);
            assertNotSame(first, second);
            assertTrue(first.closed.await(5, TimeUnit.SECONDS), "closed, so that its threads end");
            settled(pool);
            assertEquals(100, stranded.bytes());
            assertSame(second, use(pool, "a", 100));
            second.failure = "the model failed (rc=17): it failed";
            refused("failed twice", () -> use(pool, "a", 100));   // its close ran on this thread, as no lease was out
            settled(pool);
            assertEquals(200, stranded.bytes());
            refused("failed twice", () -> use(pool, "a", 100));
            assertEquals(200, stranded.bytes(), "counted once");
            assertEquals(2, loads.get(), "and not loaded again");
            use(pool, "b", 100);   // another's are its own
        }
    }

    @Test void whileAnythingIsKeptNoLoadGoesPastTheBudget() throws Exception {
        try (var pool = new ModelPool(100, null, stranded)) {
            fail(pool, "a", 60, true);
            pool.unload("a");
            refused("doesn't fit", () -> use(pool, "a", 60));
            refused("doesn't fit", () -> use(pool, "b", 41));
            use(pool, "b", 40);
            assertEquals(40, pool.loadedBytes());
            use(pool, "c", 40);   // b, which is idle and healthy, makes room
            assertEquals(40, pool.loadedBytes());
        }
        // as ever, with nothing kept, where the floor holds
        try (var pool = new ModelPool(100, null, 0, 50, MadeUp.roomy(), new Stranded())) { use(pool, "big", 500); }
    }

    /**
     * While anything is kept, a request's own memory ({@link ModelPool#hold}) doesn't go past the budget either, however
     * much the machine has free (#460): it is refused as a load would be, and nothing is held.
     */
    @Test void whileAnythingIsKeptNoHoldGoesPastTheBudget() throws Exception {
        try (var pool = new ModelPool(100, null, 0, 50, MadeUp.roomy(), stranded)) {
            fail(pool, "a", 60, true);
            pool.unload("a");
            refused("doesn't fit", () -> pool.hold("STEMS:x separating 9 s of audio", 41));
            assertEquals(0, pool.workingBytes());
            try (var held = pool.hold("STEMS:x separating 9 s of audio", 40)) { assertEquals(40, pool.workingBytes()); }
            assertEquals(0, pool.workingBytes());
        }
    }

    /** A pinned model stays as surely as one in use: a load that can't fit beside it and what is kept unloads nothing. */
    @Test void whileAnythingIsKeptALoadThatCantFitBesideAPinnedModelUnloadsNothing() throws Exception {
        try (var pool = new ModelPool(100, null, 0, 100, MadeUp.roomy(), stranded)) {
            fail(pool, "x", 10, true);
            pool.unload("x");
            assertTrue(pool.pin("p", 60, Fake::new));
            Fake u = use(pool, "u", 20);
            refused("doesn't fit", () -> use(pool, "b", 35));   // 10 kept + 60 pinned + 35 is over 100, u gone or not
            assertEquals(1, u.closed.getCount(), "u isn't unloaded for a load that is refused");
            assertEquals(80, pool.loadedBytes());
        }
    }

    /**
     * While anything is kept, a load that would be over the budget even with every idle model gone is refused before
     * any goes, counting a failed model whose close is still running, which the first check doesn't.
     */
    @Test void whileAnythingIsKeptALoadPastTheBudgetUnloadsNothingWhileAFailedOnesCloseRuns() throws Exception {
        var go = new CountDownLatch(1);
        final class Slow extends Fake {
            @Override public void close() {
                // bounded: a failed assertion mustn't leave its close waiting for ever
                try { go.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                super.close();
            }
        }
        try (var pool = new ModelPool(1000, null, 0, 500, MadeUp.roomy(), stranded)) {
            fail(pool, "x", 100, true);
            pool.unload("x");
            Fake idle = use(pool, "c", 200);
            Slow a;
            try (var l = pool.<Slow>acquire("a", 500, Slow::new)) { a = l.model(); }
            a.failure = "the model failed (rc=17): it failed";
            try {
                // b meets a, whose close runs on its own thread: 100 kept + 500 closing + 500 is over, c gone or not
                refused("doesn't fit", () -> use(pool, "b", 500));
                assertEquals(500, pool.closingBytes());
                assertEquals(1, idle.closed.getCount(), "c isn't unloaded for a load that is refused");
            } finally { go.countDown(); }
            settled(pool);
        }
    }

    @Test void manySmallKeysCantAddUp() throws Exception {
        try (var pool = new ModelPool(400, null, stranded)) {
            for (String k : new String[] {"a", "b", "c"}) {
                fail(pool, k, 40, true);
                pool.unload(k);
            }
            refused("failed models kept 120", () -> use(pool, "e", 1));
        }
    }

    @Test void norCanTinyOnesWhoseSizeSaysLittle() throws Exception {
        try (var pool = new ModelPool(1L << 40, null, stranded)) {
            for (int i = 0; i < Stranded.MOST; i++) fail(pool, "k" + i, 1, true);
            pool.unloadAll();   // all met
            settled(pool);
            refused("4 failed models kept", () -> use(pool, "another", 1));
        }
    }

    @Test void norManyFreedOnesAddUpToARefusal() throws Exception {
        try (var pool = new ModelPool(1L << 40, null, stranded)) {
            for (int i = 0; i < 3 * Stranded.MOST; i++) fail(pool, "k" + i, 1);
            pool.unloadAll();
            use(pool, "another", 1);
            assertEquals(0, stranded.bytes());
        }
    }

    @Test void oneKeptModelOfAnySizeIsWithinTheShare() throws Exception {
        try (var pool = new ModelPool(400, null, stranded)) {
            fail(pool, "a", 200, true);
            pool.unload("a");
            use(pool, "a", 200);
        }
    }

    @Test void theCountIsTheProcessesNotThePools() throws Exception {
        try (var one = new ModelPool(1000, null, stranded); var two = new ModelPool(1000, null, stranded)) {
            fail(one, "a", 600, true);
            one.unload("a");
            refused("doesn't fit", () -> use(two, "x", 500));
            fail(two, "a", 100, true);   // the same key, in another pool: its second
            two.unload("a");
            refused("failed twice", () -> use(two, "a", 100));
        }
    }

    @Test void aModelIsCountedOnceWhateverItsEquals() {
        var one = new Fake();
        stranded.add("a", one, 10);
        stranded.add("b", one, 10);   // pooled under two keys
        stranded.add("c", new Fake(), 5);
        assertEquals(15, stranded.bytes());
        assertNull(stranded.refusal("b", 1000));
    }

    @Test void aRefusedLoadLeavesItsKeyFree() throws Exception {
        try (var pool = new ModelPool(100, null, stranded)) {
            fail(pool, "a", 60, true);
            pool.unload("a");
            for (int i = 0; i < 3; i++) refused("doesn't fit", () -> use(pool, "a", 60));
            use(pool, "a", 40);
            assertEquals(1, pool.entries().size());
        }
    }

    @Test void aRefusalUnloadsNothing() throws Exception {
        try (var pool = new ModelPool(1000, null, stranded)) {
            for (int i = 0; i < 2; i++) {
                fail(pool, "a", 10, true);
                pool.unload("a");
            }
            Fake b = use(pool, "b", 900);
            refused("failed twice", () -> use(pool, "a", 500));
            refused("doesn't fit", () -> use(pool, "c", 990));
            assertSame(b, use(pool, "b", 900), "kept, as nothing was loaded in its place");
            try (var held = pool.acquire("b", 900, Fake::new)) {
                refused("doesn't fit", () -> use(pool, "c", 200));
                assertSame(b, held.model());
            }
            use(pool, "c", 500);
            assertEquals(0, b.closed.getCount(), "for one that fits, b makes room");
        }
    }

    /** One that hadn't failed, whose close's own free failed part-way (another model lost the device). */
    @Test void aHealthyOneWhoseCloseKeptItIsCounted() {
        try (var pool = new ModelPool(1000, null, stranded)) {
            use(pool, "a", 300, true);
            assertTrue(pool.unload("a"));
            assertEquals(300, stranded.bytes());
            assertEquals(0, pool.loadedBytes());
            use(pool, "b", 200);
            assertTrue(pool.unload("b"));
            assertEquals(300, stranded.bytes(), "b's close freed it");
        }
    }

    @Test void whatAnEvictionKeptIsntHandedOutAgain() {
        try (var pool = new ModelPool(1000, null, 0, 500, MadeUp.roomy(), stranded)) {
            use(pool, "a", 600, true);
            use(pool, "c", 100);
            refused("doesn't fit", () -> use(pool, "b", 700));   // making room for it unloads a, which keeps its memory
            assertEquals(600, stranded.bytes());
            use(pool, "b", 300);
        }
    }

    /** Kept memory is the reason, whatever the machine has free: not the floor, which a load past it never gets to. */
    @Test void whatAnEvictionKeptIsTheRefusalEvenWhereFreeMemoryCantBeRead() {
        try (var pool = new ModelPool(1000, null, 0, 500, new MemoryReader(SystemReader.UNKNOWN, GpuReader.UNKNOWN),
                stranded)) {
            use(pool, "a", 600, true);
            use(pool, "c", 100);
            refused("doesn't fit", () -> use(pool, "b", 700));
            assertEquals(600, stranded.bytes());
        }
    }

    // ---- a lost device: nothing loads on it again in this process, and that is said once per acquire ----

    @Test void aLostDeviceIsReportedWithoutLoadingAgain() throws Exception {
        try (var pool = new ModelPool(1000, null, stranded)) {
            Fake healthy = use(pool, "b", 100);
            Fake a = use(pool, "a", 100);
            a.failure = LOST;
            for (String key : new String[] {"a", "c", "a", "c"}) {
                var e = assertThrows(ModelFailedException.class, () -> use(pool, key, 100));
                assertEquals(LOST, e.getMessage(), "the backend's own message, as it is");
                assertTrue(e.deviceLost());
            }
            assertEquals(2, loads.get(), "not one more load");
            assertTrue(a.closed.await(5, TimeUnit.SECONDS), "the failed one is still closed");
            assertSame(healthy, use(pool, "b", 100), "a model loaded and well is lent as before");
            pool.unload("b");
            assertEquals(LOST, assertThrows(ModelFailedException.class, () -> use(pool, "b", 100)).getMessage());
            assertEquals(2, loads.get());
        }
    }

    @Test void aLostDeviceIsTheProcessesNotThePools() {
        try (var one = new ModelPool(1000, null, stranded); var two = new ModelPool(1000, null, stranded)) {
            use(one, "a", 100).failure = LOST;
            refused("restart the application", () -> use(one, "a", 100));
            refused("restart the application", () -> use(two, "x", 100));
            assertEquals(1, loads.get());
        }
    }

    /** One met by another key's load, before any acquire of its own. */
    @Test void aLostDeviceIsKnownBeforeAnyLoad() {
        try (var pool = new ModelPool(1000, null, stranded)) {
            use(pool, "a", 100).failure = LOST;
            refused("restart the application", () -> use(pool, "b", 100));
            assertEquals(1, loads.get());
        }
    }

    /** A load that finds the device lost (no model had failed on it here): the next would only fail the same way. */
    @Test void aLoadThatFindsTheDeviceLostIsTheLastTried() {
        try (var pool = new ModelPool(1000, null, stranded)) {
            String why = "fornax_llama_create: ggml_vulkan: the GPU device was lost; restart the application (an isolation worker restarts itself)";
            var e = assertThrows(IllegalStateException.class,
                    () -> pool.acquire("a", 100, () -> { loads.incrementAndGet(); throw new IllegalStateException(why); }));
            assertEquals(why, e.getMessage());
            for (String key : new String[] {"a", "b"}) assertEquals(why, assertThrows(ModelFailedException.class, () -> use(pool, key, 100)).getMessage());
            assertEquals(1, loads.get());
        }
    }

    /** An ordinary failure, however its message reads otherwise, doesn't stop loads. */
    @Test void anOrdinaryFailureIsNotALostDevice() {
        try (var pool = new ModelPool(1000, null, stranded)) {
            use(pool, "a", 100).failure = "the model failed (rc=17): a computation in this model failed part-way, so its result"
                    + " isn't used and the model can't be used any more: load it again (the cause: out of memory)";
            use(pool, "a", 100);
            use(pool, "b", 100);
            assertEquals(3, loads.get());
        }
    }

    @Test void theWordsAreTheBackends() {
        assertTrue(ModelFailedException.deviceLost(LOST));
        assertFalse(ModelFailedException.deviceLost("the model failed (rc=17): load it again"));
        assertFalse(ModelFailedException.deviceLost(null));
    }
}
