package org.liberationdata.fornax.api;

/**
 * A Fornax4j Server doesn't take, or doesn't say, what was asked of it ({@link Fornax#idleTimeout}), and shows it by
 * leaving it out of its {@code GET /health}: a server older than the feature. Thrown before anything is sent, where the server would otherwise take the request and
 * quietly drop what it doesn't know, as one from before context sizes loads the model at its own {@code --ctx} and
 * answers 200 to {@link Fornax#load(String, int)}. The same call without the feature goes through, as does this one
 * against a newer server; a client asks first where it can ({@link Fornax#takesContextSizes},
 * {@link Fornax#reportsIdleTimeout}), so as not to offer it.
 *
 * <p>Live transcription ({@link Transcriber#listen}) is refused the same way, before anything is sent: no server has it
 * yet, so none says it. A decision ({@link Decider#decide}) is refused once a server without its route has answered
 * {@code POST /v1/decide} with a 404, though the model was listed as deciding: nothing was decided or loaded there. (A
 * server from before deciding lists no {@code decide}, so its models are refused as any missing trait is.)
 *
 * <p>It carries the server, as messages show it (without user info, a query or a fragment), and the {@code /health}
 * field it is missing. An {@link IllegalStateException}: the server's version, not the caller's argument, is why.
 */
public class UnsupportedByServerException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final String server;
    private final String feature;

    /**
     * @param server  the server, as messages show it: never with user info, a query or a fragment
     * @param feature the {@code /health} field that says a server has the feature, which this one doesn't say
     *                ({@code context_sizes}, {@code idle_minutes}), or {@code listen} for live transcription, or
     *                {@code decide} for a decision
     */
    public UnsupportedByServerException(String message, String server, String feature) {
        super(message);
        this.server = server;
        this.feature = feature;
    }

    /** The server, as messages show it: its API base ({@code http://gpu-box:8080/v1}). */
    public String server() { return server; }

    /**
     * The {@code /health} field the server doesn't say: {@code context_sizes} for a load, pin or estimate's size,
     * {@code idle_minutes} for {@link Fornax#idleTimeout}; {@code listen} for {@link Transcriber#listen}, which no
     * server has yet; {@code decide} for {@link Decider#decide}, from a server without {@code POST /v1/decide}.
     */
    public String feature() { return feature; }
}
