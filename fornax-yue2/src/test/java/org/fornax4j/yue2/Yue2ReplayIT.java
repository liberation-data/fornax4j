package org.fornax4j.yue2;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The request YuE2 hands back ({@link Yue2Model.Result#resolvedRequestJson()}) replays, with a real model rather than
 * the request text alone: taken again under {@link Yue2Model#MAX_FRAMES} and {@link Yue2Model#checked}, it renders the
 * same song.
 *
 * <p>A replay is bit for bit the same as another replay of it, on the same machine and backend. It is close to the
 * first render but not bit for bit: the first render fills the attention cache the NAR reads one token at a time as it
 * draws, a replay fills it in one forward, and the GPU sums those in another order (yue2.cpp's pipeline.h). Measured
 * on Vulkan (gfx1151, a 6 s song): 34 dB of signal to difference, a correlation of 0.9998.
 */
@Models("yue2")
class Yue2ReplayIT {
    @Test
    void aSongMadeAgainFromItsResolvedRequestIsTheSameSong() {
        String dir = System.getProperty("fornax.library.path");
        assumeTrue(dir != null && new java.io.File(dir, System.mapLibraryName("fornax_yue2")).isFile(), "native library not built");
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("yue2")).available(), "YuE2 not downloaded: fornax pull yue2");
        try (var model = new Yue2Model("yue2")) {
            var first = model.generate(Yue2Provider.request("pop, female vocal, piano", "[verse]\nHello there\n", 6, 7, null));
            String replay = first.resolvedRequestJson();
            assertNotNull(replay, "YuE2 hands back the request it ran");
            assertDoesNotThrow(() -> Yue2Model.checked(replay), "the handed-back request passes the gate");

            var again = model.generate(replay);
            var third = model.generate(replay);
            assertEquals(replay, again.resolvedRequestJson(), "a replay hands back the request it was given");
            assertEquals(first.audio().sampleRate(), again.audio().sampleRate());
            assertEquals(first.audio().left().length, again.audio().left().length, "the same length");
            assertArrayEquals(again.audio().left(), third.audio().left(), "replays: the same left samples, bit for bit");
            assertArrayEquals(again.audio().right(), third.audio().right(), "replays: the same right samples, bit for bit");

            assertTrue(rms(first.audio().left()) > 1e-3, "not silence");
            // 20 dB leaves 14 below the measured 34; a different song sits near 0 dB or below
            assertTrue(snrDb(first.audio().left(), again.audio().left()) > 20, "the first render and its replay: the same song, left");
            assertTrue(snrDb(first.audio().right(), again.audio().right()) > 20, "the first render and its replay: the same song, right");
        }
    }

    private static double rms(float[] a) {
        double sum = 0;
        for (float s : a) sum += s * (double) s;
        return Math.sqrt(sum / a.length);
    }

    /** The signal to difference ratio of b against a, in dB. */
    private static double snrDb(float[] a, float[] b) {
        double signal = 0, difference = 0;
        for (int i = 0; i < a.length; i++) {
            signal += a[i] * (double) a[i];
            difference += (a[i] - (double) b[i]) * (a[i] - (double) b[i]);
        }
        return difference == 0 ? Double.POSITIVE_INFINITY : 10 * Math.log10(signal / difference);
    }
}
