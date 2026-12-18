package org.fornax4j.sd;

import org.fornax4j.api.internal.Requests;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.*;

class KeyframeTest {
    private static BufferedImage of(int w, int h, java.util.function.IntBinaryOperator rgb) {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, rgb.applyAsInt(x, y));
        return img;
    }

    private static int grey(BufferedImage img, int x, int y) { return img.getRGB(x, y) & 255; }

    @Test void aPictureOfItsOwnSizeIsLeftAsItIs() {
        var img = of(96, 64, (x, y) -> x * 2 << 16 | y * 3 << 8 | x + y);
        var out = Keyframe.cover(img, 96, 64);
        for (int y = 0; y < 64; y++) for (int x = 0; x < 96; x++) assertEquals(img.getRGB(x, y), out.getRGB(x, y), x + "," + y);
    }

    @Test void theCentreIsKept() {
        // a red band top and bottom, a sixth of the height each, which 3:2 cuts off a square
        var img = of(1024, 1024, (x, y) -> y < 160 || y >= 864 ? 0xFF0000 : 0x00FF00);
        var out = Keyframe.cover(img, 672, 448);
        assertEquals(672, out.getWidth());
        assertEquals(448, out.getHeight());
        for (int y : new int[]{0, 224, 447}) assertEquals(0x00FF00, out.getRGB(300, y) & 0xFFFFFF, "row " + y);
        // and the sides of a wide one
        var wide = of(1000, 500, (x, y) -> x < 240 || x >= 760 ? 0xFF0000 : 0x00FF00);
        var sq = Keyframe.cover(wide, 512, 512);
        for (int x : new int[]{0, 256, 511}) assertEquals(0x00FF00, sq.getRGB(x, 200) & 0xFFFFFF, "column " + x);
    }

    @Test void aFinePatternDoesNotAlias() {
        // one-pixel checks have no detail that 672 places can show: they come out grey, where nearest neighbour gives black and white
        var out = Keyframe.cover(of(1024, 683, (x, y) -> (x + y) % 2 == 0 ? 0xFFFFFF : 0), 672, 448);
        for (int y = 10; y < 438; y += 7) for (int x = 10; x < 662; x += 7) assertEquals(127.5, grey(out, x, y), 12, x + "," + y);
    }

    /** An eighth of the size takes from 48 pixels, not from 6, in which 5-pixel stripes would show. */
    @Test void aWidePatternDoesNotAliasWhenMadeMuchSmaller() {
        var out = Keyframe.cover(of(1024, 1024, (x, y) -> x % 5 < 2 ? 0xFFFFFF : 0), 128, 128);
        for (int x = 10; x < 118; x++) assertEquals(102, grey(out, x, 50), 12, "column " + x);
    }

    @Test void aFlatPictureStaysFlatToItsEdges() {
        for (int[] s : new int[][]{{100, 70}, {1000, 700}, {673, 449}}) {
            var out = Keyframe.cover(of(s[0], s[1], (x, y) -> 0x406080), 672, 448);
            for (int x : new int[]{0, 1, 335, 671}) for (int y : new int[]{0, 1, 447}) assertEquals(0x406080, out.getRGB(x, y) & 0xFFFFFF);
        }
    }

    @Test void anEdgeDoesNotWrapPastBlackAndWhite() {
        var out = Keyframe.cover(of(400, 300, (x, y) -> x < 200 ? 0 : 0xFFFFFF), 600, 450);
        assertEquals(0, grey(out, 10, 10));
        assertEquals(255, grey(out, 590, 10));
        assertEquals(33, grey(out, 299, 50), 3, "made larger, it is three of the picture's own pixels either way");
        for (int x = 290; x < 310; x++) assertTrue(x < 300 ? grey(out, x, 50) < 60 : grey(out, x, 50) > 195, x + ": " + grey(out, x, 50));
    }

    @Test void whatIsTransparentIsWhite() {
        var img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
        assertEquals(0xFFFFFF, Keyframe.cover(img, 64, 64).getRGB(30, 30) & 0xFFFFFF);
        for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++) img.setRGB(x, y, 0x80000000);
        assertEquals(127, grey(Keyframe.cover(img, 64, 64), 30, 30), 1);
    }

    /** Grey is its stored levels, as the engine takes them: getRGB would read them as linear light, and 128 as 188. */
    @Test void greyKeepsItsLevels() {
        var grey = java.awt.color.ColorSpace.getInstance(java.awt.color.ColorSpace.CS_GRAY);
        for (int type : new int[]{java.awt.image.DataBuffer.TYPE_BYTE, java.awt.image.DataBuffer.TYPE_USHORT}) for (boolean alpha : new boolean[]{false, true}) {
            var cm = new java.awt.image.ComponentColorModel(grey, alpha, false, alpha ? 3 : 1, type);
            var img = new BufferedImage(cm, cm.createCompatibleWritableRaster(128, 128), false, null);
            int k = type == java.awt.image.DataBuffer.TYPE_BYTE ? 1 : 257;
            for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++) {
                img.getRaster().setSample(x, y, 0, 100 * k);
                if (alpha) img.getRaster().setSample(x, y, 1, (x < 64 ? 255 : 0) * k);
            }
            var out = Keyframe.cover(img, 64, 64);
            assertEquals(0x646464, out.getRGB(10, 30) & 0xFFFFFF, type + " " + alpha);
            assertEquals(alpha ? 0xFFFFFF : 0x646464, out.getRGB(54, 30) & 0xFFFFFF, type + " " + alpha);
        }
    }

    /** A palette's colours, and its clear one, and 16-bit colour. */
    @Test void indexedAnd16BitPicturesAreRead() {
        byte[] r = {0x40, 0}, g = {0x60, 0}, b = {(byte) 0x80, 0};
        var img = new BufferedImage(128, 128, BufferedImage.TYPE_BYTE_INDEXED, new java.awt.image.IndexColorModel(8, 2, r, g, b, 1));
        for (int y = 0; y < 128; y++) for (int x = 64; x < 128; x++) img.getRaster().setSample(x, y, 0, 1);
        var out = Keyframe.cover(img, 64, 64);
        assertEquals(0x406080, out.getRGB(10, 30) & 0xFFFFFF);
        assertEquals(0xFFFFFF, out.getRGB(54, 30) & 0xFFFFFF);
        var cm = new java.awt.image.ComponentColorModel(java.awt.color.ColorSpace.getInstance(java.awt.color.ColorSpace.CS_sRGB),
                false, false, 1, java.awt.image.DataBuffer.TYPE_USHORT);
        var deep = new BufferedImage(cm, cm.createCompatibleWritableRaster(64, 64), false, null);
        for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) deep.getRaster().setPixel(x, y, new int[]{0x4040, 0x6060, 0x8080});
        assertEquals(0x406080, Keyframe.cover(deep, 64, 64).getRGB(30, 30) & 0xFFFFFF);
    }

    /** Refused before it is scaled, naming the frame: the first or the end one ({@link VideoGeneration#keyframe}). */
    @Test void aPictureTooSmallOrTooLongIsRefused() throws Exception {
        var small = assertThrows(IllegalArgumentException.class, () -> keyframe(Requests.FIRST_FRAME, of(200, 63, (x, y) -> 0)));
        assertEquals("the first frame is too small: 200x63, and each side is at least 64", small.getMessage());
        var tall = assertThrows(IllegalArgumentException.class, () -> keyframe(Requests.END_FRAME, of(100, 241, (x, y) -> 0)));
        assertTrue(tall.getMessage().startsWith("the end frame is too long"), tall.getMessage());
        assertEquals(448, keyframe(Requests.END_FRAME, of(100, 240, (x, y) -> 0)).getHeight());
        assertEquals(448, keyframe(Requests.FIRST_FRAME, of(64, 64, (x, y) -> 0)).getHeight());
    }

    /** One pass's keyframe at 672x448, which needs no ffmpeg. */
    private static BufferedImage keyframe(String frame, BufferedImage img) throws java.io.IOException {
        return VideoGeneration.keyframe(frame, img, 672, 448, false, null);
    }
}
