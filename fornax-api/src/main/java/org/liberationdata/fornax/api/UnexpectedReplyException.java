package org.liberationdata.fornax.api;

/**
 * A Fornax4j Server answered, with a success, something that isn't what was asked for: a reply that isn't JSON, a
 * streamed chat's event that isn't, a model route's reply that isn't a model, a list that isn't a list of models, a
 * chat completion without a choice, embeddings other than one vector for each text, a transcription without its text
 * or whose words aren't words with their times, images other than the {@code n} asked for or one that isn't a base64
 * PNG, or speech that isn't a WAV. Not an answer, so it is the server's fault rather than an empty or partial one; but
 * the words are this client's, saying what it got, never the server's (a reply such as a web page from something else
 * at that address is never repeated whole). From every call on a server, a streamed chat's included, and from {@link Fornax#open},
 * {@link Fornax#models}, {@link Fornax#load} and the other model routes, and {@link Fornax#download}.
 *
 * <p>Its message is the server, as messages show it, then what it answered with ({@code http://gpu-box:8080/v1
 * answered with something that isn't JSON: ...}). It carries the server (without user info, a query or a fragment,
 * which may hold a password). An {@link IllegalStateException}, as such a reply was before, so that code catching that
 * still does.
 */
public class UnexpectedReplyException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final String server;

    /**
     * @param server the server, as messages show it: never with user info, a query or a fragment
     * @param what   what it answered with, in this client's words ({@code answered with something that isn't JSON})
     */
    public UnexpectedReplyException(String server, String what) {
        super(server + " " + what);
        this.server = server;
    }

    /** The server that answered so, as messages show it: its API base ({@code http://gpu-box:8080/v1}). */
    public String server() { return server; }
}
