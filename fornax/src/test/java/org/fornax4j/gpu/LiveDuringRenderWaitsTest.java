package org.fornax4j.gpu;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link LiveDuringRenderIT}'s bound on the Partials beside a render (#1075), on made-up figures and the nightlies' own,
 * no GPU: each Partial's wait for the GPU (its latency past the alone run's median) is at most the render's longest
 * step and the slack, and their median at most {@link LiveDuringRenderIT#MEDIAN_WAIT_SHARE} of that step.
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

    /** Every nightly that printed a longest step (12-17 to 12-20): its p50 and max beside, alone's p50, its step. */
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "12-17 vulkan song, 372, 386, 1393, 1.14", "12-17 vulkan video, 390, 428, 1180, 6.23",
            "12-18 vulkan song, 427, 462, 1191, 1.60", "12-18 vulkan video, 452, 523, 1632, 6.41",
            "12-19 vulkan song, 690, 501, 1515, 1.74", "12-19 vulkan video, 474, 471, 1787, 6.03",
            "12-20 vulkan song, 425, 470, 1296, 1.28", "12-20 vulkan video, 467, 989, 1879, 7.30",
            "12-17 hip song, 442, 469, 1567, 1.34", "12-17 hip video, 452, 442, 1018, 1.99",
            "12-18 hip song, 437, 440, 1287, 1.27", "12-18 hip video, 434, 470, 1029, 2.30",
            "12-19 hip song, 514, 533, 1675, 1.37", "12-19 hip video, 519, 578, 1148, 3.56",
            "12-20 hip song, 416, 435, 1181, 1.17", "12-20 hip video, 415, 442, 2726, 4.08",
            "12-17 metal song, 636, 780, 1120, 1.52", "12-18 metal song, 613, 700, 1264, 1.78",
            "12-19 metal song, 612, 666, 1110, 1.51", "12-20 metal song, 620, 709, 1110, 1.69"})
    void everyMeasuredNightPassesWithAMargin(String night, double aloneMs, double p50Ms, double maxMs, double step) {
        // two Partials make the lower one the median, as Pass.p50 takes it
        assertDoesNotThrow(() -> LiveDuringRenderIT.assertWaitsWithinStep(night,
                List.of(p50Ms / 1000, maxMs / 1000), aloneMs, step));
        // a median wait half as long again still passes: the share isn't so tight a slightly busier night fails it
        double slower = (aloneMs + 1.5 * (p50Ms - aloneMs)) / 1000;
        assertDoesNotThrow(() -> LiveDuringRenderIT.assertWaitsWithinStep(night, List.of(slower), aloneMs, step));
    }

    @Test
    void aMedianWaitAQuarterOfAStepAllowedNowFails() {
        // 1.6 s median waits beside the busy night's 7.3 s step, three times its 0.52 s: within 0.25 x, over 0.15 x
        var video = List.of(0.5, 2.067, 2.067, 2.1, 0.6);
        assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("video", video, ALONE_P50_MS, STEP));
        // 0.3 s median waits beside a song's 1.5 s steps, twice Metal's worst night
        var song = List.of(0.5, 0.92, 0.92, 0.95, 0.6);
        assertThrows(AssertionError.class,
                () -> LiveDuringRenderIT.assertWaitsWithinStep("song", song, 620, 1.5));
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
