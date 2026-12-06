package org.liberationdata.fornax.acestep;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.hub.ModelCatalog;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** acestep.cpp's request as fornax song and Fornax4j Server send it, without the engine. */
class AceStepProviderTest {

    private static Map<?, ?> request(String set, String lyrics, Integer steps) {
        return (Map<?, ?>) Json.parse(AceStepProvider.request(ModelCatalog.require(set), "folk, \"warm\" voice", lyrics, 30, 42, steps));
    }

    /** The request's caption, length and seed (both the DiT's and the LM's), with the turbo DiT's 8 steps unless asked. */
    @Test void carriesTheRequestWithTheTurboStepsByDefault() {
        var r = request("ace-step", "[Verse] la", null);
        assertEquals("folk, \"warm\" voice", r.get("caption"));
        assertEquals("[Verse] la", r.get("lyrics"));
        assertEquals(30L, r.get("duration"));
        assertEquals(42L, r.get("seed"));
        assertEquals(42L, r.get("lm_seed"));
        assertEquals((long) AceStepProvider.STEPS, r.get("inference_steps"));
        assertEquals(20L, request("ace-step", null, 20).get("inference_steps"));
    }

    /** No lyrics: a set with the lyric LM writes its own (an empty string asks it to); one without makes an instrumental. */
    @Test void noLyricsAreTheLmsOrAnInstrumental() {
        assertEquals("", request("ace-step", null, null).get("lyrics"));
        assertEquals("", request("ace-step-xl", null, null).get("lyrics"));
        assertEquals("[Instrumental]", request("ace-step-turbo", null, null).get("lyrics"));
        assertEquals("[Instrumental]", request("ace-step-xl-turbo", null, null).get("lyrics"));
        assertEquals("[Chorus] oh", request("ace-step-turbo", "[Chorus] oh", null).get("lyrics"), "given lyrics are sung");
    }
}
