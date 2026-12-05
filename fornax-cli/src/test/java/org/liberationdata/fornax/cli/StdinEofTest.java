package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax server --exit-on-stdin-eof}, each in a JVM of its own, as an app would start it: stdin is the
 * process's. No model is given, so no engine loads.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "stdin is checked through /dev/fd, on Linux and macOS")
class StdinEofTest {
    @TempDir Path tmp;

    static final String SERVING = "serving an OpenAI-compatible API", CLOSED = "stdin closed: shutting down";

    /** {@code fornax args} in its own JVM, offline, with an empty cache, its stderr in its stdout. */
    Process start(ProcessBuilder.Redirect stdin, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                Main.class.getName()));
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectInput(stdin);
        pb.environment().keySet().removeAll(List.of("FORNAX_API_KEY", "FORNAX_KEYS_FILE", "FORNAX_LIBRARY_PATH",
                "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "HF_TOKEN", "HUGGING_FACE_HUB_TOKEN"));
        pb.environment().put("HF_HUB_CACHE", Files.createDirectories(tmp.resolve("hub")).toString());
        pb.environment().put("HF_HUB_OFFLINE", "1");
        return pb.start();
    }

    /** Collects p's output, completing {@code serving} when the server says it is serving. */
    static Thread read(Process p, StringBuffer out, CompletableFuture<Void> serving) {
        return Thread.ofVirtual().start(() -> {
            try (var r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String l; (l = r.readLine()) != null; ) {
                    out.append(l).append('\n');
                    if (l.contains(SERVING)) serving.complete(null);
                }
            } catch (Exception ignored) {
                // the process has gone
            }
            serving.complete(null);
        });
    }

    @Test
    void closingThePipeStopsTheServerWithStatus0() throws Exception {
        Process p = start(ProcessBuilder.Redirect.PIPE, "server", "--port", "0", "--exit-on-stdin-eof");
        try {
            var out = new StringBuffer();
            var serving = new CompletableFuture<Void>();
            Thread reader = read(p, out, serving);
            serving.get(2, TimeUnit.MINUTES);
            assertTrue(p.isAlive(), out::toString);
            p.getOutputStream().write("anything the parent writes is ignored\n".getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().flush();
            assertFalse(p.waitFor(500, TimeUnit.MILLISECONDS), out::toString);
            p.getOutputStream().close();   // as the OS does when the parent dies
            assertTrue(p.waitFor(10, TimeUnit.SECONDS), out::toString);
            assertTrue(reader.join(java.time.Duration.ofSeconds(10)), out::toString);
            assertEquals(0, p.exitValue(), out::toString);
            assertEquals(1, out.toString().split(CLOSED, -1).length - 1, out::toString);   // logged once
        } finally {
            p.destroyForcibly();
        }
    }

    @Test
    void withoutTheFlagTheEndOfStdinChangesNothing() throws Exception {
        Process p = start(ProcessBuilder.Redirect.PIPE, "server", "--port", "0");
        try {
            var out = new StringBuffer();
            var serving = new CompletableFuture<Void>();
            read(p, out, serving);
            serving.get(2, TimeUnit.MINUTES);
            p.getOutputStream().close();
            assertFalse(p.waitFor(2, TimeUnit.SECONDS), out::toString);
            assertFalse(out.toString().contains(CLOSED), out::toString);
        } finally {
            p.destroyForcibly();
        }
    }

    @Test
    void devNullIsRefused() throws Exception {
        String out = refused(ProcessBuilder.Redirect.from(new File("/dev/null")));
        assertTrue(out.contains("fornax server: --exit-on-stdin-eof needs stdin to be a pipe"), out);
        assertTrue(out.contains("it is /dev/null, which ends at once"), out);
    }

    @Test
    void aFileIsRefused() throws Exception {
        Path f = Files.writeString(tmp.resolve("stdin.txt"), "hello\n");
        String out = refused(ProcessBuilder.Redirect.from(f.toFile()));
        assertTrue(out.contains("it is a file, which ends once it has been read"), out);
    }

    /** Runs the server with the flag and stdin from {@code stdin}: it must stop at once, status 1, before serving. */
    String refused(ProcessBuilder.Redirect stdin) throws Exception {
        Process p = start(stdin, "server", "--port", "0", "--exit-on-stdin-eof");
        try {
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(p.waitFor(1, TimeUnit.MINUTES), out);
            assertEquals(1, p.exitValue(), out);
            assertFalse(out.contains(SERVING), out);
            assertFalse(out.contains(CLOSED), out);
            return out;
        } finally {
            p.destroyForcibly();
        }
    }
}
