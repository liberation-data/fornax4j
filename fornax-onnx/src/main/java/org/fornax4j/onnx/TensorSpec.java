package org.fornax4j.onnx;

import java.util.List;

/**
 * A model input or output as the model declares it.
 *
 * @param name  its name in the graph
 * @param type  its element type, or null if it is one Fornax doesn't use
 * @param shape each dimension, fixed or named (a batch, a sequence length)
 */
public record TensorSpec(String name, ElementType type, List<Dim> shape) {

    public TensorSpec {
        shape = List.copyOf(shape);
    }

    /** One dimension: a fixed size, or a name the model gives a size chosen at run time. */
    public sealed interface Dim {
        record Fixed(long size) implements Dim {}

        record Named(String name) implements Dim {}
    }
}
