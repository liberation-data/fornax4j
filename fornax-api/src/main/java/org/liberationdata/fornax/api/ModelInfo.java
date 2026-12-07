package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.internal.DownloadFailures;

import java.util.Objects;
import java.util.Set;

/**
 * A model {@link Fornax#models} lists, and {@link Fornax#load}, {@link Fornax#unload}, {@link Fornax#pin} and
 * {@link Fornax#unpin} give after: its name and its traits where it would run, whether it is loaded, the bytes it holds
 * of the memory budget, what loading it would take of that budget and of the disk, and whether it is pinned. The same
 * in-process and from a Fornax4j Server, whose {@code GET /v1/models} says them as {@code state},
 * {@code resident_bytes}, {@code size_bytes}, {@code disk_bytes} and {@code pinned}.
 *
 * <p>{@code sizeBytes} is there so that a caller choosing what to load (ordering models by size, or warning that one
 * won't fit in the memory free) needn't try a load to find out: it is the figure a load is held to, and the one a
 * refusal names ({@link NotLoadedException#sizeBytes}, {@link NoRoomException#needed}), so the caller's check and the
 * refusal agree. Both sizes are -1 (as {@link DownloadProgress} says a size it doesn't know) for a model not wholly on
 * disk (being downloaded, say), or whose size can't be worked out without loading it; a server leaves them out then.
 *
 * @param residentBytes what it holds of the memory budget while loading or loaded (its files, and a language model's
 *                      KV cache or a song model's working memory), else 0
 * @param sizeBytes     what loading it takes of the memory budget, whether it is loaded or not: its files, and a
 *                      language model's KV cache for the context and slots it would be loaded with, or what a song
 *                      model takes making the longest song a server makes; -1 where not known
 * @param diskBytes     the bytes of its files on disk; -1 where not known. Less than {@code sizeBytes} for a language
 *                      model with a KV cache, and for a song model
 * @param pinned        whether it is kept loaded until it is unpinned or unloaded: never unloaded to make room or for
 *                      being idle. A Fornax4j Server with a data directory saves its pins, and counts a saved pin it
 *                      couldn't honour yet (its model wasn't on disk when it started) as pinned, so from a server a
 *                      model may be pinned and {@link State#NOT_LOADED}: it loads as a pin once it can. In-process,
 *                      pins last as long as the {@code Fornax}, so a pinned model is always loading or loaded.
 * @param downloadError why its last download ({@link Fornax#download}) failed, by whichever client started it, while
 *                      the model isn't wholly on disk: kept until its next download starts, or the model is on disk.
 *                      A server says it as {@code state.error}. Null where none failed, and for a download cancelled
 *                      ({@link Download#cancel}), which leaves the model as it was. A model whose download failed is
 *                      {@link State#NOT_LOADED}: there is no state of its own for it, as a server has none
 */
public record ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, long sizeBytes,
                        long diskBytes, boolean pinned, DownloadError downloadError) {

    /**
     * Whether a model is loaded now, being loaded (by a call, or by {@link Fornax#load}), being downloaded
     * ({@link Fornax#download}), or none of these.
     */
    public enum State { NOT_LOADED, DOWNLOADING, LOADING, LOADED }

    /**
     * Why a model's download failed: {@code code}, a stable machine code to switch on, never the message, the same
     * in-process and from a server ({@code insufficient_disk}, {@code model_not_found}, {@code hub_access_denied},
     * {@code hub_rate_limited}, {@code hub_offline}, {@code hub_unreachable}, {@code checksum_mismatch},
     * {@code cache_not_writable}, {@code hub_error}, {@code download_failed}; more may come), and {@code message}, a
     * human-readable account of it.
     */
    public record DownloadError(String code, String message) {
        public DownloadError {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }

        /**
         * What {@link Fornax#download} fails with for it: a {@link NoDiskSpaceException}, an
         * {@link UnknownModelException}, a {@link HubAccessDeniedException}, or else an {@link IllegalStateException}
         * that names the code, for {@code model}.
         */
        public RuntimeException failure(String model) { return DownloadFailures.of(code, message, model); }
    }

    public ModelInfo {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(state, "state");
        capabilities = Set.copyOf(capabilities);
    }

    /** A model whose last download didn't fail (or that was never downloaded here). */
    public ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, long sizeBytes,
                     long diskBytes, boolean pinned) {
        this(id, capabilities, state, residentBytes, sizeBytes, diskBytes, pinned, null);
    }

    /** A model not loaded: holding nothing, of sizes not known, and not pinned. */
    public ModelInfo(String id, Set<Capability> capabilities) {
        this(id, capabilities, State.NOT_LOADED, 0, -1, -1, false);
    }
}
