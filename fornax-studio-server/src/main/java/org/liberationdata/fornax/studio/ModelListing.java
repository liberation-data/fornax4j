package org.liberationdata.fornax.studio;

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
     * {@code loading}, {@code lastUsed}, {@code loadSeconds}, {@code stub}, {@code license}, {@code pinned}; on a
     * server's side also {@code residentBytes}, what it holds of the server's memory while loading or loaded, KV cache
     * included (0 when it holds nothing, and from a server that doesn't say), and {@code download}: null, {@code {state: downloading, progress}} or {@code {state: failed, code,
     * message, failure}}, failure in a download's error event's shape), with this computer's {@code budgetBytes},
     * {@code loadedBytes}, {@code gpu} and {@code stubs};
     * {@code cacheRoot} for this computer's side; {@code server} for a server's, with {@code problem} when it couldn't
     * be asked (its models then empty).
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
     * @throws IllegalArgumentException for an id this side can't know (on a server's side, one that isn't a chat,
     *                                  vision or embedding model's)
     * @throws Placement.InvalidServer  on a server's side, for a model it doesn't list ready to load
     */
    Map<String, Object> load(String id);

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
    Map<String, Object> pin(String id, boolean pinned);
}
