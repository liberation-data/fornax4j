package org.fornax4j.api.plugin;

/**
 * An organisation's own rules on who may do what with which model: asked after the model's name is resolved to the id
 * the server lists it by, and before anything is loaded or downloaded. Every route goes through it, a request that
 * names no model (with the default model it gets), the calls plugins make on the server's models (each with the
 * plugin's name as its {@link Action#via}), and the server's own work: its saved pins restored at start, and an
 * embedding app's {@code FornaxServer.fornax()} outside a request, as caller {@code (server)}. Supplied by a plugin
 * ({@link ServerPlugin#accessPolicy}) that the server's settings name for it; without one, every action is allowed
 * that the allowed-models list, if the server has one, allows.
 *
 * <p>The server fails closed: an action refused is answered 403 with the decision's reason, and one whose policy
 * throws, returns null, or doesn't answer within the server's time limit is answered 503 with a generic message. A
 * request's action is decided once and stands for the rest of its request: a stream under way isn't cut off by a rule
 * changed meanwhile. A plugin's calls, on its own or for a caller ({@link PluginContext#onBehalfOf}), are decided at
 * each call. Called on many threads at once.
 *
 * <p>The SHA-256 an action carries ({@link Action#sha256}) is the file's as it was decided; the server loads it after.
 * Whoever may write the server's model files can change what runs between the two, and is trusted as the server is.
 */
@FunctionalInterface
public interface AccessPolicy {

    /** Whether {@code caller} may do {@code action} now. */
    Decision decide(Caller caller, Action action) throws Exception;
}
