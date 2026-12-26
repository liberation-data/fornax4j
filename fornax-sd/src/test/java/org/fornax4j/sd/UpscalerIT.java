package org.fornax4j.sd;

import org.fornax4j.Models;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import java.awt.image.BufferedImage;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Upscaler on its model thread, with RealESRGAN_x4plus on a 16x16 image when the weights are in the Hugging Face
 * cache; skipped otherwise.
 */
@Models("Comfy-Org/Real-ESRGAN/RealESRGAN_x4plus.safetensors")
class UpscalerIT {

    @Test
    @Tag("basic")
    void upscalesOnItsThreadAndClosesOnce() {
        var esrgan = HfCache.find("Comfy-Org/Real-ESRGAN", "RealESRGAN_x4plus.safetensors");
        assumeTrue(esrgan.isPresent(), "RealESRGAN_x4plus not downloaded");
        var img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        var up = new Upscaler(esrgan.get(), 16);
        try {
            assertEquals(4, up.scale());
            CompletableFuture<BufferedImage> first = up.upscaleAsync(img);
            CompletableFuture<BufferedImage> queued = up.upscaleAsync(img);
            queued.cancel(true);                                   // still queued behind first: never starts
            assertEquals(64, first.join().getWidth());
            assertThrows(CancellationException.class, queued::join);
            assertEquals(64, up.upscale(img).getHeight());         // blocking, on this thread
            assertThrows(IllegalArgumentException.class, () -> up.upscaleAsync(img, 8));
        } finally {
            up.close();
            up.close();  // idempotent
        }
        assertThrows(IllegalStateException.class, () -> up.upscale(img));
        var after = assertThrows(CompletionException.class, () -> up.upscaleAsync(img).join());
        assertInstanceOf(IllegalStateException.class, after.getCause());
    }

    /**
     * An upscale of many tiles (a 512x512 image in 16-pixel tiles: 1024 of them) stopped part way, by cancel() and by
     * cancelling its future: each ends with a CancellationException long before the pass could, and the upscaler
     * upscales again after. Then close() stops one the same way.
     */
    @Test
    void anUpscaleStopsPartWay() throws Exception {
        var esrgan = HfCache.find("Comfy-Org/Real-ESRGAN", "RealESRGAN_x4plus.safetensors");
        assumeTrue(esrgan.isPresent(), "RealESRGAN_x4plus not downloaded");
        var big = new BufferedImage(512, 512, BufferedImage.TYPE_INT_RGB);
        var small = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        try (var up = new Upscaler(esrgan.get(), 16)) {
            long t0 = System.nanoTime();
            up.upscale(small);   // one tile: what a tile takes here
            long tile = System.nanoTime() - t0;

            CompletableFuture<BufferedImage> running = up.upscaleAsync(big);
            Thread.sleep(Math.max(200, 3 * tile / 1_000_000));   // a few tiles in
            long asked = System.nanoTime();
            up.cancel();
            var stopped = assertThrows(CancellationException.class, running::join);
            assertEquals("sd_upscale was cancelled", stopped.getCause().getMessage(), "stopped in the engine, not only the future");
            assertTrue(System.nanoTime() - asked < Math.max(5_000_000_000L, 20 * tile),
                    "stopped within a few tiles, not after the 1024 of the pass");

            CompletableFuture<BufferedImage> again = up.upscaleAsync(big);
            Thread.sleep(Math.max(200, 3 * tile / 1_000_000));
            asked = System.nanoTime();
            again.cancel(true);
            assertThrows(CancellationException.class, again::join);
            up.upscale(small);   // waits for the stopped pass: then nothing else is running
            assertTrue(System.nanoTime() - asked < Math.max(5_000_000_000L, 20 * tile),
                    "cancelling the future stopped the pass, which the next call waited for");

            assertEquals(64, up.upscale(small).getWidth(), "a cancel doesn't stay: the next upscale runs");

            CompletableFuture<BufferedImage> closing = up.upscaleAsync(big);
            Thread.sleep(Math.max(200, 3 * tile / 1_000_000));
            asked = System.nanoTime();
            up.close();
            assertThrows(CancellationException.class, closing::join);
            assertTrue(System.nanoTime() - asked < Math.max(5_000_000_000L, 20 * tile),
                    "close stopped the pass rather than waiting for its 1024 tiles");
        }
    }
}
