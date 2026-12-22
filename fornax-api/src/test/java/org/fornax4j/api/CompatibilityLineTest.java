package org.fornax4j.api;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** A version's compatibility line (#1187): {@code 0.y} before 1.0, the major version from it, none for one unread. */
class CompatibilityLineTest {
    @Test
    void beforeOneTheLineIsTheMinorVersion() {
        assertEquals(Optional.of("0.4"), CompatibilityLine.of("0.4.7"));
        assertEquals(Optional.of("0.4"), CompatibilityLine.of("0.4.0"));
        assertEquals(Optional.of("0.10"), CompatibilityLine.of("0.10.0"), "a number, not a digit: 0.10 isn't 0.1");
        assertEquals(Optional.of("0.4"), CompatibilityLine.of("0.4"));
    }

    @Test
    void fromOneTheLineIsTheMajorVersion() {
        assertEquals(Optional.of("1"), CompatibilityLine.of("1.2.3"));
        assertEquals(Optional.of("1"), CompatibilityLine.of("1.0.0"));
        assertEquals(Optional.of("12"), CompatibilityLine.of("12.0.1"));
    }

    @Test
    void aSuffixDoesntChangeIt() {
        assertEquals(Optional.of("0.4"), CompatibilityLine.of("0.4.8-SNAPSHOT"));
        assertEquals(Optional.of("1"), CompatibilityLine.of("1.0.0-rc.1"));
        assertEquals(Optional.of("0.5"), CompatibilityLine.of("0.5.0+g1a2b3c"));
    }

    @Test
    void aVersionItCantReadHasNone() {
        for (String v : new String[] {null, "", "dev", "4", "v0.4.7", "0.4.7.1", "0.x.1", "0.4.7 SNAPSHOT",
                "99999999999999999999.1.0"})
            assertEquals(Optional.empty(), CompatibilityLine.of(v), String.valueOf(v));
    }
}
