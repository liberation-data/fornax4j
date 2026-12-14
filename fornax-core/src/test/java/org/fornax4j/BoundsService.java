package org.fornax4j;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * A service for {@link WorkerBoundsTest}: it sends the parent what an engine's service never would, on request, to see
 * that the parent bounds what it accepts from a worker. It writes frames of its own making on the worker's channel, for
 * the call it runs, through {@link WorkerMain}'s hooks for tests.
 */
public final class BoundsService implements WorkerService {
    public BoundsService(byte[] config) {}

    @Override public byte[] call(String method, byte[] args, Call call, Consumer<byte[]> events) {
        Wire.In in = new Wire.In(args == null ? new byte[0] : args);
        try {
            switch (method) {
                case "echo" -> { return args; }
                case "flood" -> {   // events, whether or not the call is cancelled
                    int n = in.integer(), size = in.integer();
                    byte[] item = new byte[size];
                    for (int i = 0; i < n; i++) events.accept(item);
                }
                case "oneOff" -> {   // an event in a file of its own: the size its frame states, and the file's own (-1: one there already)
                    int stated = in.integer();
                    long actual = in.longValue();
                    String name = in.string();
                    Path file = WorkerMain.sharedDirectory().orElseThrow().resolve(name);
                    if (actual >= 0) try (var f = new RandomAccessFile(file.toFile(), "rw")) { f.setLength(actual); }   // sparse: no memory
                    send(head(Frames.EVENT, WorkerMain.callId(call), 2).string(name).integer(stated));
                }
                case "slot" -> {   // an event in a slot of the worker's own making, marked as holding a payload
                    int stated = in.integer();
                    long actual = in.longValue();
                    String name = in.string();
                    Path file = WorkerMain.sharedDirectory().orElseThrow().resolve(name);
                    try (var f = new RandomAccessFile(file.toFile(), "rw")) {
                        f.setLength(actual);
                        f.writeInt(Integer.reverseBytes(1));   // the slot's state, in the platform's order: busy
                    }
                    send(head(Frames.EVENT, WorkerMain.callId(call), 1).string(name).integer(stated));
                }
                case "error" -> WorkerMain.writer().send(Frames.ERROR, WorkerMain.callId(call), 0, null, in.bytes());
                case "plant" -> throw new Planted("a class the parent doesn't rebuild");
                default -> throw new UnsupportedOperationException(method);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Wire.Out().string("done").toBytes();
    }

    /** A frame's head, up to its payload's kind: 1 a slot, 2 a file of its own. */
    private static Wire.Out head(byte type, long id, int kind) {
        return new Wire.Out().integer(type).longValue(id).longValue(0).string("").integer(kind);
    }

    private static void send(Wire.Out head) throws IOException {
        byte[] h = head.toBytes();
        WorkerMain.writer().write(new ByteBuffer[] {ByteBuffer.allocate(4 + h.length).putInt(h.length).put(h).flip(), ByteBuffer.allocate(0)});
    }

    /** An exception whose static initialiser leaves a mark in the JVM that initialises it. */
    public static final class Planted extends RuntimeException {
        private static final long serialVersionUID = 1L;
        static final String MARK = "worker.bounds.test.planted";

        static { System.setProperty(MARK, "initialised in " + ProcessHandle.current().pid()); }

        public Planted(String message) { super(message); }
    }
}
