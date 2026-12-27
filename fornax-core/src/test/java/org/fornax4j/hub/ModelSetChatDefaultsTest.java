package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.fornax4j.hub.ModelSet.ChatDefaults;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A catalogue model's own sampling where a chat sets none (#835): MedGemma's frequency penalty, for free text only, an
 * explicit value always winning.
 */
class ModelSetChatDefaultsTest {
    private static final ChatDefaults PENALTY = new ChatDefaults(0.3);
    private static final List<Object> TOOLS = List.of(Map.of("type", "function", "function", Map.of("name", "weather")));

    /** MedGemma alone carries one, 0.3, by its id and its alias; anything else, a fine-tune's base aside, has none. */
    @Test void medgemmaAloneHasAFrequencyPenalty() {
        assertEquals(0.3, ModelCatalog.MEDGEMMA_FREQUENCY_PENALTY);
        assertEquals(new ChatDefaults(0.3), ModelCatalog.require("medgemma-4b").chatDefaults());
        assertEquals(0.3, ModelCatalog.chatDefaults("medgemma-4b").frequencyPenalty());
        assertEquals(0.3, ModelCatalog.chatDefaults("vision:medgemma-4b").frequencyPenalty());
        for (ModelSet m : ModelCatalog.all())
            if (!m.id().equals("medgemma-4b")) assertTrue(m.chatDefaults().isEmpty(), m.id());
        assertSame(ChatDefaults.NONE, ModelCatalog.chatDefaults("qwen3-4b"));
        assertSame(ChatDefaults.NONE, ModelCatalog.chatDefaults("/models/medgemma-1.5-4b-it-Q4_K_M.gguf"), "a GGUF by path");
        assertSame(ChatDefaults.NONE, ModelCatalog.chatDefaults("unsloth/medgemma-1.5-4b-it-GGUF:Q4_K_M"), "by reference");
        assertSame(ChatDefaults.NONE, ModelCatalog.chatDefaults(null));
    }

    /** A request for free text that sets none is given the default, in a new map; the request is left as it was. */
    @Test void freeTextWithoutOneTakesTheDefault() {
        Map<String, Object> req = Map.of("messages", List.of(), "temperature", 0.0);
        Map<String, Object> with = PENALTY.applyTo(req);
        assertEquals(0.3, with.get("frequency_penalty"));
        assertEquals(0.0, with.get("temperature"));
        assertNull(req.get("frequency_penalty"));
        assertEquals(0.3, PENALTY.applyTo(Map.of("response_format", Map.of("type", "text"))).get("frequency_penalty"),
                "a text response_format is free text");
        assertEquals(0.3, PENALTY.applyTo(Map.of("tools", TOOLS, "tool_choice", "none")).get("frequency_penalty"),
                "tools it may not call");
        assertEquals(0.3, PENALTY.applyTo(Map.of("tools", List.of())).get("frequency_penalty"), "no tools");
    }

    /** A request that constrains its output, in any of the ways one can, is asked without it. */
    @Test void aConstrainedRequestIsAskedWithoutIt() {
        List<Map<String, Object>> constrained = List.of(
                Map.of("json_schema", Map.of("type", "object")),                         // fornax-api's responseSchema, a server's json_schema
                Map.of("json_schema", Map.of("type", "object"), "tools", List.of()),
                Map.of("grammar", "root ::= \"yes\" | \"no\""),
                Map.of("response_format", Map.of("type", "json_object")),               // an OpenAI body, as a server is sent it
                Map.of("response_format", Map.of("type", "json_schema", "json_schema", Map.of("schema", Map.of()))),
                Map.of("tools", TOOLS),                                                  // a call is JSON a grammar writes
                Map.of("tools", TOOLS, "tool_choice", "auto"),
                Map.of("tools", TOOLS, "tool_choice", "required"));
        for (Map<String, Object> req : constrained) {
            assertTrue(ChatDefaults.constrained(req), req.toString());
            assertSame(req, PENALTY.applyTo(req), req.toString());
            assertNull(PENALTY.frequencyPenalty(null, true), req.toString());
        }
    }

    /** An explicit value always wins: 0 means off, and 0.5 is 0.5, constrained or not. */
    @Test void anExplicitValueWins() {
        for (double asked : new double[] {0, 0.5, -1}) {
            Map<String, Object> req = Map.of("frequency_penalty", asked);
            assertSame(req, PENALTY.applyTo(req), "" + asked);
            assertEquals(asked, PENALTY.frequencyPenalty(asked, false));
            assertEquals(asked, PENALTY.frequencyPenalty(asked, true));
        }
        assertEquals(0L, PENALTY.applyTo(Map.of("frequency_penalty", 0L)).get("frequency_penalty"), "a whole 0, as JSON reads it");
        assertEquals(0.3, PENALTY.frequencyPenalty(null, false));
        Map<String, Object> asNull = new java.util.HashMap<>();
        asNull.put("frequency_penalty", null);
        assertEquals(0.3, PENALTY.applyTo(asNull).get("frequency_penalty"), "a JSON null sets none");
    }

    /** A model with no defaults sends every request as it is. */
    @Test void aModelWithNoneSendsTheRequestAsItIs() {
        Map<String, Object> req = Map.of("messages", List.of());
        assertSame(req, ChatDefaults.NONE.applyTo(req));
        assertSame(req, ModelCatalog.chatDefaults("qwen3-4b").applyTo(req));
        assertNull(ChatDefaults.NONE.frequencyPenalty(null, false));
        assertTrue(ChatDefaults.NONE.isEmpty());
        assertFalse(PENALTY.isEmpty());
    }

    /** Kept through the set's withers and when a part is dropped; an optional group's own set, another model, has none. */
    @Test void aSetKeepsItsDefaultsAsItIsChanged() {
        ModelSet m = ModelSet.of("m", Kind.VISION, "M", "llama.cpp", Part.of("model", "r/m", "m.gguf"),
                Part.of("mmproj", "r/m", "mmproj.gguf"));
        assertSame(ChatDefaults.NONE, m.chatDefaults());
        assertSame(ChatDefaults.NONE, new ModelSet("m", Kind.CHAT, "M", "x", m.parts(), null, false, List.of(), java.util.Set.of(),
                List.of(), null, null).chatDefaults(), "null is none");
        ModelSet with = m.withChatDefaults(PENALTY);
        assertEquals(PENALTY, with.withLicense("L").withGated(true).withAliases("a").withCapabilities().chatDefaults());
        assertEquals(PENALTY, with.without("mmproj", "-text", " (text)").chatDefaults());
        ModelSet grouped = with.withOptional(new ModelSet.OptionalGroup("g", "G", Kind.CHAT, "llama.cpp", null,
                List.of(Part.of("g", "r/g", "g.gguf"))));
        assertEquals(PENALTY, grouped.chatDefaults());
        assertEquals(PENALTY, grouped.includingAll().chatDefaults());
        assertSame(ChatDefaults.NONE, grouped.group("g").chatDefaults());
    }

    /** A fine-tune of MedGemma behaves as its base, as its capabilities do (ModelCatalog.base). */
    @Test void aFineTuneHasItsBasesDefaults() {
        ModelSet base = ModelCatalog.require("medgemma-4b");
        ModelSet tuned = FineTunes.assemble(base, new ModelSet.FineTune(base.id(), "acme/Med-GGUF", null, "0".repeat(40),
                null, List.of()), Map.of());
        assertEquals(PENALTY, tuned.chatDefaults());
        assertEquals(PENALTY, ModelCatalog.base(tuned).chatDefaults());
    }

    /** OpenAI's range, -2 to 2, as a request's own is checked. */
    @Test void aDefaultIsInOpenAisRange() {
        assertThrows(IllegalArgumentException.class, () -> new ChatDefaults(2.5));
        assertThrows(IllegalArgumentException.class, () -> new ChatDefaults(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new ChatDefaults(Double.POSITIVE_INFINITY));
        assertEquals(-2.0, new ChatDefaults(-2.0).frequencyPenalty());
    }
}
