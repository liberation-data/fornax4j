package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.fornax4j.Worker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * On Linux, the system-call filter fornax-av-sandbox sets before it runs the worker's JVM, seen from inside the worker
 * (LandlockProbe, beside the decoder): it makes no socket of any kind, and signals no process but itself, while its JVM
 * runs as ever. On a kernel whose Landlock is ABI 4 (the launcher's test copy pretends so), Landlock lets a process
 * connect to a Unix socket by path and signal others: the filter is what stops the worker there, and without it (the
 * test copy again) the same worker could. Its channel to this process was passed to it, and its end ends the worker.
 * Skipped where the kernel's Landlock hasn't ABI 4.
 */
@EnabledOnOs(OS.LINUX)
class SyscallFilterTest {
    static AudioDecoder decoder;
    static Worker.Instance probe;
    static final long PARENT = ProcessHandle.current().pid();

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

    static String ask(Worker.Instance probe, String method, Object arg) {
        return new String(probe.invoke(method, String.valueOf(arg).getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
    }

    static void eperm(String answer) {
        assertTrue(answer.startsWith("denied: ") && answer.endsWith("errno 1"), "EPERM, from the filter: " + answer);
    }

    @Test void itSaysItIsFiltered() {
        assertTrue(decoder.confinementApplied().contains(" and a system-call filter, every thread, from the JVM's start"), decoder.confinementApplied());
    }

    @Test void makesNoSocketOfAnyKind() {
        int[][] kinds = {{Sandbox.AF_UNIX, Sandbox.SOCK_STREAM}, {Sandbox.AF_UNIX, Sandbox.SOCK_DGRAM}, {Sandbox.AF_INET, Sandbox.SOCK_STREAM},
                {Sandbox.AF_INET, Sandbox.SOCK_DGRAM}, {Sandbox.AF_INET6, Sandbox.SOCK_STREAM}, {Sandbox.AF_INET6, Sandbox.SOCK_DGRAM},
                {Sandbox.AF_NETLINK, Sandbox.SOCK_DGRAM}, {Sandbox.AF_NETLINK, 3 /* SOCK_RAW */}};
        for (int[] k : kinds) eperm(ask(probe, "socket", k[0] + " " + k[1]));
        eperm(ask(probe, "socketpair", Sandbox.SOCK_DGRAM));
        eperm(ask(probe, "socketpair", 5 /* SOCK_SEQPACKET */));
        // but a pair of Unix stream sockets, which reach nothing but each other: Java's NIO makes one as it starts
        assertEquals("ok", ask(probe, "socketpair", Sandbox.SOCK_STREAM));
    }

    /**
     * socketpair is allowed for AF_UNIX, SOCK_STREAM (with SOCK_NONBLOCK, SOCK_CLOEXEC or both) and protocol 0 alone:
     * every other family, type, flag bit and protocol fails with EPERM, the filter's (the kernel's own answers to these
     * are EOPNOTSUPP, ESOCKTNOSUPPORT, EINVAL or EPROTONOSUPPORT).
     */
    @Test void socketpairOnlyForUnixStreamPairs() {
        int unix = Sandbox.AF_UNIX, stream = Sandbox.SOCK_STREAM, nonblock = 0x800, cloexec = 0x80000;
        for (int type : new int[] {stream, stream | nonblock, stream | cloexec, stream | nonblock | cloexec})
            assertEquals("ok", ask(probe, "socketpair", unix + " " + type + " 0"), "type " + type);
        // AF_UNSPEC, AF_INET, AF_INET6, AF_NETLINK, AF_PACKET, AF_TIPC, AF_BLUETOOTH, AF_ALG, AF_VSOCK; and AF_UNIX with a high bit
        for (int family : new int[] {0, Sandbox.AF_INET, Sandbox.AF_INET6, Sandbox.AF_NETLINK, 17, 30, 31, 38, 40, unix | 0x100, unix | 0x10000})
            eperm(ask(probe, "socketpair", family + " " + stream + " 0"));
        // SOCK_DGRAM, SOCK_RAW, SOCK_RDM, SOCK_SEQPACKET, SOCK_PACKET, with and without the allowed flags; and a stream
        // with any other flag bit
        for (int type : new int[] {2, 3, 4, 5, 10, 2 | cloexec, 5 | nonblock | cloexec, 3 | nonblock, 0, stream | 0x100, stream | 0x10000, stream | 0x8000_0000})
            eperm(ask(probe, "socketpair", unix + " " + type + " 0"));
        for (int protocol : new int[] {1, 6, 17, -1, 0x1_0000})
            eperm(ask(probe, "socketpair", unix + " " + stream + " " + protocol));
    }

    @Test void signalsNoOtherProcess() {
        eperm(ask(probe, "kill", PARENT + " 0"));   // this process: its parent
        eperm(ask(probe, "kill", "1 0"));
        eperm(ask(probe, "kill", "0 0"));           // its process group, which is its application's
        eperm(ask(probe, "kill", "-1 0"));          // every process it may signal
        eperm(ask(probe, "kill", -PARENT + " 0"));
    }

    @Test void itsOwnSignalsAndItsJvmStillWork() {
        String pid = ask(probe, "pid", "");
        assertEquals(String.valueOf(decoder.worker().pid()), pid);
        assertEquals("ok", ask(probe, "kill", pid + " 0"));
        assertEquals("ok", ask(probe, "pthread_kill", 0));   // tgkill(its pid, this thread)
        assertEquals("ok", ask(probe, "busy", 3000));        // collections, safepoints and handshakes, for a while
        assertEquals(8000, decoder.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT).sampleRate());
    }

    /** Two listening Unix sockets at paths the worker could find: other programs' local sockets, which it must not reach. */
    @Test void onLandlockAbi4TheFilterIsWhatKeepsItFromLocalSocketsAndSignals() throws Exception {
        Path natives = Natives.assumeTestNatives();
        List<ServerSocketChannel> servers = new ArrayList<>();
        Path dir = java.nio.file.Files.createTempDirectory(Path.of("/tmp"), "fornax-av-");   // short: a socket's path is 108 bytes at most
        try {
            for (String name : List.of("one.sock", "two.sock")) {
                ServerSocketChannel s = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                s.bind(UnixDomainSocketAddress.of(dir.resolve(name)));
                s.configureBlocking(false);
                servers.add(s);
            }
            // filtered, at ABI 4: it can't reach either, nor signal this process
            try (AudioDecoder d = abi4(natives, false)) {
                assertEquals(8000, d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT).sampleRate());
                Worker.Instance p = d.worker().open(LandlockProbe.class.getName(), new byte[0]);
                for (String name : List.of("one.sock", "two.sock")) {
                    String answer = ask(p, "unix", dir.resolve(name));
                    assertTrue(answer.startsWith("denied: ") && answer.contains("Operation not permitted"), name + ": " + answer);
                }
                for (ServerSocketChannel s : servers) assertEquals(null, s.accept(), "nothing connected");
                eperm(ask(p, "kill", PARENT + " 0"));
            }
            // not filtered, at ABI 4: the same worker reaches both, and signals this process. And refuses to decode.
            try (AudioDecoder d = abi4(natives, true)) {
                RuntimeException e = assertThrows(RuntimeException.class, () -> d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT));
                assertTrue(e.getMessage().contains("making a socket (family 1, type 1) works") && e.getMessage().contains("refuses to decode"), e.getMessage());
                Worker.Instance p = d.worker().open(LandlockProbe.class.getName(), new byte[0]);
                for (int i = 0; i < 2; i++) {
                    assertEquals("ok", ask(p, "unix", dir.resolve(List.of("one.sock", "two.sock").get(i))));
                    try (SocketChannel accepted = servers.get(i).accept()) { assertTrue(accepted != null, "connected"); }
                }
                assertEquals("ok", ask(p, "kill", PARENT + " 0"));
            }
        } finally {
            for (ServerSocketChannel s : servers) s.close();
            for (String name : List.of("one.sock", "two.sock")) java.nio.file.Files.deleteIfExists(dir.resolve(name));
            java.nio.file.Files.delete(dir);
        }
    }

    /**
     * Where the kernel won't take a seccomp filter (the launcher's test copy fails as it would there), the launcher
     * refuses to run the worker, and its line saying why is the decoder's refusal: not a crash.
     */
    @Test void withoutSeccompTheLauncherSaysWhyAndTheDecoderRefuses() {
        Path natives = Natives.assumeTestNatives();
        try (AudioDecoder d = AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Dfornax.ffmpeg.library.path=" + natives))) {
            d.launcher().testOptions = List.of("--test-filter", "fail");
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT));
            assertEquals("fornax-av-sandbox: this kernel doesn't allow a seccomp filter (Invalid argument; needs CONFIG_SECCOMP_FILTER, as Linux "
                    + "distributions build it); the worker can't be confined, so fornax-av won't decode", e.getMessage());
            // and again, for a decode after it: each start is refused the same way
            assertEquals(e.getMessage(), assertThrows(IllegalStateException.class, () -> d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT)).getMessage());
        }
    }

    /** A decoder whose worker the launcher's test copy confines at Landlock ABI 4 at most, filtered or not. */
    private static AudioDecoder abi4(Path testNatives, boolean unfiltered) {
        AudioDecoder d = AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Dfornax.ffmpeg.library.path=" + testNatives));
        List<String> options = new ArrayList<>(List.of("--test-landlock-abi", "4"));
        if (unfiltered) options.addAll(List.of("--test-filter", "off"));
        d.launcher().testOptions = List.copyOf(options);
        return d;
    }

    @Test void theWorkerGoesWithItsParent() throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--enable-native-access=ALL-UNNAMED"));
        for (String key : System.getProperties().stringPropertyNames()) if (key.startsWith("fornax.")) cmd.add("-D" + key + "=" + System.getProperty(key));
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), Parent.class.getName()));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), out);
        long pid = out.lines().filter(l -> l.startsWith("worker=")).mapToLong(l -> Long.parseLong(l.substring(7).trim())).findFirst()
                .orElseThrow(() -> new AssertionError("no worker= in:\n" + out));
        ProcessHandle.of(pid).ifPresent(h -> h.onExit().orTimeout(15, TimeUnit.SECONDS).join());
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "worker " + pid + " outlived its parent");
    }

    /** Decodes once in a confined worker, prints its pid, and dies without closing it. */
    static final class Parent {
        public static void main(String[] args) {
            AudioDecoder d = AudioDecoder.open();
            d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT);
            System.out.println("worker=" + d.worker().pid());
            System.out.flush();
            Runtime.getRuntime().halt(0);
        }
    }
}
