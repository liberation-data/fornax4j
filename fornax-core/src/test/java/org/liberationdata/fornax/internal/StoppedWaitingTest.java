package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StoppedWaitingTest {
    /** Whole seconds as seconds, anything else in milliseconds; a load under way, or a model still in use. */
    @Test void namesTheModelTheTimeAndWhatItWasDoing() {
        assertEquals("stopped waiting after 10 s for qwen3-4b (chat) to finish loading: leaving it to the process's end",
                StoppedWaiting.words("qwen3-4b (chat)", true, Duration.ofSeconds(10)));
        assertEquals("stopped waiting after 1500 ms for flux, still in use: leaving it to the process's end",
                StoppedWaiting.words("flux", false, Duration.ofMillis(1500)));
    }
}
