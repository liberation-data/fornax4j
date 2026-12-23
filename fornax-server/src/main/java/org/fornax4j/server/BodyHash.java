package org.fornax4j.server;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * A request's body, hashed as its route reads it, for its record ({@link org.fornax4j.api.plugin.Event#bodySha256}):
 * nothing is buffered. The hash is the body's only if the route read it to its end before it was sealed
 * ({@link #seal}), as its route returned or threw; never a part of it. Reads after that (an error's drain of what is
 * left) pass through and hash nothing.
 */
final class BodyHash extends FilterInputStream {
    private final MessageDigest digest;
    private boolean ended, sealed;   // guarded by this

    BodyHash(InputStream in) {
        super(in);
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("every JDK has SHA-256", e); }
    }

    @Override public int read() throws IOException {
        int b = in.read();
        synchronized (this) {
            if (!sealed) {
                if (b < 0) ended = true;
                else digest.update((byte) b);
            }
        }
        return b;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        int n = in.read(b, off, len);
        synchronized (this) {
            if (!sealed) {
                if (n < 0) ended = true;
                else digest.update(b, off, n);
            }
        }
        return n;
    }

    /** Skipped bytes are read, so that they are hashed too. */
    @Override public long skip(long n) throws IOException {
        byte[] buf = new byte[(int) Math.min(Math.max(n, 0), 8192)];
        long skipped = 0;
        while (skipped < n) {
            int r = read(buf, 0, (int) Math.min(buf.length, n - skipped));
            if (r < 0) break;
            skipped += r;
        }
        return skipped;
    }

    @Override public boolean markSupported() { return false; }

    /**
     * Ends the hashing, as its route returns or throws: the body's SHA-256, 64 lower-case hex digits, if the route read
     * it to its end; else null. Once sealed, it gives null to every later seal.
     */
    synchronized String seal() {
        if (sealed) return null;
        sealed = true;
        return ended ? HexFormat.of().formatHex(digest.digest()) : null;
    }
}
