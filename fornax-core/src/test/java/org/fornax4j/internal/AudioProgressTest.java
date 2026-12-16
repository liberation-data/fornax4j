package org.fornax4j.internal;

import org.fornax4j.api.Progress;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** A transcription's progress in seconds of audio, its time left at its own pace, only rising. */
class AudioProgressTest {

    final List<Progress> heard = new ArrayList<>();
    final AtomicLong now = new AtomicLong(1_000);

    @Test
    void theShareHeardIsToldInSecondsWithTheTimeLeftAtItsOwnPace() {
        var p = new AudioProgress(120, heard::add, now::get);
        p.waiting();
        p.loading();
        p.began();
        now.addAndGet(10_000_000_000L);   // 10 s
        p.heard(0.25);
        assertEquals(List.of(new Progress(0, 120, "Waiting for the model"), new Progress(0, 120, "Loading the model"),
                new Progress(30, 120, "30 s of 120 s", Duration.ofSeconds(30))), heard);
        now.addAndGet(10_000_000_000L);
        p.heard(1);
        assertEquals(new Progress(120, 120, "120 s of 120 s", Duration.ZERO), heard.getLast());
    }

    @Test
    void aShareThatFallsBackOrIsntOneGoesUntold() {
        var p = new AudioProgress(60, heard::add, now::get);
        p.heard(0.5);
        p.heard(0.25);
        p.heard(Double.NaN);
        p.waiting();
        assertEquals(1, heard.size(), heard.toString());
        p.heard(2);
        assertEquals(60, heard.getLast().progress(), "clamped to the whole");
        assertThrows(IllegalArgumentException.class, () -> new AudioProgress(-1, heard::add));
    }

    /** Heard before it was told it began: timed from that first share, so the first estimate is none-too-soon zero. */
    @Test
    void aShareBeforeBeganStartsTheClock() {
        var p = new AudioProgress(10, heard::add, now::get);
        p.heard(0.5);
        assertEquals(Duration.ZERO, heard.getLast().remaining());
    }

    /** Nothing heard yet (whisper's 0 %): told after the load, as the engine's own, with no time left to say. */
    @Test
    void aShareOfNothingIsToldWithNoTimeLeft() {
        var p = new AudioProgress(120, heard::add, now::get);
        p.loading();
        p.began();
        now.addAndGet(10_000_000_000L);
        p.heard(0);
        p.heard(0);
        assertEquals(List.of(new Progress(0, 120, "Loading the model"), new Progress(0, 120, "0 s of 120 s")), heard);
    }

    /** Whisper's 100 % and the whole told once it is done are the same progress: told once. */
    @Test
    void theSameShareAgainGoesUntold() {
        var p = new AudioProgress(10, heard::add, now::get);
        p.waiting();
        p.loading();
        p.heard(1);
        p.heard(1);
        assertEquals(3, heard.size(), heard.toString());
    }

    /** An exception the listener throws reaches the engine's callback, which fails the call with it. */
    @Test
    void anExceptionTheListenerThrowsIsThrown() {
        var p = new AudioProgress(10, x -> { throw new IllegalStateException("enough"); }, now::get);
        assertEquals("enough", assertThrows(IllegalStateException.class, () -> p.heard(0.5)).getMessage());
    }

    /** A clock whose nanoseconds start at 0 is a clock like any other: began once, and timed from it. */
    @Test
    void theClockMayReadZeroAndBeganIsOnlyOnce() {
        now.set(0);
        var p = new AudioProgress(100, heard::add, now::get);
        p.began();
        now.set(10_000_000_000L);
        p.began();
        p.heard(0.5);
        assertEquals(Duration.ofSeconds(10), heard.getLast().remaining());
        assertThrows(IllegalArgumentException.class, () -> new AudioProgress(Double.NaN, heard::add));
        assertThrows(IllegalArgumentException.class, () -> new AudioProgress(Double.POSITIVE_INFINITY, heard::add));
    }

    /**
     * Heard all: the whole told though the engine never told it (Qwen3-ASR's audio too short to hear, no pieces), once
     * however often; and nothing told once the call's future is done (cancelled as the engine ended), which throws.
     */
    @Test
    void heardAllTellsTheWholeOnceUnlessTheCallIsDone() {
        var p = new AudioProgress(0.05, heard::add, now::get);
        p.loading();
        var call = new CompletableFuture<String>();
        p.heardAll(call);
        p.heardAll(call);
        assertEquals(List.of(new Progress(0, 0.05, "Loading the model"), new Progress(0.05, 0.05, "0 s of 0 s",
                Duration.ZERO)), heard);
        var cancelled = new AudioProgress(10, heard::add, now::get);
        call.cancel(true);
        assertThrows(CancellationException.class, () -> cancelled.heardAll(call));
        assertEquals(2, heard.size(), heard.toString());
    }
}
