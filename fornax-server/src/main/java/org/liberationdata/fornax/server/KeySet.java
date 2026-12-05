package org.liberationdata.fornax.server;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * The keys a server takes, as names and SHA-256 digests (never the keys themselves): {@link FornaxServer.Builder#apiKey}'s
 * as {@value ApiKeys#DEFAULT_NAME}, and a keys file's ({@link ApiKeys}). Immutable, so a request reads one whole set
 * while a reload makes the next.
 */
final class KeySet {
    private final String[] names;
    private final byte[][] digests;

    private KeySet(List<String> names, List<byte[]> digests) {
        this.names = names.toArray(String[]::new);
        this.digests = digests.toArray(byte[][]::new);
    }

    /** {@code defaultDigest} (null for none) as {@value ApiKeys#DEFAULT_NAME}, then the file's keys in its order. */
    static KeySet of(byte[] defaultDigest, List<ApiKeys.Line> lines) {
        List<String> names = new ArrayList<>();
        List<byte[]> digests = new ArrayList<>();
        if (defaultDigest != null) { names.add(ApiKeys.DEFAULT_NAME); digests.add(defaultDigest.clone()); }
        for (ApiKeys.Line l : lines)
            if (l.name() != null) { names.add(l.name()); digests.add(l.digest().clone()); }
        return new KeySet(names, digests);
    }

    int size() { return names.length; }

    List<String> names() { return List.of(names); }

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
}
