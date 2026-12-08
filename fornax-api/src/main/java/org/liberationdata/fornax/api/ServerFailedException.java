package org.liberationdata.fornax.api;

/**
 * A Fornax4j Server answered with an error of its own that no more specific exception stands for: a status such as a
 * 500 or a 502, a 409 other than {@code insufficient_memory} and {@code model_not_loaded}, a 404
 * {@code download_route_off} (its download route turned off), or an error event in a streamed chat. Its words are the
 * server's ({@link #serverMessage}), as it gave them, and so is the failure: whether the work ran there is the server's
 * to say. From every call on a server, a streamed chat's included, and from {@link Fornax#open}, {@link Fornax#models},
 * {@link Fornax#load} and the other model routes, and {@link Fornax#download}.
 *
 * <p>Its message is the server, as messages show it, then the server's words ({@code http://gpu-box:8080/v1: ...}),
 * or the status where it gave none. It carries the server (without user info, a query or a fragment, which may hold a
 * password), the status, the error's {@code code} and the server's words, each by itself, so that a client tells the
 * server's words apart from this client's without reading the message. An {@link IllegalStateException}, as a server's
 * failure was before, so that code catching that still does.
 */
public class ServerFailedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /**
     * The status of an error event in a streamed chat ({@link #status}): the stream's own, as its response had begun,
     * with a 200, before the server failed.
     */
    public static final int IN_STREAM = 200;

    private final String server;
    private final int status;
    private final String code;
    private final String serverMessage;

    /**
     * @param server        the server, as messages show it: never with user info, a query or a fragment
     * @param status        the HTTP status it answered with, or {@link #IN_STREAM} for an error event in a stream
     * @param code          its error's {@code code}, or null where it gave none
     * @param serverMessage its error's {@code message}, as it gave it, or null where it gave none (a body that isn't
     *                      its JSON error: a proxy's page, or nothing)
     */
    public ServerFailedException(String server, int status, String code, String serverMessage) {
        super(server + ": " + (serverMessage != null ? serverMessage
                : status == IN_STREAM ? "an error mid-stream" : "HTTP " + status));
        this.server = server;
        this.status = status;
        this.code = code;
        this.serverMessage = serverMessage;
    }

    /** The server that failed, as messages show it: its API base ({@code http://gpu-box:8080/v1}). */
    public String server() { return server; }

    /**
     * The HTTP status it answered with ({@code 500}, {@code 502}, {@code 409}, ...), or {@link #IN_STREAM} (200) for an
     * error event in a streamed chat, whose response had begun before it failed.
     */
    public int status() { return status; }

    /** Its error's OpenAI-style {@code code} ({@code download_route_off}, say), or null where it gave none. */
    public String code() { return code; }

    /**
     * The server's own words for the failure, its error's {@code message} as it gave it, or null where it gave none (a
     * body that isn't its JSON error, such as a proxy's page, which is never repeated).
     */
    public String serverMessage() { return serverMessage; }
}
