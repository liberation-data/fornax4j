package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.List;
import java.util.Objects;

/**
 * A {@link Fornax} over providers a host made and keeps, such as a Fornax4j Server's, which share its model pool:
 * what a server plugin is given ({@code PluginContext.fornax()}), and the app a server runs in
 * ({@code FornaxServer.fornax()}). Its {@code close()} does nothing, as the host closes
 * the providers; {@link #end} cuts it off once the plugin has stopped, or the server closes.
 *
 * <p>Internal: it is public only so the server can make one, and may change in any release.
 */
public final class Hosting {
    /** What {@link Fornax} gives, as it loads, to make one: its constructor is its own. */
    public interface Access {
        Fornax over(List<? extends LocalProvider> providers);

        void end(Fornax fornax);
    }

    private static volatile Access access;

    private Hosting() {}

    /**
     * Called by {@link Fornax} alone, as its class loads: from anywhere else (a plugin's code, run before anything has
     * loaded Fornax), it throws, or that code would be handed every plugin's providers.
     *
     * @throws IllegalStateException if given already, or not called by {@link Fornax}
     */
    public static synchronized void install(Access access) {
        if (StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass() != Fornax.class)
            throw new IllegalStateException("only Fornax gives its hosting access");
        if (Hosting.access != null) throw new IllegalStateException("Fornax's hosting access is given already");
        Hosting.access = Objects.requireNonNull(access, "access");
    }

    /** A {@code Fornax} over {@code providers}, which it never closes: they are the host's. */
    public static Fornax over(List<? extends LocalProvider> providers) {
        return access().over(List.copyOf(providers));
    }

    /** Closes {@code fornax}, made by {@link #over}, without closing its providers: it throws from then on. */
    public static void end(Fornax fornax) { access().end(Objects.requireNonNull(fornax, "fornax")); }

    /** Unlocked while Fornax loads, which takes its class's lock and then {@link #install}'s: else two threads deadlock. */
    private static Access access() {
        if (access == null) {
            try { Class.forName(Fornax.class.getName(), true, Fornax.class.getClassLoader()); }   // its loading installs it
            catch (ClassNotFoundException e) { throw new IllegalStateException(e); }
        }
        return access;
    }
}
