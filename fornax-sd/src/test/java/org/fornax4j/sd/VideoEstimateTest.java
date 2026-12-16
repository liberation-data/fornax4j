package org.fornax4j.sd;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A clip's time left: each stage's steps at that stage's own pace, the clip's once it has timed a step there, else the
 * model's kept one; and the decode and encode after, once the model has made a clip.
 */
class VideoEstimateTest {

    final AtomicLong now = new AtomicLong(1);
    final Pace pace = new Pace();
    /** 1000x1000x10: 10 megapixel-frames. */
    static final int W = 1000, H = 1000, F = 10;

    VideoEstimate clip(int... steps) { return new VideoEstimate(steps, W, H, F, "ltx", pace, now::get); }

    void after(double seconds) { now.addAndGet((long) (seconds * 1e9)); }

    @Test
    void aFirstClipHasNoEstimateUntilEachStageHasAPace() {
        var e = clip(8, 3);
        assertNull(e.remaining(1, 0), "nothing to go by");
        e.step(1, 2f);
        assertNull(e.remaining(1, 1), "the refine has no pace yet");
        for (int s = 2; s <= 8; s++) e.step(1, 2f);
        e.step(2, 10f);
        assertEquals(Duration.ofSeconds(20), e.remaining(2, 1), "two refine steps of 10 s; no tail yet");
        assertNull(e.encoding(), "no clip made: the tail isn't known");
    }

    @Test
    void theNextClipGoesByTheStagesAndTheTailItKept() {
        var first = clip(8, 3);
        for (int s = 1; s <= 8; s++) first.step(1, 2f);
        for (int s = 1; s <= 3; s++) first.step(2, 10f);
        after(30);
        first.done();
        var next = clip(8, 3);
        // 8 draft steps of 2 s, 3 refine steps of 10 s, and a 30 s tail, all from the model's kept pace
        assertEquals(Duration.ofSeconds(16 + 30 + 30), next.remaining(1, 0));
        next.step(1, 4f);   // this clip's own draft pace is 4 s
        assertEquals(Duration.ofSeconds(7 * 4 + 30 + 30), next.remaining(1, 1));
        for (int s = 2; s <= 8; s++) next.step(1, 4f);
        for (int s = 1; s <= 3; s++) next.step(2, 10f);
        assertEquals(Duration.ofSeconds(30), next.remaining(2, 3), "steps done: the tail");
        after(12);
        assertEquals(Duration.ofSeconds(18), next.encoding(), "the tail, less its time so far");
        after(60);
        assertEquals(Duration.ZERO, next.encoding(), "past the tail: none left, not less");
    }

    /** Another model's pace is its own; an untimed step feeds none. */
    @Test
    void eachModelKeepsItsOwnPace() {
        var e = clip(2);
        e.step(1, 0f);
        e.step(1, Float.NaN);
        assertNull(e.remaining(1, 1));
        e.step(1, 3f);
        assertNotNull(pace.of("ltx|stage 1"));
        var other = new VideoEstimate(new int[] {2}, W, H, F, "wan", pace, now::get);
        assertNull(other.remaining(1, 0));
    }

    /** An engine that told no step: encoding has the whole tail left, and the clip's tail, unmeasured, feeds none. */
    @Test
    void aClipWithNoStepToldHasTheWholeTailLeftAndKeepsNone() {
        var first = clip(1);
        first.step(1, 2f);
        after(30);
        first.done();
        var e = clip(1);
        after(100);
        assertEquals(Duration.ofSeconds(30), e.encoding(), "no step to count from");
        e.done();
        assertEquals(3.0, pace.of("ltx|decode and encode"), 1e-9, "30 s over 10 megapixel-frames, as it was");
    }

    @Test
    void aStepPastTheStageOrOfAStageNotThereCountsAsItsLast() {
        var e = clip(2);
        e.step(1, 2f);
        assertEquals(Duration.ZERO, e.remaining(1, 5));
        e.step(3, 2f);   // a stage the clip hasn't: the last
        assertEquals(Duration.ofSeconds(2), e.remaining(1, 1));
    }
}
