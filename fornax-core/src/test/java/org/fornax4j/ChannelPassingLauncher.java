package org.fornax4j;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * For the worker tests: a {@link Worker.Launcher} that {@linkplain Worker.Launcher#passesChannel() passes the channel},
 * as fornax-av-sandbox does. It is a JVM of its own ({@link #main}), which, through libc, connects to the worker's socket,
 * makes the connection its standard input, and runs the worker's {@code java} command in its own place (execv). Linux
 * and macOS.
 */
final class ChannelPassingLauncher implements Worker.Launcher {
    /** Connects, then waits for good instead of running the JVM: a worker that never starts. */
    static final String HANG = "--hang";
    private final boolean hang;

    ChannelPassingLauncher(boolean hang) { this.hang = hang; }

    @Override public List<String> prefix(Path socket, Path sharedDirectory) {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), ChannelPassingLauncher.class.getName(),
                socket.toString()));
        if (hang) cmd.add(HANG);
        cmd.add("--");
        return cmd;
    }

    @Override public boolean passesChannel() { return true; }

    /** args: the socket, {@link #HANG} or not, "--", then the program and its arguments. */
    public static void main(String[] args) throws Throwable {
        Linker linker = Linker.nativeLinker();
        SymbolLookup libc = linker.defaultLookup();
        MethodHandle socket = linker.downcallHandle(libc.find("socket").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        MethodHandle connect = linker.downcallHandle(libc.find("connect").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));
        MethodHandle dup2 = linker.downcallHandle(libc.find("dup2").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT));
        MethodHandle execv = linker.downcallHandle(libc.find("execv").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        boolean mac = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("mac");
        int at = 1;
        boolean hang = args[at].equals(HANG);
        if (hang) at++;
        if (!args[at++].equals("--")) throw new IllegalArgumentException("no -- before the program");
        try (Arena arena = Arena.ofConfined()) {
            // struct sockaddr_un: Linux's family is 16 bits, then 108 bytes of path; macOS's a length byte, a family byte, then 104
            byte[] path = args[0].getBytes(StandardCharsets.UTF_8);
            MemorySegment addr = arena.allocate(110);
            if (mac) {
                addr.set(JAVA_BYTE, 0, (byte) 106);
                addr.set(JAVA_BYTE, 1, (byte) 1);
            } else {
                addr.set(JAVA_BYTE, 0, (byte) 1);   // AF_UNIX, little-endian
            }
            MemorySegment.copy(path, 0, addr, JAVA_BYTE, 2, path.length);
            int fd = (int) socket.invokeExact(1, 1, 0);   // AF_UNIX, SOCK_STREAM
            if (fd < 0 || (int) connect.invokeExact(fd, addr, mac ? 106 : 110) != 0) throw new IllegalStateException("could not connect to " + args[0]);
            if ((int) dup2.invokeExact(fd, 0) != 0) throw new IllegalStateException("could not make it standard input");
            if (hang) Thread.sleep(Long.MAX_VALUE);
            int n = args.length - at;
            MemorySegment argv = arena.allocate(ADDRESS, n + 1);
            for (int i = 0; i < n; i++) argv.setAtIndex(ADDRESS, i, arena.allocateFrom(args[at + i]));
            argv.setAtIndex(ADDRESS, n, MemorySegment.NULL);
            int r = (int) execv.invokeExact(argv.getAtIndex(ADDRESS, 0), argv);
            throw new IllegalStateException("could not run " + args[at] + " (" + r + ")");
        }
    }
}
