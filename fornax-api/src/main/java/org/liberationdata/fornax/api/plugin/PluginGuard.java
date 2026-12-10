package org.liberationdata.fornax.api.plugin;

/**
 * The server's request checks, for a plugin's own listener ({@link PluginContext#guard}): what the server's own routes
 * are held to, by the same code. Thread-safe. Give each header's value as the request has it, or null when it hasn't
 * the header; a request with the header twice is given as null, which the {@code Host} check refuses.
 */
public interface PluginGuard {

    /**
     * The whole check, as the server's own routes have it: the {@code Host} (on loopback, a loopback name or address
     * and the listener's port, which refuses DNS rebinding), the {@code Origin} (a request from a web page only from an
     * origin allowed with {@code --cors}, which gets CORS headers, on a refusal too), a preflight (an {@code OPTIONS}
     * with an {@code Origin}, which carries no credentials and is answered), and, when the server has API keys,
     * {@code authorization} as {@code Bearer <key>} for one of them.
     *
     * @param method        the request's method ({@code GET}, {@code OPTIONS}, ...)
     * @param authorization the {@code Authorization} header, or null
     */
    Admission admit(String method, String host, String origin, String authorization);

    /**
     * {@link #admit}'s checks but the key: for a plugin whose callers send their credential another way (a query
     * parameter, a first message), which it then checks with {@link PluginAuth#accepts}. A method of its own, so that
     * skipping the key check is always a choice made in the open, never a null header that happens to skip it.
     */
    Admission admitOrigin(String method, String host, String origin);
}
