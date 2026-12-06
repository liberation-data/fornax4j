package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.Call;
import org.liberationdata.fornax.Wire;
import org.liberationdata.fornax.WorkerService;

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * The worker side of the header reader ({@link HeaderReader}): reads GGUF headers in a helper process, through the
 * engine library opened without its GPU check ({@link GgufHeaders#unchecked()}), and runs no model. Not for direct
 * use; the worker creates it by name.
 *
 * <p>Methods: {@code chatTraits} (a path; a {@link ChatTemplates.Read}, {@link #encode encoded}) and {@code kvBytes}
 * (a path and a context in tokens; the bytes, or an {@link IllegalStateException} for a file that isn't a GGUF).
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
                int context = in.integer();
                GgufHeaders headers;
                try { headers = GgufHeaders.unchecked(); }
                catch (LinkageError e) { throw new IllegalStateException(ChatTemplates.noLibrary(e)); }
                yield new Wire.Out().longValue(headers.kvBytes(gguf, context)).toBytes();
            }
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
