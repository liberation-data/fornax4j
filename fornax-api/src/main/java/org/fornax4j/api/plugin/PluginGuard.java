package org.fornax4j.api.plugin;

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
     * {@code authorization} as {@code Bearer <key>} for one of them. Where the server's settings name an
     * {@link Identifier}, that identifies the caller in place of the keys, from these headers alone, and a request
     * admitted carries the caller it gave ({@link Admission#caller}). Without one, this method gives no caller, as
     * before: give {@link #admit(RequestHead)} the whole head instead, to have the caller the keys name, and so an
     * identifier that reads more than these headers sees them.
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

    /**
     * {@link #admit}'s checks on the whole of a request's head, which also say who is asking
     * ({@link Admission#caller}): by the server's API keys, or, where the server's settings name an
     * {@link Identifier}, by it, as the server's own routes identify their callers. So a plugin's own listener is held
     * to the same identification as the server's routes. A request admitted carries its caller; a plugin runs the calls
     * it makes for it on the server's models as that caller ({@link PluginContext#onBehalfOf}), so that the server's
     * access rules and records see who asked.
     *
     * <p>By default, for a server older than this method, {@link #admit(String, String, String, String)} on the head's
     * {@code Host}, {@code Origin} and {@code Authorization}, with no caller.
     */
    default Admission admit(RequestHead head) {
        return admit(head.method(), head.header("host"), head.header("origin"), head.header("authorization"));
    }
}
