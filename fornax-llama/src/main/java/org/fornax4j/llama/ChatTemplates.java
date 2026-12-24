package org.fornax4j.llama;

import org.fornax4j.Isolation;
import org.fornax4j.LocalModels;
import org.fornax4j.NativeLibrary;
import org.fornax4j.Once;
import org.fornax4j.api.Capability;

import java.lang.foreign.FunctionDescriptor;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * What a GGUF's chat template can do, as llama.cpp reads it: whether it has a tool-call format, and whether it can be
 * told to think. From the file's header alone, through the engine library ({@code fornax_llama_chat_traits}): no
 * weights are loaded and no backend is started, so a listing can say which models call tools before any is loaded.
 *
 * <p>A template without a tool-call format matters most: llama.cpp would run a chat with tools on it as if there were
 * none, dropping them without a word. Fornax4j calls them through a format of its own instead ({@link GenericTools}),
 * so such a model lists {@link Capability#TOOLS} with {@link Capability#GENERIC_TOOLS}. One whose template can't be
 * read lists neither, and a chat with tools on it is refused ({@link #checkTools}) rather than answered without them.
 *
 * <p>Each file is read once, until it changes (its size or modification time): a listing asks again on every request.
 * With {@code fornax.isolation=process} {@link #SHARED} reads the file in a helper process ({@link HeaderReader}), never
 * in this JVM; {@link #HERE}, for a model loaded in this JVM, reads it here.
 */
final class ChatTemplates {
    /** The engine's bits: the template has a tool-call format (a chat with a required tool gets a grammar). */
    static final int TOOLS_NATIVE = 1;
    /** It has none: llama.cpp's autoparser found no tool format, and a chat with tools would drop them. */
    static final int NO_TOOL_FORMAT = 2;
    /** It can be told to think or not ({@code enable_thinking}). */
    static final int THINKING = 4;
    /** The header or the template can't be read or applied. */
    static final int UNREADABLE = -1;

    /**
     * Whether a template without a tool-call format calls tools through Fornax4j's own format ({@link GenericTools}),
     * listing {@code TOOLS} and {@code GENERIC_TOOLS}, rather than being refused them as llama.cpp would drop them.
     */
    static final boolean GENERIC_TOOLS = true;

    /**
     * The engine's function, bound on first use, as {@link LlamaModel}'s are: loading the library starts no backend. A
     * failure isn't kept, so the next use tries again.
     */
    private static final Once<MethodHandle> BACKEND_STARTED = new Once<>(() -> NativeLibrary.load("fornax_llama").function(
            "fornax_llama_backend_started", FunctionDescriptor.of(JAVA_INT)));

    /**
     * What was read from one file: the engine's bits, and why it couldn't when they are {@link #UNREADABLE}.
     *
     * @param kept whether a cache may keep it: not when the library itself couldn't be loaded, which says nothing of
     *             the file
     */
    record Read(int bits, String error, boolean kept) {}

    /** The one every provider shares, over the engine library: in this JVM, or in a helper process ({@link #classifyConfigured}). */
    static final ChatTemplates SHARED = new ChatTemplates(ChatTemplates::classifyConfigured);

    /**
     * Over the engine library in this JVM whatever {@code fornax.isolation} says: for a model loaded here (a worker's
     * among them), which has loaded the library already, so a helper process would only cost a process.
     */
    static final ChatTemplates HERE = new ChatTemplates(ChatTemplates::classify);

    private final Function<Path, Read> classify;
    /** By path and {@link LocalModels#stamp}: a file replaced is read again. */
    private final Map<String, Read> read = new ConcurrentHashMap<>();

    /** Over {@code classify}: the engine's, but in tests. */
    ChatTemplates(Function<Path, Read> classify) { this.classify = classify; }

    /** What the template in this GGUF can do beyond chat: {@code TOOLS}, {@code GENERIC_TOOLS} and {@code THINKING}, or none. */
    Set<Capability> traits(Path gguf) { return traits(read(gguf).bits(), GENERIC_TOOLS); }

    /**
     * Whether a chat with tools on this GGUF goes through {@link GenericTools}: its template has no tool-call format, as
     * llama.cpp's autoparser reads it (format NONE), and the generic format is on.
     */
    boolean generic(Path gguf) { return generic(read(gguf).bits(), GENERIC_TOOLS); }

    /** Whether the engine's bits are a template the generic format calls tools for ({@code generic} on). */
    static boolean generic(int bits, boolean generic) {
        return generic && bits != UNREADABLE && (bits & NO_TOOL_FORMAT) != 0;
    }

    /**
     * Refuses tools for a model whose template can't be read, or has no tool-call format while the generic format is
     * off, with a message naming it: the same wherever the model runs, so a server's 400 and an in-process exception
     * say the same thing.
     *
     * @param model the model's name, as the caller gave it
     * @throws IllegalArgumentException for such a model
     */
    void checkTools(String model, Path gguf) {
        Read r = read(gguf);
        if (traits(r.bits(), GENERIC_TOOLS).contains(Capability.TOOLS)) return;
        throw new IllegalArgumentException(refusal(model, r));
    }

    /** Why a model with this reading can't be given tools. */
    static String refusal(String model, Read r) {
        String why = r.bits() == UNREADABLE ? "its chat template can't be read (" + r.error() + ")"
                : "its chat template has no tool-call format, so llama.cpp would drop the tools";
        return model + " can't call tools: " + why + ". A model that can lists \"tools\" among its capabilities";
    }

    /**
     * The engine's bits as traits: {@code TOOLS} for a tool-call format; for none, {@code TOOLS} and
     * {@code GENERIC_TOOLS} when the generic format is on ({@code generic}); {@code THINKING} for a template that can be
     * told to think. None for one that can't be read.
     */
    static Set<Capability> traits(int bits, boolean generic) {
        if (bits == UNREADABLE) return Set.of();
        EnumSet<Capability> t = EnumSet.noneOf(Capability.class);
        if ((bits & TOOLS_NATIVE) != 0) t.add(Capability.TOOLS);
        if (generic(bits, generic)) t.addAll(EnumSet.of(Capability.TOOLS, Capability.GENERIC_TOOLS));
        if ((bits & THINKING) != 0) t.add(Capability.THINKING);
        return Collections.unmodifiableSet(t);
    }

    /** The file's reading, from the cache while it is unchanged. */
    Read read(Path gguf) {
        String stamp = LocalModels.stamp(gguf);
        if (stamp.isEmpty()) return classify.apply(gguf);   // gone, or can't be read: nothing to keep it by
        String key = gguf.toAbsolutePath() + ":" + stamp;
        Read known = read.get(key);
        if (known != null) return known;
        Read r = classify.apply(gguf);
        if (r.kept()) read.put(key, r);
        return r;
    }

    /**
     * Reads the file where {@code fornax.isolation} says models run: in this JVM ({@link #classify(Path)}), or with
     * {@code process} in the helper process that reads headers ({@link HeaderReader}), so that a template, which comes
     * from a downloaded file, is never parsed in this one.
     */
    static Read classifyConfigured(Path gguf) {
        return Isolation.configured() == Isolation.PROCESS ? HeaderReader.SHARED.chatTraits(gguf) : classify(gguf);
    }

    /** Reads the file through the engine, in this JVM; a library that can't be loaded makes it unreadable, for now. */
    static Read classify(Path gguf) { return classify(GgufHeaders::here, gguf); }

    /** Reads the file through the library {@code headers} opens; one that can't be loaded makes the file unreadable, for now. */
    static Read classify(Supplier<GgufHeaders> headers, Path gguf) {
        try {
            return headers.get().chatTraits(gguf);
        } catch (LinkageError e) {   // the library isn't there, or its GPU check refused it: the next read tries again
            return new Read(UNREADABLE, noLibrary(e), false);
        }
    }

    /** Why a header couldn't be read when the library itself can't be loaded. */
    static String noLibrary(LinkageError e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        return "the engine library can't be loaded: " + cause.getMessage();
    }

    /**
     * Whether a model has been loaded in this process, which starts llama.cpp's backends (a GPU's among them): reading
     * templates never does. It loads the engine library in this JVM, as reading one here does ({@link #classify(Path)}).
     */
    static boolean backendStarted() {
        try { return (int) BACKEND_STARTED.get().invokeExact() != 0; }
        catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }
}
