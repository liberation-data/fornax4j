package org.fornax4j.examples;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VideoClipTest {
    @Test
    void devInTwoStageIsRefusedBeforeItsFilesAreLookedFor() {
        System.setProperty("model", "dev");
        System.setProperty("recipe", "two-stage");
        try {
            var e = assertThrows(IllegalArgumentException.class, () -> VideoClip.main(new String[] {"out.mp4", "x"}));
            assertTrue(e.getMessage().contains("-Dmodel=distilled"), e.getMessage());
        } finally {
            System.clearProperty("model");
            System.clearProperty("recipe");
        }
    }
}
