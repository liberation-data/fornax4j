package org.liberationdata.fornax.onnx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.foreign.Arena;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Wire;

/** What crosses between {@link OnnxModel} and its worker: specs and tensors there and back, and bytes refused. */
class OnnxServiceTest {

    @Test
    void specsCrossAsTheyAre() {
        var specs = List.of(
                new TensorSpec("input_ids", ElementType.INT64,
                        List.of(new TensorSpec.Dim.Named("batch"), new TensorSpec.Dim.Fixed(128))),
                new TensorSpec("odd", null, List.of()));
        var out = new Wire.Out();
        OnnxService.encodeSpecs(out, specs);
        OnnxService.encodeSpecs(out, specs.subList(0, 1));
        var in = new Wire.In(out.toBytes());
        assertEquals(specs, OnnxService.decodeSpecs(in));
        assertEquals(specs.subList(0, 1), OnnxService.decodeSpecs(in));
    }

    @Test
    void tensorsCrossAsTypeShapeAndBytes() {
        try (var arena = Arena.ofConfined()) {
            var tensors = new LinkedHashMap<String, Tensor>();
            tensors.put("a", Tensor.ofFloats(arena, new float[] {1, 2, 3, 4, 5, 6}, 2, 3));
            tensors.put("b", Tensor.ofLongs(arena, new long[] {7}));
            var back = OnnxService.decodeTensors(OnnxService.encodeTensors(tensors), arena);
            assertEquals(List.of("a", "b"), List.copyOf(back.keySet()));
            assertArrayEquals(new long[] {2, 3}, back.get("a").shape());
            assertArrayEquals(new float[] {1, 2, 3, 4, 5, 6}, back.get("a").floats());
            assertArrayEquals(new long[0], back.get("b").shape());
            assertArrayEquals(new long[] {7}, back.get("b").longs());
        }
    }

    @Test
    void initializersCrossInTheConfig() {
        var source = new OnnxModel.Source(new OnnxModel.Pinned(Path.of("m.onnx"), "0".repeat(64)));
        var k = new OrtSession.Initializer(new long[] {2}, new float[] {0.25f, -1e-9f});
        var options = new OrtSession.Options(3, Map.of("k", k, "s", OrtSession.Initializer.scalar(1 / 192f)));
        var in = new Wire.In(OnnxService.config(source, options));
        assertEquals("m.onnx", in.string());
        assertEquals("0".repeat(64), in.string());
        assertEquals(0, in.integer());
        assertEquals(3, in.integer());
        assertEquals(options.initializers(), OnnxService.initializers(in));
    }

    @Test
    void anInitializersValuesMustMatchItsShape() {
        assertThrows(IllegalArgumentException.class, () -> new OrtSession.Initializer(new long[] {3}, new float[2]));
        assertThrows(IllegalArgumentException.class, () -> new OrtSession.Initializer(new long[] {-1}, new float[0]));
        var bad = new Wire.Out().integer(1).string("k").integer(1).longValue(2).bytes(new byte[4]).toBytes();
        assertThrows(IllegalArgumentException.class, () -> OnnxService.initializers(new Wire.In(bad)));
        var odd = new Wire.Out().integer(1).string("k").integer(0).bytes(new byte[3]).toBytes();
        assertThrows(IllegalArgumentException.class, () -> OnnxService.initializers(new Wire.In(odd)));
    }

    /** One tensor's encoding with these fields, as the other side might send it. */
    static byte[] tensor(int rank, long[] shape, byte[] data) {
        var out = new Wire.Out().integer(1).string("x").string(ElementType.FLOAT32.name()).integer(rank);
        for (long d : shape) out.longValue(d);
        return out.bytes(data).toBytes();
    }

    @Test
    void bytesThatDontMatchTheShapeAreRefused() {
        try (var arena = Arena.ofConfined()) {
            assertThrows(IllegalArgumentException.class,
                    () -> OnnxService.decodeTensors(tensor(1, new long[] {2}, new byte[4]), arena));
            assertThrows(IllegalArgumentException.class,
                    () -> OnnxService.decodeTensors(tensor(1, new long[] {1}, null), arena));
            assertThrows(IllegalArgumentException.class,
                    () -> OnnxService.decodeTensors(tensor(1, new long[] {-1}, new byte[0]), arena));
        }
    }

    /** A shape is checked against the bytes that came with it before it sizes any allocation. */
    @Test
    void aHugeShapeIsRefusedBeforeAnythingIsAllocated() {
        try (var arena = Arena.ofConfined()) {
            assertThrows(IllegalArgumentException.class,
                    () -> OnnxService.decodeTensors(tensor(1, new long[] {1L << 40}, new byte[0]), arena));
            assertThrows(IllegalArgumentException.class,
                    () -> OnnxService.decodeTensors(tensor(Integer.MAX_VALUE, new long[0], new byte[0]), arena));
            assertThrows(IllegalArgumentException.class,
                    () -> OnnxService.decodeTensors(tensor(-1, new long[0], new byte[0]), arena));
            assertThrows(IllegalArgumentException.class,
                    () -> OnnxService.decodeTensors(tensor(Tensor.MAX_RANK + 1, new long[0], new byte[0]), arena));
        }
    }
}
