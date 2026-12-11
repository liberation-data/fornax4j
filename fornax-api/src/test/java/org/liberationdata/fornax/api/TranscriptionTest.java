package org.liberationdata.fornax.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TranscriptionTest {

    /** A word from before probabilities, made with three arguments, has none: as from a server older than them. */
    @Test
    void aWordMadeWithoutAProbabilityHasNone() {
        var w = new Transcription.Word("kiln", 0, 1);
        assertNull(w.probability());
        assertEquals(new Transcription.Word("kiln", 0, 1, null), w);
        assertEquals(0.5, new Transcription.Word("kiln", 0, 1, 0.5).probability());
    }

    @Test
    void aProbabilityIsFromZeroToOne() {
        assertEquals(0.0, new Transcription.Word("kiln", 0, 1, 0.0).probability());
        assertEquals(1.0, new Transcription.Word("kiln", 0, 1, 1.0).probability());
        for (double p : new double[] {-0.01, 1.01, Double.NaN, Double.POSITIVE_INFINITY}) {
            var e = assertThrows(IllegalArgumentException.class, () -> new Transcription.Word("kiln", 0, 1, p), "" + p);
            assertEquals("probability must be from 0 to 1, not " + p, e.getMessage());
        }
    }
}
