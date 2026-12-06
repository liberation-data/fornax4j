package org.liberationdata.fornax.yue2;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** yue2.cpp's request as fornax song and Fornax4j Server send it, without the engine. */
class Yue2ProviderTest {

    /** The style, lyrics, length and both seeds; steps only where asked, else the engine's own. */
    @Test void carriesTheRequestWithTheEnginesStepsByDefault() {
        var r = (Map<?, ?>) Json.parse(Yue2Provider.request("rock\n\"loud\"", "[verse] yeah", 60, 9, null));
        assertEquals("rock\n\"loud\"", r.get("style"));
        assertEquals("[verse] yeah", r.get("lyrics"));
        assertEquals(60L, r.get("duration"));
        assertEquals(9L, r.get("seed"));
        assertEquals(9L, r.get("lm_seed"));
        assertFalse(r.containsKey("steps"), "the engine's own");
        assertEquals(16L, ((Map<?, ?>) Json.parse(Yue2Provider.request("rock", null, 60, 9, 16))).get("steps"));
    }

    /** No lyrics: YuE2 writes its own, asked by an empty string. */
    @Test void noLyricsAreYuE2sOwn() {
        assertEquals("", ((Map<?, ?>) Json.parse(Yue2Provider.request("rock", null, 60, 9, null))).get("lyrics"));
    }
}
