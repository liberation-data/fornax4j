package org.fornax4j.internal;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** A principal's key: the same object every time, bound only where bound, and carried to another thread only when wrapped. */
class CallScopeTest {
    @Test void aPrincipalHasOneKeyForTheLifeOfTheProcess() {
        assertSame(CallScope.of("IDENTIFIED", "ada"), CallScope.of("IDENTIFIED", "ada"));
        assertNotEquals(CallScope.of("IDENTIFIED", "ada"), CallScope.of("PLUGIN", "ada"));
        assertFalse(CallScope.of("IDENTIFIED", "ada").toString().contains("ada"), "opaque");
    }

    @Test void boundOnlyWhileTheWorkRuns() {
        var ada = CallScope.of("IDENTIFIED", "ada");
        var bob = CallScope.of("IDENTIFIED", "bob");
        assertNull(CallScope.key(), "nothing bound");
        CallScope.run(ada, () -> {
            assertSame(ada, CallScope.key());
            CallScope.run(bob, () -> assertSame(bob, CallScope.key()));
            assertSame(ada, CallScope.key(), "the outer one again");
        });
        assertNull(CallScope.key());
    }

    @Test void anotherThreadHasItOnlyWhenWrapped() throws Exception {
        var ada = CallScope.of("IDENTIFIED", "ada");
        AtomicReference<Object> plain = new AtomicReference<>("unset"), wrapped = new AtomicReference<>();
        CallScope.run(ada, () -> {
            CompletableFuture.runAsync(() -> plain.set(CallScope.key())).join();
            CompletableFuture.runAsync(CallScope.wrap(() -> wrapped.set(CallScope.key()))).join();
        });
        assertNull(plain.get());
        assertSame(ada, wrapped.get());
    }

    /** A host's context goes where its key goes, and a key bound alone binds none. */
    @Test void aContextGoesWithItsKey() {
        var ada = CallScope.of("IDENTIFIED", "ada");
        Object request = new Object();
        AtomicReference<Object> wrapped = new AtomicReference<>();
        CallScope.run(new CallScope.Bound(ada, request), () -> {
            assertSame(request, CallScope.context());
            assertSame(ada, CallScope.key());
            CompletableFuture.runAsync(CallScope.wrap(() -> wrapped.set(CallScope.context()))).join();
            CallScope.run(ada, () -> assertNull(CallScope.context(), "a key alone"));
            assertSame(request, CallScope.context(), "the outer one again");
        });
        assertSame(request, wrapped.get());
        assertNull(CallScope.context());
        assertNull(CallScope.bound());
    }
}
