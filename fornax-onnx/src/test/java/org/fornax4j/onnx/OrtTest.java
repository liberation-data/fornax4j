package org.fornax4j.onnx;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The binding's decisions that need no library: which versions it calls, and which failures break a session. */
class OrtTest {

    @Test
    void aLibraryOlderThanTheApiOrWithAVersionItCantReadIsRefused() {
        for (String v : new String[] {"1.29.0", "1.29", "1.30.1", "2.0.0", "1.29.0-dev"}) {
            assertTrue(Ort.atLeast(v, 1, Ort.API_VERSION), v);
        }
        for (String v : new String[] {"1.28.2", "0.99.0", "1", "", "one.29", "1.x"}) {
            assertFalse(Ort.atLeast(v, 1, Ort.API_VERSION), v);
        }
    }

    @Test
    void whatBreaks() {
        for (int code : new int[] {1, 5, 6, 11, 15}) assertTrue(OrtSession.breaks(code), "code " + code);
        for (int code : new int[] {-1, 0, 2, 9}) assertFalse(OrtSession.breaks(code), "code " + code);
    }
}
