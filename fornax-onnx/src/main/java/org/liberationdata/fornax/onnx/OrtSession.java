package org.liberationdata.fornax.onnx;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.liberationdata.fornax.onnx.Ort.SIZE_T;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.liberationdata.fornax.NativeLibrary;

/**
 * One ONNX model loaded in ONNX Runtime, on the CPU (the spike's first step).
 *
 * <p>The model comes as bytes, never a path: the bytes pass {@link OnnxScan} first, and tensors kept in a sibling
 * file get that file's bytes through {@code AddExternalInitializersFromFilesInMemory}, so ORT is given no file name
 * to open. Runs are serialised: ORT's header doesn't say a session may run from several threads at once, so until
 * that is measured this class doesn't assume it. Outputs are copied into the caller's arena, so nothing ORT allocated
 * outlives a run.
 *
 * <p><b>The breaker.</b> A run that fails with a code saying the runtime's state may be unknown (the engine's
 * or an execution provider's failure, a runtime exception, a device reset, or a failure ORT doesn't classify) breaks
 * the session: that run, and later ones, throw {@link SessionBroken} until it is closed and the model opened again. A failure that
 * says only that the call's own input was wrong ({@code ORT_INVALID_ARGUMENT}) or asks for something not built in
 * ({@code ORT_NOT_IMPLEMENTED}) doesn't. Closing a broken session releases it: ORT's own guidance for a device reset
 * is to release the session and create another.
 */
public final class OrtSession implements AutoCloseable {

    /**
     * How a session is set up.
     *
     * @param threads      0 leaves ORT's default
     * @param initializers tensors that replace the model's own initializers of these names, given to ORT through
     *                     {@code AddInitializer}: for a model whose file has a wrong constant baked in. ORT ignores a
     *                     name the model doesn't have, so a caller checks the model's outputs, not this.
     */
    public record Options(int threads, Map<String, Initializer> initializers) {
        public Options {
            initializers = Map.copyOf(initializers);
        }

        public Options(int threads) {
            this(threads, Map.of());
        }

        public static Options defaults() {
            return new Options(0);
        }

        /** These options with {@code more} initializers replaced as well; a name given twice keeps the later one. */
        public Options withInitializers(Map<String, Initializer> more) {
            var all = new LinkedHashMap<>(initializers);
            all.putAll(more);
            return new Options(threads, all);
        }
    }

    /**
     * A float tensor to stand in for a model's initializer, held on the heap: options outlive a session, and a worker
     * that restarts opens its model with them again.
     */
    public record Initializer(long[] shape, float[] values) {
        public Initializer {
            shape = shape.clone();
            values = values.clone();
            if (shape.length > Tensor.MAX_RANK) throw new IllegalArgumentException("an initializer's rank is out of range");
            for (long d : shape) if (d < 0) throw new IllegalArgumentException("an initializer's shape has a negative size");
            if (Tensor.elements(shape) != values.length) throw new IllegalArgumentException("an initializer's values don't match its shape");
        }

        /** A scalar: shape {@code []}. */
        public static Initializer scalar(float value) {
            return new Initializer(new long[0], new float[] {value});
        }

        @Override
        public long[] shape() {
            return shape.clone();
        }

        @Override
        public float[] values() {
            return values.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Initializer i && Arrays.equals(shape, i.shape) && Arrays.equals(values, i.values);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(shape) + Arrays.hashCode(values);
        }

        @Override
        public String toString() {
            return "Initializer" + Arrays.toString(shape);
        }
    }

    private static final int LOGGING_WARNING = 2;
    private static final int ORT_ENABLE_ALL = 99;
    private static final int ORT_DEVICE_ALLOCATOR = 0;
    private static final int ORT_MEM_TYPE_DEFAULT = 0;

    private static MemorySegment env;
    private static Ort envOwner;

    private final Ort ort;
    private final MemorySegment session;
    private final List<TensorSpec> inputs;
    private final List<TensorSpec> outputs;
    private final MethodHandle run, createTensor, releaseValue, typeAndShape, releaseShapeInfo, elementType,
            dimensionsCount, dimensions, elementCount, mutableData, createCpuMemoryInfo, releaseMemoryInfo;
    private boolean closed;
    private String broken;
    private final long expectedBytes;
    private final Overrides overrides;

    // OrtErrorCode, onnxruntime_error_code.h at 1.29.
    static final int ORT_INVALID_ARGUMENT = 2, ORT_NOT_IMPLEMENTED = 9;

    /**
     * Whether a run's failure with this code leaves the session's state unknown. Fornax's own refusals (code -1: an
     * output of a type it doesn't read) are about the model, not the runtime's state, and don't break it.
     */
    static boolean breaks(int code) {
        return code > 0 && code != ORT_INVALID_ARGUMENT && code != ORT_NOT_IMPLEMENTED;
    }

    private OrtSession(Ort ort, MemorySegment session, long expectedBytes, Overrides overrides) {
        this.ort = ort;
        this.session = session;
        this.expectedBytes = expectedBytes;
        this.overrides = overrides;
        run = ort.status(Ort.RUN, ADDRESS, ADDRESS, ADDRESS, ADDRESS, SIZE_T, ADDRESS, SIZE_T, ADDRESS);
        createTensor = ort.status(Ort.CREATE_TENSOR_WITH_DATA_AS_ORT_VALUE,
                ADDRESS, ADDRESS, SIZE_T, ADDRESS, SIZE_T, JAVA_INT, ADDRESS);
        releaseValue = ort.release(Ort.RELEASE_VALUE);
        typeAndShape = ort.status(Ort.GET_TENSOR_TYPE_AND_SHAPE, ADDRESS, ADDRESS);
        releaseShapeInfo = ort.release(Ort.RELEASE_TENSOR_TYPE_AND_SHAPE_INFO);
        elementType = ort.status(Ort.GET_TENSOR_ELEMENT_TYPE, ADDRESS, ADDRESS);
        dimensionsCount = ort.status(Ort.GET_DIMENSIONS_COUNT, ADDRESS, ADDRESS);
        dimensions = ort.status(Ort.GET_DIMENSIONS, ADDRESS, ADDRESS, SIZE_T);
        elementCount = ort.status(Ort.GET_TENSOR_SHAPE_ELEMENT_COUNT, ADDRESS, ADDRESS);
        mutableData = ort.status(Ort.GET_TENSOR_MUTABLE_DATA, ADDRESS, ADDRESS);
        createCpuMemoryInfo = ort.status(Ort.CREATE_CPU_MEMORY_INFO, JAVA_INT, JAVA_INT, ADDRESS);
        releaseMemoryInfo = ort.release(Ort.RELEASE_MEMORY_INFO);
        try {
            inputs = specs(true);
            outputs = specs(false);
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    /**
     * Loads a model from heap bytes: for small models and tests; {@link OnnxModel} loads from native memory.
     *
     * @param model    the whole .onnx file
     * @param siblings files the model keeps tensor data in, by plain file name; empty for most models
     * @throws ModelRefused   if the scan refuses the model
     * @throws RuntimeFailure if ORT can't load it
     */
    public static OrtSession open(Ort ort, byte[] model, Map<String, byte[]> siblings, Options options) {
        try (var arena = Arena.ofConfined()) {
            return open(ort, copy(arena, model), copies(arena, siblings), options);
        }
    }

    /**
     * Loads a model from native memory, which ORT copies as it creates the session, so the caller may free it once this
     * returns. Neither "session.use_ort_model_bytes_directly" nor borrowing external initializers is set, which would
     * make ORT keep pointers into it.
     *
     * @param model    the whole .onnx file
     * @param siblings files the model keeps tensor data in, by plain file name; empty for most models
     * @throws ModelRefused   if the scan refuses the model, or it is over 2 GB (protobuf's limit: bigger models keep
     *                        their weights in sibling files)
     * @throws RuntimeFailure if ORT can't load it
     */
    public static OrtSession open(Ort ort, MemorySegment model, Map<String, MemorySegment> siblings, Options options) {
        if (model.byteSize() > Integer.MAX_VALUE) throw new ModelRefused("a model file is over 2 GB; its weights belong in sibling files");
        var sizes = new LinkedHashMap<String, Long>();
        siblings.forEach((name, bytes) -> sizes.put(name, bytes.byteSize()));
        OnnxScan.scan(model.asByteBuffer(), OnnxScan.Policy.standard().withSiblings(sizes));
        return openUnscanned(ort, model, siblings, options);
    }

    /** {@link #open} without the scan: only for the test that shows what ORT itself does with a hostile model. */
    static OrtSession openUnscanned(Ort ort, byte[] model, Map<String, byte[]> siblings, Options options) {
        try (var arena = Arena.ofConfined()) {
            return openUnscanned(ort, copy(arena, model), copies(arena, siblings), options);
        }
    }

    private static MemorySegment copy(Arena arena, byte[] bytes) {
        var segment = arena.allocate(Math.max(1, bytes.length), 64).asSlice(0, bytes.length);
        MemorySegment.copy(bytes, 0, segment, java.lang.foreign.ValueLayout.JAVA_BYTE, 0, bytes.length);
        return segment;
    }

    private static Map<String, MemorySegment> copies(Arena arena, Map<String, byte[]> files) {
        var out = new LinkedHashMap<String, MemorySegment>();
        files.forEach((name, bytes) -> out.put(name, copy(arena, bytes)));
        return out;
    }

    private static OrtSession openUnscanned(Ort ort, MemorySegment model, Map<String, MemorySegment> siblings, Options options) {
        try (var arena = Arena.ofConfined()) {
            var out = arena.allocate(ADDRESS);
            ort.check((MemorySegment) ort.status(Ort.CREATE_SESSION_OPTIONS, ADDRESS).invokeExact(out));
            var opts = out.get(ADDRESS, 0);
            Overrides overrides = null;
            try {
                if (!options.initializers().isEmpty()) overrides = Overrides.add(ort, opts, options.initializers());
                if (options.threads() > 0) {
                    ort.check((MemorySegment) ort.status(Ort.SET_INTRA_OP_NUM_THREADS, ADDRESS, JAVA_INT)
                            .invokeExact(opts, options.threads()));
                }
                ort.check((MemorySegment) ort.status(Ort.SET_SESSION_GRAPH_OPTIMIZATION_LEVEL, ADDRESS, JAVA_INT)
                        .invokeExact(opts, ORT_ENABLE_ALL));
                if (!siblings.isEmpty()) {
                    int n = siblings.size();
                    var names = arena.allocate(ADDRESS, n);
                    var buffers = arena.allocate(ADDRESS, n);
                    var lengths = arena.allocate(JAVA_LONG, n);
                    int i = 0;
                    for (var e : siblings.entrySet()) {
                        names.setAtIndex(ADDRESS, i, arena.allocateFrom(e.getKey()));
                        buffers.setAtIndex(ADDRESS, i, e.getValue());
                        lengths.setAtIndex(JAVA_LONG, i, e.getValue().byteSize());
                        i++;
                    }
                    ort.check((MemorySegment) ort.status(Ort.ADD_EXTERNAL_INITIALIZERS_FROM_FILES_IN_MEMORY,
                            ADDRESS, ADDRESS, ADDRESS, ADDRESS, SIZE_T).invokeExact(opts, names, buffers, lengths, (long) n));
                }
                ort.check((MemorySegment) ort.status(Ort.CREATE_SESSION_FROM_ARRAY,
                        ADDRESS, ADDRESS, SIZE_T, ADDRESS, ADDRESS)
                        .invokeExact(env(ort), model, model.byteSize(), opts, out));
                long expected = model.byteSize();
                for (var b : siblings.values()) expected += b.byteSize();
                var made = overrides;
                overrides = null; // the session owns them now, and its constructor closes them if it fails
                return new OrtSession(ort, out.get(ADDRESS, 0), expected, made);
            } finally {
                ort.release(Ort.RELEASE_SESSION_OPTIONS).invokeExact(opts);
                if (overrides != null) overrides.close();
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /** The process's one ORT environment, made on first use. */
    private static synchronized MemorySegment env(Ort ort) throws Throwable {
        if (env == null) {
            try (var arena = Arena.ofConfined()) {
                var out = arena.allocate(ADDRESS);
                ort.check((MemorySegment) ort.status(Ort.CREATE_ENV, JAVA_INT, ADDRESS, ADDRESS)
                        .invokeExact(LOGGING_WARNING, arena.allocateFrom("fornax"), out));
                env = out.get(ADDRESS, 0);
                envOwner = ort;
                // The rest of ORT's telemetry, after ORT_DISABLE_TELEMETRY (NativeLibrary's tunables) stopped its
                // uploader: Windows' trace events. Unless asked for, as the variable is.
                if (!Boolean.getBoolean("fornax.onnxruntime.telemetry")) {
                    ort.check((MemorySegment) ort.status(Ort.DISABLE_TELEMETRY_EVENTS, ADDRESS).invokeExact(env));
                }
            }
        } else if (envOwner != ort) {
            throw new IllegalStateException("one ONNX Runtime library per process");
        }
        return env;
    }

    /**
     * The memory this session is expected to take: the model's file and its siblings' bytes, which ORT copies in. The
     * runtime's working memory (its arena) isn't counted: ORT doesn't report it before a run. For the memory check
     * (#248, #272); an estimate, never a reservation.
     */
    public long expectedBytes() {
        return expectedBytes;
    }

    /** Why the session broke, or null if it hasn't. */
    public synchronized String broken() {
        return broken;
    }

    public List<TensorSpec> inputs() {
        return inputs;
    }

    public List<TensorSpec> outputs() {
        return outputs;
    }

    private List<TensorSpec> specs(boolean input) {
        try (var arena = Arena.ofConfined()) {
            var count = arena.allocate(JAVA_LONG);
            ort.check((MemorySegment) ort.status(input ? Ort.SESSION_GET_INPUT_COUNT : Ort.SESSION_GET_OUTPUT_COUNT,
                    ADDRESS, ADDRESS).invokeExact(session, count));
            var allocatorOut = arena.allocate(ADDRESS);
            ort.check((MemorySegment) ort.status(Ort.GET_ALLOCATOR_WITH_DEFAULT_OPTIONS, ADDRESS)
                    .invokeExact(allocatorOut));
            var allocator = allocatorOut.get(ADDRESS, 0);
            var getName = ort.status(input ? Ort.SESSION_GET_INPUT_NAME : Ort.SESSION_GET_OUTPUT_NAME,
                    ADDRESS, SIZE_T, ADDRESS, ADDRESS);
            var getType = ort.status(input ? Ort.SESSION_GET_INPUT_TYPE_INFO : Ort.SESSION_GET_OUTPUT_TYPE_INFO,
                    ADDRESS, SIZE_T, ADDRESS);
            var free = ort.status(Ort.ALLOCATOR_FREE, ADDRESS, ADDRESS);
            var cast = ort.status(Ort.CAST_TYPE_INFO_TO_TENSOR_INFO, ADDRESS, ADDRESS);
            var symbolic = ort.status(Ort.GET_SYMBOLIC_DIMENSIONS, ADDRESS, ADDRESS, SIZE_T);
            var releaseType = ort.release(Ort.RELEASE_TYPE_INFO);
            var specs = new ArrayList<TensorSpec>();
            for (long i = 0; i < count.get(JAVA_LONG, 0); i++) {
                var p = arena.allocate(ADDRESS);
                ort.check((MemorySegment) getName.invokeExact(session, i, allocator, p));
                var namePtr = p.get(ADDRESS, 0);
                String name = NativeLibrary.string(namePtr);
                ort.check((MemorySegment) free.invokeExact(allocator, namePtr));
                ort.check((MemorySegment) getType.invokeExact(session, i, p));
                var typeInfo = p.get(ADDRESS, 0);
                try {
                    ort.check((MemorySegment) cast.invokeExact(typeInfo, p));
                    var info = p.get(ADDRESS, 0);
                    if (info.equals(MemorySegment.NULL)) {
                        specs.add(new TensorSpec(name, null, List.of()));
                        continue;
                    }
                    var type = arena.allocate(JAVA_INT);
                    ort.check((MemorySegment) elementType.invokeExact(info, type));
                    long[] dims = dims(arena, info);
                    var names = arena.allocate(ADDRESS, Math.max(1, dims.length));
                    ort.check((MemorySegment) symbolic.invokeExact(info, names, (long) dims.length));
                    var shape = new ArrayList<TensorSpec.Dim>();
                    for (int d = 0; d < dims.length; d++) {
                        var sym = names.getAtIndex(ADDRESS, d);
                        String symName = sym.equals(MemorySegment.NULL) ? "" : NativeLibrary.string(sym);
                        shape.add(dims[d] >= 0 ? new TensorSpec.Dim.Fixed(dims[d])
                                : new TensorSpec.Dim.Named(symName.isEmpty() ? "?" : symName));
                    }
                    specs.add(new TensorSpec(name, ElementType.ofOnnx(type.get(JAVA_INT, 0)), shape));
                } finally {
                    releaseType.invokeExact(typeInfo);
                }
            }
            return List.copyOf(specs);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private long[] dims(Arena arena, MemorySegment info) throws Throwable {
        var n = arena.allocate(JAVA_LONG);
        ort.check((MemorySegment) dimensionsCount.invokeExact(info, n));
        long count = n.get(JAVA_LONG, 0);
        if (count > Tensor.MAX_RANK) {
            throw new RuntimeFailure(-1, "a tensor with more than " + Tensor.MAX_RANK + " dimensions");
        }
        var dims = arena.allocate(JAVA_LONG, Math.max(1, count));
        ort.check((MemorySegment) dimensions.invokeExact(info, dims, count));
        long[] out = new long[(int) count];
        for (int i = 0; i < count; i++) out[i] = dims.getAtIndex(JAVA_LONG, i);
        return out;
    }

    /**
     * Runs the model on these inputs, by name, and returns every output, copied into {@code results}.
     *
     * @throws RuntimeFailure if ORT reports an error that leaves the session usable (a missing input, a wrong type)
     * @throws SessionBroken  if this run's failure broke the session, its cause the {@link RuntimeFailure}, or an
     *                        earlier run's did (see the class's notes on the breaker)
     */
    public synchronized Map<String, Tensor> run(Map<String, Tensor> in, Arena results) {
        if (closed) throw new IllegalStateException("the session is closed");
        if (broken != null) throw new SessionBroken("the session broke in an earlier run; open the model again");
        try {
            return runOnce(in, results);
        } catch (RuntimeFailure e) {
            if (!breaks(e.code())) throw e;
            broken = "ONNX Runtime error code " + e.code();
            // As SessionBroken, not RuntimeFailure, so that it is recognised from a worker too, where the code is lost.
            throw new SessionBroken("the run broke the session (" + broken + "); open the model again", e);
        }
    }

    private Map<String, Tensor> runOnce(Map<String, Tensor> in, Arena results) {
        try (var arena = Arena.ofConfined()) {
            var mi = arena.allocate(ADDRESS);
            ort.check((MemorySegment) createCpuMemoryInfo.invokeExact(ORT_DEVICE_ALLOCATOR, ORT_MEM_TYPE_DEFAULT, mi));
            var memoryInfo = mi.get(ADDRESS, 0);
            int n = in.size();
            int m = outputs.size();
            var inNames = arena.allocate(ADDRESS, Math.max(1, n));
            var inValues = arena.allocate(ADDRESS, Math.max(1, n));
            var outNames = arena.allocate(ADDRESS, Math.max(1, m));
            var outValues = arena.allocate(ADDRESS, Math.max(1, m));
            int made = 0;
            try {
                for (var e : in.entrySet()) {
                    var t = e.getValue();
                    var data = t.data();
                    if (!data.isNative()) data = arena.allocate(data.byteSize(), 64).copyFrom(data);
                    long[] shape = t.shape();
                    var shapeSeg = arena.allocate(JAVA_LONG, Math.max(1, shape.length));
                    for (int d = 0; d < shape.length; d++) shapeSeg.setAtIndex(JAVA_LONG, d, shape[d]);
                    var p = arena.allocate(ADDRESS);
                    ort.check((MemorySegment) createTensor.invokeExact(memoryInfo, data, data.byteSize(), shapeSeg,
                            (long) shape.length, t.type().onnx, p));
                    inNames.setAtIndex(ADDRESS, made, NativeLibrary.cString(arena, e.getKey()));
                    inValues.setAtIndex(ADDRESS, made, p.get(ADDRESS, 0));
                    made++;
                }
                for (int o = 0; o < m; o++) outNames.setAtIndex(ADDRESS, o, arena.allocateFrom(outputs.get(o).name()));
                ort.check((MemorySegment) run.invokeExact(session, MemorySegment.NULL, inNames, inValues, (long) n,
                        outNames, (long) m, outValues));
                var result = new LinkedHashMap<String, Tensor>();
                for (int o = 0; o < m; o++) {
                    result.put(outputs.get(o).name(), copyOut(arena, outValues.getAtIndex(ADDRESS, o), results));
                }
                return result;
            } finally {
                for (int i = 0; i < made; i++) releaseValue.invokeExact(inValues.getAtIndex(ADDRESS, i));
                for (int o = 0; o < m; o++) {
                    var v = outValues.getAtIndex(ADDRESS, o);
                    if (!v.equals(MemorySegment.NULL)) releaseValue.invokeExact(v);
                }
                releaseMemoryInfo.invokeExact(memoryInfo);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private Tensor copyOut(Arena arena, MemorySegment value, Arena results) throws Throwable {
        var p = arena.allocate(ADDRESS);
        ort.check((MemorySegment) typeAndShape.invokeExact(value, p));
        var info = p.get(ADDRESS, 0);
        try {
            var type = arena.allocate(JAVA_INT);
            ort.check((MemorySegment) elementType.invokeExact(info, type));
            var et = ElementType.ofOnnx(type.get(JAVA_INT, 0));
            if (et == null) throw new RuntimeFailure(-1, "an output of a type Fornax doesn't read");
            long[] shape = dims(arena, info);
            var count = arena.allocate(JAVA_LONG);
            ort.check((MemorySegment) elementCount.invokeExact(info, count));
            long bytes = Math.multiplyExact(count.get(JAVA_LONG, 0), et.bytes());
            if (bytes != Tensor.byteSize(et, shape)) throw new RuntimeFailure(-1, "an output's size doesn't match its shape");
            ort.check((MemorySegment) mutableData.invokeExact(value, p));
            var src = p.get(ADDRESS, 0).reinterpret(bytes);
            var t = Tensor.of(results, et, shape);
            MemorySegment.copy(src, 0, t.data(), 0, bytes);
            return t;
        } finally {
            releaseShapeInfo.invokeExact(info);
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            ort.release(Ort.RELEASE_SESSION).invokeExact(session);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        } finally {
            if (overrides != null) overrides.close();
        }
    }

    /**
     * The values given to {@code AddInitializer}, which ORT doesn't copy: they must outlive the session, so the session
     * owns them and releases them after itself.
     */
    private static final class Overrides implements AutoCloseable {
        private final Ort ort;
        private final Arena arena = Arena.ofShared();
        private final List<MemorySegment> values = new ArrayList<>();
        private MemorySegment memoryInfo = MemorySegment.NULL;

        private Overrides(Ort ort) {
            this.ort = ort;
        }

        static Overrides add(Ort ort, MemorySegment opts, Map<String, Initializer> initializers) throws Throwable {
            var o = new Overrides(ort);
            try {
                var p = o.arena.allocate(ADDRESS);
                ort.check((MemorySegment) ort.status(Ort.CREATE_CPU_MEMORY_INFO, JAVA_INT, JAVA_INT, ADDRESS)
                        .invokeExact(ORT_DEVICE_ALLOCATOR, ORT_MEM_TYPE_DEFAULT, p));
                o.memoryInfo = p.get(ADDRESS, 0);
                var create = ort.status(Ort.CREATE_TENSOR_WITH_DATA_AS_ORT_VALUE,
                        ADDRESS, ADDRESS, SIZE_T, ADDRESS, SIZE_T, JAVA_INT, ADDRESS);
                var addInitializer = ort.status(Ort.ADD_INITIALIZER, ADDRESS, ADDRESS, ADDRESS);
                for (var e : initializers.entrySet()) {
                    float[] v = e.getValue().values();
                    long[] shape = e.getValue().shape();
                    var data = o.arena.allocate(JAVA_FLOAT, Math.max(1, v.length)).asSlice(0, (long) v.length * Float.BYTES);
                    MemorySegment.copy(v, 0, data, JAVA_FLOAT, 0, v.length);
                    var dims = o.arena.allocate(JAVA_LONG, Math.max(1, shape.length));
                    for (int d = 0; d < shape.length; d++) dims.setAtIndex(JAVA_LONG, d, shape[d]);
                    ort.check((MemorySegment) create.invokeExact(o.memoryInfo, data, data.byteSize(), dims,
                            (long) shape.length, ElementType.FLOAT32.onnx, p));
                    var value = p.get(ADDRESS, 0);
                    o.values.add(value);
                    ort.check((MemorySegment) addInitializer.invokeExact(opts, o.arena.allocateFrom(e.getKey()), value));
                }
                return o;
            } catch (RuntimeException | Error e) {
                o.close();
                throw e;
            }
        }

        @Override
        public void close() {
            try {
                for (var v : values) ort.release(Ort.RELEASE_VALUE).invokeExact(v);
                if (!memoryInfo.equals(MemorySegment.NULL)) ort.release(Ort.RELEASE_MEMORY_INFO).invokeExact(memoryInfo);
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            } finally {
                values.clear();
                memoryInfo = MemorySegment.NULL;
                if (arena.scope().isAlive()) arena.close();
            }
        }
    }
}
