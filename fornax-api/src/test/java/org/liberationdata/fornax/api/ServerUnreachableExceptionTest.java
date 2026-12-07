package org.liberationdata.fornax.api;

import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;

import javax.net.ssl.SSLHandshakeException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** "Can't connect to" is for a server never reached (refused, unknown host, connect timeout, TLS handshake), "lost" for one reached. */
class ServerUnreachableExceptionTest {
    private static final String S = "http://gpu-box:8080/v1";

    @Test
    void aConnectionThatNeverWasIsNotOneLost() {
        assertEquals("can't connect to " + S + ": refused", new ServerUnreachableException(S, new ConnectException("refused")).getMessage());
        assertEquals("can't connect to " + S + ": HTTP connect timed out",
                new ServerUnreachableException(S, new HttpConnectTimeoutException("HTTP connect timed out")).getMessage());
        assertEquals("can't connect to " + S + ": no cipher",
                new ServerUnreachableException(S, new SSLHandshakeException("no cipher")).getMessage());
    }

    @Test
    void aConnectionThatWasIsLost() {
        assertEquals("lost the connection to " + S + ": request timed out",
                new ServerUnreachableException(S, new HttpTimeoutException("request timed out")).getMessage());
        assertEquals("lost the connection to " + S, new ServerUnreachableException(S, new EOFException()).getMessage());
    }
}
