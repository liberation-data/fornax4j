package org.liberationdata.fornax.internal;

import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;

/**
 * Which way up a JPEG is meant to be seen: a phone stores its picture as the sensor read it and says in its EXIF header
 * how to turn it, which ImageIO doesn't read. Fornax4j Server's image edits and Fornax4j Studio's reference images both
 * put a picture upright with it, before its size is looked at.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the two servers are other
 * modules. Don't build on it: it may change or go in any release.
 */
public final class ExifOrientation {
    private ExifOrientation() {}

    /** A JPEG's EXIF orientation, 1 to 8: which way up a phone's picture is. 1 when there is none, or for another type. */
    public static int of(byte[] b) {
        if (b.length < 4 || (b[0] & 255) != 0xFF || (b[1] & 255) != 0xD8) return 1;
        for (int at = 2; at + 4 <= b.length && (b[at] & 255) == 0xFF; ) {
            if ((b[at + 1] & 255) == 0xFF) { at++; continue; }   // a fill byte
            int marker = b[at + 1] & 255, length = be(b, at + 2, 2);
            if (marker == 0xDA || length < 2) return 1;   // the picture itself
            if (marker == 0xE1 && at + 10 <= b.length && new String(b, at + 4, 4, StandardCharsets.ISO_8859_1).equals("Exif"))
                return exif(b, at + 10, Math.min(b.length, at + 2 + length));
            at += 2 + length;
        }
        return 1;
    }

    /** Whether a picture of this orientation is seen a quarter turned: its width and height swap. */
    public static boolean turned(int orientation) { return orientation >= 5 && orientation <= 8; }

    private static int exif(byte[] b, int tiff, int end) {
        if (tiff + 8 > end) return 1;
        boolean le = b[tiff] == 'I';
        long ifd = tiff + (le ? Integer.toUnsignedLong(le(b, tiff + 4, 4)) : Integer.toUnsignedLong(be(b, tiff + 4, 4)));
        if (ifd + 2 > end) return 1;
        int n = le ? le(b, (int) ifd, 2) : be(b, (int) ifd, 2);
        for (int i = 0; i < n; i++) {
            long e = ifd + 2 + 12L * i;
            if (e + 12 > end) return 1;
            int at = (int) e;
            if ((le ? le(b, at, 2) : be(b, at, 2)) != 0x0112) continue;
            int v = le ? le(b, at + 8, 2) : be(b, at + 8, 2);
            return v >= 1 && v <= 8 ? v : 1;
        }
        return 1;
    }

    private static int be(byte[] b, int at, int n) {
        int v = 0;
        for (int i = 0; i < n; i++) v = v << 8 | b[at + i] & 255;
        return v;
    }

    private static int le(byte[] b, int at, int n) {
        int v = 0;
        for (int i = n - 1; i >= 0; i--) v = v << 8 | b[at + i] & 255;
        return v;
    }

    /** The picture the right way up: itself for orientation 1, or one not from 1 to 8. */
    public static BufferedImage upright(BufferedImage img, int orientation) {
        if (orientation <= 1 || orientation > 8) return img;
        int w = img.getWidth(), h = img.getHeight();
        boolean turned = turned(orientation);
        var out = new BufferedImage(turned ? h : w, turned ? w : h, img.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        var g = out.createGraphics();
        g.drawImage(img, switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, w, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, w, h);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, h);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, h, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, h, w);
            default -> new AffineTransform(0, -1, 1, 0, 0, w);
        }, null);
        g.dispose();
        return out;
    }
}
