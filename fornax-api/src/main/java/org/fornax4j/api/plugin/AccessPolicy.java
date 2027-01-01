package org.fornax4j.api.plugin;

import java.time.Duration;

/**
 * An organisation's own rules on who may do what with which model, supplied by a plugin ({@link ServerPlugin#accessPolicy})
 * that the server's settings name for it. Asked by the server's runtime once a model's name is resolved and before
 * anything is downloaded, loaded or read, for every request's models, the server's own work and the plugins' calls;
 * once per call ({@link Action#call}) for each action on each model. An action refused is answered 403 with the
 * decision's reason; a policy that throws, returns null or doesn't answer within the server's time limit fails the
 * request with a 503 and a generic message. Called on many threads at once, each call on a thread of its own; while 64
 * of them are still running, those past their time limit included, the next is a 503 without it.
 *
 * <p>Past the server's time limit ({@link #TIME_LIMIT}), the call's thread is interrupted, and whatever it returns or
 * throws after that is ignored: the request fails with a 503, even where its late answer is an allow. A plugin that
 * keeps its own record of what it allowed should take each call's outcome from the {@link Event} its
 * {@link UsageRecorder} is given, not from its {@code decide} having returned: {@link Event#asked} marks the actions
 * it was asked, and it isn't asked of a call once that call has ended, its event made (a 503 then). It matches
 * each decision to its event by {@link Action#call}, which is {@link Event#call}: one request can have several calls
 * under it deciding the same action. A policy
 * should respond to the
 * interrupt, as blocking calls that throw {@link InterruptedException} do, or by checking {@link Thread#interrupted()}
 * : a call still running holds one of its 64 places until it ends. A policy that waits on something of its own (a
 * service it asks, a lock) should bound that wait below the limit, so that it answers, allow or refuse, in time.
 *
 * <p>A policy that does better deciding many actions at once (a model listing's {@code info} on each model) can
 * implement {@link BatchAccessPolicy} instead: the server then asks it about them in one call, answered with one
 * decision for each, keyed by its action.
 */
@FunctionalInterface
public interface AccessPolicy {

    /**
     * How long the server waits for each call to a plugin's {@link Identifier}, {@link AccessPolicy} and
     * {@link UsageRecorder}, and for the plugin's {@link ServerPlugin#identifier}, {@link ServerPlugin#accessPolicy}
     * and {@link ServerPlugin#usageRecorder} as it starts.
     */
    Duration TIME_LIMIT = Duration.ofSeconds(5);

    /** Whether {@code caller} may do {@code action} now: never null. */
    Decision decide(Caller caller, Action action) throws Exception;
}
