package org.fornax4j.server;

import com.sun.net.httpserver.Headers;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * How a client that holds an API key tells this server from another process that has taken its port (a server that
 * crashed, and a port taken before the client noticed), so that it doesn't send that process its key and the user's
 * prompts. It is Desk's hosted-backend attestation, with Fornax4j's labels, keyed on each key's SHA-256: the digest
 * the keys file stores, so the server never needs the key itself.
 *
 * <p>The client sends {@code X-Desk-Challenge: <nonce>.<mac>}, a fresh nonce of 16 random bytes and
 * {@code HMAC-SHA256(K, "fornax-challenge.v1." + nonce)}, both unpadded base64url, K being {@code SHA-256(key)}. A
 * server that holds K answers with {@code X-Desk-Attestation: base64url(HMAC-SHA256(K, "fornax-attest.v1." + nonce))}
 * on every response to that request. The labels keep the two MACs apart, so an answer is never taken for a challenge,
 * and apart from Desk's own ({@code desk-challenge.v1.}, {@code desk-attest.v1.}), so a Desk secret's MACs mean
 * nothing here. The answer proves something only to a holder of a key; it lets no one in ({@link Guard} still needs the
 * bearer token), and anything wrong with the challenge gets no answer, never an error. The discovery file's token is
 * such a key too, keys or not ({@link Discovery#attesting}): fornax-api's {@code ServerDiscovery} challenges the server
 * a file names before it sends the token, and holds its own copy of these names and labels, as a client in another
 * language would.
 */
final class Attestation {
    private Attestation() {}

    /** The request header that carries the challenge: Desk's name, so a Desk host and other clients share one scheme. */
    static final String CHALLENGE = "X-Desk-Challenge";
    /** The response header that carries the answer. */
    static final String ANSWER = "X-Desk-Attestation";
    static final String CHALLENGE_LABEL = "fornax-challenge.v1.";
    static final String ANSWER_LABEL = "fornax-attest.v1.";

    /**
     * A challenge: a nonce of 16 bytes (22 base64url characters) and a 32-byte mac (43), unpadded. The shape is checked
     * before any MAC is computed, so what is MACed is always the label and 22 ASCII characters; the JDK has already
     * trimmed the value's surrounding spaces, and nothing else is forgiven.
     */
    private static final Pattern SHAPE = Pattern.compile("([A-Za-z0-9_-]{22})\\.([A-Za-z0-9_-]{43})");

    /**
     * The answer to the request's challenge from one of {@code keys}, or null: for no challenge, more than one (each
     * might name a different nonce, and the client couldn't tell which was answered), one of the wrong shape, or one
     * no key made ({@link KeySet#attest}).
     */
    static String answer(Headers request, KeySet keys) {
        List<String> all = request.get(CHALLENGE);
        if (all == null || all.size() != 1) return null;
        Matcher m = SHAPE.matcher(all.get(0));
        if (!m.matches()) return null;
        return keys.attest(m.group(1), m.group(2).getBytes(StandardCharsets.US_ASCII));
    }

    /** A new HMAC-SHA256, which {@link #mac} keys afresh for each key. */
    static Mac hmac() {
        try { return Mac.getInstance("HmacSHA256"); }
        catch (GeneralSecurityException e) { throw new IllegalStateException("this JDK has no HmacSHA256", e); }   // all must
    }

    /** {@code base64url(HMAC-SHA256(key, label + nonce))}, unpadded, as ASCII: the form both MACs are compared and sent in. */
    static byte[] mac(Mac hmac, byte[] key, String label, String nonce) {
        try { hmac.init(new SecretKeySpec(key, "HmacSHA256")); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }   // a 32-byte key is always a valid one
        byte[] raw = hmac.doFinal((label + nonce).getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encode(raw);
    }
}
