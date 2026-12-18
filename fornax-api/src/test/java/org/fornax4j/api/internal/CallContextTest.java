package org.fornax4j.api.internal;

import org.fornax4j.api.Priority;
import org.fornax4j.api.UsageMeter;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link CallContext}: the class and meter taken on one thread, set for work on another, and that thread's own put back
 * after, however the work ends; none taken changes nothing but the meter, as {@link UsageMeter#where} does for null.
 */
class CallContextTest {
    private static final UsageMeter A = new UsageMeter() {}, B = new UsageMeter() {};

    /** What a thread has: its class and meter, either null. */
    private record Seen(Priority priority, UsageMeter meter) {
        static Seen now() { return new Seen(Priority.requested().orElse(null), UsageMeter.current().orElse(null)); }
    }

    /** {@code op} run on a thread of its own, which has no class nor meter. */
    private static <T> T elsewhere(java.util.concurrent.Callable<T> op) throws Exception {
        var out = new CompletableFuture<T>();
        Thread.ofVirtual().start(() -> {
            try { out.complete(op.call()); }
            catch (Throwable t) { out.completeExceptionally(t); }
        });
        return out.get(10, TimeUnit.SECONDS);
    }

    @Test
    void takesBothOnOneThreadAndSetsThemForWorkOnAnother() throws Exception {
        CallContext taken = Priority.where(Priority.BACKGROUND, () -> UsageMeter.where(A, CallContext::capture));
        assertEquals(new Seen(null, null), Seen.now(), "taking them sets nothing here");
        assertEquals(new Seen(Priority.BACKGROUND, A), elsewhere(() -> taken.run(Seen::now)));
        assertEquals(new Seen(null, null), elsewhere(() -> {
            taken.run(Seen::now);
            return Seen.now();
        }), "and the other thread's put back after");
        Seen[] wrapped = {null};
        elsewhere(() -> {
            taken.wrap(() -> wrapped[0] = Seen.now()).run();
            return null;
        });
        assertEquals(new Seen(Priority.BACKGROUND, A), wrapped[0], "the Runnable form");
    }

    @Test
    void puttingBackHoldsWhenTheWorkThrows() {
        CallContext taken = Priority.where(Priority.BACKGROUND, () -> UsageMeter.where(A, CallContext::capture));
        Priority.where(Priority.INTERACTIVE, () -> UsageMeter.where(B, () -> {
            var e = assertThrows(IOException.class, () -> taken.run(() -> {
                assertEquals(new Seen(Priority.BACKGROUND, A), Seen.now());
                throw new IOException("checked, as it is");   // passes through as itself
            }));
            assertEquals("checked, as it is", e.getMessage());
            assertEquals(new Seen(Priority.INTERACTIVE, B), Seen.now(), "this thread's own again");
            Runnable failing = taken.wrap(() -> { throw new IllegalStateException(); });
            assertThrows(IllegalStateException.class, failing::run);
            assertEquals(new Seen(Priority.INTERACTIVE, B), Seen.now(), "and after the Runnable form's");
        }));
        assertEquals(new Seen(null, null), Seen.now());
    }

    @Test
    void noneTakenLeavesTheClassAndRunsWithNoMeter() {
        CallContext none = CallContext.capture();
        Priority.where(Priority.BACKGROUND, () -> UsageMeter.where(B, () -> {
            assertEquals(new Seen(Priority.BACKGROUND, null), none.run(Seen::now),
                    "null means none: the class here holds, the meter is none (UsageMeter.where(null, ...))");
            assertEquals(new Seen(Priority.BACKGROUND, B), Seen.now());
        }));
    }

    @Test
    void aClassTakenOnlyLowersTheOneWhereItRuns() {
        CallContext interactive = Priority.where(Priority.INTERACTIVE, CallContext::capture);
        assertEquals(Optional.of(Priority.BACKGROUND), Priority.where(Priority.BACKGROUND,
                () -> interactive.run(Priority::requested)), "as Priority.where: never raised");
    }
}
