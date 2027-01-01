package org.fornax4j.acestep;

import org.junit.jupiter.api.Test;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.Json;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The request AceStepModel hands the engine, checked before anything reaches it, and the GPU turn it hands on (no model or
 * native library needed).
 */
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
        assertDoesNotThrow(() -> AceStepModel.checked("{\"lyrics\": null}"), "lyrics that aren't a string the engine ignores");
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

    private static String codes(int n, String sep) {
        var b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(i == 0 ? "" : sep).append(i % 64000);
        return b.toString();
    }

    @Test void maxAudioCodesIsTheLongestSongsCodes() {
        assertEquals(3000, AceStepModel.MAX_AUDIO_CODES);
        assertEquals(org.fornax4j.internal.Songs.MAX_SECONDS * 5, AceStepModel.MAX_AUDIO_CODES);
    }

    @Test void maxAudioCodesAreTakenAndOneMoreIsRefused() {
        String most = codes(AceStepModel.MAX_AUDIO_CODES, ",");
        String sent = AceStepModel.checked("{\"caption\": \"folk\", \"audio_codes\": " + Json.quote(most) + "}");
        assertEquals(most, ((Map<?, ?>) Json.parse(sent)).get("audio_codes"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> AceStepModel.checked("{\"caption\": \"folk\", \"audio_codes\": " + Json.quote(most + ",7") + "}"));
        assertEquals("audio_codes can hold at most 3000 codes (600 seconds at 5 a second)", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"audio_codes\": " + Json.quote(codes(224000, ", ")) + "}"));
        assertThrows(IllegalArgumentException.class,
                () -> AceStepModel.checked("{\"audio_codes\": " + Json.quote(codes(AceStepModel.MAX_AUDIO_CODES + 1, " ")) + "}"));
        assertDoesNotThrow(() -> AceStepModel.checked("{\"audio_codes\": null}"));
        // what the engine doesn't read isn't counted: past the first value that isn't one, and audio_codes not a string
        assertDoesNotThrow(() -> AceStepModel.checked("{\"audio_codes\": " + Json.quote(most + ",x," + most) + "}"));
        assertDoesNotThrow(() -> AceStepModel.checked("{\"audio_codes\": " + Json.quote(most + "\t" + most) + "}"));
        assertDoesNotThrow(() -> AceStepModel.checked("{\"audio_codes\": [" + codes(5000, ",") + "]}"));
    }

    /**
     * Codes counted as acestep.cpp's parse_csv reads them: only ',' and ' ' separate; a value is an optional '-' and
     * ASCII digits that fit an int; the first that isn't one ends the list. native/test/acestep_codes_test.cpp counts the
     * same cases with the engine's own reader.
     */
    @Test void audioCodesAreCountedAsTheEngineReadsThem() {
        Object[][] cases = {
            {"", 0}, {"1,2,3", 3}, {" 1 , 2 ,3 ", 3}, {"1,,2", 2}, {",,, ,", 0}, {"1 2 3", 3}, {"1-2", 2}, {"-1,-2", 2},
            {"+1", 0}, {"1,+2", 1}, {"1\t2", 1}, {"1\n2", 1}, {"1,x,2", 1}, {"12abc,3", 1}, {"1.5,2", 1}, {"-", 0}, {"--1", 0},
            {"2147483647,1", 2}, {"2147483648,1", 0}, {"-2147483648", 1}, {"-2147483649", 0}, {"00000000000000000001", 1},
            {"-0-0", 2}, {"1\u00002,3", 1}, {"\uff11", 0}, {"7\u00a08", 1},
            {"0000000000000000000002147483648", 0}, {"-0000000000002147483648,1", 2}, {"99999999999999999999,1", 0},
        };
        for (Object[] c : cases) assertEquals(c[1], AceStepModel.audioCodes((String) c[0]), (String) c[0]);
        // and as the engine reads them once the request is written again
        for (Object[] c : cases) {
            String sent = AceStepModel.checked("{\"audio_codes\": " + Json.quote((String) c[0]) + "}");
            assertEquals(c[1], AceStepModel.audioCodes((String) Json.get(Json.parse(sent), "audio_codes")), (String) c[0]);
        }
    }

    /** Audio codes given twice, or under an escaped key, are checked as the engine will read them. */
    @Test void audioCodesGivenTwiceOrEscapedAreCheckedAsTheEngineReadsThem() {
        String over = Json.quote(codes(AceStepModel.MAX_AUDIO_CODES + 1, ","));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"audio_codes\": \"1\", \"audio_codes\": " + over + "}"));
        assertEquals("{\"audio_codes\":\"1\"}", AceStepModel.checked("{\"audio_codes\": " + over + ", \"audio_codes\": \"1\"}"));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"\\u0061udio_codes\": " + over + "}"));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"audio\\u005fcodes\": " + over + "}"));
        assertEquals("{\"Audio_codes\":" + over + "}", AceStepModel.checked("{\"Audio_codes\": " + over + "}"));
    }

    /** A number past a double's range is refused, as the engine's parser refuses it, rather than sent as null. */
    @Test void aNumberPastADoubleIsRefused() {
        for (String n : List.of("1e999", "-1e999", "[1, 1e400]", "{\"x\": 2E+310}"))
            assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"caption\": \"folk\", \"duration\": " + n + "}"), n);
        assertDoesNotThrow(() -> AceStepModel.checked("{\"seed\": 1.7976931348623157e308}"));
    }

    /**
     * Half a surrogate pair, in a value or a key, is refused, as acestep.cpp's yyjson refuses it ("no low surrogate",
     * "invalid high surrogate") rather than send the engine a request it can't read; a whole pair is taken.
     */
    @Test void halfASurrogatePairIsRefused() {
        for (String r : List.of("{\"caption\": \"folk\\ud800\"}", "{\"lyrics\": \"\\udd1e la\"}", "{\"lyrics\": \"\\udd1e\\ud834\"}",
                "{\"x\\ud800\": 1}", "{\"nested\": [\"\\udfff\"]}", "{\"caption\": \"folk\ud800\"}")) {
            var e = assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked(r), r);
            assertEquals("malformed request JSON: a string in the request has half a surrogate pair", e.getMessage(), r);
        }
        assertEquals("folk \ud834\udd1e", Json.get(Json.parse(AceStepModel.checked("{\"caption\": \"folk \\ud834\\udd1e\"}")), "caption"));
    }

    /**
     * Every refusal fornax_acestep.cpp makes once the model is loaded, before it runs, is AceStepModel.checked's too, with
     * the shim's message: each case is a request the shim refuses and the shim's message for it, then one just inside
     * the bound that both take. A refusal added to the shim gets a case here and its twin in checked. Where a request
     * breaks two rules, the message is the one the shim's order gives. A request yyjson can't read is "malformed request
     * JSON" in both, checked's followed by why.
     */
    @Test void everyRefusalTheShimMakesIsMirrored() {
        String longest = "duration must be at most 600 seconds (0 leaves it to the engine)",
                codes = "audio_codes can hold at most 3000 codes (600 seconds at 5 a second)",
                shortest = "duration must be at least 0.04 seconds (0 leaves it to the engine)",
                lm = "lm_temperature, lm_top_p and lm_cfg_scale must be numbers",
                dit = "guidance_scale, shift, latent_shift and latent_rescale must be numbers";
        String over = Json.quote(codes(AceStepModel.MAX_AUDIO_CODES + 1, ","));
        List<String[]> refused = new java.util.ArrayList<>(List.of(new String[][]{
                {"{\"duration\": 600.1}", longest},
                {"{\"duration\": 601}", longest},
                {"{\"duration\": 1e39}", longest},   // past a float: infinite as acestep.cpp reads it
                {"{\"duration\": -1e39}", longest},
                {"{\"duration\": 1e300}", longest},
                {"{\"duration\": 18446744073709551615}", longest},
                {"{\"audio_codes\": " + over + "}", codes},
                {"{\"audio_codes\": " + Json.quote(codes(AceStepModel.MAX_AUDIO_CODES + 1, " ")) + "}", codes},
                {"{\"duration\": 0.039}", shortest},
                {"{\"duration\": 0.01}", shortest},
                {"{\"duration\": 1e-40}", shortest},   // a float under its normal range, but over 0
                // in the shim's order: the longest duration, the codes, the shortest, the LM's floats, the DiT's
                {"{\"duration\": 601, \"audio_codes\": " + over + "}", longest},
                {"{\"duration\": 0.01, \"audio_codes\": " + over + "}", codes},
                {"{\"duration\": 0.01, \"lm_top_p\": 1e39}", shortest},
                {"{\"guidance_scale\": 1e39, \"lm_top_p\": 1e39}", lm},
        }));
        for (String key : List.of("lm_temperature", "lm_top_p", "lm_cfg_scale"))
            for (String n : List.of("1e39", "-1e39", "3.5e38"))
                refused.add(new String[]{"{\"" + key + "\": " + n + "}", lm});
        for (String key : List.of("guidance_scale", "shift", "latent_shift", "latent_rescale"))
            for (String n : List.of("1e39", "-1e39", "-3.5e38"))
                refused.add(new String[]{"{\"" + key + "\": " + n + "}", dit});
        for (String[] c : refused)
            assertEquals(c[1], assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked(c[0]), c[0]).getMessage(), c[0]);
        List<String> taken = new java.util.ArrayList<>(List.of(
                "{\"duration\": 600}", "{\"duration\": 600.00001}",   // 600 as a float
                "{\"duration\": 0}", "{\"duration\": -0.0}", "{\"duration\": -5}", "{\"duration\": -1e30}",
                "{\"duration\": 0.04}", "{\"duration\": 0.0400001}", "{\"duration\": 1e-50}",   // 0 as a float: left to the engine
                "{\"audio_codes\": " + Json.quote(codes(AceStepModel.MAX_AUDIO_CODES, ",")) + "}",
                "{\"audio_codes\": " + Json.quote(codes(AceStepModel.MAX_AUDIO_CODES, ",") + ",x," + codes(10, ",")) + "}",
                // a value of a type acestep.cpp ignores, the check ignores too
                "{\"duration\": \"1e39\", \"lm_temperature\": [1e39], \"guidance_scale\": {\"x\": 1e39}, \"shift\": \"inf\"}",
                "{\"duration\": null, \"lm_top_p\": true, \"latent_rescale\": null, \"audio_codes\": [" + codes(5000, ",") + "]}",
                // and numbers the shim doesn't check: other floats, and those read as ints or 64-bit
                "{\"dcw_scaler\": 1e39, \"audio_cover_strength\": 1e39, \"repainting_start\": -1e39, \"adapter_scale\": 1e39}",
                "{\"bpm\": 1e39, \"seed\": 1e300, \"inference_steps\": 1e39}"));
        for (String key : List.of("lm_temperature", "lm_top_p", "lm_cfg_scale", "guidance_scale", "shift", "latent_shift", "latent_rescale"))
            for (String n : List.of("3.4e38", "-3.4e38", "0"))
                taken.add("{\"" + key + "\": " + n + "}");
        for (String t : taken) assertDoesNotThrow(() -> AceStepModel.checked(t), t);
        // a request yyjson can't read: not JSON, not an object, a number past a double, half a surrogate pair
        for (String bad : List.of("{\"caption\": ", "[]", "{\"duration\": 1e999}", "{\"lyrics\": \"la\\ud800\"}"))
            assertTrue(assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked(bad), bad).getMessage()
                    .startsWith("malformed request JSON: "), bad);
        assertEquals("malformed request JSON: the request must be a JSON object",
                assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("[]")).getMessage());
    }

    @Test void aRequestThatIsNoJsonObjectIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("[]"));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"caption\": "));
        assertThrows(NullPointerException.class, () -> AceStepModel.checked(null));
    }

    /**
     * Its runs yield the GPU at their engine's steps only if it hands the call's turn on to its engine: GpuWork's own
     * bindTurn binds nothing, and a run that keeps its turn throughout still works, so nothing else would notice.
     */
    @Test void itHandsItsCallsTurnToItsEngine() throws NoSuchMethodException {
        assertEquals(AceStepModel.class, AceStepModel.class.getMethod("bindTurn", GpuGate.Turn.class).getDeclaringClass());
    }
}
