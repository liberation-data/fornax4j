package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * One {@code Fornax}'s {@link LocalProvider.Shared}: what its providers share, one of each type, in the order made, so
 * it can be closed the other way round (what was made later may use what was made before).
 *
 * <p>Internal: it is public only so Fornax's own modules (and their tests, which make providers without a
 * {@code Fornax}) can share it, and may change in any release.
 */
public final class SharedState implements LocalProvider.Shared, AutoCloseable {
    private final Map<Class<?>, AutoCloseable> made = new LinkedHashMap<>();
    /** The types whose makers are running now: one that asks for its own type would make it again, without end. */
    private final Set<Class<?>> making = new HashSet<>();
    private boolean closed;

    /** Empty: {@link #get} makes each type the first time it is asked for. */
    public SharedState() {}

    /**
     * Held while {@code make} runs, so a type is made once; a maker may ask for another type it needs, but not for its
     * own, which is an {@link IllegalStateException} rather than a stack overflow.
     */
    @Override public synchronized <T extends AutoCloseable> T get(Class<T> type, Supplier<T> make) {
        Objects.requireNonNull(type, "type");
        if (closed) throw new IllegalStateException("this Fornax is closed");
        AutoCloseable known = made.get(type);
        if (known != null) return type.cast(known);
        if (!making.add(type)) throw new IllegalStateException("making " + type.getName() + " asks for " + type.getName() + " itself");
        T t;
        try { t = Objects.requireNonNull(make.get(), "make gave null"); }
        finally { making.remove(type); }
        made.put(type, type.cast(t));
        return t;
    }

    /**
     * Puts in state of this type made elsewhere, before any provider asks for it: so a server can make the providers'
     * runtime with its own settings and then the providers over this state, which find it rather than make their own.
     * Closed with the rest, as if made here.
     *
     * @throws IllegalStateException if one of this type is here already, or is being made, or this is closed: a
     *                               provider may have made it with other settings already
     */
    public synchronized <T extends AutoCloseable> void put(Class<T> type, T state) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(state, "state");
        if (closed) throw new IllegalStateException("this Fornax is closed");
        if (made.containsKey(type) || making.contains(type))
            throw new IllegalStateException(type.getName() + " is here already: put it before any provider is made");
        made.put(type, type.cast(state));
    }

    /**
     * Closes each provider, then this (the pool their models are in, which they may use until they are closed), past
     * any that fails: so a {@code Fornax} and a Fornax4j Server, which make providers over one state, close them
     * alike. Never throws.
     *
     * @return the first failure, with the rest suppressed in it, or null
     */
    public RuntimeException closeAfter(List<? extends LocalProvider> providers) { return closeAfter(providers, () -> {}); }

    /**
     * {@link #closeAfter(List)}, running {@code between} once the providers are closed, before this is: a Fornax4j
     * Server's bounded close of the runtime in this state, which this then finds closed already. Its failure is
     * given back as theirs are.
     */
    public RuntimeException closeAfter(List<? extends LocalProvider> providers, Runnable between) {
        RuntimeException first = null;
        for (LocalProvider p : providers) {
            try { p.close(); }
            catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
        }
        try { between.run(); }
        catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
        try { close(); }
        catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
        return first;
    }

    /**
     * Closes each, the last made first, past any that fails: the first failure is thrown, the rest suppressed in it.
     * Once closed, it makes nothing more.
     */
    @Override public void close() {
        List<AutoCloseable> all;
        synchronized (this) {
            if (closed) return;
            closed = true;
            all = new ArrayList<>(made.values());
            made.clear();
        }
        RuntimeException first = null;
        for (AutoCloseable c : all.reversed()) {
            try { c.close(); }
            catch (Exception e) {
                RuntimeException r = e instanceof RuntimeException re ? re : new IllegalStateException("closing " + c + " failed", e);
                if (first == null) first = r; else first.addSuppressed(r);
            }
        }
        if (first != null) throw first;
    }
}
