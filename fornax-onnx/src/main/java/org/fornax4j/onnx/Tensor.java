package org.fornax4j.onnx;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

/**
 * A dense tensor in memory the caller's {@link Arena} owns. A runtime reads it during a run and keeps nothing after,
 * so the caller decides how long it lives. Its shape is fixed; its contents aren't copied when wrapped.
 */
public final class Tensor {

    /** The most dimensions a tensor may have: what a runtime reports, and what crosses from a worker, is held to it. */
    static final int MAX_RANK = 64;

    private final ElementType type;
    private final long[] shape;
    private final MemorySegment data;

    private Tensor(ElementType type, long[] shape, MemorySegment data) {
        this.type = type;
        this.shape = shape;
        this.data = data;
    }

    /** A zeroed tensor of this type and shape, in {@code arena}. */
    public static Tensor of(Arena arena, ElementType type, long... shape) {
        return new Tensor(type, shape.clone(), arena.allocate(byteSize(type, shape), 64));
    }

    /** Wraps {@code data}, which must hold exactly this type and shape. */
    public static Tensor wrap(MemorySegment data, ElementType type, long... shape) {
        if (data.byteSize() != byteSize(type, shape)) {
            throw new IllegalArgumentException("the data's size doesn't match the type and shape");
        }
        return new Tensor(type, shape.clone(), data);
    }

    /** A tensor of floats, copied into {@code arena}. */
    public static Tensor ofFloats(Arena arena, float[] values, long... shape) {
        var t = of(arena, ElementType.FLOAT32, shape);
        if (values.length != t.elements()) throw new IllegalArgumentException("values don't match the shape");
        MemorySegment.copy(values, 0, t.data, ValueLayout.JAVA_FLOAT, 0, values.length);
        return t;
    }

    /** A tensor of longs, copied into {@code arena}. */
    public static Tensor ofLongs(Arena arena, long[] values, long... shape) {
        var t = of(arena, ElementType.INT64, shape);
        if (values.length != t.elements()) throw new IllegalArgumentException("values don't match the shape");
        MemorySegment.copy(values, 0, t.data, ValueLayout.JAVA_LONG, 0, values.length);
        return t;
    }

    static long byteSize(ElementType type, long[] shape) {
        return Math.multiplyExact(elements(shape), type.bytes);
    }

    static long elements(long[] shape) {
        long n = 1;
        for (long d : shape) {
            if (d < 0) throw new IllegalArgumentException("a dimension can't be negative");
            n = Math.multiplyExact(n, d);
        }
        return n;
    }

    public ElementType type() {
        return type;
    }

    public long[] shape() {
        return shape.clone();
    }

    public long elements() {
        return elements(shape);
    }

    public MemorySegment data() {
        return data;
    }

    /** The elements as floats, copied; the type must be {@link ElementType#FLOAT32}. */
    public float[] floats() {
        if (type != ElementType.FLOAT32) throw new IllegalStateException("not a float tensor");
        return data.toArray(ValueLayout.JAVA_FLOAT);
    }

    /** The elements as longs, copied; the type must be {@link ElementType#INT64}. */
    public long[] longs() {
        if (type != ElementType.INT64) throw new IllegalStateException("not a long tensor");
        return data.toArray(ValueLayout.JAVA_LONG);
    }

    @Override
    public String toString() {
        return type + Arrays.toString(shape);
    }
}
