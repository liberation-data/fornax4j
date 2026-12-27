package org.fornax4j.internal;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** A principal's key: the same object every time, bound only where bound, and carried to another thread only when wrapped. */
class CallScopeTest {
    @Test void aPrincipalHasOneKeyForTheLifeOfTheProcess() {
        assertSame(CallScope.of("IDENTIFIED", "ada"), CallScope.of("IDENTIFIED", "ada"));
        assertNotEquals(CallScope.of("IDENTIFIED", "ada"), CallScope.of("PLUGIN", "ada"));
        // a name with letters hex never has, so the key's hex identity hash can't contain it by chance (#1333)
        assertFalse(CallScope.of("IDENTIFIED", "zoe").toString().contains("zoe"), "opaque");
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

    /**
     * A key's token stands for it where the key can't go (native code, a worker): the same key's is the same, no two
     * keys' are, none is NONE, and it is what token() gives where the key is bound.
     */
    @Test void aKeysTokenIsItsAloneAndStable() {
        var ada = CallScope.of("IDENTIFIED", "ada");
        assertEquals(ada.token(), CallScope.of("IDENTIFIED", "ada").token());
        assertEquals(CallScope.NONE, CallScope.token(), "nothing bound");
        assertEquals(ada.token(), CallScope.call(ada, CallScope::token));
        Set<Long> tokens = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            long t = CallScope.of("test-token", "k" + i).token();
            assertNotEquals(CallScope.NONE, t);
            assertTrue(tokens.add(t), "each key's own");
        }
        assertFalse(tokens.contains(ada.token()));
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
