package org.fornax4j;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SilenceTest {
    private long now = -50;   // nanoTime may be negative
    private final Silence s = new Silence(() -> now);

    private long after(long n) { now += n; return s.nanos(); }

    @Test void timePassesWhileNothingIsHeard() {
        assertEquals(10, after(10));
        s.heard();
        assertEquals(0, s.nanos());
        assertEquals(7, after(7));
    }

    @Test void eachTimeItIsHeardStartsAgain() {
        for (int i = 0; i < 10; i++) { after(100); s.heard(); }
        assertEquals(3, after(3));
    }
}
