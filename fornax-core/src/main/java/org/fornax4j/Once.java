package org.fornax4j;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * A value made on first use and kept once made, as a {@code static final} field of a holder class is, except that a
 * failure isn't kept: the next {@link #get} tries again. For native bindings above all. A holder class whose initialiser
 * fails stays failed for the life of the JVM, and every later use throws {@code NoClassDefFoundError: Could not
 * initialize class}, which no longer says why; a library that wasn't findable once (not unpacked yet, a setting fixed
 * since) would never be tried again. Through {@code Once}, each use after a failure makes it again, and a failure that
 * repeats throws what making it threw, unwrapped: the library's own {@link UnsatisfiedLinkError}, say, with its message.
 *
 * <p>Thread-safe: of threads that ask at once, one makes it, the others wait and take it; if making it fails, the next
 * waiting thread makes it again. After it is made, {@code get} is one volatile read. Making one {@code Once} may ask
 * another for its value, but not itself: that is refused with an {@link IllegalStateException}, not made twice nested.
 *
 * <p>Keep the value with a {@code static final Once} field of the class that uses it, not of the holder class: that
 * class's own initialiser then can't fail for want of the library.
 *
 * @param <T> what is made; never null
 */
public final class Once<T> implements Supplier<T> {
    private final Supplier<? extends T> make;
    private volatile T value;
    /** The thread making it, while one is: guarded by this. */
    private Thread making;

    /** @param make makes the value; what it throws, {@link #get} throws */
    public Once(Supplier<? extends T> make) {
        this.make = Objects.requireNonNull(make, "make");
    }

    /**
     * The value: the one made before, or one made now.
     *
     * @throws NullPointerException if making it gave null (which isn't kept either)
     * @throws IllegalStateException if making it asked for this value again, on the thread making it
     * @throws RuntimeException or {@link Error}: whatever making it threw, as it threw it
     */
    @Override
    public T get() {
        T v = value;
        if (v != null) return v;
        synchronized (this) {
            v = value;
            if (v != null) return v;
            Thread self = Thread.currentThread();
            if (making == self) throw new IllegalStateException("Once's maker asked for its own value");
            making = self;
            try { return value = Objects.requireNonNull(make.get(), "Once made null"); }
            finally { making = null; }
        }
    }
}
