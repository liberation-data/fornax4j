package org.fornax4j.onnx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.fornax4j.Isolation;
import org.fornax4j.onnx.OnnxScanTest.Pb;

/**
 * A model bigger than the JVM's heap loads: {@link OnnxModel} reads it into native memory, not a byte array. The model
 * is Shape(w) over a 600 MB initializer, written a chunk at a time (the heap couldn't hold it whole), under the build
 * directory rather than /tmp, which may be a RAM disk. Needs ONNX Runtime.
 */
@Models({})
class BigModelIT {

    static final long FLOATS = 150_000_000L;   // 600 MB
    static Path file;
    static String sha256;

    @BeforeAll
    static void write() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("fornax.onnxruntime.lib") != null, "no -Pfornax.onnx.library");
        assertTrue(Runtime.getRuntime().maxMemory() < FLOATS * 4,
                "the test's heap (" + Runtime.getRuntime().maxMemory() + ") must be smaller than the model for this to show anything");
        Path dir = Files.createDirectories(Path.of("build", "tmp", "big-model"));
        file = dir.resolve("big.onnx");
        long raw = FLOATS * 4;
        byte[] tensorHead = new Pb().varint(1, FLOATS).varint(2, 1).str(8, "w").raw(9 << 3 | 2).varintRaw(raw).build();
        long tensorLen = tensorHead.length + raw;
        var shape = new Pb().str(1, "w").str(2, "y").str(4, "Shape");
        var output = new Pb().str(1, "y").msg(2, new Pb().msg(1, new Pb().varint(1, 7)));   // int64 tensor
        byte[] graphHead = new Pb().msg(1, shape).str(2, "g").raw(5 << 3 | 2).varintRaw(tensorLen).build();
        byte[] graphTail = new Pb().msg(12, output).build();
        long graphLen = graphHead.length + tensorLen + graphTail.length;
        byte[] modelHead = new Pb().varint(1, 8).msg(8, new Pb().str(1, "").varint(2, 17)).raw(7 << 3 | 2).varintRaw(graphLen).build();
        var digest = MessageDigest.getInstance("SHA-256");
        try (OutputStream out = new DigestOutputStream(new BufferedOutputStream(Files.newOutputStream(file), 1 << 20), digest)) {
            out.write(modelHead);
            out.write(graphHead);
            out.write(tensorHead);
            byte[] zeros = new byte[1 << 20];
            for (long left = raw; left > 0; left -= zeros.length) out.write(zeros, 0, (int) Math.min(zeros.length, left));
            out.write(graphTail);
        }
        sha256 = HexFormat.of().formatHex(digest.digest());
    }

    @AfterAll
    static void delete() throws Exception {
        if (file != null) Files.deleteIfExists(file);
    }

    @Test
    void aModelBiggerThanTheHeapLoadsAndRuns() {
        var source = new OnnxModel.Source(new OnnxModel.Pinned(file, sha256), List.of());
        try (var model = OnnxModel.open(source, OrtSession.Options.defaults(), Isolation.IN_PROCESS, n -> {});
             var arena = Arena.ofConfined()) {
            assertArrayEquals(new long[] {FLOATS}, model.run(Map.of(), arena).get("y").longs());
            assertTrue(model.expectedBytes() > FLOATS * 4);
        }
    }

    @Test
    void aWrongHashIsRefusedWithoutLoading() {
        var source = new OnnxModel.Source(new OnnxModel.Pinned(file, "0".repeat(64)), List.of());
        var e = org.junit.jupiter.api.Assertions.assertThrows(ModelRefused.class,
                () -> OnnxModel.open(source, OrtSession.Options.defaults(), Isolation.IN_PROCESS, n -> {}));
        assertTrue(e.getMessage().contains("sha256"));
    }
}
