package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A request read as an engine's yyjson reads it, and written again for it. */
class EngineRequestTest {
    /** yyjson takes a key's first value, the parser here its last: written again, the request has the one parse gave. */
    @Test void aKeyGivenTwiceIsWrittenOnceWithTheValueParseGave() {
        var request = EngineRequest.parse("{\"a\": 1, \"b\": {\"c\": \"x\", \"c\": \"y\"}, \"a\": 2}");
        assertEquals(2L, request.get("a"));
        assertEquals("{\"a\":2,\"b\":{\"c\":\"y\"}}", EngineRequest.write(request));
    }

    @Test void aKeysEscapesAreDecoded() {
        assertEquals("{\"key\":1}", EngineRequest.write(EngineRequest.parse("{\"k\\u0065y\": 1}")));
    }

    /** Every value goes as it means: each number, string, array and object, at any depth. */
    @Test void everyValueIsKeptAsItMeans() {
        String request = "{\"s\": \"caf\\u00e9 \\ud834\\udd1e \\\"q\\\" \\/ \\b\\f\\n\\r\\t \\u0000\", \"max\": 9223372036854775807,"
                + " \"min\": -9223372036854775808, \"big\": 18446744073709551615, \"e\": 1e2, \"small\": -1.5E-300, \"nz\": -0.0,"
                + " \"t\": true, \"no\": false, \"nil\": null, \"nested\": [1, [2.5, {\"k\": [\"v\", null]}], {}, []]}";
        Object sent = Json.parse(EngineRequest.write(EngineRequest.parse(request)));
        assertEquals(Json.parse(request), sent);
        assertEquals(Long.MAX_VALUE, Json.get(sent, "max"));
        assertEquals("-0.0", String.valueOf(Json.get(sent, "nz")));
    }

    /** A number past a double's range is refused, as yyjson refuses it, rather than written as null. */
    @Test void aNumberPastADoubleIsRefused() {
        for (String n : List.of("1e999", "-1e999", "[1, 1e400]", "{\"x\": 2E+310}"))
            assertEquals("malformed request JSON: a number in the request is too large: " + (n.startsWith("-") ? "-" : "") + "Infinity",
                    assertThrows(IllegalArgumentException.class, () -> EngineRequest.parse("{\"n\": " + n + "}"), n).getMessage(), n);
        assertDoesNotThrow(() -> EngineRequest.parse("{\"n\": 1.7976931348623157e308}"));
    }

    /** Half a surrogate pair, in a key or a string at any depth, is refused as yyjson refuses it, rather than sent as a ?. */
    @Test void halfASurrogatePairIsRefused() {
        for (String r : List.of("{\"s\": \"\\ud800\"}", "{\"s\": \"a\\udd1e\"}", "{\"s\": \"\\ud834\\ud834\\udd1e\"}",
                "{\"\\ud800\": 1}", "{\"n\": [{\"k\": \"x\\udbff\"}]}"))
            assertEquals("malformed request JSON: a string in the request has half a surrogate pair",
                    assertThrows(IllegalArgumentException.class, () -> EngineRequest.parse(r), r).getMessage(), r);
        assertEquals("{\"\ud834\udd1e\":\"\ud834\udd1e\ud834\udd1e\"}",
                EngineRequest.write(EngineRequest.parse("{\"\\ud834\\udd1e\": \"\\ud834\\udd1e\ud834\udd1e\"}")));
    }

    /** Each refusal is the shims' "malformed request JSON", then why: a request that isn't an object, or isn't JSON. */
    @Test void aRequestThatIsNoJsonObjectIsRefused() {
        assertEquals("malformed request JSON: the request must be a JSON object",
                assertThrows(IllegalArgumentException.class, () -> EngineRequest.parse("[]")).getMessage());
        assertEquals("malformed request JSON: the request must be a JSON object",
                assertThrows(IllegalArgumentException.class, () -> EngineRequest.parse("\"x\"")).getMessage());
        var e = assertThrows(IllegalArgumentException.class, () -> EngineRequest.parse("{\"a\": "));
        assertTrue(e.getMessage().startsWith(EngineRequest.MALFORMED + "bad JSON at "), e.getMessage());
        assertThrows(NullPointerException.class, () -> EngineRequest.parse(null));
    }
}
