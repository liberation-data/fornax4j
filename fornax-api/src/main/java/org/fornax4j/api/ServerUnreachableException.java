package org.fornax4j.api;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;

import javax.net.ssl.SSLHandshakeException;

/**
 * A Fornax4j Server that can't be reached ({@code can't connect to ...}), or was lost during a call ({@code lost the
 * connection to ...}: it hung up, a streamed chat ended before {@code data: [DONE]}, or it was waited for past one of
 * {@link FornaxConfig}'s bounds, which the message names). Nothing it said is in it: the
 * words are this client's, and the I/O failure is the cause. From every call on a server, a streamed chat's included,
 * and from {@link Fornax#open}, {@link Fornax#models}, {@link Fornax#load} and the other model routes, and
 * {@link Fornax#download}. Whether the work ran there isn't known: a call lost part-way may have.
 *
 * <p>It carries the server, as messages show it (without user info, a query or a fragment, which may hold a password).
 * An {@link UncheckedIOException}, as an unreachable server was before, so that code catching that still does. Once the
 * {@link Fornax} is closed, a call cut off by its close is the {@link IllegalStateException} that says so, not this.
 */
public class ServerUnreachableException extends UncheckedIOException {
    private static final long serialVersionUID = 1L;

    private final String server;
    private final boolean neverConnected;

    /**
     * @param server the server, as messages show it: never with user info, a query or a fragment
     * @param cause  why it couldn't be reached: a {@link ConnectException} (refused, or a host that doesn't resolve), an
     *               {@link HttpConnectTimeoutException} or an {@link SSLHandshakeException} for one that can't be
     *               connected to (one not connected within {@link FornaxConfig#connectTimeout}), anything else (a
     *               reply not begun within {@link FornaxConfig#requestTimeout}, or silent for its
     *               {@link FornaxConfig#readTimeout}, say) for one lost during the call
     */
    public ServerUnreachableException(String server, IOException cause) {
        super((neverConnected(cause) ? "can't connect to " : "lost the connection to ") + server
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage()), cause);
        this.server = server;
        this.neverConnected = neverConnected(cause);
    }

    /** The server that couldn't be reached, as messages show it: its API base ({@code http://gpu-box:8080/v1}). */
    public String server() { return server; }

    /**
     * Whether no connection to the server was ever made ({@code can't connect to ...}): refused, a host that doesn't
     * resolve, not connected within {@link FornaxConfig#connectTimeout}, or not past the TLS handshake. Then the
     * request was never sent, so no server acted on it, and sending it again (to the same server once it is back, or to
     * another) can't do its work twice; {@link Fornax#shared()} sends such a request once more itself, to the shared
     * server it joins again. False for a connection lost once made ({@code lost the connection to ...}), when the work
     * may have run there.
     */
    public boolean neverConnected() { return neverConnected; }

    /** A connection that was never made: refused, unresolved, timed out connecting, or not past the TLS handshake. */
    private static boolean neverConnected(IOException e) {
        return e instanceof ConnectException || e instanceof HttpConnectTimeoutException
                || e instanceof SSLHandshakeException;
    }
}
