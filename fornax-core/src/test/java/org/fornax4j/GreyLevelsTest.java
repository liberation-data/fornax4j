package org.fornax4j;

import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class GreyLevelsTest {

    /** 8-bit levels as stored, row by row; getRGB would make 100 into 168. */
    @Test void eightBitGreyKeepsItsLevels() {
        var img = new BufferedImage(2, 2, BufferedImage.TYPE_BYTE_GRAY);
        img.getRaster().setSample(0, 0, 0, 100);
        img.getRaster().setSample(1, 0, 0, 0);
        img.getRaster().setSample(0, 1, 0, 255);
        img.getRaster().setSample(1, 1, 0, 7);
        assertArrayEquals(new byte[] {100, 0, (byte) 255, 7}, GreyLevels.of(img));
    }

    /** 16-bit levels keep their high byte, as stb_image reads them. */
    @Test void sixteenBitGreyKeepsTheHighByte() {
        var img = new BufferedImage(2, 1, BufferedImage.TYPE_USHORT_GRAY);
        img.getRaster().setSample(0, 0, 0, 100 << 8 | 0xff);
        img.getRaster().setSample(1, 0, 0, 0xffff);
        assertArrayEquals(new byte[] {100, (byte) 255}, GreyLevels.of(img));
    }

    /** Fewer than 8 bits are spread over 0..255, so the brightest level is white. */
    @Test void fewerBitsAreScaledToEight() {
        var cm = new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_GRAY), new int[] {4}, false, false,
                Transparency.OPAQUE, DataBuffer.TYPE_BYTE);
        var img = new BufferedImage(cm, cm.createCompatibleWritableRaster(3, 1), false, null);
        img.getRaster().setSample(0, 0, 0, 0);
        img.getRaster().setSample(1, 0, 0, 5);
        img.getRaster().setSample(2, 0, 0, 15);
        assertArrayEquals(new byte[] {0, 85, (byte) 255}, GreyLevels.of(img));
    }

    /** As RGB, a grey level goes to all three channels as stored; a colour pixel keeps its channels, less alpha. */
    @Test void rgbIsTheGreyLevelsOrTheColoursWithoutAlpha() {
        var grey = new BufferedImage(2, 1, BufferedImage.TYPE_BYTE_GRAY);
        grey.getRaster().setSample(0, 0, 0, 100);
        grey.getRaster().setSample(1, 0, 0, 255);
        assertArrayEquals(new byte[] {100, 100, 100, (byte) 255, (byte) 255, (byte) 255}, GreyLevels.rgb(grey));
        var colour = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB);
        colour.setRGB(0, 0, 0x80102030);
        colour.setRGB(1, 0, 0xff405060);
        assertArrayEquals(new byte[] {0x10, 0x20, 0x30, 0x40, 0x50, 0x60}, GreyLevels.rgb(colour));
    }

    /** Grey with alpha (as ImageIO reads a grey-and-alpha PNG): the grey band as stored, the alpha band dropped. */
    @Test void greyWithAlphaKeepsItsLevels() {
        var cm = new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_GRAY), true, false,
                Transparency.TRANSLUCENT, DataBuffer.TYPE_BYTE);
        var img = new BufferedImage(cm, cm.createCompatibleWritableRaster(1, 1), false, null);
        img.getRaster().setSample(0, 0, 0, 100);
        img.getRaster().setSample(0, 0, 1, 7);
        assertArrayEquals(new byte[] {100, 100, 100}, GreyLevels.rgb(img));
    }

    @Test void aColourImageHasNoGreyLevels() {
        assertNull(GreyLevels.of(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)));
        assertNull(GreyLevels.of(new BufferedImage(1, 1, BufferedImage.TYPE_BYTE_BINARY)));   // a palette, even of greys
    }
}
