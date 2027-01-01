package org.fornax4j.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** A Fornax4j version, read and ordered as {@link VersionRange} has them (#1452). */
class VersionTest {
    static Version v(String text) { return Version.parse(text).orElseThrow(() -> new AssertionError(text)); }

    @Test void aReleaseIsRead() {
        assertEquals("0.4.15", v("0.4.15").toString());
        assertEquals("1.0.0", v("1").toString(), "a missing number is 0");
        assertEquals("0.4.0", v("0.4").toString());
        assertEquals("0.4.15", v(" 0.4.15 ").toString(), "whitespace around it ignored");
    }

    @Test void aPreReleaseIsRead() {
        assertEquals("0.4.8-SNAPSHOT", v("0.4.8-SNAPSHOT").toString());
        assertEquals("0.4.10-rc.1", v("0.4.10-rc.1").toString());
    }

    /** A build suffix is ignored, as SemVer has it: not in the order, not in the text. */
    @Test void aBuildSuffixIsIgnored() {
        assertEquals("0.4.8", v("0.4.8+g1a2b").toString());
        assertEquals(0, v("0.4.8+g1a2b").compareTo(v("0.4.8")));
        assertEquals(v("0.4.8"), v("0.4.8+g1a2b"));
        assertEquals(v("0.4.8").hashCode(), v("0.4.8+g1a2b").hashCode());
        assertEquals("0.4.8-rc.1", v("0.4.8-rc.1+g1a2b").toString());
    }

    /** What can't be read is empty, never an exception: dev, a build from source, is the common one. */
    @Test void whatIsntAVersionIsEmpty() {
        for (String bad : new String[]{"dev", "", " ", "v0.4.8", "0.4.x", "0.04.1", "0.4.8-", "0.4.8+", "1.2.3.4",
                "[0.4,0.5)", "*"})
            assertEquals(Optional.empty(), Version.parse(bad), bad);
        assertEquals(Optional.empty(), Version.parse(null));
    }

    /** SemVer's order: numbers, then a pre-release below its release, then pre-releases part by part. */
    @Test void versionsSortAsSemVerHasThem() {
        String[] ordered = {"0.3.12", "0.4.7-alpha", "0.4.7-alpha.1", "0.4.7-beta", "0.4.7-rc.2", "0.4.7-rc.9",
                "0.4.7-rc.10", "0.4.7", "0.4.8-SNAPSHOT", "0.4.8", "0.4.10", "0.10.0", "1.0.0-rc.1", "1.0.0"};
        for (int i = 0; i < ordered.length; i++)
            for (int j = 0; j < ordered.length; j++)
                assertEquals(Integer.signum(Integer.compare(i, j)), Integer.signum(v(ordered[i]).compareTo(v(ordered[j]))),
                        ordered[i] + " vs " + ordered[j]);
        assertTrue(v("0.4.7-rc.9").compareTo(v("0.4.7-rc.10")) < 0, "by value, not by text");
        assertTrue(v("0.4.8-SNAPSHOT").compareTo(v("0.4.8")) < 0, "a pre-release is below its release");
        List<Version> sorted = new ArrayList<>(List.of(v("0.4.10"), v("0.4.8"), v("0.4.8-SNAPSHOT"), v("0.4.9")));
        sorted.sort(null);
        assertEquals(List.of(v("0.4.8-SNAPSHOT"), v("0.4.8"), v("0.4.9"), v("0.4.10")), sorted);
    }

    /** Equal is compareTo's 0, so a sorted set and equals agree: a leading zero in a pre-release's number counts not. */
    @Test void equalIsTheSameInTheOrder() {
        assertEquals(v("0.4.7-rc.1"), v("0.4.7-rc.01"));
        assertEquals(v("0.4.7-rc.1").hashCode(), v("0.4.7-rc.01").hashCode());
        assertNotEquals(v("0.4.8"), v("0.4.8-SNAPSHOT"));
        assertNotEquals(v("0.4.8"), v("0.4.9"));
        assertEquals(v("0.4"), v("0.4.0"));
        assertThrows(NullPointerException.class, () -> v("0.4.8").compareTo(null));
    }
}
