package org.fornax4j.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The versions a client takes a shared server at ({@link SharedServer.Options.Builder#versions}). */
class VersionRangeTest {
    static boolean in(String range, String version) { return VersionRange.parse(range).contains(version); }

    @Test void anyTakesEveryVersionUnchecked() {
        assertFalse(VersionRange.parse("*").checks());
        assertTrue(in("*", "0.4.7"));
        assertTrue(in("*", "dev"), "a build from source too");
        assertTrue(in(" * ", "1.0.0"), "whitespace around it ignored");
    }

    /** A line is any version on it, as CompatibilityLine puts versions on lines: snapshots included. */
    @Test void aLineIsEveryVersionOnIt() {
        assertTrue(in("0.4", "0.4.0"));
        assertTrue(in("0.4", "0.4.8-SNAPSHOT"));
        assertTrue(in("0.4", "0.4.12"));
        assertFalse(in("0.4", "0.5.0"));
        assertFalse(in("0.4", "0.40.0"));
        assertFalse(in("0.4", "dev"));
        assertTrue(in("1", "1.9.3"));
        assertFalse(in("1", "2.0.0"));
    }

    @Test void anIntervalTakesItsBoundsAsBracketsSay() {
        assertTrue(in("[0.4.7,0.5)", "0.4.7"));
        assertTrue(in("[0.4.7,0.5)", "0.4.9"));
        assertFalse(in("[0.4.7,0.5)", "0.4.6"));
        assertFalse(in("[0.4.7,0.5)", "0.5.0"));
        assertFalse(in("(0.4.7,0.5)", "0.4.7"), "( leaves its bound out");
        assertTrue(in("[0.4.7,0.5]", "0.5.0"), "] takes its bound");
        assertTrue(in("[0.4.7,)", "3.1.0"), "no upper bound");
        assertTrue(in("(,0.5)", "0.1.0"), "no lower bound");
        assertTrue(in("[ 0.4.7 , 0.5 )", "0.4.8"), "whitespace around the bounds ignored");
        assertTrue(in("[0.4.7,0.4.7]", "0.4.7"), "one version alone");
        assertFalse(in("[0.4.7,0.4.7]", "0.4.8"));
        assertFalse(in("[0.4.7,)", "dev"), "a version that can't be read is in * alone");
    }

    /** As SemVer has them: a pre-release just below its release, a build suffix ignored. */
    @Test void preReleasesSortBelowTheirRelease() {
        assertFalse(in("[0.4.8,0.5)", "0.4.8-SNAPSHOT"));
        assertTrue(in("[0.4.8-SNAPSHOT,0.5)", "0.4.8-SNAPSHOT"));
        assertTrue(in("[0.4.8-SNAPSHOT,0.5)", "0.4.8"));
        assertTrue(in("[0.4.8,0.5)", "0.4.8+g1a2b"));
        assertFalse(in("[0.4,0.5)", "0.5.0-SNAPSHOT"), "on the next line, below 0.5.0 as it is");
        assertTrue(in("[0.4,0.5.0-rc1)", "0.5.0-beta"), "a bound with a pre-release of its own compares by it");
    }

    /**
     * Two pre-releases of one version, as SemVer's rule 11 orders them: part by part, digits by their value and below
     * other parts, and fewer parts below more. By their text, rc.10 would sort before rc.9.
     */
    @Test void preReleasesOfOneVersionSortAsSemVerHasThem() {
        String[] ordered = {"0.4.7-alpha", "0.4.7-alpha.1", "0.4.7-alpha.beta", "0.4.7-beta", "0.4.7-beta.2",
                "0.4.7-beta.11", "0.4.7-rc.1", "0.4.7-rc.2", "0.4.7-rc.10", "0.4.7"};
        for (int i = 0; i < ordered.length; i++)
            for (int j = 0; j < ordered.length; j++) {
                var a = VersionRange.Version.of(ordered[i]).orElseThrow();
                var b = VersionRange.Version.of(ordered[j]).orElseThrow();
                assertEquals(Integer.signum(Integer.compare(i, j)), Integer.signum(a.compareTo(b)),
                        ordered[i] + " vs " + ordered[j]);
            }
        assertTrue(in("[0.4.7-rc.9,0.5)", "0.4.7-rc.10"));
        assertFalse(in("[0.4.7-rc.2,0.5)", "0.4.7-rc.1"));
        assertTrue(in("[0.4.7-rc.2,0.5)", "0.4.7"));
        assertEquals(0, VersionRange.Version.of("0.4.7-rc.01").orElseThrow()
                .compareTo(VersionRange.Version.of("0.4.7-rc.1").orElseThrow()), "a leading zero doesn't count");
    }

    /** [0.4,0.4] is 0.4.0 alone, a missing number being 0. */
    @Test void aBoundOfALinesNumbersIsItsDotZero() {
        assertTrue(in("[0.4,0.4]", "0.4.0"));
        assertFalse(in("[0.4,0.4]", "0.4.1"));
        assertFalse(in("[0.4,0.4]", "0.4.0-SNAPSHOT"));
    }

    /** The default: the client's own line, at its version or later; nothing checked for a client with no version. */
    @Test void theClientsDefaultIsItsLineAtItsVersionOrLater() {
        assertEquals("[0.4.7,0.5)", VersionRange.forClient("0.4.7").toString());
        assertEquals("[1.2.0,2)", VersionRange.forClient("1.2.0").toString());
        assertEquals("[0.4.8-SNAPSHOT,0.5)", VersionRange.forClient("0.4.8-SNAPSHOT").toString());
        assertFalse(VersionRange.forClient(null).checks(), "classes outside a jar: nothing to check against");
        assertFalse(VersionRange.forClient("dev").checks());
        assertTrue(VersionRange.forClient("0.4.7").contains("0.4.9"));
        assertFalse(VersionRange.forClient("0.4.7").contains("0.4.6"));
        assertFalse(VersionRange.forClient("0.4.7").contains("0.5.0"));
    }

    @Test void anythingElseIsRefusedSayingWhatItTakes() {
        for (String bad : new String[]{"", "0.4.x", "v0.4", "[0.4", "0.4,0.5", "[0.4,0.5,0.6)", "[a,b)", "[0.5,0.4)",
                "0.04", ">=0.4"}) {
            var e = assertThrows(IllegalArgumentException.class, () -> VersionRange.parse(bad), bad);
            assertTrue(e.getMessage().contains(bad.strip()), e.getMessage());
        }
        var e = assertThrows(IllegalArgumentException.class, () -> VersionRange.parse("0.4.7"));
        assertTrue(e.getMessage().contains("[0.4.7,0.5)"), "a version says how to write it as a range: " + e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> VersionRange.parse("1.2"));
        assertTrue(e.getMessage().contains("[1.2,2)"), e.getMessage());
        assertThrows(NullPointerException.class, () -> VersionRange.parse(null));
    }
    static boolean below(String range, String version) { return VersionRange.parse(range).below(version); }

    /**
     * Below the range is older than all of it, so that an install too old for the app is passed over
     * ({@link SharedServer.Options.Builder#olderInstall}), and never one that is newer, unreadable or in it.
     */
    @Test void belowIsOlderThanAllOfTheRange() {
        assertTrue(below("[0.4.8,0.5)", "0.4.7"));
        assertTrue(below("[0.4.8,0.5)", "0.3.12"));
        assertTrue(below("[0.4.8,0.5)", "0.4.8-SNAPSHOT"), "a pre-release is below its release");
        assertTrue(below("(0.4.8,0.5)", "0.4.8"), "( leaves its bound out, below with it");
        assertFalse(below("[0.4.8,0.5)", "0.4.8"));
        assertFalse(below("[0.4.8,0.5)", "0.4.9"));
        assertFalse(below("[0.4.8,0.5)", "0.5.0"), "newer is not below");
        assertFalse(below("[0.4.8,0.5)", "dev"), "unreadable may be anything");
        assertFalse(below("[0.4.8,0.5)", null));
        assertFalse(below("(,0.5)", "0.0.1"), "no lower bound to be below");
        assertTrue(below("0.4", "0.3.9"));
        assertFalse(below("0.4", "0.4.0-SNAPSHOT"), "a line takes its pre-releases");
        assertFalse(below("0.4", "0.5.0"));
        assertTrue(below("1", "0.9.0"));
        assertFalse(below("*", "0.0.1"), "* checks nothing");
    }
}
