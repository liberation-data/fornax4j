package org.fornax4j.yue2;

import org.junit.jupiter.api.Test;
import org.fornax4j.SingleModelEngine;

import static org.junit.jupiter.api.Assertions.*;

/** Yue2Model's result from fornax_yue2_run's output, which needs no model. */
class Yue2ResultTest {
    @Test
    void theReplayRequestComesBackAsYue2CppWroteIt() {
        float[] l = {1, 2}, r = {3, 4};
        // as the shim writes it: the replay request quoted into a string, the score beside it
        String json = "{\"request\": \"{\\\"abc\\\": \\\"X:1\\\\nK:C\\\", \\\"seed\\\": 7}\", \"score\": \"X:1\\nK:C\"}";
        var result = Yue2Model.result(new SingleModelEngine.Output(json, new float[][] {l, r}, 48000));
        assertEquals("{\"abc\": \"X:1\\nK:C\", \"seed\": 7}", result.resolvedRequestJson());
        assertEquals("X:1\nK:C", result.abcScore());
        assertArrayEquals(l, result.audio().left());
        assertArrayEquals(r, result.audio().right());
        assertEquals(48000, result.audio().sampleRate());
    }
}
