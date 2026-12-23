package org.fornax4j.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** A body is hashed only when read to its end before its route ended: never a part (#1143). */
class BodyHashTest {

    private static final byte[] BODY = "{\"model\": \"m\", \"messages\": []}".getBytes(StandardCharsets.UTF_8);

    private static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    @Test
    void aBodyReadToItsEndIsHashedWhole() throws Exception {
        var h = new BodyHash(new ByteArrayInputStream(BODY), -1);
        h.read();   // a byte at a time, then the rest in pieces
        byte[] buf = new byte[7];
        while (h.read(buf, 0, buf.length) >= 0) { }
        assertEquals(sha256(BODY), h.seal());
        assertNull(h.seal(), "sealed once");
    }

    @Test
    void aBodyNotReadToItsEndHasNoHash() throws Exception {
        var h = new BodyHash(new ByteArrayInputStream(BODY), -1);
        byte[] buf = new byte[BODY.length];
        assertEquals(BODY.length, h.read(buf, 0, buf.length));   // every byte, but not its end: the route stopped there
        assertNull(h.seal(), "never a part, nor a whole it didn't see end");
    }

    @Test
    void whatIsReadAfterTheSealIsInNoHash() throws Exception {
        var h = new BodyHash(new ByteArrayInputStream(BODY), -1);
        h.readNBytes(5);   // failed after a part of it
        assertNull(h.seal());
        h.readAllBytes();   // an error's drain of what is left
        assertNull(h.seal(), "the drain completes no hash");
    }

    @Test
    void anEmptyBodyReadToItsEndHasTheEmptyHash() throws Exception {
        var h = new BodyHash(new ByteArrayInputStream(new byte[0]), -1);
        assertEquals(-1, h.read());
        assertEquals(sha256(new byte[0]), h.seal());
    }

    @Test
    void skippedBytesAreHashed() throws Exception {
        var h = new BodyHash(new ByteArrayInputStream(BODY), -1);
        assertEquals(4, h.skip(4));
        h.readAllBytes();
        assertEquals(sha256(BODY), h.seal());
    }

    @Test
    void aBodyReadToItsDeclaredLengthIsWholeThoughItsEndWasntSeen() throws Exception {
        var h = new BodyHash(new ByteArrayInputStream(BODY), BODY.length);
        byte[] buf = new byte[BODY.length];
        assertEquals(BODY.length, h.read(buf, 0, buf.length));   // exactly its Content-Length, then stops
        assertEquals(sha256(BODY), h.seal());
        var part = new BodyHash(new ByteArrayInputStream(BODY), BODY.length);
        part.readNBytes(BODY.length - 1);
        assertNull(part.seal(), "short of its declared length: a part");
        var unread = new BodyHash(new ByteArrayInputStream(new byte[0]), 0);
        assertNull(unread.seal(), "an empty body never read (a GET's Content-Length of 0) has no hash");
    }
}
