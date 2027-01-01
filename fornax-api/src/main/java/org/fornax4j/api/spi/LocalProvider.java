package org.fornax4j.api.spi;

import org.fornax4j.api.Capability;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Runs models in-process for {@link org.fornax4j.api.Fornax}: each engine module has one (fornax-llama
 * for chat and embeddings, fornax-whisper for transcription, ...), found through {@link java.util.ServiceLoader} as
 * a {@link Factory}, so an app that only chats carries only llama's engine.
 */
public interface LocalProvider extends AutoCloseable {

    /** Makes the provider for one {@code Fornax}; a no-argument constructor, for {@link java.util.ServiceLoader}. */
    interface Factory {
        /**
         * The provider for a {@code Fornax} opened with {@code config}, which {@code Fornax.close()} closes.
         *
         * @param shared what the providers of this {@code Fornax} share (one memory budget for the models they load),
         *               the same for every factory it calls, and closed by it after them
         */
        LocalProvider create(FornaxConfig config, Shared shared);
    }

    /**
     * State one {@code Fornax} keeps for all its providers, one of each type: so the engines it runs in-process share
     * what one application has, such as one pool of loaded models within one memory budget, while another
     * {@code Fornax} has its own. {@code Fornax.close()} closes it after every provider, in reverse order of making.
     * Thread-safe.
     */
    interface Shared {
        /**
         * The state of this type, made with {@code make} by the first provider to ask (at most once), else the one
         * made already.
         *
         * @throws IllegalStateException once its {@code Fornax} is closed
         */
        <T extends AutoCloseable> T get(Class<T> type, Supplier<T> make);
    }

    /** The traits it can run at all, whatever the model: to say which module to add when none can. */
    Set<Capability> capabilities();

    /**
     * The model by this name, or null if it isn't one this provider runs. Nothing loads until a call.
     *
     * @throws IllegalArgumentException for a model of a kind it runs that it refuses as named: {@code Fornax.open}
     *                                  asks no other provider
     */
    Model open(String id);

    /** The models it would run here. */
    List<ModelInfo> models();

    /**
     * What {@link #manage} does to a model already on disk: {@code Fornax}'s {@code load}, {@code unload}, {@code pin}
     * and {@code unpin}, and a Fornax4j Server's {@code POST /v1/models/{id}/load}, {@code /unload} and {@code /pin}
     * and {@code DELETE /v1/models/{id}/pin}.
     */
    enum Action {
        /** Loads it unless it is loaded, with nothing unloaded to make room. */
        LOAD,
        /** Unloads it once the calls running on it are done, and unpins it. */
        UNLOAD,
        /** Loads it as {@link #LOAD} does unless it is loaded, and keeps it loaded: never unloaded to make room or idle. */
        PIN,
        /** Lets a pinned model go: it stays loaded, and is unloaded as any other is. */
        UNPIN
    }

    /**
     * Does {@code action} to the model by this name, if it is one this provider runs, and gives it as {@link #models}
     * lists it after; null if it isn't (for {@code Fornax} to ask the next provider), which is all a provider that
     * keeps no models loaded need say. Nothing is downloaded.
     *
     * @throws org.fornax4j.api.UnknownModelException  for a model not on disk (nor, to unload or unpin, in
     *                                                              memory)
     * @throws org.fornax4j.api.ModelRefusedException  for one it can't run
     * @throws org.fornax4j.api.NoRoomException        for a load or pin that doesn't fit even with the idle
     *                                                              unpinned models unloaded, or a pin over the pin cap
     */
    default ModelInfo manage(String id, Action action) { return null; }

    /**
     * {@link #manage(String, Action)}, a load or a pin with a context of {@code contextLength} tokens (each slot's), or
     * with the default for 0. By default, for 0, {@code manage(id, action)}, and null for a size, as from a provider that
     * keeps no models loaded: one that loads models with a context overrides it.
     *
     * @throws org.fornax4j.api.ContextLengthException   for a size past what the model was trained for,
     *                                                                 or for a model that takes no context size
     * @throws org.fornax4j.api.ContextMismatchException for a size other than the one the model is loaded
     *                                                                 with
     */
    default ModelInfo manage(String id, Action action, int contextLength) {
        return contextLength == 0 ? manage(id, action) : null;
    }

    /**
     * What loading the model by this name with each of these context sizes would take, and whether each would fit now,
     * in the order asked, if it is one this provider runs; null if it isn't (for {@code Fornax} to ask the next
     * provider), which is all a provider that keeps no models loaded need say. Nothing is loaded or downloaded.
     *
     * @throws org.fornax4j.api.UnknownModelException   for a model not on disk, but a catalogue model the provider sizes
     *                                                  from the catalogue ({@link org.fornax4j.api.ContextEstimate#sized})
     * @throws org.fornax4j.api.ContextLengthException  for a model that takes no context size
     */
    default List<org.fornax4j.api.ContextEstimate> estimate(String id, List<Integer> contextLengths) {
        return null;
    }

    /**
     * Downloads the model by this name to the cache in the background, if it is one this provider runs, telling
     * {@code progress} how far it has got on the downloading thread; or joins its download under way. Null if it isn't
     * one this provider runs (for {@code Fornax} to ask the next provider), which is all a provider that downloads
     * nothing need say. Nothing is loaded.
     *
     * @throws IllegalArgumentException                             for a path, a URL, or a model it can't run
     * @throws org.fornax4j.api.UnknownModelException  for a reference the Hub hasn't
     * @throws org.fornax4j.api.NoDiskSpaceException   when the disk hasn't room for it
     * @throws org.fornax4j.api.HubAccessDeniedException for a gated or private repo the token can't read
     * @throws IllegalStateException                                as the Hub refuses otherwise (offline)
     */
    default org.fornax4j.api.Download download(String id,
            java.util.function.Consumer<org.fornax4j.api.DownloadProgress> progress) { return null; }

    /**
     * Imports a model file the caller has on disk ({@code file}, named by an absolute path) into the cache, if the model
     * by this name is one this provider runs: placed only as the bytes the catalogue's pin of it has, and pinned after
     * where {@code pin} asks, whatever the import found ({@code Fornax.importModel}). Null if it isn't one this provider
     * runs (for {@code Fornax} to ask the next provider), which is all a provider that downloads nothing need say.
     *
     * @throws IllegalArgumentException                          for a file that isn't named by an absolute path, isn't
     *                                                           a regular file or can't be read, a name the catalogue
     *                                                           doesn't pin, or a file whose bytes aren't the
     *                                                           catalogue's (and nothing is left of it)
     * @throws org.fornax4j.api.NoDiskSpaceException             when the disk hasn't room for a copy
     * @throws IllegalStateException                             as the cache refuses it (a folder in it that is a
     *                                                           link, a cache that can't be written)
     * @throws org.fornax4j.api.NoRoomException                  for a pin that doesn't fit, as {@link #manage} throws
     */
    default org.fornax4j.api.ModelImport importModel(String id, java.nio.file.Path file, boolean pin) { return null; }

    /**
     * How long a model it loaded stays loaded unused before it is unloaded; empty for never. The providers of one
     * {@code Fornax} keep their models in one pool, so they give the same answer, the pool's. By default empty: a
     * provider that keeps no models in a pool unloads none for being idle.
     */
    default java.util.Optional<java.time.Duration> idleTimeout() { return java.util.Optional.empty(); }

    /**
     * Cuts off its calls under way and frees what it holds itself; models it keeps in its {@link Shared} state (the
     * pool) are unloaded when {@code Fornax.close()} closes that, after every provider.
     */
    @Override void close();
}
