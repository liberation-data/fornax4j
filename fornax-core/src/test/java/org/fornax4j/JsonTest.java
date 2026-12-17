package org.fornax4j;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JsonTest {
    @Test
    void parsesAChatJsonResponse() {
        Object r = Json.parse("""
            {"message": {"role": "assistant", "content": "{\\"total\\": 12.5}", "tool_calls": []},
             "finish_reason": "stop", "usage": {"prompt_tokens": 85, "completion_tokens": 9}, "ok": true, "none": null}""");
        assertEquals("{\"total\": 12.5}", Json.get(r, "message", "content"));
        assertEquals("stop", Json.get(r, "finish_reason"));
        assertEquals(85L, Json.get(r, "usage", "prompt_tokens"));
        assertEquals(List.of(), Json.get(r, "message", "tool_calls"));
        assertEquals(true, Json.get(r, "ok"));
        assertNull(Json.get(r, "none"));
        assertNull(Json.get(r, "missing", "deeper"));
    }

    @Test
    void parsesNumbersArraysAndEscapes() {
        var m = (Map<?, ?>) Json.parse("{\"a\": [1, -2.5, 3e2], \"s\": \"tab\\tquote\\\" \\u00e9 slash\\/\"}");
        assertEquals(List.of(1L, -2.5, 300.0), m.get("a"));
        assertEquals("tab\tquote\" é slash/", m.get("s"));
        assertEquals(-2.5, Json.get(m, "a", 1));
        assertNull(Json.get(m, "a", 7));
        assertEquals(1.2345678901234567e19, Json.parse("12345678901234567890"));  // past a long: a double, not an error
        assertThrows(IllegalArgumentException.class, () -> Json.parse("1-2"));
    }

    @Test
    void quoteRoundTrips() {
        String s = "line\nbreak \"quoted\" back\\slash \u0001 café";
        assertEquals(s, Json.parse(Json.quote(s)));
    }

    @Test
    void rejectsMalformedJson() {
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\": }"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("[1, 2"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{} extra"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("\"unterminated"));
    }

    /** Numbers and escapes as JSON writes them: Long.parseLong and Integer.parseInt took a sign, leading zeros and more. */
    @Test
    void numbersAndEscapesAreStrict() {
        for (String bad : new String[]{"+1", "01", "-01", "1.", ".1", "1e", "1e+", "-", "--1", "0x10", "1.5.5", "\"\\u+041\"",
                "\"\\u-041\"", "\"\\u 041\"", "\"\\u12\"", "\"\\uzzzz\"", "\"\\u\uff10\uff10\uff14\uff11\""})
            assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
        assertEquals(0L, Json.parse("0"));
        assertEquals(0L, Json.parse("-0"));
        assertEquals(-0.0, Json.parse("-0.0"));
        assertEquals(1500.0, Json.parse("1.5E+3"));
        assertEquals(1e-3, Json.parse("1e-3"));
        assertEquals(Double.POSITIVE_INFINITY, Json.parse("1e999"));
        assertEquals("A\u00e9\ud800", Json.parse("\"\\u0041\\u00E9\\ud800\""));
    }

    /** Arrays, objects or both, nested n deep: [[1]], {"a":{"a":1}}, [{"a":[1]}]. */
    static String nested(int n, String kind) {
        var open = new StringBuilder();
        var close = new StringBuilder();
        for (int k = 0; k < n; k++) {
            boolean array = kind.equals("arrays") || kind.equals("mixed") && k % 2 == 0;
            open.append(array ? "[" : "{\"a\":");
            close.append(array ? ']' : '}');
        }
        return open + "1" + close.reverse();
    }

    /** Up to the limit parses; one level more is refused, not a StackOverflowError, however deep it goes. */
    @Test
    void nestingPastTheLimitIsRefused() {
        for (String kind : List.of("arrays", "objects", "mixed")) {
            Object v = Json.parse(nested(Json.MAX_DEPTH, kind));
            for (int k = 1; k < Json.MAX_DEPTH; k++) v = v instanceof List<?> l ? l.get(0) : ((Map<?, ?>) v).get("a");
            assertEquals(1L, v instanceof List<?> l ? l.get(0) : ((Map<?, ?>) v).get("a"), kind);
            var e = assertThrows(IllegalArgumentException.class, () -> Json.parse(nested(Json.MAX_DEPTH + 1, kind)), kind);
            assertTrue(e.getMessage().contains("nested more than 128 levels deep"), e.getMessage());
        }
        assertEquals(128, Json.MAX_DEPTH);
        // A million deep, closed or not: refused at the limit, long before the stack would run out.
        assertThrows(IllegalArgumentException.class, () -> Json.parse("[".repeat(1_000_000)));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":".repeat(1_000_000)));
        assertThrows(IllegalArgumentException.class, () -> Json.parse(nested(1_000_000, "mixed")));
        // brackets inside strings aren't nesting
        assertEquals("[".repeat(10_000), Json.parse("\"" + "[".repeat(10_000) + "\""));
        // the depth is counted down again: many shallow siblings are fine
        assertEquals(1_000, ((List<?>) Json.parse("[" + String.join(",", java.util.Collections.nCopies(1_000, nested(Json.MAX_DEPTH - 1, "mixed"))) + "]")).size());
    }

    /**
     * The limit leaves room on the stack: the deepest document parses, and a deeper one is refused, on a quarter of
     * the usual 1 MB (each level takes 0.5 to 1.2 KB, as the JIT has compiled the parser or not).
     */
    @Test
    void theDeepestDocumentParsesOnASmallStack() throws InterruptedException {
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread t = new Thread(null, () -> {
            try {
                for (String kind : List.of("arrays", "objects", "mixed")) Json.parse(nested(Json.MAX_DEPTH, kind));
                Json.parse("[".repeat(1_000_000));
            } catch (Throwable e) { failure.set(e); }
        }, "small-stack", 256 << 10);
        t.start();
        t.join();
        assertInstanceOf(IllegalArgumentException.class, failure.get(), "only the million-deep one is refused, and cleanly");
    }
}
