package org.fornax4j.onnx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.foreign.Arena;
import org.junit.jupiter.api.Test;

/** {@link Tensor}'s checks on what the caller gives it. */
class TensorTest {

    @Test
    void wrapsOnlyDataOfExactlyItsTypeAndShape() {
        try (var arena = Arena.ofConfined()) {
            var t = Tensor.wrap(arena.allocate(24), ElementType.FLOAT32, 2, 3);
            assertEquals(6, t.elements());
            assertArrayEquals(new long[] {2, 3}, t.shape());
            assertThrows(IllegalArgumentException.class, () -> Tensor.wrap(arena.allocate(20), ElementType.FLOAT32, 2, 3));
            assertThrows(IllegalArgumentException.class, () -> Tensor.wrap(arena.allocate(24), ElementType.INT64, 2, 3));
        }
    }

    @Test
    void refusesANegativeOrOverflowingShapeAndValuesThatDontFit() {
        try (var arena = Arena.ofConfined()) {
            assertThrows(IllegalArgumentException.class, () -> Tensor.of(arena, ElementType.FLOAT32, 2, -1));
            assertThrows(ArithmeticException.class, () -> Tensor.of(arena, ElementType.INT64, Long.MAX_VALUE / 4, 2));
            assertThrows(IllegalArgumentException.class, () -> Tensor.ofFloats(arena, new float[] {1, 2}, 3));
            assertThrows(IllegalArgumentException.class, () -> Tensor.ofLongs(arena, new long[] {1, 2}, 1));
        }
    }

    @Test
    void readsBackOnlyAsItsOwnType() {
        try (var arena = Arena.ofConfined()) {
            var f = Tensor.ofFloats(arena, new float[] {1, 2}, 2);
            var l = Tensor.ofLongs(arena, new long[] {3}, 1);
            assertArrayEquals(new float[] {1, 2}, f.floats());
            assertArrayEquals(new long[] {3}, l.longs());
            assertThrows(IllegalStateException.class, f::longs);
            assertThrows(IllegalStateException.class, l::floats);
        }
    }

    @Test
    void itsShapeCantBeChangedFromOutside() {
        try (var arena = Arena.ofConfined()) {
            long[] shape = {2};
            var t = Tensor.of(arena, ElementType.INT8, shape);
            shape[0] = 9;
            t.shape()[0] = 9;
            assertArrayEquals(new long[] {2}, t.shape());
        }
    }
}
