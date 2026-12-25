package org.fornax4j.contract;

import org.junit.jupiter.api.Test;
import org.fornax4j.api.Chat;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Model;
import org.fornax4j.api.Speaker;
import org.fornax4j.internal.ImageAgreement;
import org.junit.jupiter.api.Timeout;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What an {@link ImageMaker} does wherever its model runs: {@link InProcessImageMakerIT} and
 * {@link RemoteImageMakerIT}. Tiny images in two steps, so that it runs on a CPU: what is checked is the shape of the
 * answer and its sameness, not the picture.
 */
// 35 minutes a test, not the build's 10 (#1290): a draw waits up to 30 minutes for its result or first step (here and in InProcessImageMakerIT), and its own message says more than a JUnit timeout.
@Timeout(value = 35, unit = TimeUnit.MINUTES)
abstract class ImageMakerContract {

    /** The Fornax the model runs through, opened once for the class. */
    abstract Fornax fornax();

    /** Which side this is, for {@link Sides#GIVEN}. */
    abstract String side();

    ImageMaker maker() { return fornax().imageMaker(Sides.IMAGE); }

    static final ImageRequest TINY = ImageRequest.of("a red fox in the snow").withSize(256, 256).withSteps(2).withSeed(42);

    private static final Map<Class<?>, Image> drawn = new ConcurrentHashMap<>();

    /** {@link #TINY}, drawn once per side: each image costs a minute or so on a CPU. */
    Image drawn() {
        return drawn.computeIfAbsent(getClass(), c -> {
            List<Image> images = maker().generate(TINY);
            assertEquals(1, images.size());
            return images.getFirst();
        });
    }

    @Test
    void drawsAPngOfTheSizeAsked() throws Exception {
        Image image = drawn();
        assertEquals(256, image.width());
        assertEquals(256, image.height());
        BufferedImage read = ImageIO.read(new ByteArrayInputStream(image.png()));
        assertNotNull(read, "not a PNG");
        assertEquals(256, read.getWidth());
        assertEquals(256, read.getHeight());
        int first = read.getRGB(0, 0);
        boolean varied = false;
        for (int y = 0; y < 256 && !varied; y += 8) for (int x = 0; x < 256 && !varied; x += 8) varied = read.getRGB(x, y) != first;
        assertTrue(varied, "an image of one colour");
    }

    /** The same request with the same seed gives the same PNG, asked for off the calling thread too. */
    @Test
    void anAsyncImageIsTheSyncOne() throws Exception {
        List<Image> again = maker().generateAsync(TINY).get(30, TimeUnit.MINUTES);
        assertEquals(1, again.size());
        assertArrayEquals(drawn().png(), again.getFirst().png());
    }

    /**
     * In-process and on a server, the same request draws the same picture: the second side to run checks. The same, not
     * the same bytes: a GPU's sums need not come out alike from run to run (#455: once on Vulkan), and on Metal the
     * in-process side draws differently after the whole suite has run in its JVM (80% of pixels off, by 0.72 of 255 on
     * average and 27 at most; the same 102984-byte PNG in two release suites), where run alone the two sides are
     * identical. So the same size, and at least 30 dB of PSNR ({@link ImageAgreement#psnr}): a difference smaller
     * than a visible one, where another picture scores under 20.
     */
    @Test
    void drawsWhatTheOtherSideDraws() throws Exception {
        Object other = Sides.GIVEN.putIfAbsent("image " + TINY, new Object[] {side(), drawn().png()});
        if (other instanceof Object[] o && !o[0].equals(side())) {
            BufferedImage theirs = ImageIO.read(new ByteArrayInputStream((byte[]) o[1])), ours = ImageIO.read(new ByteArrayInputStream(drawn().png()));
            double psnr = ImageAgreement.psnr(theirs, ours);
            assertTrue(psnr >= 30, "drawn " + o[0] + " and " + side() + ": " + psnr + " dB");
        }
    }

    @Test
    void refusesARequestItCantTake() {
        ImageMaker m = maker();
        assertEquals("prompt is required", assertThrows(IllegalArgumentException.class, () -> m.generate(" ")).getMessage());
        assertEquals("size must be from 64 to 4096 a side, in multiples of 16",
                assertThrows(IllegalArgumentException.class, () -> m.generate(TINY.withSize(250, 250))).getMessage());
        assertEquals("n can be at most 8", assertThrows(IllegalArgumentException.class, () -> m.generate(TINY.withN(9))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> m.generateAsync(TINY.withSteps(0)));
        var file = assertThrows(IllegalArgumentException.class, () -> m.generate(ImageRequest.of("a fox <image:/etc/hosts>").withSize(256, 256)));
        assertTrue(file.getMessage().startsWith("prompt may not name a file"), file.getMessage());
    }

    @Test
    void isAnImageMakerAndNoMore() {
        Model m = fornax().open(Sides.IMAGE);
        assertTrue(m.is(ImageMaker.class));
        assertFalse(m.is(Chat.class));
        assertFalse(m.is(Speaker.class));
    }
}
