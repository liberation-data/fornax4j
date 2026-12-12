package org.liberationdata.fornax.api;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerSentEventsTest {

    /** What passing the cap throws here, the cap in its message. */
    private static final class TooLarge extends IllegalStateException {
        @java.io.Serial private static final long serialVersionUID = 1L;

        TooLarge(String message) { super(message); }
    }

    private static ServerSentEvents events(String s, long max) { return events(bytes(s), max); }

    private static ServerSentEvents events(InputStream in, long max) { return new ServerSentEvents(in, max, cap -> new TooLarge("more than " + cap)); }

    private static InputStream bytes(String s) { return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)); }

    /** A stream that gives at most {@code n} bytes a read, so lines and characters fall across reads. */
    private static InputStream trickling(String s, int n) {
        return new FilterInputStream(bytes(s)) {
            @Override public int read(byte[] b, int off, int len) throws IOException { return super.read(b, off, Math.min(len, n)); }
        };
    }

    private static List<String> all(ServerSentEvents events, List<String> comments) throws IOException {
        List<String> out = new ArrayList<>();
        for (String d; (d = events.next(comments::add)) != null; ) out.add(d);
        return out;
    }

    @Test
    void eachLineEndServerSentEventsHaveEndsALineWhereverTheReadsFall() throws IOException {
        String stream = "data: a\n\ndata: b\r\n\r\ndata: c\r\rdata: d\ndata: é€\r\n\n: hi\n\nevent: x\nid: 2\ndata:e\n\n";
        for (int n : new int[] {1, 2, 3, 8192}) {
            List<String> comments = new ArrayList<>();
            assertEquals(List.of("a", "b", "c", "d\né€", "e"), all(events(trickling(stream, n), 1 << 10), comments), "reads of " + n);
            assertEquals(List.of("hi"), comments);
        }
    }

    @Test
    void aStreamThatEndsMidEventGivesNoMoreEvents() throws IOException {
        var events = events("data: a\n\ndata: b", 64);
        assertEquals("a", events.next(c -> {}));
        assertNull(events.next(c -> {}), "an event without its blank line never ended");
        assertNull(events("", 64).next(c -> {}));
    }

    @Test
    void anEventUpToTheCapIsReadAndOneByteMoreIsRefused() throws IOException {
        assertEquals("xxxxx\nxxxx", events("data:xxxxx\ndata:xxxx\n\n", 10).next(c -> {}), "the newline joining two lines counts");
        assertThrows(TooLarge.class, () -> events("data:xxxxx\ndata:xxxxx\n\n", 10).next(c -> {}));
        assertEquals("x".repeat(10), events("data:" + "x".repeat(10) + "\n\n", 10).next(c -> {}));
        assertThrows(TooLarge.class, () -> events("data:" + "x".repeat(11) + "\n\n", 10).next(c -> {}));
        // the cap is in bytes, not characters: four of 3 bytes each pass 10
        assertEquals("€€€", events("data:€€€\n\n", 10).next(c -> {}));
        assertThrows(TooLarge.class, () -> events("data:€€€€\n\n", 10).next(c -> {}));
        assertThrows(TooLarge.class, () -> events("data:€€\ndata:€€\n\n", 10).next(c -> {}));
    }

    /** A line is capped whatever it holds, so a line without end, a comment's or a field's, is refused as it comes. */
    @Test
    void aLineWithoutEndIsRefusedBeforeItIsAllRead() {
        for (String start : List.of("data: ", ": ", "event: ")) {
            var endless = new InputStream() {
                long given;
                @Override public int read() { given++; return 'x'; }
                @Override public int read(byte[] b, int off, int len) {
                    if (given == 0) {
                        byte[] s = start.getBytes(StandardCharsets.US_ASCII);
                        System.arraycopy(s, 0, b, off, s.length);
                        given = s.length;
                        return s.length;
                    }
                    java.util.Arrays.fill(b, off, off + len, (byte) 'x');
                    given += len;
                    return len;
                }
            };
            var e = assertThrows(TooLarge.class, () -> events(endless, 1 << 16).next(c -> {}), start);
            assertEquals("more than 65536", e.getMessage());
            assertTrue(endless.given < (1 << 16) + 2 * 8192, "read no further than a buffer past the cap: " + endless.given);
        }
    }

    @Test
    void aCapOfNothingIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> events("", 0));
    }
}
