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
        for (int s = 1; s <= 3; s++) sink.progress(s, 3, 0);   // untimed: no estimate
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

    /** A megapixel: 1024x1024 is a little more. */
    static final double MP = 1024 * 1024 / 1e6;

    static DiffusionModel.Request large(int steps) {
        return new DiffusionModel.Request("a fornax at dusk", 1024, 1024, steps, 1.0, 7);
    }

    /**
     * Once a step is timed, the time left is the work left at this call's pace: two images of two steps, the first
     * step 2 s, leaves three steps of 2 s; the next, 4 s, makes the pace 3 s a step, and two steps left 6 s.
     */
    @Test
    void theTimeLeftIsTheWorkLeftAtTheCallsOwnPace() {
        var pace = new Pace();
        var p = new ImageProgress(List.of(large(2), large(2)), "flux2-klein", pace, heard::add);
        p.waiting();
        assertNull(heard.getLast().remaining(), "no pace yet: nothing to go by");
        p.image(0).progress(1, 2, 2f);
        assertEquals(java.time.Duration.ofSeconds(6), heard.getLast().remaining());
        p.image(0).progress(2, 2, 4f);
        assertEquals(java.time.Duration.ofSeconds(6), heard.getLast().remaining());
        p.image(1).progress(2, 2, 3f);
        assertEquals(java.time.Duration.ZERO, heard.getLast().remaining(), "done: none left");
        assertNotNull(pace.of("flux2-klein"), "the steps went into the model's pace");
        assertNull(pace.of("another"));
    }

    /** Before its first step, a call goes by the pace its model kept: every step's work at it, from the first progress. */
    @Test
    void beforeItsFirstStepACallGoesByItsModelsPace() {
        var pace = new Pace();
        pace.heard("flux2-klein", 2.0);
        var p = new ImageProgress(List.of(large(3), large(3)), "flux2-klein", pace, heard::add);
        p.loading();
        assertEquals(java.time.Duration.ofMillis(Math.round(6 * MP * 2.0 * 1000)), heard.getLast().remaining());
        assertEquals(6, heard.getLast().total(), "the size, up front");
        var untimed = new ImageProgress(List.of(large(3)), "another", pace, heard::add);
        untimed.waiting();
        assertNull(heard.getLast().remaining(), "another model has no pace");
    }

    /**
     * A step's work is its image's megapixels: a 1024x1024 step timed at 4 s leaves its other step at 4 s and the
     * 512x512 image's two steps at a quarter of that each.
     */
    @Test
    void imagesOfDifferentSizesWeighTheirMegapixels() {
        var p = new ImageProgress(List.of(large(2), new DiffusionModel.Request("a fornax at dusk", 512, 512, 2, 1.0, 7)),
                "m", new Pace(), heard::add);
        p.image(0).progress(1, 2, 4f);
        assertEquals(java.time.Duration.ofSeconds(6), heard.getLast().remaining());
        p.image(1).progress(1, 2, 1f);
        assertEquals(java.time.Duration.ofSeconds(1), heard.getLast().remaining());
    }

    /**
     * A step told again, or past its image's steps, was work the engine did: it goes into the pace, but the work left
     * is still counted from the steps told, so the estimate doesn't jump.
     */
    @Test
    void aStepToldAgainOrPastTheStepsLeavesTheWorkLeft() {
        var p = new ImageProgress(List.of(large(2), large(2)), "m", new Pace(), heard::add);
        var first = p.image(0);
        first.progress(2, 2, 2f);
        first.progress(2, 2, 2f);
        first.progress(3, 2, 2f);
        assertEquals(java.time.Duration.ofSeconds(4), heard.getLast().remaining(), "two steps left at 2 s");
        assertEquals(2, heard.getLast().progress(), "past its steps counts as its last");
    }

    /** Without a model id (the two-argument form) a call still goes by its own steps, and keeps no pace. */
    @Test
    void aCallWithNoModelGoesByItsOwnSteps() {
        var p = new ImageProgress(List.of(large(2)), heard::add);
        p.waiting();
        assertNull(heard.getLast().remaining());
        p.image(0).progress(1, 2, 2f);
        assertEquals(java.time.Duration.ofSeconds(2), heard.getLast().remaining());
    }

    /** A step with no time, or of an image of no pixels, gives no pace: the call and its model have none to go by. */
    @Test
    void anUntimedOrEmptyStepGivesNoPace() {
        var pace = new Pace();
        var p = new ImageProgress(List.of(new DiffusionModel.Request("a fornax at dusk", 0, 64, 2, 1.0, 7), large(2)),
                "m", pace, heard::add);
        p.image(0).progress(1, 2, 3f);
        p.image(1).progress(1, 2, 0f);
        p.image(1).progress(2, 2, Float.NaN);
        assertNull(heard.getLast().remaining());
        assertNull(pace.of("m"));
    }

    /** A step's pace moves the model's a little, and one that isn't timed (0 s, NaN) moves it not at all. */
    @Test
    void aModelsPaceMovesALittleWithEachStep() {
        var pace = new Pace();
        pace.heard("m", 10);
        pace.heard("m", 0);
        pace.heard("m", Double.NaN);
        pace.heard("m", Double.POSITIVE_INFINITY);
        assertEquals(10, pace.of("m"));
        pace.heard("m", 20);
        assertEquals(10 + Pace.WEIGHT * 10, pace.of("m"), 1e-9);
    }

    @Test
    void anImageThatIsntOneIsRefused() {
        var p = new ImageProgress(List.of(request(1)), heard::add);
        assertThrows(IndexOutOfBoundsException.class, () -> p.image(1));
    }
}
