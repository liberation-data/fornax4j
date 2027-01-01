package org.fornax4j.yue2;

import org.junit.jupiter.api.Test;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.Json;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The request Yue2Model hands the engine, checked before anything reaches it, and the GPU turn it hands on (no model or
 * native library needed).
 */
class Yue2ModelTest {
    private static final int MAX = Yue2Model.MAX_FRAMES;

    /** n frames as yue2.cpp writes a stream: comma-separated codec values. */
    private static String tokens(int n) { return IntStream.range(0, n).mapToObj(i -> String.valueOf(i % 1024)).collect(Collectors.joining(",")); }

    @Test void maxFramesIsTheLmContext() { assertEquals(24576, MAX); }

    @Test void aReplayOfMaxFramesIsTakenAndOneMoreIsRefused() {
        for (String key : List.of("semantic_tokens", "source_tokens")) {
            String longest = tokens(MAX);
            String sent = Yue2Model.checked("{\"style\": \"folk\", \"" + key + "\": \"" + longest + "\"}");
            assertEquals(longest, Json.get(Json.parse(sent), key), key);
            var e = assertThrows(IllegalArgumentException.class,
                    () -> Yue2Model.checked("{\"style\": \"folk\", \"" + key + "\": \"" + tokens(MAX + 1) + "\"}"));
            assertEquals("semantic_tokens and source_tokens can list at most 24576 frames", e.getMessage());
        }
    }

    /** Frames are counted as yue2.cpp's pipeline_parse_tokens reads them: values between its separators and strtol's own. */
    @Test void framesAreCountedAsYue2CppReadsThem() {
        assertEquals(0, Yue2Model.frames(""));
        assertEquals(0, Yue2Model.frames(" ,\n\r\t,"));
        assertEquals(3, Yue2Model.frames("1,22,333"));
        assertEquals(3, Yue2Model.frames(" 1 \n22\t\r333, "));
        assertEquals(3, Yue2Model.frames("1,,,2,  ,3"));
        assertEquals(2, Yue2Model.frames("+1+2"), "strtol takes a sign, so the next value starts at it");
        assertEquals(2, Yue2Model.frames("1\u000b2"), "and skips a vertical tab or form feed before a value");
        assertEquals(1, Yue2Model.frames("000000000000000000001"), "one value however many digits");
        // what the engine refuses still counts as many as the runs of digits, never fewer
        assertEquals(3, Yue2Model.frames("1-2x3"));
        // separated by spaces alone, as by commas
        String spaced = tokens(MAX + 1).replace(',', ' ');
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"semantic_tokens\": \"" + spaced + "\"}"));
        String lines = tokens(MAX).replace(',', '\n');
        assertDoesNotThrow(() -> Yue2Model.checked("{\"semantic_tokens\": " + Json.quote(lines) + "}"));
    }

    /** yue2.cpp reads a token list only as a string: one of another type it ignores, and so does the check. */
    @Test void aTokenListThatIsNoStringIsLeftToTheEngine() {
        String array = "[" + tokens(MAX + 1) + "]";
        assertDoesNotThrow(() -> Yue2Model.checked("{\"semantic_tokens\": " + array + ", \"source_tokens\": 7}"));
        assertDoesNotThrow(() -> Yue2Model.checked("{\"semantic_tokens\": null}"));
    }

    @Test void aMaxTokensOfMaxFramesIsTakenAndOneMoreIsRefused() {
        for (String key : List.of("abc_sampling", "semantic_sampling")) {
            assertDoesNotThrow(() -> Yue2Model.checked("{\"" + key + "\": {\"max_tokens\": " + MAX + "}}"), key);
            assertDoesNotThrow(() -> Yue2Model.checked("{\"" + key + "\": {\"max_tokens\": 1}}"), key);
            var e = assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"" + key + "\": {\"max_tokens\": " + (MAX + 1) + "}}"));
            assertEquals("abc_sampling.max_tokens and semantic_sampling.max_tokens can be at most 24576", e.getMessage());
            assertEquals(key + ".max_tokens must be at least 1, not 0",
                    assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"" + key + "\": {\"max_tokens\": 0}}")).getMessage());
            // past an int, a long and a double's integers; and one whose low 32 bits are in range
            for (String n : List.of("2147483648", "9223372036854775807", "18446744073709551617", "4294967396", "-4294942720", "0", "-1", "24576.5", "1e9"))
                assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"" + key + "\": {\"top_k\": 5, \"max_tokens\": " + n + "}}"), key + " " + n);
            // a preset that isn't an object, or a max_tokens that isn't a number, the engine ignores
            assertDoesNotThrow(() -> Yue2Model.checked("{\"" + key + "\": [{\"max_tokens\": 99999}]}"));
            assertDoesNotThrow(() -> Yue2Model.checked("{\"" + key + "\": {\"max_tokens\": \"99999\"}}"));
            assertDoesNotThrow(() -> Yue2Model.checked("{\"" + key + "\": {\"top_k\": 99999}}"));
        }
    }

    /** yue2.cpp reads a key's first value, the parser here its last: the request is written again with the one checked. */
    @Test void aKeyGivenTwiceIsCheckedAsTheEngineWillReadIt() {
        String over = tokens(MAX + 1);
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"semantic_tokens\": \"1,2\", \"semantic_tokens\": \"" + over + "\"}"));
        assertEquals("{\"semantic_tokens\":\"1,2\"}", Yue2Model.checked("{\"semantic_tokens\": \"" + over + "\", \"semantic_tokens\": \"1,2\"}"));
        assertThrows(IllegalArgumentException.class,
                () -> Yue2Model.checked("{\"semantic_sampling\": {\"max_tokens\": 10, \"max_tokens\": 30000}}"));
        assertEquals("{\"semantic_sampling\":{\"max_tokens\":10}}",
                Yue2Model.checked("{\"semantic_sampling\": {\"max_tokens\": 30000, \"max_tokens\": 10}}"));
        assertEquals("{\"abc_sampling\":{\"max_tokens\":10}}",
                Yue2Model.checked("{\"abc_sampling\": {\"max_tokens\": 30000}, \"abc_sampling\": {\"max_tokens\": 10}}"));
    }

    /** A key is checked by the name the engine reads: escapes decoded; another case is another key, which it ignores. */
    @Test void aKeyIsCheckedAsTheEngineReadsIt() {
        String over = "\"" + tokens(MAX + 1) + "\"";
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"semantic_tok\\u0065ns\": " + over + "}"));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"\\u0073ource_tokens\": " + over + "}"));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"abc_sampling\": {\"max\\u005ftokens\": 30000}}"));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"semantic\\u005fsampling\": {\"max_tokens\": 30000}}"));
        assertEquals("{\"Semantic_tokens\":" + over + "}", Yue2Model.checked("{\"Semantic_tokens\": " + over + "}"));
    }

    /** The rest of the request goes as it came, as yue2.cpp's own replay request writes it. */
    @Test void theRestOfTheRequestIsKept() {
        String sent = Yue2Model.checked("{\"style\": \"folk\\u0000x\", \"lyrics\": \"[verse]\\nla\", \"duration\": 30, \"cfg_scale\": 1.5,"
                + " \"seed\": 42, \"abc\": \"\", \"semantic_sampling\": {\"temperature\": 1.0, \"top_k\": 100, \"max_tokens\": 9000},"
                + " \"adapters\": [], \"peak_clip\": null}");
        assertEquals("{\"style\":\"folk\\u0000x\",\"lyrics\":\"[verse]\\nla\",\"duration\":30,\"cfg_scale\":1.5,\"seed\":42,\"abc\":\"\","
                + "\"semantic_sampling\":{\"temperature\":1.0,\"top_k\":100,\"max_tokens\":9000},\"adapters\":[],\"peak_clip\":null}", sent);
        assertEquals("{}", Yue2Model.checked("{}"));
    }

    /**
     * Every refusal fornax_yue2.cpp makes once the model is loaded, before it runs, is Yue2Model.checked's too, with the
     * shim's message: each case is a request the shim refuses and the shim's message for it, then one just inside the
     * bound that both take. A refusal added to the shim gets a case here and its twin in checked. A request yyjson can't
     * read is "malformed request JSON" in both, checked's followed by why.
     */
    @Test void everyRefusalTheShimMakesIsMirrored() {
        String tokens = "semantic_tokens and source_tokens can list at most 24576 frames",
                maxTokens = "abc_sampling.max_tokens and semantic_sampling.max_tokens can be at most 24576",
                duration = "duration must be at most 1000000 seconds", floats = "cfg_scale, source_start and source_end must be numbers";
        String[][] refused = {
                {"{\"semantic_tokens\": \"" + tokens(MAX + 1) + "\"}", tokens},
                {"{\"source_tokens\": \"" + tokens(MAX + 1) + "\"}", tokens},
                {"{\"abc_sampling\": {\"max_tokens\": 24577}}", maxTokens},
                {"{\"semantic_sampling\": {\"max_tokens\": 24577}}", maxTokens},
                {"{\"duration\": 1000000.1}", duration},
                {"{\"duration\": 1000001}", duration},
                {"{\"duration\": 1e39}", duration},   // past a float: infinite as yue2.cpp reads it
                {"{\"duration\": -1e39}", duration},
                {"{\"duration\": 1e300}", duration},
                {"{\"cfg_scale\": 1e39}", floats},
                {"{\"cfg_scale\": -1e39}", floats},
                {"{\"source_start\": 3.5e38}", floats},
                {"{\"source_start\": -1e39}", floats},
                {"{\"source_end\": 1e39}", floats},
                {"{\"source_end\": -3.5e38}", floats},
                {"{\"cfg_scale\": 3.4028236e38}", floats},   // past halfway from the largest float to 2^128
                // a request past several bounds is refused for the one the shim checks first, whatever the key order
                {"{\"cfg_scale\": 1e39, \"duration\": 1e39, \"semantic_sampling\": {\"max_tokens\": 24577}, \"source_tokens\": \""
                        + tokens(MAX + 1) + "\"}", tokens},
                {"{\"cfg_scale\": 1e39, \"duration\": 1e39, \"semantic_sampling\": {\"max_tokens\": 24577}}", maxTokens},
                {"{\"cfg_scale\": 1e39, \"duration\": 1e39}", duration},
        };
        for (String[] c : refused)
            assertEquals(c[1], assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked(c[0]), c[0]).getMessage(), c[0]);
        String[] taken = {
                "{\"semantic_tokens\": \"" + tokens(MAX) + "\"}", "{\"source_tokens\": \"" + tokens(MAX) + "\"}",
                "{\"abc_sampling\": {\"max_tokens\": 24576}}", "{\"semantic_sampling\": {\"max_tokens\": 24576}}",
                "{\"duration\": 1000000}", "{\"duration\": 1000000.01}",   // 1000000 as a float
                "{\"duration\": -1e30}", "{\"duration\": 0}",
                "{\"cfg_scale\": 3.4e38}", "{\"cfg_scale\": -3.4e38}", "{\"source_start\": 3.4e38}", "{\"source_end\": -3.4e38}",
                "{\"source_end\": 18446744073709551615}", "{\"cfg_scale\": 3.4028235e38}", "{\"source_start\": -0.0}",
                // a value of a type yue2.cpp ignores, the check ignores too
                "{\"duration\": \"1e39\", \"cfg_scale\": \"1e39\", \"source_start\": [1e39], \"source_end\": {\"x\": 1e39}}",
                "{\"duration\": null, \"cfg_scale\": true}",
                // and a float field the shim doesn't check
                "{\"adapters\": [{\"name\": \"a\", \"scale\": 1e39}], \"semantic_sampling\": {\"temperature\": 1e39}}",
        };
        for (String t : taken) assertDoesNotThrow(() -> Yue2Model.checked(t), t);
        // a request yyjson can't read: not JSON (NaN among it), not an object, a number past a double, half a surrogate pair
        for (String bad : List.of("{\"style\": ", "{\"cfg_scale\": NaN}", "[]", "{\"duration\": 1e999}", "{\"lyrics\": \"la\\ud800\"}"))
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked(bad), bad).getMessage().startsWith("malformed request JSON: "), bad);
    }

    @Test void aRequestThatIsNoJsonObjectIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("[]"));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"style\": "));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"duration\": 1e999}"));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"lyrics\": \"la\\ud800\"}"));
        assertThrows(NullPointerException.class, () -> Yue2Model.checked(null));
    }

    /**
     * Its runs yield the GPU at their engine's steps only if it hands the call's turn on to its engine: GpuWork's own
     * bindTurn binds nothing, and a run that keeps its turn throughout still works, so nothing else would notice.
     */
    @Test void itHandsItsCallsTurnToItsEngine() throws NoSuchMethodException {
        assertEquals(Yue2Model.class, Yue2Model.class.getMethod("bindTurn", GpuGate.Turn.class).getDeclaringClass());
    }
}
