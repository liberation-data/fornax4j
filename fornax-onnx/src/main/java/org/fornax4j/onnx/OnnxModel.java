package org.fornax4j.onnx;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.fornax4j.Isolation;
import org.fornax4j.MemoryCheck;
import org.fornax4j.Worker;

/**
 * An ONNX model, loaded from pinned files, run in this JVM or in an isolation {@link Worker}.
 *
 * <p>Both ways take and give the same things: {@link Tensor}s in, {@link Tensor}s out, {@link TensorSpec}s to
 * describe them. Nothing native crosses: in a worker, tensors go over the wire as their bytes, and the session lives
 * and dies there. An ONNX file is parsed by native code that has had its share of bugs, so a model from outside the
 * catalogue belongs in a worker (#42).
 *
 * <p>Every file is checked against its pinned sha256 before anything reads it further; then {@link OnnxScan} reads
 * the model, then ONNX Runtime. ONNX Runtime's library is the one {@code -Dfornax.onnxruntime.lib} names (the natives
 * jars come later).
 */
public final class OnnxModel implements AutoCloseable {
    static {
        // an isolated session's failures arrive here as themselves, for run() and its callers to tell them apart
        Worker.rebuilds(SessionBroken.class, SessionBroken::new);
        Worker.rebuilds(RuntimeFailure.class, RuntimeFailure::new);
        Worker.rebuilds(ModelRefused.class, ModelRefused::new);
    }

    /**
     * One file, pinned by its sha256 in lower-case hex. Any other spelling is refused here: it would never match, and
     * the file would be refused as if it had changed.
     */
    public record Pinned(Path path, String sha256) {
        public Pinned {
            if (!sha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("not a sha256 in lower-case hex");
        }
    }

    /** A model file, and the files it keeps tensor data in, each pinned. */
    public record Source(Pinned model, List<Pinned> siblings) {
        public Source {
            siblings = List.copyOf(siblings);
        }

        public Source(Pinned model) {
            this(model, List.of());
        }

        List<Path> files() {
            var files = new ArrayList<Path>();
            files.add(model.path());
            siblings.forEach(s -> files.add(s.path()));
            return files;
        }
    }

    private static final System.Logger LOG = System.getLogger(OnnxModel.class.getName());

    private final Source source;
    private final OrtSession.Options options;
    private final List<TensorSpec> inputs, outputs;
    private final long expectedBytes;
    private final OrtSession session;      // in process
    private final Worker worker;           // isolated
    private Worker.Instance instance;

    private OnnxModel(Source source, OrtSession.Options options, OrtSession session, Worker worker,
                      Worker.Instance instance, List<TensorSpec> inputs, List<TensorSpec> outputs, long expectedBytes) {
        this.source = source;
        this.options = options;
        this.session = session;
        this.worker = worker;
        this.instance = instance;
        this.inputs = inputs;
        this.outputs = outputs;
        this.expectedBytes = expectedBytes;
    }

    /** Opens the model where {@link Isolation#configured()} says, logging the memory check's notices. */
    public static OnnxModel open(Source source, OrtSession.Options options) {
        return open(source, options, Isolation.configured(),
                notice -> LOG.log(System.Logger.Level.WARNING, notice));
    }

    /**
     * Opens the model, in this JVM or in a worker of its own.
     *
     * @param notice the memory check's notice, if the model may not fit
     * @throws ModelRefused   if a file doesn't match its pin, or the scan refuses the model
     * @throws RuntimeFailure if ONNX Runtime can't load it
     */
    public static OnnxModel open(Source source, OrtSession.Options options, Isolation isolation, Consumer<String> notice) {
        return open(source, options, isolation, notice, Worker.Options.DEFAULT);
    }

    /**
     * {@link #open(Source, OrtSession.Options)}, its worker, where {@code fornax.isolation} asks for one, started with
     * {@code worker}: a runtime's, which gives it the runtime's environment ({@link Worker.Options#environmentEdit},
     * {@code InProcessProvider.workerOptions}, #1273).
     */
    public static OnnxModel open(Source source, OrtSession.Options options, Worker.Options worker) {
        return open(source, options, Isolation.configured(), notice -> LOG.log(System.Logger.Level.WARNING, notice),
                Objects.requireNonNull(worker, "worker"));
    }

    private static OnnxModel open(Source source, OrtSession.Options options, Isolation isolation, Consumer<String> notice,
                                  Worker.Options workerOptions) {
        MemoryCheck.files(Ort.LIBRARY, source.model().path().getFileName().toString(), source.files(), notice);
        if (isolation == Isolation.PROCESS) {
            var worker = new Worker("onnx", workerOptions);
            try {
                var instance = worker.open(OnnxService.class.getName(), OnnxService.config(source, options));
                var info = new org.fornax4j.Wire.In(instance.invoke("info", new byte[0]));
                var in = OnnxService.decodeSpecs(info);
                var out = OnnxService.decodeSpecs(info);
                return new OnnxModel(source, options, null, worker, instance, in, out, info.longValue());
            } catch (RuntimeException | Error e) {
                worker.close();
                throw e;
            }
        }
        var session = load(source, options);
        return new OnnxModel(source, options, session, null, null, session.inputs(), session.outputs(),
                session.expectedBytes());
    }

    /** Reads, checks and loads the files in this JVM: in process, and in the worker. */
    static OrtSession load(Source source, OrtSession.Options options) {
        // Off the heap: a model is often larger than a JVM's heap (Grounding DINO tiny is 719 MB). ORT copies the model
        // and its siblings' bytes as it creates the session, so the memory is freed as soon as that returns.
        try {
            // protobuf's limit, checked before anything is read: a bigger model keeps its weights in sibling files
            if (Files.size(source.model().path()) > Integer.MAX_VALUE) {
                throw new ModelRefused("a model file is over 2 GB; its weights belong in sibling files");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try (var arena = Arena.ofConfined()) {
            MemorySegment model = pinnedNative(source.model(), arena);
            var siblings = new LinkedHashMap<String, MemorySegment>();
            for (var s : source.siblings()) siblings.put(s.path().getFileName().toString(), pinnedNative(s, arena));
            return OrtSession.open(Ort.shared(), model, siblings, options);
        }
    }

    private static final int CHUNK = 16 << 20;

    /**
     * Reads a pinned file into native memory from {@code arena}, a chunk at a time, and checks it against its sha256 as
     * it goes: what is checked is what ORT is given, and the heap holds none of it. Not mapped: a file truncated or
     * rewritten under a mapping would end the JVM (SIGBUS), where a read throws.
     */
    static MemorySegment pinnedNative(Pinned p, Arena arena) {
        try (var ch = FileChannel.open(p.path(), StandardOpenOption.READ)) {
            long size = ch.size();
            var segment = arena.allocate(Math.max(1, size), 64).asSlice(0, size);
            var digest = MessageDigest.getInstance("SHA-256");
            long done = 0;
            while (done < size) {
                var buf = segment.asSlice(done, Math.min(CHUNK, size - done)).asByteBuffer();
                while (buf.hasRemaining()) {
                    if (ch.read(buf) < 0) throw new ModelRefused("a model file changed size while it was read");
                }
                buf.flip();
                digest.update(buf);
                done += buf.limit();
            }
            if (ch.read(ByteBuffer.allocate(1)) >= 0) throw new ModelRefused("a model file changed size while it was read");
            String got = HexFormat.of().formatHex(digest.digest());
            if (!got.equals(p.sha256())) throw new ModelRefused("a model file doesn't match its pinned sha256");
            return segment;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The most {@link #read} reads onto the heap: a tokenizer or a config, not a model. */
    static final long MAX_READ = 64L << 20;

    /**
     * Reads a small pinned file whole (a model's tokenizer), checked against its sha256 as {@link #pinnedNative} reads it,
     * so what was checked is what is used. A model's own files are read off the heap, by {@link #open}.
     *
     * @throws ModelRefused if it doesn't match its pin, or is over 64 MB
     */
    public static byte[] read(Pinned p) {
        try {
            if (Files.size(p.path()) > MAX_READ) throw new ModelRefused("a file read whole is over 64 MB");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try (var arena = Arena.ofConfined()) {
            return pinnedNative(p, arena).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        }
    }

    public List<TensorSpec> inputs() {
        return inputs;
    }

    public List<TensorSpec> outputs() {
        return outputs;
    }

    /** The memory the model is expected to take: its files' bytes, the runtime's working memory not counted. */
    public long expectedBytes() {
        return expectedBytes;
    }

    /** Whether it runs in a worker. */
    public boolean isolated() {
        return worker != null;
    }

    /**
     * Runs the model; its outputs are copied into {@code results}. In a worker, a broken session ({@link SessionBroken})
     * is replaced: the worker's instance is closed, and the next run opens the model again there.
     *
     * @throws RuntimeFailure if the runtime refuses this run but the session goes on; from a worker its code is -1
     * @throws SessionBroken  if the run broke the session; in process, close the model and open it again
     */
    public synchronized Map<String, Tensor> run(Map<String, Tensor> in, Arena results) {
        if (session != null) return session.run(in, results);
        if (instance == null) instance = worker.open(OnnxService.class.getName(), OnnxService.config(source, options));
        try {
            return OnnxService.decodeTensors(instance.invoke("run", OnnxService.encodeTensors(in)), results);
        } catch (SessionBroken e) {
            instance.close();
            instance = null;
            throw e;
        }
    }

    @Override
    public synchronized void close() {
        if (session != null) session.close();
        if (instance != null) instance.close();
        if (worker != null) worker.close();
    }
}
