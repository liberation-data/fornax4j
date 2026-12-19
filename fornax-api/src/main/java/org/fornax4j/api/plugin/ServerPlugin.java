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
 * <p>The server calls {@link #start} once, after its models given to start with have loaded and before it answers
 * requests, and {@link #stop} once as it stops, before its models are unloaded. A plugin whose {@code start} throws
 * stops the server from starting, its message naming the plugin.
 *
 * <p>A plugin may also supply the server's extension points for an organisation's own access rules and records: who
 * is asking ({@link #identifier}), whether they may ({@link #accessPolicy}), what was done ({@link #usageRecorder}) and
 * which models may run ({@link #allowedModels}). A plugin supplies one only where the server's settings name it for
 * that point (the plugins file's {@code caller}, {@code decision}, {@code record} and {@code allowed-models} lines, or
 * the server builder's), so loading a plugin never changes who may call the server; and a named plugin that doesn't
 * supply its point stops the server from starting. Each is asked for once, as the server loads its plugins, before
 * {@link #start}. The server may call it as soon as its plugins start, before this plugin's own {@code start} has
 * returned: for a call another plugin makes on the server's models ({@link PluginContext#fornax}), or a request to its
 * listener, as plugins start in the order of their names. One not ready to answer may throw: the server fails closed.
 *
 * <p><b>A loaded plugin is trusted.</b> It runs in the server's process with the server's rights, so load only plugins
 * you would trust with the server itself. The server takes any {@link Caller} a plugin gives
 * {@link PluginContext#onBehalfOf} as it is; what its access rules can see is that the call came through the plugin
 * ({@link Action#via}).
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
     * thread, which waits for it; long work belongs on threads of its own. Throwing stops the server from starting.
     * A server closed while it runs waits for it within the time it gives {@link #stop}, and past that interrupts it.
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
     * Who is asking, in place of the server's API keys ({@link Identifier}), where the server's settings name this
     * plugin for it ({@code caller = NAME}); empty (the default) for none.
     */
    default Optional<Identifier> identifier() { return Optional.empty(); }

    /**
     * The organisation's rules on who may do what with which model ({@link AccessPolicy}), where the server's settings
     * name this plugin for them ({@code decision = NAME}); empty (the default) for none.
     */
    default Optional<AccessPolicy> accessPolicy() { return Optional.empty(); }

    /**
     * The organisation's record of what was used ({@link UsageRecorder}), where the server's settings name this plugin
     * for it ({@code record = NAME}); empty (the default) for none.
     */
    default Optional<UsageRecorder> usageRecorder() { return Optional.empty(); }

    /**
     * The models the server may run ({@link AllowedModels}), where the server's settings name this plugin for them
     * ({@code allowed-models = NAME}); empty (the default) for none.
     */
    default Optional<AllowedModels> allowedModels() { return Optional.empty(); }
}
