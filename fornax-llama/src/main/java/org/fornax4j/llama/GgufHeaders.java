package org.fornax4j.llama;

import org.fornax4j.NativeLibrary;
import org.fornax4j.Once;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * The engine library's functions that read a GGUF's header without loading its weights: what its chat template can do
 * ({@code fornax_llama_chat_traits}) and the size of its KV cache ({@code fornax_llama_kv_bytes}). No backend starts.
 * Over the library as {@link #here()} opens it in this JVM, with its GPU check, or as {@link #unchecked()} opens it
 * without, in the helper process that reads headers under {@code fornax.isolation=process} ({@link HeaderService}).
 */
final class GgufHeaders {
    private final MethodHandle chatTraits;
    private final MethodHandle kvBytes;
    private final MethodHandle lastError;

    private GgufHeaders(NativeLibrary lib) {
        chatTraits = lib.function("fornax_llama_chat_traits", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        kvBytes = lib.function("fornax_llama_kv_bytes", FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
        lastError = lib.function("fornax_llama_last_error", FunctionDescriptor.of(ADDRESS));
    }

    /** Opened on first use, as {@link LlamaModel}'s functions are; a failure isn't kept, so the next use tries again. */
    private static final Once<GgufHeaders> HERE = new Once<>(() -> new GgufHeaders(NativeLibrary.load("fornax_llama")));
    private static final Once<GgufHeaders> UNCHECKED = new Once<>(() -> new GgufHeaders(NativeLibrary.loadWithoutGpuCheck("fornax_llama")));

    /**
     * Over the library as a model would load it in this JVM: its GPU check runs ({@link NativeLibrary#load}).
     * @throws LinkageError if the library can't be loaded, or its GPU check refuses it
     */
    static GgufHeaders here() { return HERE.get(); }

    /**
     * Over the library opened without its GPU check ({@link NativeLibrary#loadWithoutGpuCheck}): only in a process that
     * runs no model, the header reader's helper.
     * @throws LinkageError if the library can't be loaded
     */
    static GgufHeaders unchecked() { return UNCHECKED.get(); }

    /** The template's bits ({@link ChatTemplates#TOOLS_NATIVE} and the rest), or {@code UNREADABLE} with the engine's reason. */
    ChatTemplates.Read chatTraits(Path gguf) {
        try (Arena a = Arena.ofConfined()) {
            int bits = (int) chatTraits.invokeExact(NativeLibrary.cString(a, gguf.toString()));
            return new ChatTemplates.Read(bits, bits == ChatTemplates.UNREADABLE ? error() : null, true);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    /**
     * The bytes of the KV cache for a context of {@code contextTokens} that {@code sequences} share, with or without
     * {@code fullWindowCache}, as {@link LlamaModel#kvCacheBytes(String, int, int, boolean)} says. A GGUF without the
     * keys it's worked out from ({@code <arch>.block_count} and the rest) is 0, as is a model with no attention layers:
     * the engine can't tell them apart from the header, so neither is refused here.
     * @throws Unreadable if the file can't be read as a GGUF
     */
    long kvBytes(String gguf, int contextTokens, int sequences, boolean fullWindowCache) {
        try (Arena a = Arena.ofConfined()) {
            long n = (long) kvBytes.invokeExact(NativeLibrary.cString(a, gguf), contextTokens, sequences, fullWindowCache ? 1 : 0);
            if (n < 0) throw new Unreadable(error());
            return n;
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    /**
     * A file whose header the engine can't read as a GGUF to size a KV cache from, or that crashed or hung the helper
     * reading it: said of the file, so a cache may keep it until the file changes, as
     * {@link ChatTemplates} keeps an unreadable template. A failure of the reader itself (its library, its helper not
     * starting) is any other exception, and isn't kept.
     */
    static final class Unreadable extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Unreadable(String message) { super(message); }
    }

    private String error() {
        try { return NativeLibrary.string((MemorySegment) lastError.invokeExact()); }
        catch (Throwable t) { return t.toString(); }
    }
}
