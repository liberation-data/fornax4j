package org.fornax4j.demucs;

import org.fornax4j.gpu.GpuGate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** DemucsModel's nested types, and the GPU turn it hands on, which need no native library. */
class OptionsTest {
    @Test
    void optionsRefuseWhatStemsCppWould() {
        var o = DemucsModel.Options.DEFAULT;
        assertThrows(IllegalArgumentException.class, () -> o.withShifts(-1));
        assertThrows(IllegalArgumentException.class, () -> o.withShifts(11));
        assertThrows(IllegalArgumentException.class, () -> o.withOverlap(1));
        assertThrows(IllegalArgumentException.class, () -> o.withOverlap(Float.NaN));
        var ok = o.withShifts(10).withOverlap(0.5f).withSeed(7);
        assertEquals(new DemucsModel.Options(10, 0.5f, 7), ok);
    }

    @Test
    void theRequestIsJsonForEveryOptionsAllowed() {
        var song = new org.fornax4j.Audio(new float[] {0}, new float[] {0}, 44100);
        var o = DemucsModel.Options.DEFAULT;
        assertEquals("{\"shifts\": 0, \"overlap\": -1.0, \"seed\": 0}", DemucsModel.request(song, o));
        assertEquals("{\"shifts\": 0, \"overlap\": -1.0, \"seed\": 0}",
                DemucsModel.request(song, o.withOverlap(Float.NEGATIVE_INFINITY)));   // "-Infinity" isn't JSON
        assertEquals("{\"shifts\": 2, \"overlap\": 0.5, \"seed\": 4294967295}",
                DemucsModel.request(song, o.withShifts(2).withOverlap(0.5f).withSeed(-1)));   // the seed is unsigned
        var silence = new org.fornax4j.Audio(new float[0], new float[0], 44100);
        assertThrows(IllegalArgumentException.class, () -> DemucsModel.request(silence, o));
    }

    @Test
    void weightsByName() {
        assertEquals(DemucsModel.Weights.HTDEMUCS, DemucsModel.Weights.named("htdemucs"));
        assertEquals(DemucsModel.Weights.HTDEMUCS_6S, DemucsModel.Weights.named("htdemucs-6s"));
        assertEquals(DemucsModel.Weights.HTDEMUCS_FT, DemucsModel.Weights.named("HTDEMUCS_ft"));
        assertEquals(DemucsModel.Weights.HTDEMUCS_F16, DemucsModel.Weights.named("htdemucs-f16"));
        assertThrows(IllegalArgumentException.class, () -> DemucsModel.Weights.named("mdx"));
    }

    /**
     * Its runs yield the GPU at their engine's steps only if it hands the call's turn on to its engine: GpuWork's own
     * bindTurn binds nothing, and a run that keeps its turn throughout still works, so nothing else would notice.
     */
    @Test void itHandsItsCallsTurnToItsEngine() throws NoSuchMethodException {
        assertEquals(DemucsModel.class, DemucsModel.class.getMethod("bindTurn", GpuGate.Turn.class).getDeclaringClass());
    }
}
