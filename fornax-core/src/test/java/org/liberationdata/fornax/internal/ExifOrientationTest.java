package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ExifOrientationTest {
    private static BufferedImage of(int w, int h, java.util.function.IntBinaryOperator rgb) {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, rgb.applyAsInt(x, y));
        return img;
    }

    /** A 2x3 picture whose corners differ, turned each way and back. */
    @Test void everyOrientationIsPutUpright() {
        int[] a = {0x010000, 0x020000, 0x030000, 0x040000, 0x050000, 0x060000};
        var want = of(2, 3, (x, y) -> a[y * 2 + x]);
        java.util.function.IntFunction<BufferedImage> stored = o -> o < 5
                ? of(2, 3, (x, y) -> a[(o == 3 || o == 4 ? 2 - y : y) * 2 + (o == 2 || o == 3 ? 1 - x : x)])
                : of(3, 2, (x, y) -> a[switch (o) {
                    case 5 -> x * 2 + y;              // transposed
                    case 6 -> x * 2 + (1 - y);        // needs a quarter turn clockwise
                    case 7 -> (2 - x) * 2 + (1 - y);  // transverse
                    default -> (2 - x) * 2 + y;       // needs a quarter turn back
                }]);
        for (int o = 1; o <= 8; o++) {
            var got = ExifOrientation.upright(stored.apply(o), o);
            assertEquals(2, got.getWidth(), "orientation " + o);
            for (int y = 0; y < 3; y++) for (int x = 0; x < 2; x++)
                assertEquals(want.getRGB(x, y), got.getRGB(x, y), "orientation " + o + " at " + x + "," + y);
        }
    }

    static byte[] jpeg(boolean le, int orientation, int... ifdOffset) {
        var b = new ByteArrayOutputStream();
        b.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 4, 1, 2});   // another segment first
        b.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xE1, 0, 2 + 6 + 8 + 2 + 12, 'E', 'x', 'i', 'f', 0, 0});
        int off = ifdOffset.length > 0 ? ifdOffset[0] : 8;
        b.writeBytes(le ? new byte[]{'I', 'I', 42, 0, (byte) off, 0, 0, (byte) (off >> 24), 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, (byte) orientation, 0, 0, 0}
                : new byte[]{'M', 'M', 0, 42, 0, 0, 0, (byte) off, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) orientation, 0, 0});
        return b.toByteArray();
    }

    @Test void theOrientationIsReadInEitherByteOrder() {
        for (int o = 1; o <= 8; o++) {
            assertEquals(o, ExifOrientation.of(jpeg(true, o)));
            assertEquals(o, ExifOrientation.of(jpeg(false, o)));
        }
        assertEquals(1, ExifOrientation.of(jpeg(true, 9)));
        assertEquals(1, ExifOrientation.of(new byte[0]));
        assertEquals(1, ExifOrientation.of(new byte[]{(byte) 0x89, 'P', 'N', 'G'}));
        assertEquals(1, ExifOrientation.of(jpeg(true, 6, 0x7F000010)), "an offset past the end");
        assertEquals(1, ExifOrientation.of(jpeg(true, 6, 0xF0000010)), "an offset past 2 GB");
    }

    /** A marker may have any number of fill bytes before it. */
    @Test void fillBytesBeforeAMarkerAreSkipped() {
        byte[] b = jpeg(false, 6), filled = new byte[b.length + 2];
        System.arraycopy(b, 0, filled, 0, 8);
        filled[8] = filled[9] = (byte) 0xFF;
        System.arraycopy(b, 8, filled, 10, b.length - 8);
        assertEquals(6, ExifOrientation.of(filled));
        byte[] all = new byte[4096];
        java.util.Arrays.fill(all, (byte) 0xFF);
        all[1] = (byte) 0xD8;
        assertEquals(1, ExifOrientation.of(all));
    }

    /** XMP is an APP1 segment too, and may come first; nothing after the start of the scan is a header. */
    @Test void onlyAnExifSegmentBeforeTheScanIsRead() {
        byte[] b = jpeg(false, 6), xmp = b.clone(), scan = b.clone();
        xmp[3] = (byte) 0xE1;
        assertEquals(6, ExifOrientation.of(xmp));
        scan[3] = (byte) 0xDA;
        assertEquals(1, ExifOrientation.of(scan));
    }

    /** A phone's header names its maker and model first. */
    @Test void theOrientationNeedNotBeTheFirstEntry() {
        byte[] b = jpeg(false, 6), two = new byte[b.length + 12];
        System.arraycopy(b, 0, two, 0, 28);
        two[11] += 12;   // the segment's length
        two[27] = 2;     // the entries
        two[28] = 1;
        two[29] = 0x0F;  // Make
        two[39] = 8;     // not to be taken for the orientation
        System.arraycopy(b, 28, two, 40, 12);
        assertEquals(6, ExifOrientation.of(two));
    }

    @Test void anEntryPastTheSegmentsEndIsNotRead() {
        byte[] b = jpeg(false, 6);
        b[11] = 20;   // ends before its entry does
        assertEquals(1, ExifOrientation.of(b));
    }

    @Test void whatIsTransparentStaysSoWhenTurned() {
        var img = new BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, 0xFF010203);
        var out = ExifOrientation.upright(img, 6);
        assertEquals(0xFF010203, out.getRGB(1, 0));
        assertEquals(0, out.getRGB(0, 2) >>> 24);
    }

    /** 5 to 8 are seen a quarter turned, their width and height swapped; 1 to 4, and an unknown one, are not. */
    @Test void onlyFiveToEightAreTurned() {
        for (int o = 0; o <= 9; o++) assertEquals(o >= 5 && o <= 8, ExifOrientation.turned(o), "orientation " + o);
    }

    @Test void anUnknownOrientationLeavesThePictureAsItIs() {
        var img = of(3, 2, (x, y) -> x);
        for (int o : new int[]{0, 1, 9}) assertSame(img, ExifOrientation.upright(img, o));
    }

    /** Cut anywhere, or any byte of it changed, it is an orientation or 1, and never an exception. */
    @Test void aDamagedHeaderIsNoOrientation() {
        byte[] whole = jpeg(false, 6);
        for (int n = 0; n < whole.length; n++) assertTrue(ExifOrientation.of(java.util.Arrays.copyOf(whole, n)) >= 1);
        for (int i = 0; i < whole.length; i++) for (int v : new int[]{0, 1, 127, 128, 255}) {
            byte[] b = whole.clone();
            b[i] = (byte) v;
            int o = ExifOrientation.of(b);
            assertTrue(o >= 1 && o <= 8);
        }
    }
}
