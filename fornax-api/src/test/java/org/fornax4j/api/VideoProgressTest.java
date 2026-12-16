package org.fornax4j.api;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class VideoProgressTest {

    /** The seven-argument constructor of before the time left: no estimate. A time left below 0 is refused. */
    @Test
    void theOldConstructorHasNoTimeLeftAndANegativeOneIsRefused() {
        var p = new VideoProgress(VideoProgress.Phase.GENERATING, 0, 1, 8, 1, 2, 0.1);
        assertNull(p.remaining(), "no estimate");
        assertEquals(p, new VideoProgress(VideoProgress.Phase.GENERATING, 0, 1, 8, 1, 2, 0.1, null));
        assertEquals(Duration.ZERO, new VideoProgress(VideoProgress.Phase.ENCODING, 0, 8, 8, 2, 2, 1, Duration.ZERO)
                .remaining(), "none left");
        assertThrows(IllegalArgumentException.class,
                () -> new VideoProgress(VideoProgress.Phase.GENERATING, 0, 1, 8, 1, 2, 0.1, Duration.ofSeconds(-1)));
        assertThrows(NullPointerException.class, () -> new VideoProgress(null, 0, 1, 8, 1, 2, 0.1));
    }
}
