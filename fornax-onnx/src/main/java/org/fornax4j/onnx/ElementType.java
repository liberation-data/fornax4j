package org.fornax4j.onnx;

/** The element types the adapters use; more are added when a model needs one. Codes are ONNX's TensorProto ones. */
public enum ElementType {
    FLOAT32(1, 4), UINT8(2, 1), INT8(3, 1), INT32(6, 4), INT64(7, 8), BOOL(9, 1), FLOAT16(10, 2);

    final int onnx;
    final int bytes;

    ElementType(int onnx, int bytes) {
        this.onnx = onnx;
        this.bytes = bytes;
    }

    /** The size of one element in bytes. */
    public int bytes() {
        return bytes;
    }

    static ElementType ofOnnx(int code) {
        for (var t : values()) if (t.onnx == code) return t;
        return null;
    }
}
