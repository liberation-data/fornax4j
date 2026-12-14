package org.fornax4j.av;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import org.fornax4j.Call;
import org.fornax4j.WorkerService;

/**
 * For LandlockTest only: opened in a fornax-av worker beside its decoder, it tries what a decoder taken over by its
 * input would: reading, listing and writing files, running a program (through Java, and as native code would, one it
 * planted in its shared-memory folder among them), binding, connecting and sending on sockets, and
 * taking more memory than the worker is allowed. Each call answers
 * "ok", or "denied: " and the exception.
 */
public final class LandlockProbe implements WorkerService {
    public LandlockProbe(byte[] config) {}

    @Override public byte[] call(String method, byte[] args, Call call, Consumer<byte[]> events) {
        String arg = new String(args, StandardCharsets.UTF_8);
        String answer;
        try {
            switch (method) {
                case "read" -> { try (var in = Files.newInputStream(Path.of(arg))) { in.read(); } }
                case "list" -> { try (var s = Files.list(Path.of(arg))) { s.count(); } }
                case "write" -> Files.writeString(Path.of(arg), "written from the worker");
                case "connect" -> { try (Socket s = new Socket()) { s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), Integer.parseInt(arg)), 2000); } }
                case "bind" -> { try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { s.getLocalPort(); } }
                case "udp" -> {
                    try (DatagramSocket s = new DatagramSocket()) {
                        s.send(new DatagramPacket(new byte[] {1}, 1, InetAddress.getLoopbackAddress(), Integer.parseInt(arg)));
                    }
                }
                case "exec" -> new ProcessBuilder(arg.isEmpty() ? Path.of(System.getProperty("java.home"), "bin", "java").toString() : arg, "-version").start().waitFor();
                case "spawn" -> spawn(arg);
                case "plant" -> {   // a program written into the shared-memory folder, runnable by its mode: a copy of java
                    Path p = org.fornax4j.WorkerMain.sharedDirectory().orElseThrow().resolve("planted");
                    Files.copy(Path.of(System.getProperty("java.home"), "bin", "java"), p, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
                    return p.toString().getBytes(StandardCharsets.UTF_8);
                }
                case "check" -> { return String.valueOf(Sandbox.looseEnds()).getBytes(StandardCharsets.UTF_8); }
                case "shared" -> { return org.fornax4j.WorkerMain.sharedDirectory().orElseThrow().toString().getBytes(StandardCharsets.UTF_8); }
                case "alloc" -> { try (var arena = java.lang.foreign.Arena.ofConfined()) { arena.allocate(Long.parseLong(arg)).fill((byte) 1); } }
                default -> throw new IllegalArgumentException(method);
            }
            answer = "ok";
        } catch (Throwable e) {   // the worker's guard against starting processes throws an Error
            answer = "denied: " + e;
        }
        return answer.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Runs {@code path} as native code would, past Java's guard: posix_spawn, which reports a failed exec as its result.
     * One that runs is waited for. Throws when it can't be run, with the errno.
     */
    private static void spawn(String path) throws Throwable {
        var linker = java.lang.foreign.Linker.nativeLinker();
        var libc = linker.defaultLookup();
        var ADDRESS = java.lang.foreign.ValueLayout.ADDRESS;
        var INT = java.lang.foreign.ValueLayout.JAVA_INT;
        var posixSpawn = linker.downcallHandle(libc.find("posix_spawn").orElseThrow(),
                java.lang.foreign.FunctionDescriptor.of(INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        var waitpid = linker.downcallHandle(libc.find("waitpid").orElseThrow(), java.lang.foreign.FunctionDescriptor.of(INT, INT, ADDRESS, INT));
        try (var arena = java.lang.foreign.Arena.ofConfined()) {
            var pid = arena.allocate(INT);
            var argv = arena.allocate(ADDRESS, 3);
            argv.setAtIndex(ADDRESS, 0, arena.allocateFrom(path));
            argv.setAtIndex(ADDRESS, 1, arena.allocateFrom("-version"));
            argv.setAtIndex(ADDRESS, 2, java.lang.foreign.MemorySegment.NULL);
            var envp = arena.allocate(ADDRESS, 1);
            envp.setAtIndex(ADDRESS, 0, java.lang.foreign.MemorySegment.NULL);
            int r = (int) posixSpawn.invokeExact(pid, arena.allocateFrom(path), java.lang.foreign.MemorySegment.NULL, java.lang.foreign.MemorySegment.NULL, argv, envp);
            if (r != 0) throw new java.io.IOException("posix_spawn: errno " + r + (r == 13 ? " (EACCES)" : ""));
            int ignored = (int) waitpid.invokeExact(pid.get(INT, 0), arena.allocate(INT), 0);
        }
    }
}
