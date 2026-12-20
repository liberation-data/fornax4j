package org.fornax4j.api.plugin;

import java.net.URI;
import java.util.Optional;

/**
 * Code a Fornax4j Server runs inside its own process, sharing its loaded models and its memory budget, rather than a
 * second process that loads the same models again: a protocol or an endpoint added without forking the server.
 *
 * <p>A plugin is one jar holding one implementation of this interface, named in the jar's
 * {@code META-INF/services/org.fornax4j.api.plugin.ServerPlugin}, and built against fornax-api alone: its
 * class loader sees the JDK and fornax-api, nothing else of the server's, so the jar carries any other library it uses
 * (never fornax-api itself, which the server refuses). Nothing loads unless the server's operator lists the plugin in
 * its plugins file, with the jar's SHA-256: see the server guide's "Plugins". A plugin is trusted code once it loads;
 * the protection is in what is loaded. An app that embeds the server may instead give it a plugin of its own code
 * ({@code FornaxServer.Builder.plugin}): no jar or pin, as that code is already in its JVM, and the same life
 * otherwise.
 *
 * <p>The server calls {@link #start} once, after its models given to start with have loaded (but for a plugin that
 * supplies an extension point, below) and before it answers requests, and {@link #stop} once as it stops, before its
 * models are unloaded. A plugin whose {@code start} throws stops the server from starting, its message naming the
 * plugin.
 *
 * <p>A plugin the server's settings name for an {@link #identifier}, an {@link #accessPolicy} or a
 * {@link #usageRecorder} starts first, before the server's own start work (its saved pins restored, its models given
 * to start with loaded and warmed up), so that work is decided on and recorded by a plugin that has started: the
 * policy's plugin first, then the recorder's, then the identifier's; then the server's own work; then the other
 * plugins, in the order of their names. Such a plugin's {@code start} can use {@link PluginContext#fornax}, its calls
 * decided on as {@code (plugin NAME)} by the policy, but no model given to start with is loaded yet. The policy has
 * started by then, but for its own plugin's {@code start}, whose calls it is asked to decide on before that start has
 * returned, so a policy that isn't ready yet should refuse rather than allow. The records of calls made before the
 * recorder's plugin has started are given to it once it has. As the server stops, the records still waiting are given
 * before any plugin stops, and then every plugin's {@code stop} is called at once.
 */
public interface ServerPlugin {

    /**
     * Its name: from 1 to 64 lower-case letters, digits and hyphens, starting with a letter or a digit, and no other
     * plugin's on the server. The plugins file lists it under this name, which must match, and {@code /health} and the
     * server's log show it.
     */
    String name();

    /**
     * Its version, as {@code /health} shows it: by default the {@code Implementation-Version} of its jar's manifest,
     * or null when it has none.
     */
    default String version() {
        Package p = getClass().getPackage();
        return p == null ? null : p.getImplementationVersion();
    }

    /**
     * Starts it: a listener of its own, say, bound to {@link PluginContext#listenAddress}. Called once, on the server's
     * thread, which waits for it, in the order the class's Javadoc gives; long work belongs on threads of its own.
     * Throwing stops the server from starting. A server closed while it runs waits for it within the time it gives
     * {@link #stop}, and past that interrupts it.
     *
     * @param context what it is given of the server: its models ({@link PluginContext#fornax}), its own settings, a
     *                log, and the server's keys and request checks, for its own listener
     */
    void start(PluginContext context) throws Exception;

    /**
     * Where its own listener serves, once started, as {@code /health} shows it ({@code http://127.0.0.1:8095/});
     * null (the default) for a plugin with none. When {@link PluginContext#listenAddress}'s port is 0, its
     * {@link PluginContext#guard} checks a request's {@code Host} against this URL's port.
     */
    default URI url() { return null; }

    /**
     * Stops it: its listener closed, and its calls on the server's models ended. Called once as the server stops, before
     * the models are unloaded, if {@link #start} returned. The server waits for it 10 seconds at most (less when its
     * shutdown is bounded by less), then interrupts the thread calling it, logs the plugin as not stopped in time, and
     * goes on.
     */
    void stop() throws Exception;

    /**
     * Who requests are for ({@link Identifier}), in place of the server's API keys, where the server's settings name
     * this plugin for it ({@code caller = NAME} in the plugins file). Asked once, before {@link #start}, within
     * {@link AccessPolicy#TIME_LIMIT}.
     */
    default Optional<Identifier> identifier() { return Optional.empty(); }

    /** The rules on who may do what with which model ({@link AccessPolicy}), as {@link #identifier} ({@code decision = NAME}). */
    default Optional<AccessPolicy> accessPolicy() { return Optional.empty(); }

    /** Where the server's records go ({@link UsageRecorder}), as {@link #identifier} ({@code record = NAME}). */
    default Optional<UsageRecorder> usageRecorder() { return Optional.empty(); }
}
