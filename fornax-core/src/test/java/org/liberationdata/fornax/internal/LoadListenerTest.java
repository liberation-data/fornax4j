package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.CallTiming;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LoadListenerTest {

    /** A listener that is also told the call's timing still hears everything, the wait for a busy model included. */
    @Test
    void alsoForwardsEverythingAndTellsTheTiming() {
        List<String> heard = new ArrayList<>();
        LoadListener loads = new LoadListener() {
            @Override public void waiting() { heard.add("waiting"); }

            @Override public void loading() { heard.add("loading"); }

            @Override public void loaded(Duration took) { heard.add("loaded " + took.toMillis()); }

            @Override public void timed(CallTiming timing) { heard.add("timed " + timing.elapsed().toMillis()); }
        };
        List<CallTiming> captured = new ArrayList<>();
        LoadListener also = LoadListener.also(loads, captured::add);
        var t = new CallTiming(Duration.ofMillis(1), Duration.ofMillis(2), Duration.ofMillis(5));
        also.waiting();
        also.loading();
        also.loaded(Duration.ofMillis(2));
        also.timed(t);
        assertEquals(List.of("waiting", "loading", "loaded 2", "timed 5"), heard);
        assertEquals(List.of(t), captured);
    }
}
