package org.liberationdata.fornax.server;

import com.sun.net.httpserver.Headers;
import org.liberationdata.fornax.http.Loopback;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Who may call the server. Listening on loopback alone doesn't keep out the web pages open in the user's browser: a
 * page can send a "simple" POST to 127.0.0.1 with no CORS preflight, and DNS rebinding gets round the same-origin
 * check. So, as Fornax Studio's server does:
 * <ul>
 *   <li>on a loopback address, a request whose {@code Host} isn't a loopback name or address (localhost, [::1],
 *       127.x.y.z) and this server's port is
 *       refused (a rebound name); bound to another address, the server is meant to be reached by other names, and
 *       the API key is what keeps callers out</li>
 *   <li>a request with an {@code Origin} (a browser sends one with every cross-origin request, and with every POST) is
 *       refused unless the origin is one allowed with {@code --cors}; an allowed one gets CORS headers (on a refusal too,
 *       so its page can read why), and its preflight an answer</li>
 *   <li>with API keys ({@link FornaxServer.Builder#apiKey}, {@link FornaxServer.Builder#keysFile}), a request
 *       without {@code Authorization: Bearer <key>} for one of them is refused ({@link KeySet#match}: hashed, and
 *       compared in constant time); a preflight carries no credentials, so it needs none. While the keys file can't
 *       be read, every request is refused (503) rather than let in</li>
 * </ul>
 * The reasons are generic, and never repeat what was sent.
 */
final class Guard {
    private static final Pattern HEADER_LIST = Pattern.compile("[A-Za-z0-9-]+(\\s*,\\s*[A-Za-z0-9-]+)*");

    private final boolean checkHost;
    private final Set<String> origins;   // "*" allows any
    private final Supplier<KeySet> keys;   // null for none; gives null while the keys file can't be read

    /** A request's admission: why it is refused (null when it isn't), and the name of the key it carried (null for none). */
    record Verdict(ApiError refusal, String key) {
        static final Verdict IN = new Verdict(null, null);

        /** Whether it was refused for its key (not its Host, Origin or an unreadable keys file): logged with its address. */
        boolean badKey() { return refusal != null && "invalid_api_key".equals(refusal.code); }
    }

    /**
     * @param checkHost whether the Host must be a loopback name and the port (the server is bound to loopback)
     * @param origins   the origins a browser may call from ({@code https://app.example}), or {@code *} for any
     * @param keys      the keys every request must carry one of as a bearer token, as each request is checked (null
     *                  for none: anyone may call; a supplier that gives null refuses every request with a 503)
     */
    Guard(boolean checkHost, Set<String> origins, Supplier<KeySet> keys) {
        this.checkHost = checkHost;
        this.origins = Set.copyOf(origins);
        this.keys = keys;
    }

    /** Whether the request may go on, and its key's name. {@code port} is the server's own; {@code preflight}: a CORS preflight. */
    Verdict check(Headers h, int port, boolean preflight) {
        if (checkHost) {
            List<String> hosts = h.get("Host");
            if (hosts == null || hosts.size() != 1 || !Loopback.host(hosts.get(0), port))
                return new Verdict(forbidden("this server only answers requests to its own loopback address (wrong Host)"), null);
        }
        if (h.containsKey("Origin") && allowedOrigin(h) == null)
            return new Verdict(forbidden("requests from web pages are refused unless their origin is allowed "
                    + "(start the server with --cors ORIGIN)"), null);
        if (keys == null || preflight) return Verdict.IN;
        KeySet set = keys.get();
        if (set == null)
            return new Verdict(new ApiError(503, "server_error", "the server's API keys couldn't be read", null, null), null);
        String auth = h.getFirst("Authorization");
        // no header, or not a bearer one, is the empty token, checked the same way (and matching nothing)
        String token = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).strip() : "";
        String name = set.match(token);
        if (name == null)
            return new Verdict(new ApiError(401, "invalid_request_error", "a valid API key is required (Authorization: Bearer <key>)",
                    null, "invalid_api_key"), null);
        return new Verdict(null, name);
    }

    /** The request's Origin when it may call (one Origin, allowed), else null. */
    String allowedOrigin(Headers h) {
        List<String> all = h.get("Origin");
        if (all == null || all.size() != 1) return null;
        String origin = all.get(0).strip();
        if (origin.isEmpty()) return null;
        return origins.contains("*") || origins.contains(origin) ? origin : null;
    }

    /** The CORS headers for a request from an allowed origin; for a preflight, what it may send too. */
    void cors(Headers request, Headers response, boolean preflight) {
        String origin = allowedOrigin(request);
        if (origin == null) return;
        response.set("Access-Control-Allow-Origin", origin);
        response.add("Vary", "Origin");
        if (!preflight) return;
        response.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        String asked = request.getFirst("Access-Control-Request-Headers");
        response.set("Access-Control-Allow-Headers", asked != null && HEADER_LIST.matcher(asked.strip()).matches()
                ? asked.strip() : "Authorization, Content-Type");
        response.set("Access-Control-Max-Age", "600");
    }

    private static ApiError forbidden(String message) {
        return new ApiError(403, "permission_error", message, null, "forbidden");
    }
}
