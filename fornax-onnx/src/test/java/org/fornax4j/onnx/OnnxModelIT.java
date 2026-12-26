package org.fornax4j.onnx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Isolation;
import org.fornax4j.onnx.OnnxScanTest.Pb;

/**
 * {@link OnnxModel} in process and in an isolation worker, the breaker, and the pins. Needs
 * {@code -Pfornax.onnx.library}; the MiniLM test needs MiniLM in the Hugging Face cache.
 */
@Models({})   // none but what a method names
class OnnxModelIT {

    static final String MINILM_SHA256 = "6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452";

    @BeforeAll
    static void library() {
        OrtAvailable.assume();
    }

    static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    static OnnxModel.Source write(Path dir, String name, byte[] model) throws Exception {
        Path p = dir.resolve(name);
        Files.write(p, model);
        return new OnnxModel.Source(new OnnxModel.Pinned(p, sha256(model)));
    }

    /** Reshape(x, [3]) -> y, x a float vector of any length: three elements run, any other count fails at run time. */
    static byte[] reshapeTo3() {
        byte[] three = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(3).array();
        var s = new Pb().varint(1, 1).varint(2, 7).str(8, "s").bytes(9, three);
        var vector = new Pb().msg(1, new Pb().varint(1, 1).msg(2, new Pb().msg(1, new Pb().str(2, "n"))));
        var graph = new Pb().msg(1, new Pb().str(1, "x").str(1, "s").str(2, "y").str(4, "Reshape"))
                .str(2, "g").msg(5, s).msg(11, new Pb().str(1, "x").msg(2, vector))
                .msg(12, new Pb().str(1, "y").msg(2, new Pb().msg(1, new Pb().varint(1, 1))));
        return new Pb().varint(1, 8).msg(8, new Pb().str(1, "").varint(2, 17)).msg(7, graph).build();
    }

    static Map<String, Tensor> floats(Arena arena, float... v) {
        return Map.of("x", Tensor.ofFloats(arena, v, v.length));
    }

    @Test
    void theBreakerInProcess(@TempDir Path dir) throws Exception {
        try (var model = OnnxModel.open(write(dir, "r.onnx", reshapeTo3()), OrtSession.Options.defaults(),
                Isolation.IN_PROCESS, n -> {}); var arena = Arena.ofConfined()) {
            assertArrayEquals(new float[] {1, 2, 3}, model.run(floats(arena, 1, 2, 3), arena).get("y").floats());

            // A wrong input type is the caller's: ORT says INVALID_ARGUMENT, and the session goes on.
            var wrongType = Map.of("x", Tensor.ofLongs(arena, new long[] {1, 2, 3}, 3));
            var invalid = assertThrows(RuntimeFailure.class, () -> model.run(wrongType, arena));
            System.out.println("wrong type: code " + invalid.code() + ": " + invalid.getMessage());
            assertEquals(OrtSession.ORT_INVALID_ARGUMENT, invalid.code());
            assertArrayEquals(new float[] {4, 5, 6}, model.run(floats(arena, 4, 5, 6), arena).get("y").floats());

            // A failure inside a kernel (ORT_FAIL) breaks the session, and that run says so.
            var broke = assertThrows(SessionBroken.class, () -> model.run(floats(arena, 1, 2, 3, 4), arena));
            var kernel = assertInstanceOf(RuntimeFailure.class, broke.getCause());
            System.out.println("reshape 4 -> 3: code " + kernel.code() + ": " + kernel.getMessage());
            assertTrue(OrtSession.breaks(kernel.code()), "code " + kernel.code());
            assertThrows(SessionBroken.class, () -> model.run(floats(arena, 1, 2, 3), arena));
        }
    }

    /** Mul(x, k) -> y, k a scalar initializer of 2. */
    static byte[] timesTwo() {
        byte[] two = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(2).array();
        var k = new Pb().varint(2, 1).str(8, "k").bytes(9, two);
        var vector = new Pb().msg(1, new Pb().varint(1, 1).msg(2, new Pb().msg(1, new Pb().str(2, "n"))));
        var graph = new Pb().msg(1, new Pb().str(1, "x").str(1, "k").str(2, "y").str(4, "Mul"))
                .str(2, "g").msg(5, k).msg(11, new Pb().str(1, "x").msg(2, vector))
                .msg(12, new Pb().str(1, "y").msg(2, new Pb().msg(1, new Pb().varint(1, 1))));
        return new Pb().varint(1, 8).msg(8, new Pb().str(1, "").varint(2, 17)).msg(7, graph).build();
    }

    /** An initializer given in the options stands in for the model's own, in process and in a worker. */
    @Test
    void anInitializerIsReplaced(@TempDir Path dir) throws Exception {
        var source = write(dir, "k.onnx", timesTwo());
        var three = OrtSession.Options.defaults().withInitializers(Map.of("k", OrtSession.Initializer.scalar(3)));
        for (var isolation : List.of(Isolation.IN_PROCESS, Isolation.PROCESS)) {
            try (var arena = Arena.ofConfined()) {
                try (var model = OnnxModel.open(source, OrtSession.Options.defaults(), isolation, n -> {})) {
                    assertArrayEquals(new float[] {2, 4}, model.run(floats(arena, 1, 2), arena).get("y").floats(), isolation.name());
                }
                try (var model = OnnxModel.open(source, three, isolation, n -> {})) {
                    assertArrayEquals(new float[] {3, 6}, model.run(floats(arena, 1, 2), arena).get("y").floats(), isolation.name());
                }
                // a name the model doesn't have is ignored by ORT, as the options' notes say
                var stray = OrtSession.Options.defaults().withInitializers(Map.of("nothing", OrtSession.Initializer.scalar(3)));
                try (var model = OnnxModel.open(source, stray, isolation, n -> {})) {
                    assertArrayEquals(new float[] {2, 4}, model.run(floats(arena, 1, 2), arena).get("y").floats(), isolation.name());
                }
            }
        }
    }

    @Test
    void theMemoryCheckFindsTheLibraryTheModelLoads(@TempDir Path dir) throws Exception {
        var notices = new java.util.ArrayList<String>();
        try (var model = OnnxModel.open(write(dir, "r.onnx", reshapeTo3()), OrtSession.Options.defaults(),
                Isolation.IN_PROCESS, notices::add)) {
            assertEquals(reshapeTo3().length, model.expectedBytes());
        }
        assertTrue(notices.stream().noneMatch(n -> n.startsWith("couldn't check")), notices.toString());
    }

    @Test
    void aBrokenSessionInAWorkerIsReplaced(@TempDir Path dir) throws Exception {
        try (var model = OnnxModel.open(write(dir, "r.onnx", reshapeTo3()), OrtSession.Options.defaults(),
                Isolation.PROCESS, n -> {}); var arena = Arena.ofConfined()) {
            assertTrue(model.isolated());
            assertArrayEquals(new float[] {1, 2, 3}, model.run(floats(arena, 1, 2, 3), arena).get("y").floats());
            // The run that breaks the session says so across the worker, so the next request goes to a fresh one.
            var broke = assertThrows(SessionBroken.class, () -> model.run(floats(arena, 1, 2, 3, 4), arena));
            var kernel = assertInstanceOf(RuntimeFailure.class, broke.getCause());
            assertEquals(-1, kernel.code(), "the code doesn't cross; the message does");
            assertArrayEquals(new float[] {7, 8, 9}, model.run(floats(arena, 7, 8, 9), arena).get("y").floats());

            // A failure that leaves the session usable crosses as RuntimeFailure, and the instance is kept.
            var wrongType = Map.of("x", Tensor.ofLongs(arena, new long[] {1, 2, 3}, 3));
            assertThrows(RuntimeFailure.class, () -> model.run(wrongType, arena));
            assertArrayEquals(new float[] {4, 5, 6}, model.run(floats(arena, 4, 5, 6), arena).get("y").floats());
        }
    }

    @Test
    void aFileThatDoesntMatchItsPinIsRefusedInBothPlaces(@TempDir Path dir) throws Exception {
        Path p = dir.resolve("r.onnx");
        Files.write(p, reshapeTo3());
        var wrong = new OnnxModel.Source(new OnnxModel.Pinned(p, "0".repeat(64)));
        assertThrows(ModelRefused.class,
                () -> OnnxModel.open(wrong, OrtSession.Options.defaults(), Isolation.IN_PROCESS, n -> {}));
        var e = assertThrows(ModelRefused.class,
                () -> OnnxModel.open(wrong, OrtSession.Options.defaults(), Isolation.PROCESS, n -> {}));
        assertEquals("a model file doesn't match its pinned sha256", e.getMessage());
    }

    @Test
    @Models("sentence-transformers/all-MiniLM-L6-v2/onnx/model.onnx@1110a243fdf4706b3f48f1d95db1a4f5529b4d41")
    void miniLmInAWorkerMatchesInProcess() throws Exception {
        assumeTrue(Files.exists(OrtSessionIT.MINILM), "MiniLM isn't in the HF cache");
        var source = new OnnxModel.Source(new OnnxModel.Pinned(OrtSessionIT.MINILM, MINILM_SHA256));
        long[] ids = {101, 7592, 2088, 102};
        long[] ones = {1, 1, 1, 1};
        float[] here, there;
        List<TensorSpec> specsHere, specsThere;
        long bytesHere, bytesThere;
        try (var arena = Arena.ofConfined()) {
            Map<String, Tensor> in = Map.of(
                    "input_ids", Tensor.ofLongs(arena, ids, 1, 4),
                    "attention_mask", Tensor.ofLongs(arena, ones, 1, 4),
                    "token_type_ids", Tensor.ofLongs(arena, new long[4], 1, 4));
            try (var m = OnnxModel.open(source, OrtSession.Options.defaults(), Isolation.IN_PROCESS, n -> {})) {
                here = m.run(in, arena).get("last_hidden_state").floats();
                specsHere = m.inputs();
                bytesHere = m.expectedBytes();
            }
            long t0 = System.nanoTime();
            try (var m = OnnxModel.open(source, OrtSession.Options.defaults(), Isolation.PROCESS, n -> {})) {
                long t1 = System.nanoTime();
                there = m.run(in, arena).get("last_hidden_state").floats();
                long t2 = System.nanoTime();
                m.run(in, arena);
                long t3 = System.nanoTime();
                specsThere = m.inputs();
                bytesThere = m.expectedBytes();
                System.out.printf("worker: open %.0f ms, first run %.1f ms, second %.1f ms%n",
                        (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6);
            }
        }
        assertArrayEquals(here, there);
        assertEquals(specsHere, specsThere);
        assertEquals(Files.size(OrtSessionIT.MINILM), bytesHere);
        assertEquals(bytesHere, bytesThere);
    }
}
