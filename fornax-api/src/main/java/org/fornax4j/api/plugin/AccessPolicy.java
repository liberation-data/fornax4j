package org.fornax4j.api.plugin;

/**
 * An organisation's own rules on who may do what with which model: asked once per request, after the model's name is
 * resolved to the id the server lists it by, and before anything is loaded or downloaded. Every route goes through it,
 * a request that names no model (with the default model it gets), and the calls plugins make on the server's models.
 * Supplied by a plugin ({@link ServerPlugin#accessPolicy}) that the server's settings name for it; without one, every
 * action is allowed that the allowed-models list, if the server has one, allows.
 *
 * <p>The server fails closed: an action refused is answered 403 with the decision's reason, and one whose policy
 * throws, returns null, or doesn't answer within the server's time limit is answered 503 with a generic message. A
 * decision stands for the rest of its request: a stream under way isn't cut off by a rule changed meanwhile. Called on
 * many threads at once.
 */
@FunctionalInterface
public interface AccessPolicy {

    /** Whether {@code caller} may do {@code action} now. */
    Decision decide(Caller caller, Action action) throws Exception;
}
