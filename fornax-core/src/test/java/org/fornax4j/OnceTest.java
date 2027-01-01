package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link Once}: a success kept, a failure not, and the failure's own error each time (#1262). */
class OnceTest {
    @TempDir Path tmp;

    @Test
    void keepsWhatItMade() {
        var made = new AtomicInteger();
        var once = new Once<>(() -> "value " + made.incrementAndGet());
        assertEquals("value 1", once.get());
        assertEquals("value 1", once.get());
        assertEquals(1, made.get(), "made once");
    }

    @Test
    void keepsNoFailureAndThrowsItsOwnErrorEachTime() {
        var tries = new AtomicInteger();
        var thrown = new ArrayList<UnsatisfiedLinkError>();
        var once = new Once<>(() -> {
            if (tries.incrementAndGet() <= 2) {
                var e = new UnsatisfiedLinkError("Fornax could not find libnothing.so (try " + tries.get() + ")");
                thrown.add(e);
                throw e;
            }
            return "found";
        });
        var first = assertThrows(UnsatisfiedLinkError.class, once::get);
        var second = assertThrows(UnsatisfiedLinkError.class, once::get, "tried again, not NoClassDefFoundError");
        assertSame(thrown.get(0), first, "as thrown, unwrapped");
        assertSame(thrown.get(1), second, "made again, and thrown as it was");
        assertEquals("Fornax could not find libnothing.so (try 2)", second.getMessage());
        assertEquals("found", once.get(), "a later success is kept");
        assertEquals("found", once.get());
        assertEquals(3, tries.get());
    }

    @Test
    void aRuntimeExceptionPassesUnwrappedToo() {
        var once = new Once<String>(() -> { throw new IllegalStateException("no GPU"); });
        assertEquals("no GPU", assertThrows(IllegalStateException.class, once::get).getMessage());
        assertEquals("no GPU", assertThrows(IllegalStateException.class, once::get).getMessage());
    }

    @Test
    void nullIsRefusedAndNotKept() {
        var tries = new AtomicInteger();
        var once = new Once<>(() -> tries.incrementAndGet() == 1 ? null : "made");
        assertThrows(NullPointerException.class, once::get);
        assertEquals("made", once.get());
    }

    @Test
    void aSupplierThatAsksForItsOwnValueIsRefusedAndNotKept() {
        var tries = new AtomicInteger();
        var holder = new ArrayList<Once<String>>();
        holder.add(new Once<>(() -> tries.incrementAndGet() == 1 ? holder.getFirst().get() : "made"));
        var e = assertThrows(IllegalStateException.class, holder.getFirst()::get, "not a StackOverflowError");
        assertTrue(e.getMessage().contains("its own value"), e.getMessage());
        assertEquals("made", holder.getFirst().get(), "the refusal isn't kept either");
    }

    @Test
    void aSupplierMayAskAnotherOnceButNotRoundBackToItself() {
        var inner = new Once<>(() -> "inner");
        var outer = new Once<>(() -> "outer over " + inner.get());
        assertEquals("outer over inner", outer.get(), "one Once's maker asking another isn't reentrancy");

        var loop = new ArrayList<Once<String>>();
        loop.add(new Once<>(() -> loop.get(1).get()));
        loop.add(new Once<>(() -> loop.get(0).get()));
        assertThrows(IllegalStateException.class, loop.getFirst()::get, "refused, not a StackOverflowError");
    }

    @Test
    void threadsRacingMakeItOnce() throws Exception {
        int threads = 16;
        var made = new AtomicInteger();
        var once = new Once<>(() -> {
            made.incrementAndGet();
            sleep(50);   // long enough that the others arrive while it's being made
            return new Object();
        });
        List<Object> got = race(threads, once::get);
        assertEquals(1, made.get(), "made once");
        for (Object o : got) assertSame(got.getFirst(), o, "every thread took the one made");
    }

    @Test
    void threadsRacingAFailureAllFailWithItsError() throws Exception {
        int threads = 16;
        var tries = new AtomicInteger();
        var once = new Once<Object>(() -> {
            tries.incrementAndGet();
            sleep(5);
            throw new UnsatisfiedLinkError("Fornax could not find libnothing.so");
        });
        List<Object> got = race(threads, () -> {
            try { return once.get(); } catch (Throwable t) { return t; }
        });
        for (Object o : got) {
            var e = assertInstanceOf(UnsatisfiedLinkError.class, o);
            assertEquals("Fornax could not find libnothing.so", e.getMessage());
        }
        assertEquals(threads, tries.get(), "each tried for itself, one at a time: none was handed another's failure");
    }

    /**
     * Over the real lookup ({@link NativeLibrary#find}): a library that isn't in {@code fornax.library.path} fails with
     * the lookup's own message, twice, and is found once it is there. A file, not opened: no native code needed.
     */
    @Test
    void aLookupThatMissesIsTriedAgainAndFindsTheLibraryOnceItIsThere() throws Exception {
        String name = "fornax_once_test";
        String before = System.getProperty("fornax.library.path");
        System.setProperty("fornax.library.path", tmp.toString());
        try {
            var once = new Once<>(() -> NativeLibrary.find(name));
            var first = assertThrows(UnsatisfiedLinkError.class, once::get);
            assertTrue(first.getMessage().contains("could not find " + System.mapLibraryName(name)), first.getMessage());
            var again = assertThrows(UnsatisfiedLinkError.class, once::get);
            assertEquals(first.getMessage(), again.getMessage(), "the same reason, not a NoClassDefFoundError");
            Path lib = Files.writeString(tmp.resolve(System.mapLibraryName(name)), "not a library: found, not opened");
            assertEquals(lib, once.get());
            assertEquals(lib, once.get());
        } finally {
            if (before == null) System.clearProperty("fornax.library.path"); else System.setProperty("fornax.library.path", before);
        }
    }

    private static List<Object> race(int threads, java.util.concurrent.Callable<Object> task) throws Exception {
        var start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) futures.add(pool.submit(() -> { start.await(); return task.call(); }));
            start.countDown();
            List<Object> got = new ArrayList<>();
            for (var f : futures) got.add(f.get(30, TimeUnit.SECONDS));
            return got;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
