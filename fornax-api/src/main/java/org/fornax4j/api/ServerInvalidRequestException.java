package org.fornax4j.api;

/**
 * A Fornax4j Server refused a request as invalid, and no more specific exception stands for the refusal: a 400 or a
 * 404 other than those below, an error event of type {@code invalid_request_error} in a streamed reply, or a failed
 * video job's {@code invalid_request} (a first frame that doesn't decode, say). Nothing was made, but what a stream
 * gave before its error event. The words are the server's, not this client's, so that a client passing them on
 * (Studio, to its own caller) can say whose they are.
 *
 * <p>A 400 or a 404 is not always this type. A 404 {@code model_not_found} is {@link UnknownModelException}, a 400 on
 * {@code model} {@link ModelRefusedException}, a 400 {@code context_too_large} or {@code context_length_unsupported}
 * {@link ContextLengthException}, a 400 {@code context_length_exceeded} {@link ContextFullException}, a 404
 * {@code download_route_off} {@link ServerFailedException}, and a 404 for a video job the server no longer has a
 * {@link java.util.concurrent.CancellationException}. Those are thrown in-process too, so they don't extend this.
 *
 * <p>Its message is the server's words, as it gave them, or where it gave none the status ({@code HTTP 400}), an
 * error event's {@code an error mid-stream} or a video job's {@code the clip failed on} and the server, as a plain
 * {@link IllegalArgumentException}'s was before. It carries the server (without user info, a query or a fragment,
 * which may hold a password), the status, the error's {@code code} and the server's words, each by itself. An
 * {@link IllegalArgumentException}, as the server's refusal was before, so that code catching that still does.
 */
public class ServerInvalidRequestException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final String server;
    private final int status;
    private final String code;
    private final String serverMessage;

    /**
     * @param server        the server, as messages show it: never with user info, a query or a fragment
     * @param status        the HTTP status it answered with (400 or 404), or {@link ServerFailedException#IN_STREAM}
     *                      for a refusal inside a reply that had begun with a 200: a stream's error event, a video
     *                      job's error
     * @param code          its error's {@code code}, or null where it gave none
     * @param serverMessage its error's {@code message}, as it gave it, or null where it gave none (a body that isn't
     *                      its JSON error: a proxy's page, or nothing)
     */
    public ServerInvalidRequestException(String server, int status, String code, String serverMessage) {
        this(serverMessage != null ? serverMessage
                : status == ServerFailedException.IN_STREAM ? "an error mid-stream" : "HTTP " + status,
                server, status, code, serverMessage);
    }

    /** With a message of fornax-api's own where the server gave no words: a video job's, which names the server. */
    ServerInvalidRequestException(String message, String server, int status, String code, String serverMessage) {
        super(message);
        this.server = server;
        this.status = status;
        this.code = code;
        this.serverMessage = serverMessage;
    }

    /** The server that refused the request, as messages show it: its API base ({@code http://gpu-box:8080/v1}). */
    public String server() { return server; }

    /** The HTTP status it answered with, 400 or 404, or {@link ServerFailedException#IN_STREAM} for one in a reply. */
    public int status() { return status; }

    /** Its error's {@code code} ({@code invalid_request}, say), or null where it gave none. */
    public String code() { return code; }

    /** Its error's {@code message}, as the server gave it, or null where it gave none. */
    public String serverMessage() { return serverMessage; }
}
