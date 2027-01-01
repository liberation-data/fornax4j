package org.fornax4j.llama;

import org.fornax4j.Call;
import org.fornax4j.Wire;
import org.fornax4j.WorkerService;

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * The worker side of the header reader ({@link HeaderReader}): reads GGUF headers in a helper process, through the
 * engine library opened without its GPU check ({@link GgufHeaders#unchecked()}), and runs no model. Not for direct
 * use; the worker creates it by name.
 *
 * <p>Methods: {@code chatTraits} (a path; a {@link ChatTemplates.Read}, {@link #encode encoded}), {@code kvBytes}
 * (a path, a context in tokens, the sequences sharing it and whether the window cache is full; {@code true} and the
 * bytes, or {@code false} and why for a file it can't size a KV cache from: {@link GgufHeaders.Unreadable}, said apart
 * from the library failing, which throws) and {@code devices}
 * (nothing; the engine's JSON of {@link Devices#list}, read through the same library: it starts ggml's backends, a GPU's
 * runtime among them, in the helper rather than here).
 */
public final class HeaderService implements WorkerService {
    /** config: none. */
    public HeaderService(byte[] config) {}

    @Override public byte[] call(String method, byte[] args, Call call, Consumer<byte[]> events) {
        Wire.In in = new Wire.In(args == null ? new byte[0] : args);
        return switch (method) {
            case "chatTraits" -> encode(ChatTemplates.classify(GgufHeaders::unchecked, Path.of(in.string())));
            case "kvBytes" -> {
                String gguf = in.string();
                int context = in.integer(), sequences = in.integer();
                boolean fullWindowCache = in.bool();
                GgufHeaders headers;
                try { headers = GgufHeaders.unchecked(); }
                catch (LinkageError e) { throw new IllegalStateException(ChatTemplates.noLibrary(e)); }
                // the file's fault said apart from the reader's, so the caller can keep it (ChatSlots)
                try { yield new Wire.Out().bool(true).longValue(headers.kvBytes(gguf, context, sequences, fullWindowCache)).toBytes(); }
                catch (GgufHeaders.Unreadable e) { yield new Wire.Out().bool(false).string(e.getMessage()).toBytes(); }
            }
            case "devices" -> new Wire.Out().string(Devices.json(Devices.Engine::unchecked)).toBytes();
            default -> throw new IllegalArgumentException("HeaderService has no method " + method);
        };
    }

    /** A reading, for the wire. */
    static byte[] encode(ChatTemplates.Read r) {
        return new Wire.Out().integer(r.bits()).string(r.error()).bool(r.kept()).toBytes();
    }

    /** A reading {@link #encode} wrote. */
    static ChatTemplates.Read decode(byte[] b) {
        Wire.In in = new Wire.In(b);
        return new ChatTemplates.Read(in.integer(), in.string(), in.bool());
    }
}
