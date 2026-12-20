package org.fornax4j.api.plugin;

/**
 * An organisation's own rules on who may do what with which model, supplied by a plugin ({@link ServerPlugin#accessPolicy})
 * that the server's settings name for it. Asked by the server's runtime once a model's name is resolved and before
 * anything is downloaded, loaded or read, for every request's models, the server's own work and the plugins' calls;
 * once per request for each action on each model. An action refused is answered 403 with the decision's reason; a
 * policy that throws, returns null or doesn't answer within the server's time limit fails the request with a 503 and
 * a generic message. Called on many threads at once, each call on a thread of its own; while 64 of them are still
 * running, those past their time limit included, the next is a 503 without it.
 *
 * <p>Past the server's time limit (5 seconds), the call's thread is interrupted, and whatever it returns or throws
 * after that is ignored: the request fails with a 503, even where its late answer is an allow. A plugin that keeps
 * its own record of what it allowed should take each request's outcome from the {@link Event} its
 * {@link UsageRecorder} is given, not from its {@code decide} having returned. A policy should respond to the
 * interrupt, as blocking calls that throw {@link InterruptedException} do, or by checking
 * {@link Thread#interrupted()}: a call still running holds one of its 64 places until it ends.
 */
@FunctionalInterface
public interface AccessPolicy {

    /** Whether {@code caller} may do {@code action} now: never null. */
    Decision decide(Caller caller, Action action) throws Exception;
}
