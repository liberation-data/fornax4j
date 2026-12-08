package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Studio's server ends when the app that started it ends ({@code FORNAX_STUDIO_PARENT_PID}), so a backend, and the
 * models it holds, never outlives its app, however that app dies. The server runs in a JVM of its own
 * ({@link StudioProcess}); a short-lived {@code sleep} stands in for the app.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "the stand-in parent is sleep(1)")
class ParentExitTest {
    @TempDir Path tmp;

    /** How long the server may take to exit: to start its JVM, see its parent gone or its setting wrong, and end. */
    static final long EXIT_SECONDS = 60;

    @Test
    void theServerExitsWhenItsParentIsKilled() throws Exception {
        Process parent = new ProcessBuilder("sleep", "600").start();
        try {
            Process server = StudioProcess.of(StudioServer.class, tmp, Map.of("FORNAX_STUDIO_PARENT_PID", String.valueOf(parent.pid()))).start();
            try {
                var out = new StudioProcess.Output(server);
                out.listening.get(2, TimeUnit.MINUTES);
                assertTrue(server.isAlive(), out::text);
                parent.destroyForcibly();   // SIGKILL: the app gets no say
                assertTrue(server.waitFor(EXIT_SECONDS, TimeUnit.SECONDS), "still running with its parent gone: " + out.text());
                assertEquals(0, server.exitValue(), out::text);
            } finally { server.destroyForcibly(); }
        } finally { parent.destroyForcibly(); }
    }

    @Test
    void aParentGoneAlreadyEndsTheServerBeforeItListens() throws Exception {
        Process parent = new ProcessBuilder("true").start();
        assertTrue(parent.waitFor(30, TimeUnit.SECONDS));
        Process server = StudioProcess.of(StudioServer.class, tmp, Map.of("FORNAX_STUDIO_PARENT_PID", String.valueOf(parent.pid()))).start();
        try {
            var out = new StudioProcess.Output(server);
            assertTrue(server.waitFor(EXIT_SECONDS, TimeUnit.SECONDS), out::text);
            assertTrue(out.reader.join(Duration.ofMinutes(1)), out::text);   // the last lines
            assertEquals(0, server.exitValue(), out::text);
            assertFalse(out.text().contains(StudioProcess.LISTENING), out::text);
        } finally { server.destroyForcibly(); }
    }

    /** A blank value is no parent: the server starts, as when it is unset. */
    @Test
    void aBlankParentIsNone() throws Exception {
        Process server = StudioProcess.of(StudioServer.class, tmp, Map.of("FORNAX_STUDIO_PARENT_PID", " ")).start();
        try {
            var out = new StudioProcess.Output(server);
            out.listening.get(2, TimeUnit.MINUTES);
            assertTrue(server.isAlive(), out::text);
        } finally { server.destroyForcibly(); }
    }

    /** Not a pid fails the start before it listens, with one line naming the setting and the value: no stack trace. */
    @Test
    void aParentThatIsntAPidFailsTheStartSayingSo() throws Exception {
        Process server = StudioProcess.of(StudioServer.class, tmp, Map.of("FORNAX_STUDIO_PARENT_PID", "the-app")).start();
        try {
            var out = new StudioProcess.Output(server);
            assertTrue(server.waitFor(EXIT_SECONDS, TimeUnit.SECONDS), out::text);
            assertTrue(out.reader.join(Duration.ofMinutes(1)), out::text);   // the last lines
            assertEquals(1, server.exitValue(), out::text);
            assertTrue(out.text().contains("[fornax-studio] FORNAX_STUDIO_PARENT_PID is \"the-app\", not a process id; leave it"
                    + " unset to run without a parent\n"), out::text);
            assertFalse(out.text().contains("Exception"), out::text);
            assertFalse(out.text().contains("\tat "), out::text);
            assertFalse(out.text().contains(StudioProcess.LISTENING), out::text);
        } finally { server.destroyForcibly(); }
    }
}
