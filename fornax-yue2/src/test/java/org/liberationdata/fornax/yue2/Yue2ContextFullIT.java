package org.liberationdata.fornax.yue2;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.ContextFullException;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A request yue2.cpp's own check finds too long before it runs, the prompt with no room left for a stage's budget, is
 * refused as too long for the LM's context, as one the LM finds as it runs is (#586, Fornax's patch 0030), and the model
 * draws the next request as it was.
 */
class Yue2ContextFullIT {
    @Test
    void aPromptWithNoRoomForItsBudgetIsContextFull() {
        String dir = System.getProperty("fornax.library.path");
        assumeTrue(dir != null && new java.io.File(dir, System.mapLibraryName("fornax_yue2")).isFile(), "native library not built");
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("yue2")).available(), "YuE2 not downloaded: fornax pull yue2");
        try (var model = new Yue2Model("yue2")) {
            String song = Yue2Provider.request("pop, female vocal, piano", "[verse]\nHello there\n", 6, 7, null);
            // the whole context as the score's budget: any prompt and the end token are more than it holds
            String full = "{\"abc_sampling\": {\"max_tokens\": " + Yue2Model.LM_CONTEXT + "}, " + song.strip().substring(1);
            var e = assertThrows(ContextFullException.class, () -> model.generate(full));
            assertTrue(e.getMessage().contains("context"), e.getMessage());
            assertNotNull(model.generate(song).resolvedRequestJson(), "the model as it was: the next request is drawn");
        }
    }
}
