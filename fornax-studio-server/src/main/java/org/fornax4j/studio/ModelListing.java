package org.fornax4j.studio;

import java.util.List;
import java.util.Map;

/**
 * The models Studio lists and runs, wherever they are: the one seam behind {@code GET /api/models} (the Models window
 * and every model picker), its load, unload and pin routes, and the model a chat, tool or inspect request names. Its two sides are this computer's
 * Hugging Face cache ({@link Studio}) and a Fornax4j Server's models ({@link ServerModels}, its {@code GET /v1/models}
 * through fornax-api). The server picks the side by where models run ({@link Placement#onServer}), as it does
 * {@link ModelDownloads}', so a route never decides it, and the page reads one shape from either.
 */
interface ModelListing {

    /**
     * The models and the memory: {@code models} (each with {@code id}, {@code kind}, {@code name}, {@code engine},
     * {@code available}, {@code sizeBytes}, {@code parts}, {@code defaults}, {@code loaded}, {@code inUse},
     * {@code loading}, {@code lastUsed}, {@code loadSeconds}, {@code stub}, {@code license}, {@code pinned},
     * {@code capabilities} (its traits, lower case, as a Fornax4j Server's {@code /v1/models} names them: {@code tools}
     * for a chat model that calls tools, {@code image} and {@code image_edit} for an image model that draws and edits,
     * {@code word_times} for a transcription model that times its words, {@code language} for one that takes a
     * language; on this computer's side {@link Catalog#traits}, on a server's what it lists),
     * {@code takesContext} (whether a load or pin may choose its context size), {@code contextLength} (the context it is
     * loaded or loading with, else what a load without a size would give; null where unknown) and
     * {@code maxContextLength} (the window it was trained for; null where unknown), {@code residentBytes}, what it
     * holds of memory while loading or loaded (on this computer's side the pool's estimate of it, its variants with
     * another text encoder included; on a server's what the server says, KV cache included; 0 when it holds nothing,
     * and from a server that doesn't say), {@code runsOn}, where it runs while loaded ({@code cpu} or {@code gpu},
     * #1436: the CPU badge's; null while not loaded, and from a server that doesn't say); on a server's side also
     * {@code download}: null,
     * {@code {state: downloading, progress}} or {@code {state: failed, code,
     * message, failure}}, failure in a download's error event's shape), with this computer's {@code budgetBytes},
     * {@code loadedBytes}, {@code gpu} and {@code stubs};
     * {@code cacheRoot} for this computer's side; {@code unreadable}, on this computer's side the {@code .gguf} files
     * in its cache that aren't listed as models because their GGUF header can't be read ({@link Catalog#unreadable}),
     * each with {@code repo}, {@code file}, {@code path} and {@code reason} (in words), and empty on a server's;
     * {@code server} for a server's, with {@code problem} when it couldn't be asked (its models then empty).
     */
    Map<String, Object> status();

    /**
     * The model of {@code kind} a request names by an id {@link #status} listed, whether its files are here or not
     * (where it runs is {@link Placement#place}'s).
     *
     * @throws IllegalArgumentException for an id this side doesn't list as that kind
     */
    Catalog.Model known(String id, Catalog.Kind kind);

    /**
     * Loads the model {@code id} (as {@link #status} lists it), unless it is loaded: {@code id}, {@code loaded},
     * {@code loadSeconds} where it was timed, and on a server's side {@code pinned}, {@code underway} (true when the
     * server hadn't answered in time, its load going on there) and {@code server}. Nothing is downloaded.
     *
     * @throws IllegalArgumentException for an id this side can't know
     * @throws Placement.InvalidServer  on a server's side, for a model it doesn't list ready to load
     */
    default Map<String, Object> load(String id) { return load(id, 0); }

    /**
     * {@link #load(String)} with a context of {@code contextLength} tokens, or the default for 0: a model that takes
     * none ({@code takesContext} false) refuses a size, and one loaded or loading with another keeps it.
     *
     * @throws ContextRefusal           a size past the model's window, one for a model that takes none, or one other than
     *                                  the model has (on a server's side, {@link Placement.ServerRefusal} instead)
     */
    Map<String, Object> load(String id, int contextLength);

    /**
     * Unloads the model {@code id}, and unpins it on a server: {@code id}, {@code unloaded}, and on a server's side as
     * {@link #load} answers. {@code "*"} unloads every model loaded but the pinned ones, and those too with
     * {@code includePinned}, unpinning them.
     */
    Map<String, Object> unload(String id, boolean includePinned);

    /**
     * Pins the model {@code id} (loading it first, as {@link #load} does), or lets its pin go ({@code pinned} false), as
     * {@link #load} answers. A server's side alone pins.
     *
     * @throws IllegalArgumentException on this computer's side, which doesn't pin
     */
    default Map<String, Object> pin(String id, boolean pinned) { return pin(id, pinned, 0); }

    /** {@link #pin(String, boolean)}, a pin loading it with a context of {@code contextLength} tokens as {@link #load(String, int)}. */
    Map<String, Object> pin(String id, boolean pinned, int contextLength);

    /**
     * What loading the model {@code id} with each of {@code contextLengths} tokens would take, in the order asked: each
     * {@code contextLength}, {@code memoryBytes} (-1 where it can't be told), {@code fits}, {@code budgetBytes} (the
     * whole), {@code availableBytes} (what is free of it for this model, counting it unloaded) and, where it doesn't fit,
     * {@code reason}: {@code context_too_large} or {@code insufficient_memory}. A server's also says how a pin with the
     * size is weighed, its pin cap with it: {@code pinFits}, {@code pinReason} ({@code pin_cap_exceeded} too),
     * {@code pinCapBytes} and {@code pinnedBytes}; this computer's says none, as Studio pins on a server alone. A
     * server's leaves out each of {@code budgetBytes}, {@code availableBytes}, {@code pinCapBytes} and
     * {@code pinnedBytes} the server didn't say, as for a caller its access policy doesn't let observe it. Nothing is
     * loaded.
     *
     * @throws IllegalArgumentException for an id this side can't know, no size, more than {@link #MAX_ESTIMATES}, or one
     *                                  below 1
     * @throws ContextRefusal           for a model that takes no size (on a server's side, {@link Placement.ServerRefusal})
     */
    List<Map<String, Object>> estimate(String id, List<Integer> contextLengths);

    /** The most sizes one estimate weighs, as a Fornax4j Server takes them. */
    int MAX_ESTIMATES = 16;

    /** A context size the model refuses, on this computer's side: the route's status, code and figures. */
    final class ContextRefusal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** 400 for a size the model can't take, 409 for one other than it has. */
        final int status;
        /** {@link Placement#REFUSED_CONTEXT_TOO_LARGE}, {@link Placement#REFUSED_CONTEXT_UNSUPPORTED} or {@link Placement#REFUSED_CONTEXT_MISMATCH}. */
        final String code;
        /** {@code maxContextLength} or {@code contextLength}, as the code says. */
        final transient Map<String, Object> details;

        ContextRefusal(String message, int status, String code, Map<String, Object> details) {
            super(message);
            this.status = status;
            this.code = code;
            this.details = Map.copyOf(details);
        }
    }

    /** The sizes an estimate is asked for, checked: at least one, at most {@link #MAX_ESTIMATES}, each at least 1. */
    static int[] sizes(List<Integer> contextLengths) {
        if (contextLengths == null || contextLengths.isEmpty()) throw new IllegalArgumentException("contextLengths: at least one size");
        if (contextLengths.size() > MAX_ESTIMATES) throw new IllegalArgumentException("contextLengths: at most " + MAX_ESTIMATES + " sizes");
        int[] out = new int[contextLengths.size()];
        for (int i = 0; i < out.length; i++) {
            Integer n = contextLengths.get(i);
            if (n == null || n < 1) throw new IllegalArgumentException("contextLengths: each a whole number of tokens, at least 1");
            out[i] = n;
        }
        return out;
    }
}
