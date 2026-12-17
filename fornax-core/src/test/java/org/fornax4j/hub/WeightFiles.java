package org.fornax4j.hub;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;

/**
 * Small model files with real headers, for the tests of fine-tunes' matching and checking (#890): a safetensors file of
 * named tensors, each a dtype and a shape, its data zeros; and a GGUF of named tensors and a little metadata, without its
 * data, which no header reader reads. Shapes are given in PyTorch's order; the GGUF's are written reversed, as ggml
 * orders them. Public for the CLI's tests.
 */
public final class WeightFiles {
    private WeightFiles() {}

    /** A safetensors file of tensors given as name, dtype ({@code "BF16"}, {@code "F8_E4M3"}, {@code "U8"}...), shape (a {@code long[]}). */
    public static byte[] safetensors(Object... nameDtypeShape) {
        StringBuilder json = new StringBuilder("{\"__metadata__\":{\"format\":\"pt\"}");
        long offset = 0;
        for (int i = 0; i < nameDtypeShape.length; i += 3) {
            String dtype = (String) nameDtypeShape[i + 1];
            long[] shape = (long[]) nameDtypeShape[i + 2];
            long bytes = Arrays.stream(shape).reduce(1, Math::multiplyExact) * switch (dtype) {
                case "F32", "I32" -> 4;
                case "BF16", "F16" -> 2;
                default -> 1;
            };
            json.append(",\"").append(nameDtypeShape[i]).append("\":{\"dtype\":\"").append(dtype).append("\",\"shape\":")
                    .append(Arrays.toString(shape).replace(" ", "")).append(",\"data_offsets\":[").append(offset).append(',')
                    .append(offset + bytes).append("]}");
            offset += bytes;
        }
        byte[] header = json.append('}').toString().getBytes(StandardCharsets.UTF_8);
        var out = new ByteArrayOutputStream();
        out.writeBytes(le(8).putLong(header.length).array());
        out.writeBytes(header);
        out.writeBytes(new byte[(int) offset]);
        return out.toByteArray();
    }

    /** A GGUF of these string or integer metadata, and tensors given as name, shape (a {@code long[]}, PyTorch's order). */
    public static byte[] gguf(Map<String, Object> metadata, Object... nameShape) {
        var out = new ByteArrayOutputStream();
        out.writeBytes("GGUF".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(le(4).putInt(3).array());
        out.writeBytes(le(8).putLong(nameShape.length / 2).array());
        out.writeBytes(le(8).putLong(metadata.size()).array());
        for (var e : metadata.entrySet()) {
            string(out, e.getKey());
            switch (e.getValue()) {
                case String s -> { out.writeBytes(le(4).putInt(8).array()); string(out, s); }
                case Integer n -> { out.writeBytes(le(4).putInt(4).array()); out.writeBytes(le(4).putInt(n).array()); }
                default -> throw new IllegalArgumentException(String.valueOf(e.getValue()));
            }
        }
        long offset = 0;
        for (int i = 0; i < nameShape.length; i += 2) {
            long[] shape = (long[]) nameShape[i + 1];
            string(out, (String) nameShape[i]);
            out.writeBytes(le(4).putInt(shape.length).array());
            for (int d = shape.length - 1; d >= 0; d--) out.writeBytes(le(8).putLong(shape[d]).array());   // ggml's order
            out.writeBytes(le(4).putInt(8).array());          // Q8_0
            out.writeBytes(le(8).putLong(offset).array());
            offset += 64;
        }
        out.writeBytes(new byte[64]);   // a little data, so the file is more than its header
        return out.toByteArray();
    }

    /**
     * A GGUF of one tensor at {@code file}, whose header (metadata, then its table) is {@code size} bytes, padded by a u8
     * array. Sparse: the padding is a hole, which a header reader passes over, so a header of tens of MiB costs no disk.
     */
    public static Path paddedGguf(Path file, long size) throws IOException {
        var head = le(64);
        head.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(1).putLong(1)
                .putLong(3).put("pad".getBytes(StandardCharsets.US_ASCII)).putInt(9).putInt(0);
        var tail = le(64);
        tail.putLong(1).put((byte) 'w').putInt(1).putLong(4).putInt(0).putLong(0);
        long pad = size - (head.position() + 8) - tail.position();
        head.putLong(pad).flip();
        tail.flip();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ch.write(head);
            ch.write(tail, ch.position() + pad);
        }
        if (Files.size(file) != size) throw new AssertionError(file + " is " + Files.size(file) + " bytes, not " + size);
        return file;
    }

    /** A shape. */
    public static long[] shape(long... dims) { return dims; }

    private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }

    private static void string(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeBytes(le(8).putLong(b.length).array());
        out.writeBytes(b);
    }
}
