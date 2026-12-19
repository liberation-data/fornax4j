package org.fornax4j.cli;

import org.fornax4j.MemoryCheck;
import org.fornax4j.ModelTooLargeException;
import org.fornax4j.NotEnoughMemoryException;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.llama.LlamaModel;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;

/** Whether the model a command is about to load fits in memory ({@link MemoryCheck}), unless {@code --force} was given. */
final class Fit {
    static final String FLAG = "force";
    /** A sliding-window model's window cache at its window's size, not its context's ({@code LlamaModel}'s fullWindowCache). */
    static final String NO_FULL_WINDOW_CACHE = "no-full-window-cache";

    private Fit() {}

    /** A language model in llama.cpp, a sliding-window one with its full window cache. mmproj may be null. */
    static void llama(Args a, Path gguf, Path mmproj, int gpuLayers, int ctx, PrintStream err) {
        llama(a, gguf, mmproj, gpuLayers, ctx, true, err);
    }

    /**
     * A language model in llama.cpp, with or without a sliding-window model's full window cache: what that cache adds
     * is said in the memory line ({@link MemoryCheck#languageModel(String, Path, Collection, int, java.util.function.LongSupplier,
     * java.util.function.LongSupplier, java.util.function.Consumer)}). mmproj may be null.
     */
    static void llama(Args a, Path gguf, Path mmproj, int gpuLayers, int ctx, boolean fullWindowCache, PrintStream err) {
        if (a.has(FLAG)) return;
        String g = gguf.toString();
        java.util.function.LongSupplier kv = () -> ctx > 0 ? kv(() -> LlamaModel.kvCacheBytes(g, ctx, 1, fullWindowCache)) : 0;
        java.util.function.LongSupplier window = () -> ctx > 0 && fullWindowCache
                ? kv.getAsLong() - kv(() -> LlamaModel.kvCacheBytes(g, ctx, 1, false)) : 0;
        refusals(() -> MemoryCheck.languageModel("fornax_llama", gguf, mmproj == null ? List.of() : List.of(mmproj), gpuLayers,
                kv, window, notice(err)));
    }

    /** A speech model, which fornax-tts loads with its own copy of llama.cpp. */
    static void tts(Args a, Path gguf, Path mmproj, PrintStream err) { language("fornax_tts", a, gguf, mmproj, -1, () -> 0, err); }

    private static void language(String library, Args a, Path gguf, Path mmproj, int gpuLayers, java.util.function.LongSupplier kv, PrintStream err) {
        if (a.has(FLAG)) return;
        refusals(() -> MemoryCheck.languageModel(library, gguf, mmproj == null ? List.of() : List.of(mmproj), gpuLayers, kv, notice(err)));
    }

    /** A model that isn't refused, such as an image or song model. */
    static void files(Args a, String library, String name, Collection<Path> files, PrintStream err) {
        if (!a.has(FLAG)) MemoryCheck.files(library, name, files, notice(err));
    }

    /** An image or song set, as {@code fornax image}, {@code song} and {@code test} load it. */
    static void set(Args a, ModelSet m, Collection<Path> files, PrintStream err) {
        files(a, switch (m.engine()) {
            case "acestep.cpp" -> "fornax_acestep";
            case "yue2.cpp" -> "fornax_yue2";
            default -> "stable-diffusion";
        }, m.id(), files, err);
    }

    static void refusals(Runnable check) {
        try {
            check.run();
        } catch (ModelTooLargeException e) {
            throw new Main.Failure(e.getMessage() + " (--force loads it anyway).");
        } catch (NotEnoughMemoryException e) {
            throw new Main.Failure(e.getMessage() + ", or --force to load it anyway.");
        }
    }

    /** A notice names a model's files, which someone else chose: printed as {@link Fmt#message} prints them. */
    static java.util.function.Consumer<String> notice(PrintStream err) {
        return s -> err.println(Main.style.warning("[fornax] " + Fmt.message(s)));
    }

    /** The KV cache's size; 0 for a GGUF that can't be read. Without the engine's library, its error, which Main explains. */
    static long kv(java.util.function.LongSupplier bytes) {
        try {
            return bytes.getAsLong();
        } catch (IllegalStateException unreadable) {
            return 0;
        } catch (RuntimeException e) {
            if (e.getCause() instanceof LinkageError missing) throw missing;
            throw e;
        }
    }
}
