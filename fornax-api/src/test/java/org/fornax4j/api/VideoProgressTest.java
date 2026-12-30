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

    /** The constructors of before the load report have none; a report is LOADING's alone, and a load's report checks its own. */
    @Test
    void aLoadReportIsLoadingsAlone() {
        assertNull(new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, 2, 0, null).loadReport());
        var report = new LoadReport("ltx", null, Duration.ofSeconds(20));
        assertEquals(java.util.List.of(), report.unloaded(), "none unloaded");
        assertEquals(report, new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, 2, 0, null, report).loadReport());
        assertThrows(IllegalArgumentException.class,
                () -> new VideoProgress(VideoProgress.Phase.GENERATING, 0, 1, 8, 1, 2, 0.1, null, report));
        assertThrows(IllegalArgumentException.class, () -> new LoadReport("ltx", null, Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> new LoadReport.Unloaded("qwen3-4b", -1, null));
        assertThrows(IllegalArgumentException.class,
                () -> new LoadReport.Unloaded("qwen3-4b", 1, Duration.ofSeconds(-1)));
    }
}
