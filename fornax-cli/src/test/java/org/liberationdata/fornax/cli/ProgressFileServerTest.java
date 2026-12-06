package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax server --progress-file}, in a JVM of its own as an app would start it: offline, with an empty cache. The
 * file is read all through the start, as an app's bar would read it.
 */
class ProgressFileServerTest {
    @TempDir Path tmp;

    /** Reads the file over and over while the server starts: every report it saw, each well-formed and in order. */
    static final class Watcher implements AutoCloseable {
        final List<double[]> seen = new ArrayList<>();
        final AtomicBoolean stop = new AtomicBoolean();
        final Thread thread;
        volatile Throwable failed;

        Watcher(Path file) {
            thread = Thread.ofPlatform().daemon().start(() -> {
                while (!stop.get()) {
                    try {
                        double[] r = ProgressFileTest.read(file);
                        synchronized (seen) {
                            if (!seen.isEmpty()) {
                                double[] last = seen.getLast();
                                assertTrue(r[0] >= last[0] && r[1] >= last[1], "went down");
                            }
                            seen.add(r);
                        }
                    } catch (NoSuchFileException notYet) {
                        // not written yet
                    } catch (Throwable t) { failed = t; return; }
                }
            });
        }

        double[] last() { synchronized (seen) { return seen.isEmpty() ? null : seen.getLast(); } }

        @Override public void close() {
            stop.set(true);
            try { thread.join(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            if (failed != null) fail(failed);
        }
    }

    Process start(Path file, String... args) throws Exception {
        var pb = ChildJvm.builder(tmp, Main.class.getName());
        pb.command().addAll(List.of("server", "--progress-file", file.toString()));
        pb.command().addAll(List.of(args));
        return pb.start();
    }

    @Test void theFileReads1BeforeTheUrlIsPrinted() throws Exception {
        Path file = tmp.resolve("progress.json");
        Process p = start(file, "--port", "0");
        try (var w = new Watcher(file)) {
            var out = new StringBuffer();
            var url = new CompletableFuture<Void>();
            ChildJvm.read(p, out, "http://127.0.0.1:", url);
            url.get(2, TimeUnit.MINUTES);
            assertTrue(p.isAlive(), out::toString);
            assertArrayEquals(new double[] {1, 1}, ProgressFileTest.read(file), 0, out::toString);   // already, as the URL is out
            assertNotNull(w.last(), "an app reading it all along saw reports");
        } finally {
            p.destroyForcibly();
        }
    }

    @Test void aStartThatFailsLeavesTheLastReport() throws Exception {
        Path file = tmp.resolve("progress.json");
        try (var taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Process p = start(file, "--port", String.valueOf(taken.getLocalPort()));
            try (var w = new Watcher(file)) {
                var out = new StringBuffer();
                Thread reader = ChildJvm.read(p, out, null, new CompletableFuture<>());
                assertTrue(p.waitFor(2, TimeUnit.MINUTES), out::toString);
                reader.join();
                assertNotEquals(0, p.exitValue(), out::toString);
                assertTrue(out.toString().contains("can't listen on"), out::toString);
                double[] last = ProgressFileTest.read(file);
                assertNotNull(w.last());
                assertTrue(last[0] > 0 && last[0] < 1, () -> "the JVM's start done, the server's not: " + last[0] + " " + out);
            } finally {
                p.destroyForcibly();
            }
        }
    }

    @Test void aModelThatWontDownloadLeavesTheReportOfTheServerMade() throws Exception {
        Path file = tmp.resolve("progress.json");
        Process p = start(file, "--port", "0", "-m", "qwen3-0.6b");   // offline, and not in the empty cache
        try (var w = new Watcher(file)) {
            var out = new StringBuffer();
            Thread reader = ChildJvm.read(p, out, null, new CompletableFuture<>());
            assertTrue(p.waitFor(2, TimeUnit.MINUTES), out::toString);
            reader.join();
            assertNotEquals(0, p.exitValue(), out::toString);
            double[] last = ProgressFileTest.read(file);
            assertNotNull(w.last());
            assertTrue(last[0] > 0 && last[0] < 0.5, () -> "the server made, the download not begun: " + last[0] + " " + out);
            assertFalse(out.toString().contains("http://"), out::toString);
        } finally {
            p.destroyForcibly();
        }
    }

    @Test void aBlankFileIsAUsageMistake() throws Exception {
        Process p = start(Path.of(" "), "--port", "0");
        var out = new StringBuffer();
        Thread reader = ChildJvm.read(p, out, null, new CompletableFuture<>());
        assertTrue(p.waitFor(1, TimeUnit.MINUTES), out::toString);
        reader.join();
        assertNotEquals(0, p.exitValue(), out::toString);
        assertTrue(out.toString().contains("--progress-file needs a file"), out::toString);
    }
}
