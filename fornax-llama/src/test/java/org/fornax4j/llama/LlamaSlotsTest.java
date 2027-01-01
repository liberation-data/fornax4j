package org.fornax4j.llama;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** What the slots constructor refuses before it loads anything: no model or native library needed. */
class LlamaSlotsTest {
    static final String NONE = "/no/such/model.gguf";

    @Test void slotsNeedAtLeastOneAndEachSlotsContextSize() {
        var e = assertThrows(IllegalArgumentException.class, () -> new LlamaModel(NONE, -1, 2048, 0));
        assertTrue(e.getMessage().contains("slots must be at least 1"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> new LlamaModel(NONE, -1, 0, 2));
        assertTrue(e.getMessage().contains("each slot's context size"), e.getMessage());
    }

    /** The constructor with every load option (#1043) takes an mmproj and slots: both at once are refused, as is no slot. */
    @Test void theEveryOptionConstructorRefusesAnMmprojWithSlots() {
        for (boolean full : new boolean[]{true, false}) {
            var e = assertThrows(IllegalArgumentException.class, () -> new LlamaModel(NONE, "/no/such/mmproj.gguf", -1, 2048, 2, full));
            assertTrue(e.getMessage().contains("aren't batched yet"), e.getMessage());
            e = assertThrows(IllegalArgumentException.class, () -> new LlamaModel(NONE, null, -1, 2048, 0, full));
            assertTrue(e.getMessage().contains("slots must be at least 1"), e.getMessage());
        }
    }

    @Test void anIsolatedModelWithSlotsChecksTheSameBeforeItStartsAWorker() {
        var e = assertThrows(IllegalArgumentException.class, () -> LlamaModel.isolated(NONE, -1, 0, 2));
        assertTrue(e.getMessage().contains("each slot's context size"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> LlamaModel.isolated(NONE, -1, 2048, 0));
        assertTrue(e.getMessage().contains("slots must be at least 1"), e.getMessage());
    }

    /** A worker's config with slots for a mode that isn't chat (the parent never sends one) is refused as it loads. */
    @Test void slotsAreForChatOnly() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> new LlamaService(LlamaService.config(NONE, null, LlamaModel.Mode.EMBED, -1, 2048, 2, true)));
        assertTrue(e.getMessage().contains("slots are for chat"), e.getMessage());
    }
}
