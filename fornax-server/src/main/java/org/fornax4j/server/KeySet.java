package org.fornax4j.server;

import org.fornax4j.api.Priority;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Mac;

/**
 * The keys a server takes, as names and SHA-256 digests (never the keys themselves): {@link FornaxServer.Builder#apiKey}'s
 * as {@value ApiKeys#DEFAULT_NAME}, and a keys file's ({@link ApiKeys}), each with the class its requests run at when
 * they ask for none (null for none). Immutable, so a request reads one whole set while a reload makes the next.
 */
final class KeySet {
    /** The empty string's SHA-256: a key anyone can compute, so it neither lets a request in nor answers a challenge. */
    private static final byte[] EMPTY = ApiKeys.digest("");

    private final String[] names;
    private final byte[][] digests;
    private final Priority[] priorities;

    private KeySet(List<String> names, List<byte[]> digests, List<Priority> priorities) {
        this.names = names.toArray(String[]::new);
        this.digests = digests.toArray(byte[][]::new);
        this.priorities = priorities.toArray(Priority[]::new);
    }

    /** {@code defaultDigest} (null for none) as {@value ApiKeys#DEFAULT_NAME}, then the file's keys in its order. */
    static KeySet of(byte[] defaultDigest, List<ApiKeys.Line> lines) {
        List<String> names = new ArrayList<>();
        List<byte[]> digests = new ArrayList<>();
        List<Priority> priorities = new ArrayList<>();   // ArrayList: it holds nulls
        if (defaultDigest != null) { names.add(ApiKeys.DEFAULT_NAME); digests.add(defaultDigest.clone()); priorities.add(null); }
        for (ApiKeys.Line l : lines)
            if (l.name() != null) { names.add(l.name()); digests.add(l.digest().clone()); priorities.add(l.priority()); }
        return new KeySet(names, digests, priorities);
    }

    /**
     * This set and one key more, {@code name} with the SHA-256 {@code digest}, after the others: the discovery file's
     * token ({@link Discovery#admitting}), which a request may carry beside the API key and the file's keys. It has no
     * class of its own.
     */
    KeySet plus(String name, byte[] digest) {
        List<String> n = new ArrayList<>(List.of(names));
        List<byte[]> d = new ArrayList<>(List.of(digests));
        List<Priority> p = new ArrayList<>(java.util.Arrays.asList(priorities));
        n.add(name);
        d.add(digest.clone());
        p.add(null);
        return new KeySet(n, d, p);
    }

    int size() { return names.length; }

    List<String> names() { return List.of(names); }

    /**
     * The class the key named {@code name} gives its requests when they ask for none, or null: none, or no such key. By
     * its name, once {@link #match} has found it: a name is no secret, and is unique in a set (the file's are, and
     * neither {@value ApiKeys#DEFAULT_NAME} nor the discovery token's can be one of them).
     */
    Priority priority(String name) {
        for (int i = 0; i < names.length; i++) if (names[i].equals(name)) return priorities[i];
        return null;
    }

    /**
     * The name of the key {@code token} is, or null. The token is hashed and its digest compared with every key's in
     * constant time ({@link MessageDigest#isEqual} on two 32-byte digests), all of them whatever matches, the match
     * kept without a branch: neither which key matched nor whether any did shows in the time taken, beyond the number
     * of keys. Hashing first also makes every comparison the same length, whatever the length of what was sent. The
     * empty token (no header, or not a bearer one) is hashed and compared the same way, and matches nothing, even a
     * file's line holding the empty string's hash. Two keys with one digest (only the API key and a file's line can be:
     * the file refuses the same key under two names) match as the later, the file's, the name that says more.
     */
    String match(String token) {
        byte[] given = ApiKeys.digest(token);
        int found = -1;
        for (int i = 0; i < digests.length; i++) {
            int hit = -(MessageDigest.isEqual(given, digests[i]) ? 1 : 0);   // all ones on a match, else 0
            found = (found & ~hit) | (i & hit);
        }
        return found < 0 || token.isEmpty() ? null : names[found];
    }

    /**
     * The answer to the challenge {@code nonce} and {@code mac} ({@link Attestation}), from the key whose digest made
     * it, or null when none did. As in {@link #match}, the mac is compared with every key's expected one
     * ({@link MessageDigest#isEqual}, on 43 ASCII bytes each), all of them whatever matches, the match kept without a
     * branch: which key it was doesn't show in the time taken. Whether one did shows anyway, as the answer is sent or
     * not. They are compared as text, as Desk's rule has it, so a mac whose last character carries other spare bits
     * (another spelling of the same bytes) isn't taken. A key whose digest is the empty string's answers nothing, as it
     * lets nothing in: anyone can compute that K. Each key costs one HMAC per challenged request, a few microseconds;
     * the digests never leave this class.
     */
    String attest(String nonce, byte[] mac) {
        Mac hmac = Attestation.hmac();
        int found = -1;
        for (int i = 0; i < digests.length; i++) {
            byte[] expected = Attestation.mac(hmac, digests[i], Attestation.CHALLENGE_LABEL, nonce);
            int usable = MessageDigest.isEqual(digests[i], EMPTY) ? 0 : 1;
            int hit = -((MessageDigest.isEqual(expected, mac) ? 1 : 0) & usable);   // all ones on a match, else 0
            found = (found & ~hit) | (i & hit);
        }
        if (found < 0) return null;
        return new String(Attestation.mac(hmac, digests[found], Attestation.ANSWER_LABEL, nonce), StandardCharsets.US_ASCII);
    }
}
