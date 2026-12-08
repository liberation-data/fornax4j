package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.*;

class ImageAgreementTest {
    static BufferedImage image(int w, int h, int offset) {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, ((x * 3 + y + offset) & 0x7f) * 0x010101);
        return img;
    }

    @Test
    void psnrIsInfiniteForTheSameImageAndFallsWithTheError() {
        BufferedImage a = image(64, 48, 0);
        assertEquals(Double.POSITIVE_INFINITY, ImageAgreement.psnr(a, image(64, 48, 0)));
        BufferedImage offByOne = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 48; y++) for (int x = 0; x < 64; x++) offByOne.setRGB(x, y, a.getRGB(x, y) + 0x010101);
        assertEquals(20 * Math.log10(255), ImageAgreement.psnr(a, offByOne), 1e-9, "every channel off by 1: MSE 1");
        assertTrue(ImageAgreement.psnr(a, image(64, 48, 40)) < 20, "another picture");
    }

    @Test
    void imagesOfDifferentSizesHaveNoFigure() {
        var e = assertThrows(IllegalArgumentException.class, () -> ImageAgreement.psnr(image(64, 48, 0), image(48, 64, 0)));
        assertEquals("sizes differ: 64x48 against 48x64", e.getMessage());
    }
}
