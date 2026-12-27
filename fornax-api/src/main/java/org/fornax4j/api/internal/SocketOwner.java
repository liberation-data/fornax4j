package org.fornax4j.api.internal;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteOrder;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Whether a process owns the listening TCP socket a server answered on: what ties a {@code server.json}'s pid to the
 * listener that proved it holds the file's token, before anything is done to that pid. The proof alone shows only that
 * whatever listens on the port holds the token; the pid is the file's word. A server started in a Flatpak or Snap
 * sandbox writes its pid in the sandbox's pid namespace, which on the host is another process's, or none. So
 * {@code SharedServer.stop()} acts on a pid only once this has shown the pid owns the socket. It is an interface so
 * that the tests can put a stand-in in its place, as they do {@link ServiceManager.Host}.
 */
public interface SocketOwner {
    /**
     * Whether process {@code pid} owns a socket listening on {@code port} at {@code host} (the loopback literal a
     * {@code server.json}'s URL names, {@code 127.0.0.1} or {@code [::1]}), or on the wildcard address, which takes
     * connections to it too.
     */
    Check check(long pid, String host, int port);

    /**
     * What {@link #check} found: {@code owns}, or why not, in words for a person (never null then). Not shown is the
     * same as shown not: nothing is done to the pid either way.
     */
    record Check(boolean owns, String why) {
        public static final Check OWNS = new Check(true, null);

        public static Check not(String why) { return new Check(false, why); }
    }

    /**
     * The machine's own: {@code /proc} on Linux, {@code lsof} on macOS; elsewhere it can't be shown. It goes by the OS
     * this JVM runs on, as it looks at this machine.
     */
    SocketOwner REAL = (pid, host, port) -> {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.startsWith("linux")) return Proc.check(Path.of("/proc"), pid, host, port);
        if (os.startsWith("mac")) return Lsof.check(pid, port);
        return Check.not("which process owns a socket can't be checked on " + System.getProperty("os.name"));
    };

    /** Linux: the socket's inode from {@code /proc/net/tcp} and {@code tcp6}, then a link to it among the pid's fds. */
    final class Proc {
        private Proc() {}

        /** The most lines of a {@code /proc/net/tcp} file read, and the most fds of the pid looked at. */
        static final int MAX_LINES = 1 << 18, MAX_FDS = 1 << 17;

        static Check check(Path proc, long pid, String host, int port) {
            InetAddress at;
            try { at = address(host); }
            catch (UnknownHostException e) {
                return Check.not("the server's address " + host + " isn't a loopback one");
            }
            Set<Long> inodes = new HashSet<>();
            boolean read = false;
            for (String table : List.of("tcp", "tcp6")) {
                Path f = proc.resolve("net").resolve(table);
                try (BufferedReader r = Files.newBufferedReader(f)) {
                    int n = 0;
                    for (String l; (l = r.readLine()) != null && n++ < MAX_LINES; ) {
                        long inode = listening(l, at, port, ByteOrder.nativeOrder());
                        if (inode > 0) inodes.add(inode);
                    }
                    read = true;
                } catch (IOException | RuntimeException e) {
                    // tcp6 is absent on a kernel without IPv6; the other table still counts
                }
            }
            if (!read) return Check.not("couldn't read " + proc.resolve("net/tcp"));
            if (inodes.isEmpty())
                return Check.not("no socket listens on " + host + ":" + port + " in this network namespace");
            Path fds = proc.resolve(Long.toString(pid)).resolve("fd");
            try (DirectoryStream<Path> d = Files.newDirectoryStream(fds)) {
                int n = 0;
                for (Path fd : d) {
                    if (n++ >= MAX_FDS) return Check.not("pid " + pid + " has more than " + MAX_FDS + " open files");
                    String target;
                    try { target = Files.readSymbolicLink(fd).toString(); }
                    catch (IOException | UnsupportedOperationException e) { continue; }   // closed since
                    if (target.startsWith("socket:[") && target.endsWith("]")) {
                        try {
                            if (inodes.contains(Long.parseLong(target.substring(8, target.length() - 1))))
                                return Check.OWNS;
                        } catch (NumberFormatException ignored) { /* not a socket's link */ }
                    }
                }
            } catch (NoSuchFileException e) {
                return Check.not("pid " + pid + " isn't running here");
            } catch (AccessDeniedException e) {
                return Check.not("pid " + pid + "'s open files can't be read: it isn't this account's");
            } catch (IOException | RuntimeException e) {
                return Check.not("pid " + pid + "'s open files can't be read: " + e.getMessage());
            }
            return Check.not("pid " + pid + " doesn't hold the socket listening on " + host + ":" + port);
        }

        /**
         * The inode of {@code line}, a row of {@code /proc/net/tcp} or {@code tcp6}, when it is a socket listening
         * (state {@code 0A}) on {@code port} at {@code at} or the wildcard address; else 0. The address is printed as
         * 32-bit words in the kernel's byte order, {@code order}.
         */
        static long listening(String line, InetAddress at, int port, ByteOrder order) {
            String[] f = line.strip().split("\\s+");
            if (f.length < 10 || !f[0].endsWith(":") || !"0A".equals(f[3])) return 0;
            int colon = f[1].indexOf(':');
            if (colon < 0) return 0;
            String addr = f[1].substring(0, colon), hexPort = f[1].substring(colon + 1);
            try {
                if (Integer.parseInt(hexPort, 16) != port) return 0;
                if (addr.length() != 8 && addr.length() != 32) return 0;
                byte[] b = new byte[addr.length() / 2];
                for (int w = 0; w < b.length / 4; w++) {
                    int v = (int) Long.parseLong(addr.substring(w * 8, w * 8 + 8), 16);
                    if (order == ByteOrder.LITTLE_ENDIAN) v = Integer.reverseBytes(v);
                    b[w * 4] = (byte) (v >>> 24);
                    b[w * 4 + 1] = (byte) (v >>> 16);
                    b[w * 4 + 2] = (byte) (v >>> 8);
                    b[w * 4 + 3] = (byte) v;
                }
                InetAddress listens = InetAddress.getByAddress(b);   // an IPv4-mapped one comes back as IPv4
                if (!listens.isAnyLocalAddress() && !listens.equals(at)) return 0;
                long inode = Long.parseLong(f[9]);
                return inode > 0 ? inode : 0;
            } catch (NumberFormatException | UnknownHostException e) {
                return 0;
            }
        }

        /** {@code host}, one of the loopback literals a server writes, as an address; never a name looked up. */
        static InetAddress address(String host) throws UnknownHostException {
            String literal = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            if (!literal.equals("127.0.0.1") && !literal.equals("::1")) throw new UnknownHostException(host);
            return InetAddress.getByName(literal);   // a literal: no lookup
        }
    }

    /** macOS: {@code lsof}, asked for the pid's TCP sockets listening on the port. */
    final class Lsof {
        private Lsof() {}

        static final Path LSOF = Path.of("/usr/sbin/lsof");

        /** How long lsof may take; it reads only the one process's files. */
        static final Duration TIMEOUT = Duration.ofSeconds(10);

        static Check check(long pid, int port) {
            if (!Files.isExecutable(LSOF)) return Check.not(LSOF + " isn't there to check which process owns a socket");
            ServiceManager.Done d = ServiceManager.run(List.of(LSOF.toString(), "-nP", "-a", "-p", Long.toString(pid),
                    "-iTCP:" + port, "-sTCP:LISTEN", "-Fp"), TIMEOUT);
            return owns(d, pid) ? Check.OWNS : Check.not("lsof didn't show pid " + pid + " listening on port " + port
                    + (d.code() == 0 || d.code() == 1 ? "" : " (it exited with code " + d.code() + ")"));
        }

        /** Whether lsof's {@code -Fp} output, its exit 0, names {@code pid}: a line {@code p<pid>}. */
        static boolean owns(ServiceManager.Done d, long pid) {
            return d.code() == 0 && d.out().lines().anyMatch(l -> l.equals("p" + pid));
        }
    }
}
