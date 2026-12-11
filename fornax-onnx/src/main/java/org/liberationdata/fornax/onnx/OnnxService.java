package org.liberationdata.fornax.onnx;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.liberationdata.fornax.Call;
import org.liberationdata.fornax.Wire;
import org.liberationdata.fornax.WorkerService;

/**
 * The worker side of an isolated {@link OnnxModel}: an {@link OrtSession} in the worker's JVM, and the encoding of
 * what crosses. The worker creates it by name; not for direct use.
 *
 * <p>The config names pinned files, never a request's: the worker checks each against its sha256, then scans the
 * model, as in process. Tensors cross as type, shape and bytes, and are copied into memory the worker owns, so no
 * pointer crosses either way.
 */
public final class OnnxService implements WorkerService {

    private final OrtSession session;

    /** config: {@link #config}. */
    public OnnxService(byte[] config) {
        var in = new Wire.In(config);
        var model = new OnnxModel.Pinned(Path.of(in.string()), in.string());
        int n = in.integer();
        var siblings = new ArrayList<OnnxModel.Pinned>();
        for (int i = 0; i < n; i++) siblings.add(new OnnxModel.Pinned(Path.of(in.string()), in.string()));
        int threads = in.integer();
        session = OnnxModel.load(new OnnxModel.Source(model, siblings), new OrtSession.Options(threads, initializers(in)));
    }

    static Map<String, OrtSession.Initializer> initializers(Wire.In in) {
        int n = in.integer();
        if (n < 0) throw new IllegalArgumentException("a negative count of initializers");
        var out = new LinkedHashMap<String, OrtSession.Initializer>();
        for (int i = 0; i < n; i++) {
            String name = in.string();
            int rank = in.integer();
            if (rank < 0 || rank > Tensor.MAX_RANK) throw new IllegalArgumentException("an initializer's rank is out of range");
            long[] shape = new long[rank];
            for (int d = 0; d < rank; d++) shape[d] = in.longValue();
            // read as bytes, so the count of values is what crossed, not what a shape says
            byte[] bytes = in.bytes();
            if (bytes == null || bytes.length % Float.BYTES != 0) throw new IllegalArgumentException("an initializer's bytes aren't floats");
            float[] values = new float[bytes.length / Float.BYTES];
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values);
            out.put(name, new OrtSession.Initializer(shape, values));
        }
        return out;
    }

    @Override
    public byte[] call(String method, byte[] args, Call call, Consumer<byte[]> events) {
        return switch (method) {
            case "info" -> {
                var out = new Wire.Out();
                encodeSpecs(out, session.inputs());
                encodeSpecs(out, session.outputs());
                yield out.longValue(session.expectedBytes()).toBytes();
            }
            case "run" -> {
                try (var arena = Arena.ofConfined()) {
                    yield encodeTensors(session.run(decodeTensors(args, arena), arena));
                }
            }
            default -> throw new UnsupportedOperationException("OnnxService has no method " + method);
        };
    }

    @Override
    public void close() {
        session.close();
    }

    // ---- the encoding, shared with OnnxModel's isolated side

    static byte[] config(OnnxModel.Source source, OrtSession.Options options) {
        var out = new Wire.Out().string(source.model().path().toString()).string(source.model().sha256())
                .integer(source.siblings().size());
        for (var s : source.siblings()) out.string(s.path().toString()).string(s.sha256());
        out.integer(options.threads()).integer(options.initializers().size());
        options.initializers().forEach((name, init) -> {
            long[] shape = init.shape();
            out.string(name).integer(shape.length);
            for (long d : shape) out.longValue(d);
            float[] values = init.values();
            var bytes = ByteBuffer.allocate(values.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            bytes.asFloatBuffer().put(values);
            out.bytes(bytes.array());
        });
        return out.toBytes();
    }

    static void encodeSpecs(Wire.Out out, List<TensorSpec> specs) {
        out.integer(specs.size());
        for (var s : specs) {
            out.string(s.name()).string(s.type() == null ? "" : s.type().name()).integer(s.shape().size());
            for (var d : s.shape()) {
                switch (d) {
                    case TensorSpec.Dim.Fixed f -> out.bool(true).longValue(f.size());
                    case TensorSpec.Dim.Named n -> out.bool(false).string(n.name());
                }
            }
        }
    }

    static List<TensorSpec> decodeSpecs(Wire.In in) {
        int n = in.integer();
        var specs = new ArrayList<TensorSpec>(n);
        for (int i = 0; i < n; i++) {
            String name = in.string();
            String type = in.string();
            int rank = in.integer();
            var shape = new ArrayList<TensorSpec.Dim>(rank);
            for (int d = 0; d < rank; d++) {
                shape.add(in.bool() ? new TensorSpec.Dim.Fixed(in.longValue()) : new TensorSpec.Dim.Named(in.string()));
            }
            specs.add(new TensorSpec(name, type.isEmpty() ? null : ElementType.valueOf(type), shape));
        }
        return List.copyOf(specs);
    }

    static byte[] encodeTensors(Map<String, Tensor> tensors) {
        var out = new Wire.Out().integer(tensors.size());
        tensors.forEach((name, t) -> {
            long[] shape = t.shape();
            out.string(name).string(t.type().name()).integer(shape.length);
            for (long d : shape) out.longValue(d);
            out.bytes(t.data().toArray(ValueLayout.JAVA_BYTE));
        });
        return out.toBytes();
    }

    static Map<String, Tensor> decodeTensors(byte[] bytes, Arena arena) {
        var in = new Wire.In(bytes);
        int n = in.integer();
        var tensors = new LinkedHashMap<String, Tensor>();
        for (int i = 0; i < n; i++) {
            String name = in.string();
            var type = ElementType.valueOf(in.string());
            int rank = in.integer();
            if (rank < 0 || rank > Tensor.MAX_RANK) {
                throw new IllegalArgumentException("a tensor's rank is out of range");
            }
            long[] shape = new long[rank];
            for (int d = 0; d < shape.length; d++) shape[d] = in.longValue();
            byte[] data = in.bytes();
            // Checked before anything is allocated: a shape from the other side mustn't size an allocation by itself.
            if (data == null || data.length != Tensor.byteSize(type, shape)) {
                throw new IllegalArgumentException("a tensor's bytes don't match its shape");
            }
            var t = Tensor.of(arena, type, shape);
            MemorySegment.copy(data, 0, t.data(), ValueLayout.JAVA_BYTE, 0, data.length);
            tensors.put(name, t);
        }
        return tensors;
    }
}
