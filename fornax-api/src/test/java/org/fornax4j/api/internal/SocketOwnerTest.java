package org.fornax4j.api.internal;

import org.fornax4j.api.internal.ServiceManager.Done;
import org.fornax4j.api.internal.SocketOwner.Check;
import org.fornax4j.api.internal.SocketOwner.Lsof;
import org.fornax4j.api.internal.SocketOwner.Proc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SocketOwner}: the rows of {@code /proc/net/tcp} and {@code tcp6} it takes as the server's listening socket, a
 * stand-in {@code /proc} tree's fds, lsof's answer, and, on Linux, the machine's own {@code /proc}.
 */
class SocketOwnerTest {
    @TempDir Path tmp;

    static final String HEAD = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n";

    /** A row as the kernel prints it: its local address and port, its state, and its inode. */
    static String row(String local, String state, long inode) {
        return "   1: " + local + " 00000000:0000 " + state + " 00000000:00000000 00:00000000 00000000  1000        0 "
                + inode + " 1 00000000a01e576a 100 0 0 10 0\n";
    }

    static InetAddress v4() throws Exception { return Proc.address("127.0.0.1"); }

    @Test void aLoopbackListenerIsTakenInEitherByteOrder() throws Exception {
        // 127.0.0.1:9333 (0x2475): little-endian words print it 0100007F, big-endian 7F000001
        assertEquals(416514029, Proc.listening(row("0100007F:2475", "0A", 416514029), v4(), 9333,
                ByteOrder.LITTLE_ENDIAN));
        assertEquals(7, Proc.listening(row("7F000001:2475", "0A", 7), v4(), 9333, ByteOrder.BIG_ENDIAN));
        assertEquals(0, Proc.listening(row("0100007F:2475", "0A", 7), v4(), 9333, ByteOrder.BIG_ENDIAN),
                "1.0.0.127 read big-endian");
    }

    @Test void onlyAListenerOnThePortAndAddressIsTaken() throws Exception {
        var le = ByteOrder.LITTLE_ENDIAN;
        assertEquals(0, Proc.listening(row("0100007F:2475", "01", 7), v4(), 9333, le), "established, not listening");
        assertEquals(0, Proc.listening(row("0100007F:2476", "0A", 7), v4(), 9333, le), "another port");
        assertEquals(0, Proc.listening(row("0200007F:2475", "0A", 7), v4(), 9333, le), "127.0.0.2 isn't 127.0.0.1");
        assertEquals(7, Proc.listening(row("00000000:2475", "0A", 7), v4(), 9333, le), "0.0.0.0 takes 127.0.0.1 too");
        assertEquals(0, Proc.listening(row("0100007F:2475", "0A", 0), v4(), 9333, le), "no inode");
        assertEquals(0, Proc.listening(HEAD, v4(), 9333, le), "the header");
        assertEquals(0, Proc.listening("", v4(), 9333, le));
        assertEquals(0, Proc.listening(row("0100007F:zz", "0A", 7), v4(), 9333, le));
        assertEquals(0, Proc.listening(row("0100007F", "0A", 7), v4(), 9333, le));
        assertEquals(0, Proc.listening(row("0100:2475", "0A", 7), v4(), 9333, le));
        assertEquals(0, Proc.listening("   1: 0100007F:2475 00000000:0000 0A", v4(), 9333, le), "cut short");
    }

    @Test void ipv6RowsAreTakenToo() throws Exception {
        var le = ByteOrder.LITTLE_ENDIAN;
        InetAddress v6 = Proc.address("[::1]");
        assertEquals(5, Proc.listening(row("00000000000000000000000001000000:2475", "0A", 5), v6, 9333, le), "::1");
        assertEquals(5, Proc.listening(row("00000000000000000000000000000000:2475", "0A", 5), v4(), 9333, le),
                ":: takes 127.0.0.1 too");
        assertEquals(5, Proc.listening(row("0000000000000000FFFF00000100007F:2475", "0A", 5), v4(), 9333, le),
                "::ffff:127.0.0.1");
        assertEquals(0, Proc.listening(row("00000000000000000000000001000000:2475", "0A", 5), v4(), 9333, le),
                "::1 isn't 127.0.0.1");
    }

    @Test void onlyALoopbackLiteralIsAnAddress() {
        assertThrows(java.net.UnknownHostException.class, () -> Proc.address("localhost"));
        assertThrows(java.net.UnknownHostException.class, () -> Proc.address("10.0.0.1"));
        assertEquals(Check.not("the server's address example.com isn't a loopback one"),
                Proc.check(tmp, 1, "example.com", 9333));
    }

    /** A stand-in /proc: its net/tcp listing a socket, and pid 42's fds, linked as the kernel links them. */
    Path proc(String fdLink) throws Exception {
        Path proc = tmp.resolve("proc");
        Files.createDirectories(proc.resolve("net"));
        Files.writeString(proc.resolve("net/tcp"), HEAD + row(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
                ? "0100007F:2475" : "7F000001:2475", "0A", 1234));
        Path fd = Files.createDirectories(proc.resolve("42/fd"));
        Files.createSymbolicLink(fd.resolve("0"), Path.of("/dev/null"));
        Files.createSymbolicLink(fd.resolve("3"), Path.of("socket:[99]"));
        if (fdLink != null) Files.createSymbolicLink(fd.resolve("4"), Path.of(fdLink));
        return proc;
    }

    @Test @EnabledOnOs({OS.LINUX, OS.MAC})
    void thePidOwnsTheSocketWhenOneOfItsFdsLinksToIt() throws Exception {
        assertEquals(Check.OWNS, Proc.check(proc("socket:[1234]"), 42, "127.0.0.1", 9333));
    }

    @Test @EnabledOnOs({OS.LINUX, OS.MAC})
    void aPidWithoutTheSocketDoesntOwnIt() throws Exception {
        Path proc = proc("socket:[12345]");
        assertEquals(Check.not("pid 42 doesn't hold the socket listening on 127.0.0.1:9333"),
                Proc.check(proc, 42, "127.0.0.1", 9333));
        assertEquals(Check.not("pid 43 isn't running here"), Proc.check(proc, 43, "127.0.0.1", 9333));
        assertEquals(Check.not("no socket listens on 127.0.0.1:9334 in this network namespace"),
                Proc.check(proc, 42, "127.0.0.1", 9334));
        assertEquals(Check.not("couldn't read " + tmp.resolve("none/net/tcp")),
                Proc.check(tmp.resolve("none"), 42, "127.0.0.1", 9333));
    }

    @Test void lsofOwnsOnlyWithItsPidLineAndExitZero() {
        assertTrue(Lsof.owns(new Done(0, "p42\n"), 42));
        assertFalse(Lsof.owns(new Done(0, "p421\n"), 42));
        assertFalse(Lsof.owns(new Done(1, ""), 42), "none listening");
        assertFalse(Lsof.owns(new Done(1, "p42\n"), 42), "a failed run");
        assertFalse(Lsof.owns(new Done(124, "timed out after 10 s"), 42));
    }

    /** The machine's own /proc: this JVM owns a socket it listens on, and a sleep, though alive and ours, doesn't. */
    @Test @EnabledOnOs(OS.LINUX)
    void theMachinesProcShowsTheOwner() throws Exception {
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            int port = socket.getLocalPort();
            assertEquals(Check.OWNS, SocketOwner.REAL.check(ProcessHandle.current().pid(), "127.0.0.1", port));
            Process sleep = new ProcessBuilder("sleep", "60").start();
            try {
                Check c = SocketOwner.REAL.check(sleep.pid(), "127.0.0.1", port);
                assertFalse(c.owns());
                assertEquals("pid " + sleep.pid() + " doesn't hold the socket listening on 127.0.0.1:" + port, c.why());
            } finally {
                sleep.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }
}
