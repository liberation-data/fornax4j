package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Endpointing.Change;
import org.liberationdata.fornax.Endpointing.Kind;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EndpointingTest {
    static final int FRAME = 512;   // Silero's 32 ms at 16 kHz

    /** Every change these probabilities make, one frame each. */
    static List<Change> changes(Endpointing e, float... probabilities) {
        List<Change> out = new ArrayList<>();
        for (float p : probabilities) out.addAll(e.frame(p));
        return out;
    }

    static float[] repeat(float p, int frames) {
        float[] out = new float[frames];
        java.util.Arrays.fill(out, p);
        return out;
    }

    static float[] join(float[]... parts) {
        float[] out = new float[0];
        for (float[] p : parts) {
            float[] c = java.util.Arrays.copyOf(out, out.length + p.length);
            System.arraycopy(p, 0, c, out.length, p.length);
            out = c;
        }
        return out;
    }

    /** Speech starts after two loud frames in a row, at the first of them; one alone is a click. */
    @Test
    void speechStartsAfterTwoFramesAtTheFirst() {
        var e = new Endpointing(FRAME, 500);
        assertEquals(List.of(), changes(e, 0.1f, 0.9f, 0.1f, 0.9f), "one loud frame at a time: no speech");
        assertEquals(List.of(new Change(Kind.STARTED, 3 * FRAME)), changes(e, 0.6f));
        assertTrue(e.speech());
    }

    /** Between the thresholds nothing changes: a voice near one doesn't flap. */
    @Test
    void betweenTheThresholdsNothingChanges() {
        var e = new Endpointing(FRAME, 500);
        assertEquals(List.of(), changes(e, repeat(0.4f, 50)), "below on: never speech");
        changes(e, 0.9f, 0.9f);
        assertEquals(List.of(), changes(e, repeat(0.4f, 50)), "above off: still speech");
        assertTrue(e.speech());
    }

    /**
     * Speech ends after 100 ms below off (four 32 ms frames), at the first quiet frame; a shorter stop between words
     * isn't an end. The endpoint comes when the silence since that first quiet frame reaches the endpointing time,
     * at the end of that frame, once.
     */
    @Test
    void speechEndsAfterATenthOfASecondAndTheTurnAfterTheEndpointingTime() {
        var e = new Endpointing(FRAME, 500);
        changes(e, 0.9f, 0.9f, 0.9f);
        assertEquals(List.of(), changes(e, 0.1f, 0.1f, 0.1f, 0.9f), "96 ms quiet: a stop between words");
        List<Change> c = changes(e, repeat(0.1f, 40));
        long quiet = 7L * FRAME;
        // 500 ms is 8000 samples: 15.6 frames, so on the 16th frame of silence
        assertEquals(List.of(new Change(Kind.ENDED, quiet), new Change(Kind.ENDPOINT, quiet + 16L * FRAME)), c);
        assertFalse(e.speech());
    }

    /** Speech that comes back before the endpoint is the same turn: no endpoint for that silence. */
    @Test
    void speechBeforeTheEndpointKeepsTheTurn() {
        var e = new Endpointing(FRAME, 500);
        List<Change> c = changes(e, join(repeat(0.9f, 5), repeat(0.1f, 8), repeat(0.9f, 5), repeat(0.1f, 30)));
        assertEquals(List.of(Kind.STARTED, Kind.ENDED, Kind.STARTED, Kind.ENDED, Kind.ENDPOINT),
                c.stream().map(Change::kind).toList());
    }

    /** With no endpointing, speech starts and ends, and no silence ends a turn; silence before any speech never does. */
    @Test
    void withNoEndpointingThereIsNoEndpoint() {
        assertEquals(List.of(), changes(new Endpointing(FRAME, 500), repeat(0.1f, 100)), "silence alone: no turn to end");
        List<Change> c = changes(new Endpointing(FRAME, null), join(repeat(0.9f, 5), repeat(0.1f, 400)));
        assertEquals(List.of(Kind.STARTED, Kind.ENDED), c.stream().map(Change::kind).toList());
    }
}
