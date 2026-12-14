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
 * input would: reading, listing and writing files, running a program, binding, connecting and sending on sockets, and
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
                case "exec" -> new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version").start().waitFor();
                case "alloc" -> { try (var arena = java.lang.foreign.Arena.ofConfined()) { arena.allocate(Long.parseLong(arg)).fill((byte) 1); } }
                default -> throw new IllegalArgumentException(method);
            }
            answer = "ok";
        } catch (Exception | OutOfMemoryError e) {
            answer = "denied: " + e;
        }
        return answer.getBytes(StandardCharsets.UTF_8);
    }
}
