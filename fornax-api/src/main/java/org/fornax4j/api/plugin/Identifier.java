package org.fornax4j.api.plugin;

/**
 * Who a request is for, in place of the server's API keys: supplied by a plugin ({@link ServerPlugin#identifier}) that
 * the server's settings name for it. Asked once per request, from its head alone. Returning null answers 401; throwing
 * {@link IdentificationRefusedException} answers its status and reason; anything else, or no answer within the
 * server's time limit, a 503 with a generic message. Called on many threads at once, each call on a thread of its
 * own; while 64 of them are still running, those past their time limit included, the next is a 503 without it.
 *
 * <p>Past the server's time limit ({@link AccessPolicy#TIME_LIMIT}), the call's thread is interrupted, and whatever it
 * returns or throws after that is ignored: the request fails with a 503, and its {@link Event} has no caller. A plugin
 * that keeps its own record of whom it identified should take each request's outcome from the {@link Event} its
 * {@link UsageRecorder} is given, not from its {@code identify} having returned. An identifier should respond to the
 * interrupt, as blocking calls that throw {@link InterruptedException} do, or by checking {@link Thread#interrupted()}
 * : a call still running holds one of its 64 places until it ends. An identifier that waits on something of its own (a
 * service it asks, a lock) should bound that wait below the limit, so that it answers in time.
 */
@FunctionalInterface
public interface Identifier {

    /**
     * Who {@code head}'s request is for; null for no one this server knows (a 401). A name in brackets, as the server
     * names its own work and the plugins' ({@link Caller}), is the server's own: one given is a 503.
     *
     * @throws IdentificationRefusedException to refuse the request with its own status, reason and challenge
     */
    Caller identify(RequestHead head) throws Exception;
}
