package org.fornax4j.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ProgressTest {

    @Test
    void theFractionIsOfTheTotalOrNaNWithoutOne() {
        assertEquals(0.25, new Progress(1, 4, "Step 1 of 4").fraction());
        assertEquals(1.0, new Progress(5, 4, "past the end").fraction(), "never past 1");
        assertTrue(Double.isNaN(new Progress(0, 0, "Waiting for the model").fraction()));
    }

    @Test
    void aNegativeOrNotFiniteNumberOrNoMessageIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new Progress(-1, 4, "m"));
        assertThrows(IllegalArgumentException.class, () -> new Progress(Double.NaN, 4, "m"));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1, Double.POSITIVE_INFINITY, "m"));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1, -4, "m"));
        assertThrows(NullPointerException.class, () -> new Progress(1, 4, null));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1, 4, "m", java.time.Duration.ofSeconds(-1)));
        assertNull(new Progress(1, 4, "m").remaining(), "no estimate");
    }
}
