package org.fornax4j.server;

import java.nio.file.Path;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** The client registry (F4J-001 §5, #1450). Stub. */
final class ClientRegistry implements AutoCloseable {
    static final String FILE = "clients.json";
    static final int MAX_CLIENTS = 256;

    ClientRegistry(Path file, InstantSource clock, Consumer<String> log) {
        this(file, clock, log, Runnable::run, null);
    }

    ClientRegistry(Path file, InstantSource clock, Consumer<String> log, Executor flusher, DataFiles.Mover mover) {}

    Map<String, Object> register(Map<String, Object> body) { return Map.of(); }

    List<Map<String, Object>> list() { return List.of(); }

    String label(List<String> values) { return null; }

    @Override public void close() {}
}
