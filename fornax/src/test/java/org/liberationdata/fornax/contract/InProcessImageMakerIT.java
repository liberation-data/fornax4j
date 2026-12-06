package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.sd.DiffusionModel;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ImageMakerContract} in-process: through {@code Fornax.open()} and the engine module's provider. Here, and not
 * on a server, cancelling an async image stops the drawing ({@link #cancellingStopsTheDrawingAtItsNextStep}).
 */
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
