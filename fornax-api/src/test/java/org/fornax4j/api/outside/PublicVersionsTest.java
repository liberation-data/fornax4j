package org.fornax4j.api.outside;

import org.fornax4j.api.SharedServer;
import org.fornax4j.api.Version;
import org.fornax4j.api.VersionRange;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Version}, {@link VersionRange} and {@link SharedServer.Options#range()} as an app uses them (#1452), from a
 * package of its own, as an app's code is: this compiles only while they are public API.
 */
class PublicVersionsTest {
    @Test void anAppReadsARangeAndChecksVersionsWithIt() {
        VersionRange range = VersionRange.parse("[0.4.14,0.5)");
        assertEquals("[0.4.14,0.5)", range.toString());
        assertTrue(range.contains("0.4.15"));
        assertFalse(range.contains("0.4.13"));
        assertFalse(range.contains("dev"));
        assertTrue(range.below("0.4.10"));
        assertFalse(range.below("0.5.0"));
        assertTrue(VersionRange.ANY.contains("dev"));
        assertEquals("*", VersionRange.ANY.toString());
        assertSame(VersionRange.ANY, VersionRange.parse("*"));
    }

    /** As Options.Builder.versions refuses it. */
    @Test void aRangeThatCantBeReadIsRefused() {
        var e = assertThrows(IllegalArgumentException.class, () -> VersionRange.parse("0.4.7"));
        assertTrue(e.getMessage().contains("[0.4.7,0.5)"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> VersionRange.parse(">=0.4"));
        assertThrows(IllegalArgumentException.class, () -> SharedServer.Options.builder().versions(">=0.4"));
    }

    /** Rule 4.4's check: the range connect takes, the one given or this client's default. */
    @Test void theOptionsSayTheRangeConnectChecks() {
        var given = SharedServer.Options.builder().versions("[0.4.14,)").build().range();
        assertEquals("[0.4.14,)", given.toString());
        assertTrue(given.contains("1.2.0"));
        var byDefault = SharedServer.Options.builder().clientVersion("0.4.15").build().range();
        assertEquals("[0.4.15,0.5)", byDefault.toString(), "this client's line, at its version or later");
        assertFalse(byDefault.contains("0.4.14"));
        assertNotNull(SharedServer.Options.defaults().range());
        assertEquals("*", SharedServer.Options.builder().clientVersion(null).build().range().toString(),
                "nothing to check against");
    }

    @Test void anAppComparesVersions() {
        var installed = Version.parse("0.4.15").orElseThrow();
        var running = Version.parse("0.4.15-rc.1").orElseThrow();
        assertTrue(running.compareTo(installed) < 0);
        assertTrue(Version.parse("dev").isEmpty());
    }
}
