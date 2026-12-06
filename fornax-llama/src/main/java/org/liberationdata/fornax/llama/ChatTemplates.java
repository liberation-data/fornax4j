package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.Isolation;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.NativeLibrary;
import org.liberationdata.fornax.api.Capability;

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
 * none, dropping them without a word. So such a model doesn't list {@link Capability#TOOLS}, and a chat with tools on it
 * is refused ({@link #checkTools}) rather than answered without them; so is one whose template can't be read.
 *
 * <p>Each file is read once, until it changes (its size or modification time): a listing asks again on every request.
 * With {@code fornax.isolation=process} the file is read in a helper process ({@link HeaderReader}), never in this JVM.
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
     * Whether Fornax has a tool-call path of its own for a template without a format (a generic prompt and parser), so
     * that such a model calls tools too: not yet. #389 may add one, which would set this, and the models it is known to
     * work for would list {@code TOOLS} and stop being refused.
     */
    static final boolean GENERIC_TOOLS = false;

    /** The engine's function, bound on first use, as {@link LlamaModel}'s are: loading the library starts no backend. */
    private static final class N {
        static final MethodHandle BACKEND_STARTED = NativeLibrary.load("fornax_llama").function(
                "fornax_llama_backend_started", FunctionDescriptor.of(JAVA_INT));
    }

    /**
     * What was read from one file: the engine's bits, and why it couldn't when they are {@link #UNREADABLE}.
     *
     * @param kept whether a cache may keep it: not when the library itself couldn't be loaded, which says nothing of
     *             the file
     */
    record Read(int bits, String error, boolean kept) {}

    /** The one every provider shares, over the engine library: in this JVM, or in a helper process ({@link #classifyConfigured}). */
    static final ChatTemplates SHARED = new ChatTemplates(ChatTemplates::classifyConfigured);

    private final Function<Path, Read> classify;
    /** By path and {@link LocalModels#stamp}: a file replaced is read again. */
    private final Map<String, Read> read = new ConcurrentHashMap<>();

    /** Over {@code classify}: the engine's, but in tests. */
    ChatTemplates(Function<Path, Read> classify) { this.classify = classify; }

    /** What the template in this GGUF can do beyond chat: {@code TOOLS} and {@code THINKING}, or none. */
    Set<Capability> traits(Path gguf) { return traits(read(gguf).bits(), GENERIC_TOOLS); }

    /**
     * Refuses tools for a model whose template has no tool-call format, or can't be read, with a message naming it: the
     * same wherever the model runs, so a server's 400 and an in-process exception say the same thing.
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
     * The engine's bits as traits: {@code TOOLS} for a tool-call format, or for none when Fornax has a generic path
     * ({@code generic}); {@code THINKING} for a template that can be told to think. None for one that can't be read.
     */
    static Set<Capability> traits(int bits, boolean generic) {
        if (bits == UNREADABLE) return Set.of();
        EnumSet<Capability> t = EnumSet.noneOf(Capability.class);
        if ((bits & TOOLS_NATIVE) != 0 || generic && (bits & NO_TOOL_FORMAT) != 0) t.add(Capability.TOOLS);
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
        } catch (LinkageError e) {   // the library isn't there, or its GPU check refused it (ExceptionInInitializerError)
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
        try { return (int) N.BACKEND_STARTED.invokeExact() != 0; }
        catch (RuntimeException e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }
}
