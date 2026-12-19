package org.fornax4j.api.plugin;

/**
 * Identifies the caller behind a request, in place of the server's API keys: an organisation's own sign-in, such as
 * a token from its identity service. Supplied by a plugin ({@link ServerPlugin#identifier}) that the server's settings
 * name for it; the server asks it once per request, after its Host and Origin checks and before it reads the body.
 *
 * <p>The server fails closed: a request whose identifier returns null is refused (401) with a generic message; one
 * whose identifier throws {@link IdentificationRefusedException} is refused as it says (401 or 403, its reason, and its
 * {@code WWW-Authenticate} challenge if any); and one whose identifier throws anything else or doesn't answer within the
 * server's time limit is refused (503) with a generic message. With an
 * identifier, the server's own API keys aren't checked on its routes: the identifier decides, and may check a key
 * itself ({@link PluginAuth#accepts}). Called on many threads at once.
 */
@FunctionalInterface
public interface Identifier {

    /**
     * Who sent the request, or null for no one it knows.
     *
     * @param head the request's method, path, headers and client address; nothing of its body
     */
    Caller identify(RequestHead head) throws Exception;
}
