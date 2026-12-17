package org.fornax4j.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class CallTimingTest {

    @Test
    void theModelsOwnTimeIsWhatTheWaitAndTheLoadLeave() {
        var t = new CallTiming(Duration.ofMillis(300), Duration.ofMillis(200), Duration.ofSeconds(1));
        assertEquals(Duration.ofMillis(500), t.ran());
        assertEquals(Duration.ZERO, new CallTiming(Duration.ZERO, Duration.ZERO, Duration.ZERO).ran());
    }

    @Test
    void theWaitForTheGpuIsNotTheModelsOwnTime() {
        var t = new CallTiming(Duration.ofMillis(100), Duration.ofMillis(200), Duration.ofSeconds(1), Duration.ofMillis(300));
        assertEquals(Duration.ofMillis(400), t.ran());
        assertEquals(Duration.ZERO, new CallTiming(Duration.ZERO, Duration.ZERO, Duration.ofMillis(5)).gpuWaited());
        assertThrows(IllegalArgumentException.class,
                () -> new CallTiming(Duration.ZERO, Duration.ZERO, Duration.ofMillis(5), Duration.ofMillis(6)));
        assertThrows(IllegalArgumentException.class,
                () -> new CallTiming(Duration.ZERO, Duration.ZERO, Duration.ofMillis(5), Duration.ofMillis(-1)));
    }

    @Test
    void partsThatDontFitTheWholeAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> new CallTiming(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new CallTiming(Duration.ofMillis(-1), Duration.ZERO, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new CallTiming(Duration.ZERO, Duration.ofMillis(-1), Duration.ZERO));
        assertThrows(NullPointerException.class, () -> new CallTiming(null, Duration.ZERO, Duration.ZERO));
    }

    @Test
    void speechAndTranscriptionsHaveNoneUnlessTimed() {
        var t = new CallTiming(Duration.ZERO, Duration.ZERO, Duration.ofMillis(5));
        Speech s = new Speech(new float[1], 24000);
        assertNull(s.timing());
        assertSame(t, s.withTiming(t).timing());
        assertSame(s.samples(), s.withTiming(t).samples());
        Transcription heard = new Transcription("hi", "en", List.of(new Transcription.Word("hi", 0, 1)));
        assertNull(heard.timing());
        assertEquals(new Transcription("hi", "en", heard.words(), t), heard.withTiming(t));
    }

    @Test
    void aReplyHasNoneUnlessTimed() {
        var t = new CallTiming(Duration.ZERO, Duration.ZERO, Duration.ofMillis(5));
        Reply r = new Reply("hi", "stop", 3, 1);
        assertNull(r.timing());
        Reply timed = r.withTiming(t);
        assertSame(t, timed.timing());
        assertEquals(r, timed.withTiming(null), "everything else kept");
    }
}
