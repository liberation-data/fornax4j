package org.liberationdata.fornax.acestep;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The request AceStepModel hands the engine, checked before anything reaches it (no model or native library needed). */
class AceStepModelTest {
    private static String request(String caption) { return "{\"caption\": " + Json.quote(caption) + ", \"duration\": 30}"; }

    @Test void aCaptionOfMaxCaptionIsTakenAndOneMoreIsRefused() {
        String longest = "a".repeat(AceStepModel.MAX_CAPTION);
        assertEquals(longest, ((Map<?, ?>) Json.parse(AceStepModel.checked(request(longest)))).get("caption"));
        var e = assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked(request(longest + "a")));
        assertEquals("caption can be at most 2048 characters, not 2049", e.getMessage());
        // counted in UTF-16 units: 1024 characters outside the BMP are 2048, one more is over
        String astral = "𝄞".repeat(AceStepModel.MAX_CAPTION / 2);
        assertDoesNotThrow(() -> AceStepModel.checked(request(astral)));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked(request(astral + "a")));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checkCaption(longest + "a"));
        assertDoesNotThrow(() -> AceStepModel.checkCaption(longest));
    }

    /** acestep.cpp reads a key's first value, the parser here its last: the request is written again with the one checked. */
    @Test void aCaptionGivenTwiceIsCheckedAsTheEngineWillReadIt() {
        String over = "a".repeat(AceStepModel.MAX_CAPTION + 1);
        assertThrows(IllegalArgumentException.class,
                () -> AceStepModel.checked("{\"caption\": \"short\", \"caption\": " + Json.quote(over) + "}"));
        String sent = AceStepModel.checked("{\"caption\": " + Json.quote(over) + ", \"caption\": \"short\"}");
        assertEquals("{\"caption\":\"short\"}", sent);
    }

    /** The rest of the request goes as it came: numbers as integers or not, strings with what a C string can't hold escaped. */
    @Test void theRestOfTheRequestIsKept() {
        String sent = AceStepModel.checked("{\"caption\": \"folk\\u0000x\", \"lyrics\": \"[Verse] la\", \"duration\": 30,"
                + " \"guidance_scale\": 1.5, \"seed\": 42, \"use_cot_caption\": false, \"bpm\": null}");
        assertEquals("{\"caption\":\"folk\\u0000x\",\"lyrics\":\"[Verse] la\",\"duration\":30,\"guidance_scale\":1.5,\"seed\":42,"
                + "\"use_cot_caption\":false,\"bpm\":null}", sent);
        assertDoesNotThrow(() -> AceStepModel.checked("{}"));
        assertDoesNotThrow(() -> AceStepModel.checked("{\"caption\": 7}"), "a caption that isn't a string the engine ignores");
    }

    @Test void lyricsOfMaxLyricsAreTakenAndOneMoreAreRefused() {
        String longest = "a".repeat(AceStepModel.MAX_LYRICS);
        String sent = AceStepModel.checked("{\"caption\": \"folk\", \"lyrics\": " + Json.quote(longest) + "}");
        assertEquals(longest, ((Map<?, ?>) Json.parse(sent)).get("lyrics"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> AceStepModel.checked("{\"caption\": \"folk\", \"lyrics\": " + Json.quote(longest + "a") + "}"));
        assertEquals("lyrics can be at most 8192 characters, not 8193", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"lyrics\": \"la\", \"lyrics\": " + Json.quote(longest + "a") + "}"));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checkLyrics(longest + "a"));
        assertDoesNotThrow(() -> AceStepModel.checkLyrics(longest));
        assertDoesNotThrow(() -> AceStepModel.checkLyrics(null));
    }

    /** A key is checked by the name the engine reads: escapes decoded; another case is another key, which it ignores. */
    @Test void aCaptionKeyIsCheckedAsTheEngineReadsIt() {
        String over = Json.quote("a".repeat(AceStepModel.MAX_CAPTION + 1));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"\\u0063aption\": " + over + "}"));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"lyric\\u0073\": " + Json.quote("a".repeat(AceStepModel.MAX_LYRICS + 1)) + "}"));
        assertEquals("{\"Caption\":" + over + "}", AceStepModel.checked("{\"Caption\": " + over + "}"));
    }

    /** Every value the engine reads goes as it means: each number, string, array and object, at any depth. */
    @Test void everyValueIsKeptAsItMeans() {
        String request = "{\"caption\": \"caf\\u00e9 \\ud834\\udd1e \\\"q\\\" \\/ \\b\\f\\n\\r\\t \u00e9\u4e2d\uD83C\uDFB5\","
                + " \"seed\": 9223372036854775807, \"lm_seed\": -9223372036854775808, \"big\": 18446744073709551615,"
                + " \"bigger\": 123456789012345678901234567890, \"e\": 1e2, \"small\": -1.5E-300, \"z\": -0, \"nz\": -0.0,"
                + " \"f\": 0.1, \"t\": true, \"no\": false, \"nil\": null, \"nested\": [1, [2.5, {\"k\": [\"v\", null]}], {}, []]}";
        Object sent = Json.parse(AceStepModel.checked(request));
        assertEquals(Json.parse(request), sent);
        assertEquals("caf\u00e9 \uD834\uDD1E \"q\" / \b\f\n\r\t \u00e9\u4e2d\uD83C\uDFB5", Json.get(sent, "caption"));
        assertEquals(Long.MAX_VALUE, Json.get(sent, "seed"));
        assertEquals(1.8446744073709552E19, Json.get(sent, "big"), "past a long, the double the engine reads it as");
        assertEquals(100.0, Json.get(sent, "e"));
        assertEquals(-1.5E-300, Json.get(sent, "small"));
        assertEquals("-0.0", String.valueOf(Json.get(sent, "nz")));
    }

    /** A number past a double's range is refused, as the engine's parser refuses it, rather than sent as null. */
    @Test void aNumberPastADoubleIsRefused() {
        for (String n : List.of("1e999", "-1e999", "[1, 1e400]", "{\"x\": 2E+310}"))
            assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"caption\": \"folk\", \"duration\": " + n + "}"), n);
        assertDoesNotThrow(() -> AceStepModel.checked("{\"duration\": 1.7976931348623157e308}"));
    }

    @Test void aRequestThatIsNoJsonObjectIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("[]"));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"caption\": "));
        assertThrows(NullPointerException.class, () -> AceStepModel.checked(null));
    }
}
