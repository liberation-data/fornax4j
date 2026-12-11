package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Studio's server reads every start setting before anything starts, and a malformed one ends the start in one line
 * naming the setting as it was given and its value, with exit status 1: never a stack trace.
 */
class StartSettingsTest {
    @TempDir Path tmp;

    @Test
    void aValueIsReadStrippedAndCheckedOrRefusedNamingIt() {
        long port = StudioServer.<Long>checked("FORNAX_STUDIO_PORT", " 5191\n", "a port", v -> StudioServer.within(v, 0, 65535));
        assertEquals(5191L, port);
        assertEquals(Path.of(" a folder "), StudioServer.checked("FORNAX_STUDIO_HOME", " a folder ", "a folder", Path::of),
                "a folder's name is taken as it is, never stripped");
        for (String bad : new String[] {"abc", "65536", "-1", "51 91", "99999999999999999999"}) {
            var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.checked("FORNAX_STUDIO_PORT", bad, "a port, from 0 to 65535",
                    v -> StudioServer.within(v, 0, 65535)));
            assertEquals("FORNAX_STUDIO_PORT is \"" + bad.strip() + "\", not a port, from 0 to 65535", e.getMessage());
        }
        var nul = assertThrows(IllegalArgumentException.class, () -> StudioServer.checked("FORNAX_STUDIO_HOME", "a\0b", "a folder", Path::of));
        assertEquals("FORNAX_STUDIO_HOME is \"a?b\", not a folder", nul.getMessage(), "a path the system refuses is a refusal too");
        var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.checked("X", "1\n2", "one", Long::parseLong));
        assertEquals("X is \"1?2\", not one", e.getMessage(), "one line, whatever the value holds");
        assertThrows(IllegalArgumentException.class, () -> StudioServer.checked("X", "9999999999999999", "minutes",
                v -> Duration.ofMinutes(Long.parseLong(v)).multipliedBy(1_000_000)), "an ArithmeticException is a refusal too");
    }

    /** The name in the refusal is the one the value came by: the system property where it is set, else the variable. */
    @Test
    void aRefusalNamesThePropertyItCameBy() {
        String property = "fornax.studio.test.setting";
        System.setProperty(property, "lots");
        try {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> StudioServer.setting(property, "FORNAX_STUDIO_TEST_SETTING", "1", "a number", Long::parseLong));
            assertEquals("fornax.studio.test.setting is \"lots\", not a number", e.getMessage());
            System.setProperty(property, " ");
            long got = StudioServer.<Long>setting(property, "FORNAX_STUDIO_TEST_SETTING", "1", "a number", Long::parseLong);
            assertEquals(1L, got, "blank is unset: the default");
        } finally { System.clearProperty(property); }
    }

    @Test
    void aMalformedPortEndsTheStartInOneLine() throws Exception {
        assertStartRefused(Map.of("FORNAX_STUDIO_PORT", "51o1"), "[fornax-studio] FORNAX_STUDIO_PORT is \"51o1\", not a port, from 0 to 65535");
    }

    @Test
    void aMalformedServerPortEndsTheStartInOneLine() throws Exception {
        assertStartRefused(Map.of("FORNAX_STUDIO_SERVER_PORT", "54l54"),
                "[fornax-studio] FORNAX_STUDIO_SERVER_PORT is \"54l54\", not a port, from 0 to 65535 (0 for any free one)");
    }

    @Test
    void aBudgetThatIsntAboveZeroEndsTheStartInOneLine() throws Exception {
        assertStartRefused(Map.of("FORNAX_STUDIO_BUDGET_GB", "NaN"), "[fornax-studio] FORNAX_STUDIO_BUDGET_GB is \"NaN\", not a number of GB above 0");
    }

    @Test
    void aStubNoneAnswersEndsTheStartInOneLine() throws Exception {
        assertStartRefused(Map.of("FORNAX_STUDIO_STUB", "imag"), "[fornax-studio] FORNAX_STUDIO_STUB: no stub answers 'imag'; the kinds it takes are");
    }

    @Test
    void eachBoundEndsTheStartInOneLine() throws Exception {
        assertStartRefused(Map.of("FORNAX_STUDIO_BUDGET_GB", "-2"), "[fornax-studio] FORNAX_STUDIO_BUDGET_GB is \"-2\", not a number of GB above 0");
        assertStartRefused(Map.of("FORNAX_STUDIO_BUDGET_GB", "Infinity"),
                "[fornax-studio] FORNAX_STUDIO_BUDGET_GB is \"Infinity\", not a number of GB above 0");
        assertStartRefused(Map.of("FORNAX_STUDIO_IDLE_MINUTES", "-1"),
                "[fornax-studio] FORNAX_STUDIO_IDLE_MINUTES is \"-1\", not a whole number of minutes, 0 or more");
        assertStartRefused(Map.of("FORNAX_STUDIO_SHUTDOWN_SECONDS", "ten"),
                "[fornax-studio] FORNAX_STUDIO_SHUTDOWN_SECONDS is \"ten\", not a whole number of seconds, 0 or more");
    }

    @Test
    void anIdleTimeBeyondWhatTheReaperCanSubtractEndsTheStartInOneLine() throws Exception {
        assertNotNull(java.time.Instant.now().minus(Duration.ofMinutes(StudioServer.MAX_IDLE_MINUTES)), "the longest is one the reaper can use");
        String over = Long.toString(StudioServer.MAX_IDLE_MINUTES + 1);
        assertStartRefused(Map.of("FORNAX_STUDIO_IDLE_MINUTES", over),
                "[fornax-studio] FORNAX_STUDIO_IDLE_MINUTES is \"" + over + "\", not a whole number of minutes, 0 or more");
    }

    private void assertStartRefused(Map<String, String> env, String line) throws Exception {
        Process server = StudioProcess.of(StudioServer.class, tmp, env).start();
        try {
            var out = new StudioProcess.Output(server);
            assertTrue(server.waitFor(60, TimeUnit.SECONDS), out::text);
            assertTrue(out.reader.join(Duration.ofMinutes(1)), out::text);
            assertEquals(1, server.exitValue(), out::text);
            assertTrue(out.text().contains(line), out::text);
            assertFalse(out.text().contains("Exception"), out::text);
            assertFalse(out.text().contains("\tat "), out::text);
            assertFalse(out.text().contains(StudioProcess.LISTENING), out::text);
        } finally { server.destroyForcibly(); }
    }
}
