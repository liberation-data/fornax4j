package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.fornax4j.Worker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * On Linux, from inside a worker that fornax-av-sandbox started confined (LandlockProbe, opened beside the decoder): it
 * reads what it runs from, and nothing else; writes nothing but its own shared-memory folder; runs no program, neither
 * through Java (its guard) nor as native code would (Landlock), and nothing it wrote in its shared-memory folder; binds,
 * connects and sends on no socket; and takes no more memory than it is allowed. Skipped where the kernel's Landlock
 * hasn't ABI 4.
 */
@EnabledOnOs(OS.LINUX)
class LandlockTest {
    static AudioDecoder decoder;
    static Worker.Instance probe;

    @BeforeAll static void open() {
        Natives.assumeBundled();
        assumeTrue(Confined.full(), "this kernel's Landlock hasn't ABI 4: the worker can't be confined here");
        decoder = AudioDecoder.open();
        decoder.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT);   // confined before its first input
        probe = decoder.worker().open(LandlockProbe.class.getName(), new byte[0]);
    }

    @AfterAll static void close() {
        if (decoder != null) decoder.close();
    }

    static String ask(String method, Object arg) {
        return new String(probe.invoke(method, String.valueOf(arg).getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
    }

    /** The guard's Error, or (once the guard has failed ProcessImpl's start-up) that class not starting. */
    static boolean guarded(String answer) {
        return answer.contains("FORNAX_AV_WORKER_STARTS_NO_PROCESSES") || answer.contains("Could not initialize class java.lang.ProcessImpl");
    }

    static void denied(String answer) {
        assertTrue(answer.startsWith("denied: "), answer);
    }

    @Test void confinesEveryThreadFromTheStart() {
        assertTrue(decoder.confinementApplied().matches("Landlock ABI [0-9]+, every thread, from the JVM's start \\(fornax-av-sandbox\\)"),
                decoder.confinementApplied());
        assertEquals("null", ask("check", ""), "the worker's own check finds nothing it can do and mustn't");
    }

    @Test void readsWhatItRunsFromAndNothingElse(@TempDir Path dir) throws Exception {
        assertEquals("ok", ask("read", Path.of(System.getProperty("java.home"), "release")));
        Path secret = Files.writeString(dir.resolve("secret.txt"), "the application's");
        assertEquals("ok", new String(Files.readAllBytes(secret), StandardCharsets.UTF_8).isEmpty() ? "" : "ok");   // this process can
        denied(ask("read", secret));
        denied(ask("list", dir));
        denied(ask("read", "/etc/passwd"));
        denied(ask("list", System.getProperty("user.home")));
        denied(ask("read", "/proc/1/environ"));
    }

    @Test void writesNothing(@TempDir Path dir) {
        denied(ask("write", dir.resolve("from-the-worker.txt")));
        denied(ask("write", Path.of(System.getProperty("java.io.tmpdir"), "fornax-av-landlock-test.txt")));
        // nor where it reads its classes from
        String classes = Path.of(LandlockProbe.class.getProtectionDomain().getCodeSource().getLocation().getPath()).toString();
        denied(ask("write", Path.of(classes, "planted.txt")));
    }

    @Test void runsNothing() {
        // through Java: the worker's guard stops ProcessBuilder before Landlock is asked
        String java = ask("exec", "");
        denied(java);
        assertTrue(guarded(java), java);
        denied(ask("exec", "/bin/sh"));
        // as native code would, past the guard: Landlock denies running anything but java and its loader
        for (String program : new String[] {"/bin/sh", "/usr/bin/env", Path.of(System.getProperty("java.home"), "lib", "jspawnhelper").toString()})
            assertTrue(ask("spawn", program).contains("EACCES"), program + ": " + ask("spawn", program));
    }

    @Test void runsNothingFromItsSharedFolder() {
        String planted = ask("plant", "");
        assertTrue(planted.startsWith(ask("shared", "")), "written in its shared-memory folder, which it may write: " + planted);
        String spawned = ask("spawn", planted);
        assertTrue(spawned.contains("EACCES"), "but not run from there: " + spawned);
        denied(ask("exec", planted));
    }

    @Test void itsNativeMemoryIsCapped() {
        assertEquals("ok", ask("alloc", 64L << 20));
        denied(ask("alloc", 2L << 30));   // over Confinement's 1 GiB beyond what it used once started
    }

    @Test void hasNoNetwork() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            denied(ask("connect", server.getLocalPort()));
        }
        denied(ask("bind", 0));
        try (DatagramSocket udp = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            String answer = ask("udp", udp.getLocalPort());
            int abi = Integer.parseInt(decoder.confinementApplied().replaceAll("Landlock ABI ([0-9]+),.*", "$1"));
            if (abi >= 10) denied(answer);   // UDP from Landlock ABI 10
        }
    }
}
