package org.fornax4j.sd;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.Kernel;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** The measures of {@link LtxNightlyClipIT}, on frames and sounds made for them: each tells the fault from the good. */
class ClipMeasuresTest {

    static BufferedImage blurred(BufferedImage img, int radius) {
        int side = 2 * radius + 1;
        float[] k = new float[side * side];
        Arrays.fill(k, 1f / k.length);
        var out = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB);
        return new ConvolveOp(new Kernel(side, side, k), ConvolveOp.EDGE_NO_OP, null).filter(img, out);
    }

    @Test void aBlurredFrameIsLessSharp() {
        var sharp = LtxNightlyClipIT.firstFrame(320, 192);
        double s = ClipMeasures.sharpness(sharp);
        assertTrue(s > 100, "the drawn picture has edges: " + s);
        assertTrue(ClipMeasures.sharpness(blurred(sharp, 1)) < 0.3 * s);
        assertTrue(ClipMeasures.sharpness(blurred(sharp, 2)) < ClipMeasures.sharpness(blurred(sharp, 1)));
    }

    @Test void aFlatFrameHasNoSharpness() {
        var flat = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) flat.setRGB(x, y, 0x406080);
        assertEquals(0, ClipMeasures.sharpness(flat), 1e-9);
    }

    @Test void aClipThatSmearsLosesSharpnessAtItsEnd() {
        var sharp = LtxNightlyClipIT.firstFrame(320, 192);
        var soft = blurred(sharp, 2);
        var holds = List.of(sharp, sharp, sharp, sharp, sharp, sharp, sharp);
        var smears = List.of(sharp, sharp, sharp, sharp, soft, soft, soft);
        assertEquals(1, ClipMeasures.endOverStart(ClipMeasures.sharpnessAlong(holds), 3), 1e-9);
        assertTrue(ClipMeasures.endOverStart(ClipMeasures.sharpnessAlong(smears), 3) < 0.3);
        assertEquals(1, ClipMeasures.endOverStart(new double[]{9, 1, 1, 1, 1, 1, 1}, 3), 1e-9, "frame 0 is left out");
        assertThrows(IllegalArgumentException.class, () -> ClipMeasures.endOverStart(new double[6], 3));
    }

    /**
     * A weave at the grid's period, as a decoder makes it when every latent cell carries the same texture (one 32-pixel
     * tile of ±8 grey levels, repeated), stands out of a picture's own texture, which has none.
     */
    @Test void aWeaveAtTheGridsPeriodShows() {
        var plain = LtxNightlyClipIT.firstFrame(320, 192);
        var random = new Random(32);
        int[][] tile = new int[32][32];
        for (int[] row : tile) for (int i = 0; i < 32; i++) row[i] = random.nextInt(17) - 8;
        var woven = new BufferedImage(320, 192, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 192; y++)
            for (int x = 0; x < 320; x++) {
                int p = plain.getRGB(x, y);
                int d = tile[y % 32][x % 32];
                int r = clamp((p >> 16 & 255) + d), g = clamp((p >> 8 & 255) + d), b = clamp((p & 255) + d);
                woven.setRGB(x, y, r << 16 | g << 8 | b);
            }
        double without = ClipMeasures.gridEnergy(plain, 32), with = ClipMeasures.gridEnergy(woven, 32);
        assertTrue(without < 3, "the drawn picture has no grid of its own: " + without);
        assertTrue(with > 2 * without, with + " against " + without);
        assertThrows(IllegalArgumentException.class, () -> ClipMeasures.gridEnergy(plain, 30));
    }

    static int clamp(int v) { return Math.max(0, Math.min(255, v)); }

    static float[] tone(int rate, double seconds) {
        float[] s = new float[(int) (rate * seconds)];
        for (int i = 0; i < s.length; i++) {
            double t = i / (double) rate;
            s[i] = (float) (0.3 * Math.sin(2 * Math.PI * 220 * t) + 0.15 * Math.sin(2 * Math.PI * 440 * t) + 0.05 * Math.sin(2 * Math.PI * 660 * t));
        }
        return s;
    }

    static float[] whiteNoise(int rate, double seconds, double amplitude) {
        var random = new Random(7);
        float[] s = new float[(int) (rate * seconds)];
        for (int i = 0; i < s.length; i++) s[i] = (float) (amplitude * random.nextGaussian());
        return s;
    }

    @Test void aToneIsNotNoise() {
        double tone = ClipMeasures.spectralFlatness(tone(48_000, 1), 48_000);
        double noise = ClipMeasures.spectralFlatness(whiteNoise(48_000, 1, 0.1), 48_000);
        assertTrue(tone < 0.05, "tone " + tone);
        assertTrue(noise > 0.7, "noise " + noise);
    }

    @Test void levelIsInDecibelsOfFullScale() {
        float[] full = new float[4096];
        Arrays.fill(full, 1f);
        assertEquals(0, ClipMeasures.levelDb(full), 1e-9);
        assertEquals(-20 * Math.log10(Math.sqrt(2)) - 20 * Math.log10(1 / 0.3), ClipMeasures.levelDb(oneSine(0.3)), 0.05);
        assertEquals(Double.NEGATIVE_INFINITY, ClipMeasures.levelDb(new float[4096]));
    }

    static float[] oneSine(double amplitude) {
        float[] s = new float[48_000];
        for (int i = 0; i < s.length; i++) s[i] = (float) (amplitude * Math.sin(2 * Math.PI * 1000 * i / 48_000.0));
        return s;
    }

    /** A sound with pauses has its floor far below its level; steady noise has it at its level. */
    @Test void steadyNoiseHasItsFloorAtItsLevel() {
        float[] noise = whiteNoise(48_000, 1, 0.1);
        assertEquals(ClipMeasures.levelDb(noise), ClipMeasures.noiseFloorDb(noise), 1.5);
        float[] notes = tone(48_000, 1);
        for (int i = 0; i < notes.length; i++) if ((i / 6000) % 2 == 1) notes[i] = 0;   // an eighth of a second on, one off
        assertTrue(ClipMeasures.noiseFloorDb(notes) < ClipMeasures.levelDb(notes) - 40);
    }
}
