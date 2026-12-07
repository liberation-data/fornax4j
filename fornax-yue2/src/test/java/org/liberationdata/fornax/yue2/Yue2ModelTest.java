package org.liberationdata.fornax.yue2;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** The request Yue2Model hands the engine, checked before anything reaches it (no model or native library needed). */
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
            assertEquals(key + " can list at most 24576 frames, not 24577", e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> Yue2Model.checkRequest(Map.of(key, tokens(MAX + 1))));
            assertDoesNotThrow(() -> Yue2Model.checkRequest(Map.of(key, longest)));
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
            assertEquals(key + ".max_tokens must be from 1 to 24576, not 24577", e.getMessage());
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

    @Test void aRequestThatIsNoJsonObjectIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("[]"));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"style\": "));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"duration\": 1e999}"));
        assertThrows(IllegalArgumentException.class, () -> Yue2Model.checked("{\"lyrics\": \"la\\ud800\"}"));
        assertThrows(NullPointerException.class, () -> Yue2Model.checked(null));
    }
}
