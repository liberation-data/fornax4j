package org.fornax4j.sd;

import org.fornax4j.api.Progress;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** An image request's progress: steps counted across its images, only rising, each told with a line to show. */
class ImageProgressTest {

    final List<Progress> heard = new ArrayList<>();

    static DiffusionModel.Request request(int steps) {
        return new DiffusionModel.Request("a fornax at dusk", 64, 64, steps, 1.0, 7);
    }

    @Test
    void oneImageCountsItsSteps() {
        var p = new ImageProgress(List.of(request(3)), heard::add);
        p.waiting();
        p.loading();
        var sink = p.image(0);
        for (int s = 1; s <= 3; s++) sink.progress(s, 3, 0.5f);
        assertEquals(List.of(new Progress(0, 3, "Waiting for the model"), new Progress(0, 3, "Loading the model"),
                new Progress(1, 3, "Step 1 of 3"), new Progress(2, 3, "Step 2 of 3"), new Progress(3, 3, "Step 3 of 3")),
                heard);
        assertEquals(1.0, heard.getLast().fraction());
    }

    @Test
    void severalImagesCountOnFromTheImagesBefore() {
        var p = new ImageProgress(List.of(request(2), request(2), request(4)), heard::add);
        p.upsampling();
        p.image(0).progress(2, 2, 0);
        p.image(1).progress(1, 2, 0);
        p.image(2).progress(4, 4, 0);
        assertEquals(List.of(new Progress(0, 8, "Rewriting the prompt"), new Progress(2, 8, "Image 1 of 3, step 2 of 2"),
                new Progress(3, 8, "Image 2 of 3, step 1 of 2"), new Progress(8, 8, "Image 3 of 3, step 4 of 4")), heard);
    }

    /** A sampler that takes a pass more: past the image's steps counts as its last; a pass begun again goes untold. */
    @Test
    void progressOnlyRises() {
        var p = new ImageProgress(List.of(request(2), request(2)), heard::add);
        var first = p.image(0);
        first.progress(2, 2, 0);
        first.progress(3, 3, 0);
        first.progress(1, 2, 0);
        p.waiting();   // never after a step, but were it told, it would go untold too
        assertEquals(List.of(new Progress(2, 4, "Image 1 of 2, step 2 of 2"), new Progress(2, 4, "Image 1 of 2, step 2 of 2")),
                heard);
    }

    @Test
    void aListenerThatThrowsThrowsToTheEngine() {
        var failed = new IllegalStateException("the listener failed");
        var p = new ImageProgress(List.of(request(1)), x -> { throw failed; });
        assertSame(failed, assertThrows(IllegalStateException.class, () -> p.image(0).progress(1, 1, 0)));
    }

    @Test
    void anImageThatIsntOneIsRefused() {
        var p = new ImageProgress(List.of(request(1)), heard::add);
        assertThrows(IndexOutOfBoundsException.class, () -> p.image(1));
    }
}
