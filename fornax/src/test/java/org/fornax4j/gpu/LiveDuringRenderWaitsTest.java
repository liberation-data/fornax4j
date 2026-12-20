package org.fornax4j.gpu;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link LiveDuringRenderIT}'s bound on the Partials beside a render (#1075), on made-up figures, no GPU: each Partial's
 * wait for the GPU (its latency past the alone run's median) is at most the render's longest step and the slack, and
 * their median at most a quarter of that step.
 */
class LiveDuringRenderWaitsTest {
    static final double ALONE_P50_MS = 467, STEP = 7.30;

    @Test
    void aWaitIsTheLatencyPastTheAloneMedian() {
        var waits = LiveDuringRenderIT.waits(List.of(0.467, 1.467, 0.3), ALONE_P50_MS);
        assertEquals(0, waits.get(0), 1e-9);
        assertEquals(1, waits.get(1), 1e-9);
        assertEquals(-0.167, waits.get(2), 1e-9);
    }

    @Test
    void waitsWithinAStepPass() {
        // a busy night's figures: beside's median 2.12 x alone's, over the old 1.5 x bound, but every wait within a step
        var partials = List.of(0.45, 0.989, 0.6, 3.1, STEP + 0.467, STEP + 0.467 + LiveDuringRenderIT.SLACK - 0.01);
        assertDoesNotThrow(() -> LiveDuringRenderIT.assertWaitsWithinStep("video", partials, ALONE_P50_MS, STEP));
    }

    @Test
    void aLongerStepFromALoadedMachineMovesTheBoundWithIt() {
        // the same 8 s wait: over a 6 s step, within an 8 s one, as a busy CPU slows the GPU's steps and its waits alike
        var partials = List.of(0.5, 8.0 + 0.467);
        assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("video", partials, ALONE_P50_MS, 6.0));
        assertDoesNotThrow(() -> LiveDuringRenderIT.assertWaitsWithinStep("video", partials, ALONE_P50_MS, 8.0));
    }

    @Test
    void aWaitAsLongAsTheWholeRenderFails() {
        // never parked: a Partial waits out the render's 11 steps
        var partials = List.of(0.45, 0.5, 11 * STEP, 0.6);
        var e = assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("video", partials, ALONE_P50_MS, STEP));
        assertTrue(e.getMessage().contains("Partial 3 of 4"), e.getMessage());
        assertTrue(e.getMessage().contains("didn't park"), e.getMessage());
    }

    @Test
    void justOverAStepAndTheSlackFails() {
        var partials = List.of(STEP + LiveDuringRenderIT.SLACK + 0.467 + 0.01);
        assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("song", partials, ALONE_P50_MS, STEP));
    }

    @Test
    void aMedianWaitOfHalfAStepFails() {
        // 3 to 4 s waits beside 6.2 s steps, each within a step and the slack: decodes queued behind the rest of a step
        var partials = List.of(0.5, 3.5, 3.9, 4.2, 4.4, 0.6, 3.8);
        var e = assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("video", partials, ALONE_P50_MS, 6.2));
        assertTrue(e.getMessage().contains("median wait"), e.getMessage());
    }

    @Test
    void theBusyNightsMedianPasses() {
        // 12-20's figures: median 989 ms beside against 467 ms alone (a 0.52 s wait), longest 1879 ms, a 7.30 s step
        var partials = List.of(0.5, 0.7, 0.9, 0.95, 0.98, 0.989, 1.0, 1.1, 1.3, 1.5, 1.7, 1.879);
        assertDoesNotThrow(() -> LiveDuringRenderIT.assertWaitsWithinStep("video", partials, ALONE_P50_MS, STEP));
    }

    @Test
    void noPartialsFails() {
        assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("video", List.of(), ALONE_P50_MS, STEP));
    }

    @Test
    void noStepMeasuredFails() {
        assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("video", List.of(0.5), ALONE_P50_MS, Double.NaN));
    }

    @Test
    void aZeroStepFails() {
        assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("video", List.of(0.5), ALONE_P50_MS, 0));
    }

    @Test
    void noAloneMedianFails() {
        // the alone run's median is NaN when it heard no Partials: every wait would be NaN, and NaN passes no bound
        var e = assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("video", List.of(0.5), Double.NaN, STEP));
        assertTrue(e.getMessage().contains("no alone median"), e.getMessage());
    }

    @Test
    void theLoadAverageReadsOrSaysUnknown() {
        String load = LiveDuringRenderIT.loadAverage();
        assertTrue(load.equals("unknown") || load.matches("[0-9.]+ [0-9.]+ [0-9.]+"), load);
    }
}
