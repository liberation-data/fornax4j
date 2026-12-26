package org.fornax4j.contract;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.sd.DiffusionModel;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ImageMakerContract} in-process: through {@code Fornax.open()} and the engine module's provider. Here, and not
 * on a server, cancelling an async image stops the drawing ({@link #cancellingStopsTheDrawingAtItsNextStep}).
 */
@Models("flux2-klein")
class InProcessImageMakerIT extends ImageMakerContract {
    static Fornax fornax;

    @BeforeAll
    static void open() {
        Sides.assumeDownloaded(Sides.IMAGE);
        fornax = Sides.inProcess();
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    @Override Fornax fornax() { return fornax; }

    @Override String side() { return "in-process"; }

    /**
     * Progress counts every image's steps: two images of three steps are six in all, told rising, the last at six with
     * the second image's last step and no time left (none told, where nothing was timed to go by).
     */
    @Test
    void progressCountsEveryImagesSteps() {
        var heard = new java.util.concurrent.CopyOnWriteArrayList<org.fornax4j.api.Progress>();
        var images = maker().generateAsync(ImageRequest.of("a fox").withSize(256, 256).withSteps(3).withN(2).withSeed(1),
                heard::add).join();
        assertEquals(2, images.size());
        assertFalse(heard.isEmpty());
        for (int i = 1; i < heard.size(); i++)
            assertTrue(heard.get(i).progress() >= heard.get(i - 1).progress(), "went back: " + heard);
        assertTrue(heard.stream().allMatch(p -> p.total() == 6), heard.toString());
        var last = heard.getLast();
        assertEquals(6, last.progress(), heard.toString());
        assertEquals(6, last.total(), heard.toString());
        assertEquals("Image 2 of 2, step 3 of 3", last.message());
        assertTrue(last.remaining() == null || last.remaining().isZero(), "time left at the end: " + last);
    }

    /** The run stops at its next step, and the model is free for the next call at once, rather than after 20 steps. */
    @Test
    void cancellingStopsTheDrawingAtItsNextStep() throws Exception {
        int steps = 20;
        var started = new CountDownLatch(1);
        var last = new AtomicInteger();
        DiffusionModel.onProgress((step, of, t) -> {
            if (of != steps) return;   // the same sink reports the other runs
            last.set(step);
            started.countDown();
        });
        try {
            var images = maker().generateAsync(ImageRequest.of("a slow fox").withSize(256, 256).withSteps(steps).withSeed(1));
            assertTrue(started.await(30, TimeUnit.MINUTES), "no step drawn");
            assertTrue(images.cancel(true));
            assertThrows(CancellationException.class, images::join);
            assertEquals(1, maker().generate(TINY).size());   // waits for the cancelled run to give the model back
            assertTrue(last.get() < steps, "the cancelled run went on to step " + last.get());
        } finally { DiffusionModel.onProgress((step, of, t) -> {}); }
    }
}
