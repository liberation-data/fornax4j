package org.fornax4j.server;

import com.sun.net.httpserver.Headers;
import org.fornax4j.http.Loopback;
import org.fornax4j.internal.CallScope;

import java.security.SecureRandom;
import java.util.HexFormat;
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
 *
 * <p>A request that passes the Host and Origin checks, to a server with keys it can read (or, without keys, one
 * that wrote a discovery file, with its token), also has its challenge answered ({@link Attestation}), whatever its
 * bearer token: the answer lets no one in, and a client that holds a key can then check this is its server before it
 * sends the key, with a first request that carries the challenge alone (refused, 401, and answered). A revoked key's
 * challenge gets no answer, its hash being gone. While the keys file can't be read, a server that wrote a discovery
 * file still answers with its token, on the 503 too: so a shared server's client, whose work there it checks by the
 * token on each reply, sees its own server refusing for a moment, not another server, and keeps the work. One
 * refused for its Host or Origin gets no answer, as Desk's rule has it: it was meant for some other server, or sent
 * by a page.
 */
final class Guard {
    private static final Pattern HEADER_LIST = Pattern.compile("[A-Za-z0-9-]+(\\s*,\\s*[A-Za-z0-9-]+)*");

    private final boolean checkHost;
    private final Set<String> origins;   // "*" allows any
    private final Supplier<KeySet> keys;   // null for none; gives null while the keys file can't be read
    /**
     * The discovery token's key, which answers a challenge though it admits nothing: without keys, always; with keys,
     * while they can't be read. Null for a server that wrote no discovery file.
     */
    private final KeySet attesting;

    /** Mixed into each caller's key, so that what stands for a key in memory is this process's alone. */
    private static final byte[] CALLER_SALT = new byte[32];
    static { new SecureRandom().nextBytes(CALLER_SALT); }

    /**
     * A request's admission: why it is refused (null when it isn't), the name of the key it carried (null for none), the
     * answer to its challenge ({@link Attestation#ANSWER}'s value; null for none), which every response to it carries,
     * a refusal too; and who it is for ({@link #caller(String)}), which the server binds for its work
     * ({@link CallScope}): null for none, on a server without keys, whose callers are one.
     */
    record Verdict(ApiError refusal, String key, String answer, CallScope.Key caller) {
        static final Verdict IN = new Verdict(null, null, null);

        Verdict(ApiError refusal, String key, String answer) { this(refusal, key, answer, null); }

        /** Whether it was refused for its key (not its Host, Origin or an unreadable keys file): logged with its address. */
        boolean badKey() { return refusal != null && "invalid_api_key".equals(refusal.code); }
    }

    /**
     * @param checkHost whether the Host must be a loopback name and the port (the server is bound to loopback)
     * @param origins   the origins a browser may call from ({@code https://app.example}), or {@code *} for any
     * @param keys      the keys every request must carry one of as a bearer token, as each request is checked (null
     *                  for none: anyone may call; a supplier that gives null refuses every request with a 503)
     */
    Guard(boolean checkHost, Set<String> origins, Supplier<KeySet> keys) { this(checkHost, origins, keys, null); }

    /**
     * {@link #Guard(boolean, Set, Supplier)}, and {@code attesting}'s keys to answer a challenge with where
     * {@code keys} can't (null for none): a server without keys lets every request in, but one that wrote a discovery
     * file still proves to a client that it holds the file's token ({@link Discovery#attesting}); and one with keys
     * proves it while its keys file can't be read, its refusals included. Admission and attestation are kept apart, so
     * answering a challenge never makes the token required, nor lets anyone in. With keys it can read, they answer
     * (the token among them, on a server that wrote a discovery file).
     */
    Guard(boolean checkHost, Set<String> origins, Supplier<KeySet> keys, KeySet attesting) {
        this.checkHost = checkHost;
        this.origins = Set.copyOf(origins);
        this.keys = keys;
        this.attesting = attesting;
    }

    /**
     * Whether the request may go on, its key's name, and the answer to its challenge. {@code port} is the server's own;
     * {@code preflight}: a CORS preflight. The challenge is checked against the same keys as the bearer token, read
     * once, so a reload between the two can't answer from one set and admit from another.
     */
    Verdict check(Headers h, int port, boolean preflight) {
        Verdict where = hostAndOrigin(h, port);
        if (where != null) return where;
        if (keys == null) return attesting == null ? Verdict.IN : new Verdict(null, null, Attestation.answer(h, attesting));
        KeySet set = keys.get();
        // keys it can't read: every request but a preflight refused, answered with the discovery token alone, if any,
        // so a client of the shared server takes the 503 for its own server's, a passing fault, not another server's
        if (set == null) {
            String answer = attesting == null ? null : Attestation.answer(h, attesting);
            if (preflight) return answer == null ? Verdict.IN : new Verdict(null, null, answer);
            return new Verdict(new ApiError(503, "server_error", "the server's API keys couldn't be read", null, null),
                    null, answer);
        }
        String answer = Attestation.answer(h, set);
        if (preflight) return new Verdict(null, null, answer);   // a preflight carries no credentials, so needs none
        String auth = h.getFirst("Authorization");
        // no header, or not a bearer one, is the empty token, checked the same way (and matching nothing)
        String token = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).strip() : "";
        String name = set.match(token);
        if (name == null)
            return new Verdict(new ApiError(401, "invalid_request_error", "a valid API key is required (Authorization: Bearer <key>)",
                    null, "invalid_api_key"), null, answer);
        return new Verdict(null, name, answer, caller(token));
    }

    /**
     * The caller a key admitted is, for work kept by caller (a chat's kept prompt start, #1130): the same for the same
     * key for the life of the process, whatever name it goes by; another for another key, so a name revoked and given
     * again with a new key is a new caller. Made from the key's SHA-256 mixed with this process's own salt, and opaque.
     */
    static CallScope.Key caller(String token) {
        byte[] d = ApiKeys.digest(token);
        byte[] salted = new byte[CALLER_SALT.length + d.length];
        System.arraycopy(CALLER_SALT, 0, salted, 0, CALLER_SALT.length);
        System.arraycopy(d, 0, salted, CALLER_SALT.length, d.length);
        return CallScope.of("api-key", HexFormat.of().formatHex(ApiKeys.digest(salted)));
    }

    /**
     * {@link #check} without the key: its Host and Origin checks, and its answer to a challenge, for a server whose
     * callers a plugin identifies in place of its keys ({@link Access#identifies}). A key the request carries lets it in
     * no more than none does, and keys that can't be read refuse nothing here: the plugin decides who may call.
     */
    Verdict checkUnkeyed(Headers h, int port) {
        Verdict where = hostAndOrigin(h, port);
        if (where != null) return where;
        KeySet read = keys != null ? keys.get() : null, set = read != null ? read : attesting;
        return set == null ? Verdict.IN : new Verdict(null, null, Attestation.answer(h, set));
    }

    /** The refusal of a request for its Host or its Origin, or null when both may call. */
    private Verdict hostAndOrigin(Headers h, int port) {
        if (checkHost) {
            List<String> hosts = h.get("Host");
            if (hosts == null || hosts.size() != 1 || !Loopback.host(hosts.get(0), port))
                return new Verdict(forbidden("this server only answers requests to its own loopback address (wrong Host)"),
                        null, null);
        }
        if (h.containsKey("Origin") && allowedOrigin(h) == null)
            return new Verdict(forbidden("requests from web pages are refused unless their origin is allowed "
                    + "(start the server with --cors ORIGIN)"), null, null);
        return null;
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
        response.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");   // DELETE: a model's /pin and /download
        String asked = request.getFirst("Access-Control-Request-Headers");
        response.set("Access-Control-Allow-Headers", asked != null && HEADER_LIST.matcher(asked.strip()).matches()
                ? asked.strip() : "Authorization, Content-Type");
        response.set("Access-Control-Max-Age", "600");
    }

    private static ApiError forbidden(String message) {
        return new ApiError(403, "permission_error", message, null, "forbidden");
    }
}
