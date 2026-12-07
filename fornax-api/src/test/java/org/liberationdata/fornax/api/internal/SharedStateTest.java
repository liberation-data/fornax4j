package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class SharedStateTest {
    final List<String> closed = new ArrayList<>();

    final class A implements AutoCloseable {
        @Override public void close() { closed.add("A"); }
    }

    final class B implements AutoCloseable {
        final A a;

        B(A a) { this.a = a; }

        @Override public void close() throws IOException {
            closed.add("B");
            throw new IOException("B won't close");
        }
    }

    @Test
    void makesEachTypeOnce() {
        var s = new SharedState();
        var made = new AtomicInteger();
        A a = s.get(A.class, () -> { made.incrementAndGet(); return new A(); });
        assertSame(a, s.get(A.class, () -> { made.incrementAndGet(); return new A(); }));
        assertEquals(1, made.get());
    }

    @Test
    void closesTheLastMadeFirstPastOneThatFails() {
        var s = new SharedState();
        B b = s.get(B.class, () -> new B(s.get(A.class, A::new)));   // a maker may ask for what it needs
        assertSame(b.a, s.get(A.class, A::new));
        var e = assertThrows(IllegalStateException.class, s::close);
        assertEquals("B won't close", e.getCause().getMessage());
        assertEquals(List.of("B", "A"), closed, "A was made first, inside B's maker");
        s.close();   // again: nothing more
        assertEquals(List.of("B", "A"), closed);
        assertThrows(IllegalStateException.class, () -> s.get(A.class, A::new));
    }

    @Test
    void aMakerThatAsksForItsOwnTypeIsRefusedNotRecursedInto() {
        var s = new SharedState();
        var maker = new AtomicReference<Supplier<A>>();
        maker.set(() -> s.get(A.class, maker.get()));   // a stack overflow, unchecked
        var e = assertThrows(IllegalStateException.class, () -> s.get(A.class, maker.get()));
        assertTrue(e.getMessage().contains("itself"), e.getMessage());
        assertNotNull(s.get(A.class, A::new), "and it can be made after");
    }

    @Test
    void aMakerThatFailsLeavesNothingMade() {
        var s = new SharedState();
        assertThrows(IllegalArgumentException.class, () -> s.get(A.class, () -> { throw new IllegalArgumentException("no"); }));
        A a = s.get(A.class, A::new);
        assertNotNull(a);
        assertThrows(NullPointerException.class, () -> s.get(B.class, () -> null));
    }

    /** A server's runtime, put in before the providers are made: they get it, and it closes with the rest. */
    @Test
    void stateMadeElsewhereIsGivenToWhoeverAsksAndClosedWithTheRest() {
        var s = new SharedState();
        A a = new A();
        s.put(A.class, a);
        assertSame(a, s.get(A.class, () -> { throw new AssertionError("made again"); }));
        s.close();
        assertEquals(List.of("A"), closed);
        assertThrows(IllegalStateException.class, () -> s.put(A.class, new A()), "closed");
    }

    /** A provider that records its close, and fails it with {@code failure} unless that is null. */
    LocalProvider provider(String name, RuntimeException failure) {
        return new LocalProvider() {
            @Override public java.util.Set<Capability> capabilities() { return java.util.Set.of(); }
            @Override public Model open(String id) { return null; }
            @Override public List<ModelInfo> models() { return List.of(); }
            @Override public void close() {
                closed.add(name);
                if (failure != null) throw failure;
            }
        };
    }

    /**
     * closeAfter closes every provider, then the state, past any that fails, and gives back (never throws) the first
     * failure with the rest suppressed in it: the state's own failure too, which a Fornax or a server would else lose.
     */
    @Test
    void closeAfterClosesTheProvidersThenTheStatePastFailures() {
        var s = new SharedState();
        s.get(B.class, () -> new B(s.get(A.class, A::new)));   // B fails to close
        var first = new IllegalStateException("p1 won't close");
        var second = new IllegalStateException("p2 won't close");
        RuntimeException e = s.closeAfter(List.of(provider("p1", first), provider("p2", second)));
        assertSame(first, e);
        assertEquals(List.of("p1", "p2", "B", "A"), closed, "the providers first, then what they share");
        assertEquals(2, e.getSuppressed().length);
        assertSame(second, e.getSuppressed()[0]);
        assertEquals("B won't close", e.getSuppressed()[1].getCause().getMessage());

        closed.clear();
        var t = new SharedState();
        t.get(B.class, () -> new B(new A()));
        RuntimeException only = t.closeAfter(List.of(provider("p", null)));
        assertEquals("B won't close", only.getCause().getMessage(), "the state's failure, when no provider failed");
        assertEquals(List.of("p", "B"), closed);
        assertNull(new SharedState().closeAfter(List.of(provider("q", null))), "nothing failed");
    }

    /** What runs between the providers and the state does so, in that order, and its failure is given back as theirs are. */
    @Test
    void closeAfterRunsWhatItIsGivenBetweenTheProvidersAndTheState() {
        var s = new SharedState();
        s.get(A.class, A::new);
        var between = new IllegalStateException("between failed");
        RuntimeException e = s.closeAfter(List.of(provider("p", null)), () -> { closed.add("between"); throw between; });
        assertSame(between, e);
        assertEquals(List.of("p", "between", "A"), closed);
    }

    /** Put after a provider made its own, it would be ignored: refused instead, whether made already or being made. */
    @Test
    void puttingWhatIsHereAlreadyIsRefused() {
        var s = new SharedState();
        A first = s.get(A.class, A::new);
        var e = assertThrows(IllegalStateException.class, () -> s.put(A.class, new A()));
        assertTrue(e.getMessage().contains("here already"), e.getMessage());
        assertSame(first, s.get(A.class, A::new));
        assertThrows(IllegalStateException.class, () -> s.get(B.class, () -> { s.put(B.class, new B(first)); return new B(first); }),
                "put while its maker runs");
    }
}
