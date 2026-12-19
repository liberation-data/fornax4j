package org.fornax4j.api.plugin;

/**
 * Who a request is for, in place of the server's API keys: supplied by a plugin ({@link ServerPlugin#identifier}) that
 * the server's settings name for it. Asked once per request, from its head alone. Returning null answers 401; throwing
 * {@link IdentificationRefusedException} answers its status and reason; anything else, or no answer within the
 * server's time limit, a 503 with a generic message. Called on many threads at once.
 */
@FunctionalInterface
public interface Identifier {

    Caller identify(RequestHead head) throws Exception;
}
