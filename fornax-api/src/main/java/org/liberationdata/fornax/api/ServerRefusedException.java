package org.liberationdata.fornax.api;

/**
 * A Fornax4j Server refused the request as unauthorised (a 401: no key where one is needed, or one it doesn't take,
 * mistyped or revoked) or forbidden (a 403: the server's own for a wrong Host or a web page's origin, or a proxy's in
 * front of it). Nothing ran. The same request with the same key is refused again, so it isn't tried again: give the
 * client the right key ({@code fornax.api.key} for {@code fornax.server}, {@code fornax.model.<id>.api.key} for a
 * model's own server). From every call on a server, a streamed chat's included, and from {@link Fornax#open},
 * {@link Fornax#models}, {@link Fornax#load} and the other model routes, and {@link Fornax#download}.
 *
 * <p>It carries the server, as messages show it (without user info, a query or a fragment, which may hold a password),
 * and the status; never the key, and never the server's reply, whose words are the server's and not this client's. An
 * {@link IllegalStateException}, as a refused key was before, so that code catching that still does.
 */
public class ServerRefusedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final String server;
    private final int status;

    /**
     * @param server the server, as messages show it: never with user info, a query or a fragment
     * @param status the HTTP status it answered with: 401 or 403
     */
    public ServerRefusedException(String server, int status) {
        super(server + " refused the request (HTTP " + status + "): check its key "
                + "(fornax.api.key for fornax.server, fornax.model.<id>.api.key for a model's own server)");
        this.server = server;
        this.status = status;
    }

    /** The server that refused the key, as messages show it: its API base ({@code http://gpu-box:8080/v1}). */
    public String server() { return server; }

    /** The HTTP status it answered with: 401 (no key, or one it doesn't take) or 403 (forbidden). */
    public int status() { return status; }
}
