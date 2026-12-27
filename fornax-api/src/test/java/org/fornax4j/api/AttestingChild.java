package org.fornax4j.api;

import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * A stand-in for a server's process: a JVM of its own that listens on loopback and answers {@code /health}'s challenge
 * for a token, as a Fornax4j Server does, so that the pid a test's {@code server.json} names is the process that owns
 * the listening socket. It prints its port on a line of its own once it serves. {@code main(token)} stops at SIGTERM, as
 * a server does; {@code main(token, "hold")} goes on serving after one, its exit held, as a server finishing a call
 * would, until it is killed.
 */
public final class AttestingChild {
    private AttestingChild() {}

    public static void main(String[] args) throws IOException, InterruptedException {
        String token = args[0];
        HttpServer server = serve(token);
        if (args.length > 1 && args[1].equals("hold"))
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException ignored) { /* killed */ }
            }));
        System.out.println(server.getAddress().getPort());
        System.out.flush();
        new CountDownLatch(1).await();
    }

    /** An HTTP server on 127.0.0.1, started, that answers {@code /health}'s challenge for {@code token}. */
    static HttpServer serve(String token) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", ex -> {
            String challenge = ex.getRequestHeaders().getFirst("X-Desk-Challenge");
            if (ex.getRequestURI().getPath().equals("/health") && challenge != null && challenge.length() > 23) {
                String nonce = challenge.substring(0, 22);
                if (ServerDiscoveryTest.mac(token, "fornax-challenge.v1.", nonce).equals(challenge.substring(23)))
                    ex.getResponseHeaders().set("X-Desk-Attestation",
                            ServerDiscoveryTest.mac(token, "fornax-attest.v1.", nonce));
            }
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        return server;
    }

    /** A started child: its process and the port it serves on. */
    public record Child(Process process, int port) {
        public long pid() { return process.pid(); }
    }

    /** Starts one attesting for {@code token}, and waits for its port. */
    static Child start(String token, String... more) throws IOException, InterruptedException {
        var cmd = new java.util.ArrayList<>(java.util.List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m", "-XX:TieredStopAtLevel=1",
                "-cp", System.getProperty("java.class.path"), AttestingChild.class.getName(), token));
        cmd.addAll(java.util.List.of(more));
        var pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().keySet().removeAll(java.util.List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"));
        Process p = pb.start();
        var port = new java.util.concurrent.CompletableFuture<Integer>();
        Thread.ofVirtual().start(() -> {
            try (var r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l = r.readLine();
                port.complete(l == null ? -1 : Integer.parseInt(l.strip()));
            } catch (IOException | NumberFormatException e) {
                port.complete(-1);
            }
        });
        try {
            int n = port.get(60, TimeUnit.SECONDS);
            if (n <= 0) throw new IOException("the attesting child didn't serve");
            return new Child(p, n);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            p.destroyForcibly();
            throw new IOException("the attesting child didn't serve", e);
        }
    }
}
