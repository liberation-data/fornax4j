package org.fornax4j.server;

import org.fornax4j.Call;
import org.fornax4j.WorkerService;

import java.io.FileNotFoundException;
import java.io.UncheckedIOException;
import java.util.function.Consumer;

/** A worker's service whose every call fails reading a file, as an engine's does with a model file gone. */
public final class UnreadableService implements WorkerService {
    public UnreadableService(byte[] config) {}

    @Override public byte[] call(String method, byte[] args, Call call, Consumer<byte[]> events) {
        throw new UncheckedIOException("model.gguf: gone", new FileNotFoundException("model.gguf"));
    }
}
