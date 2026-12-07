package org.liberationdata.fornax.acestep;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;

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

    @Test void aRequestThatIsNoJsonObjectIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("[]"));
        assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked("{\"caption\": "));
        assertThrows(NullPointerException.class, () -> AceStepModel.checked(null));
    }
}
