package org.fornax4j.api.plugin;

import java.util.Map;
import java.util.Objects;

/**
 * What {@link PluginGuard} says of a request.
 *
 * @param refusal   why it is refused, or null when it may go on
 * @param headers   the CORS headers to add to the response, on a refusal too (so the page that sent it can read why);
 *                  empty for a request from no allowed web page. A refusal by an identifier that gave a challenge
 *                  ({@link IdentificationRefusedException#challenge}) has it here too, as {@code WWW-Authenticate}
 * @param preflight whether it is a CORS preflight that may go on, which the plugin answers with 204 and
 *                  {@code headers}, and nothing else
 * @param caller    who is asking, for a request admitted by {@link PluginGuard#admit(RequestHead)}; null for one
 *                  refused, for a preflight, and from the guard's other methods
 */
public record Admission(Refusal refusal, Map<String, String> headers, boolean preflight, Caller caller) {

    /**
     * A refusal: the HTTP status to answer with (401, 403 or 503), a short code ({@code invalid_api_key},
     * {@code forbidden}, {@code server_error}) and a message to send. Generic: it never repeats what was sent.
     */
    public record Refusal(int status, String code, String message) {
        public Refusal {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }

    public Admission {
        headers = Map.copyOf(Objects.requireNonNull(headers, "headers"));
        if (refusal != null && preflight) throw new IllegalArgumentException("a refused request isn't a preflight to answer");
        if (caller != null && (refusal != null || preflight))
            throw new IllegalArgumentException("only a request admitted, not a preflight, has a caller");
    }

    /** An admission with no caller, as {@link PluginGuard#admit(String, String, String, String)} gives it. */
    public Admission(Refusal refusal, Map<String, String> headers, boolean preflight) {
        this(refusal, headers, preflight, null);
    }

    /** Whether the request may go on. */
    public boolean admitted() { return refusal == null; }
}
