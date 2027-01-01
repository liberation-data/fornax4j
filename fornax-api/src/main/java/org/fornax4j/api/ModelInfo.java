package org.fornax4j.api;

import org.fornax4j.api.internal.DownloadFailures;
import org.fornax4j.api.internal.Titles;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A model {@link Fornax#models} lists, and {@link Fornax#load}, {@link Fornax#unload}, {@link Fornax#pin} and
 * {@link Fornax#unpin} give after: its name and its traits where it would run, whether it is loaded, the bytes it holds
 * of the memory budget, what loading it would take of that budget and of the disk, whether it is pinned, and a language
 * model's context. The same in-process and from a Fornax4j Server, whose {@code GET /v1/models} says them as
 * {@code state}, {@code resident_bytes}, {@code size_bytes}, {@code disk_bytes}, {@code pinned},
 * {@code context_length}, {@code max_context_length}, {@code kind}, {@code title} and {@code voices}.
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
 * @param contextLength the context it has, in tokens, each slot's where it has several: for a model loaded or loading,
 *                      the one it was loaded with; for one not loaded, the one a load without a size would give it now
 *                      (a pin's remembered size, else the default, capped at {@code maxContextLength}), as
 *                      {@code sizeBytes} is worked out for it. -1 where not known, or for a model that has no context
 *                      (an image model) or none a caller sizes or measures a request against: a song set, whose
 *                      language model's context is its engine's, shared with what that model writes and the song's own
 *                      tokens ({@link ContextFullException} names it for a song too long for it)
 * @param maxContextLength the longest context it was trained for, in tokens, as its file says: the most a load may ask
 *                      for ({@link Fornax#load(String, int)}); -1 where the file doesn't say
 * @param kind          what sort of model it is, as a server's listing says it: {@code chat}, {@code vision},
 *                      {@code embedding}, {@code rerank}, {@code image}, {@code speech}, {@code transcription},
 *                      {@code stems}, {@code song} and others to come, so a plain string to compare, not an enum; by its
 *                      catalogue set where it has one, else by what it is used for. Unlike {@code capabilities}, which
 *                      say what may be asked of it here, it says what the model is. Null where not known (a server from
 *                      before kinds were listed)
 * @param title         a name to show people for it: the model's own, as its file names it ("BGE M3", from a GGUF's
 *                      {@code general.name}), else its {@code id}. Never null: given none, a blank one, or one not fit
 *                      to show (a control or format character, or over 256 characters, as a server's reply may
 *                      hold), it is the id. Only for showing: a model is always asked for by its id
 * @param voices        a speech model's own voices, in the model's order (its default first), each with its language
 *                      and gender where the model says them: what {@link Speaker#speak(String, String)} takes. Known
 *                      without loading the model where its files say them (Kokoro's voice pack, whose names say
 *                      language and gender too); empty for a model that isn't a speech model, one whose voices aren't
 *                      known without loading it (or that has none), one not wholly on disk, and from a server from
 *                      before voices were listed. Never null: given none, it is empty
 * @param runsOn        where it runs while loaded, as a server's listing says it ({@code runs_on}, #1436):
 *                      {@value #CPU} or {@value #GPU}, and others may come, so a plain string to compare. On the CPU:
 *                      a model loaded on a CPU build, a CPU-light model (an embedding model or a reranker) loaded on a
 *                      machine with no GPU, and one the CPU was allowed for there ({@code fornax.allowCpu}). Null for a
 *                      model not loaded (or still loading), where it isn't known, and from a server from before it was
 *                      listed
 */
public record ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, long sizeBytes,
                        long diskBytes, boolean pinned, DownloadError downloadError, int contextLength,
                        int maxContextLength, String kind, String title, List<Voice> voices, String runsOn) {

    /** {@link #runsOn} for a model on the CPU. */
    public static final String CPU = "cpu";
    /** {@link #runsOn} for a model on the GPU. */
    public static final String GPU = "gpu";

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
        title = Objects.requireNonNullElse(Titles.fit(title), id);   // a server's reply is anyone's: as a file's name is
        voices = voices == null ? List.of() : List.copyOf(voices);
    }

    /** A model of where it runs not known: as before {@link #runsOn} was a component. */
    public ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, long sizeBytes,
                     long diskBytes, boolean pinned, DownloadError downloadError, int contextLength,
                     int maxContextLength, String kind, String title, List<Voice> voices) {
        this(id, capabilities, state, residentBytes, sizeBytes, diskBytes, pinned, downloadError, contextLength,
                maxContextLength, kind, title, voices, null);
    }

    /** A model of no voices known. */
    public ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, long sizeBytes,
                     long diskBytes, boolean pinned, DownloadError downloadError, int contextLength,
                     int maxContextLength, String kind, String title) {
        this(id, capabilities, state, residentBytes, sizeBytes, diskBytes, pinned, downloadError, contextLength,
                maxContextLength, kind, title, List.of());
    }

    /** A model titled by its id, of no voices known. */
    public ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, long sizeBytes,
                     long diskBytes, boolean pinned, DownloadError downloadError, int contextLength,
                     int maxContextLength, String kind) {
        this(id, capabilities, state, residentBytes, sizeBytes, diskBytes, pinned, downloadError, contextLength,
                maxContextLength, kind, null);
    }

    /** A model of no context known (-1 for both), and of no kind known, titled by its id. */
    public ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, long sizeBytes,
                     long diskBytes, boolean pinned, DownloadError downloadError) {
        this(id, capabilities, state, residentBytes, sizeBytes, diskBytes, pinned, downloadError, -1, -1, null);
    }

    /** A model whose last download didn't fail (or that was never downloaded here), of no context or kind known. */
    public ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, long sizeBytes,
                     long diskBytes, boolean pinned) {
        this(id, capabilities, state, residentBytes, sizeBytes, diskBytes, pinned, null);
    }

    /** A model not loaded: holding nothing, of sizes not known, and not pinned. */
    public ModelInfo(String id, Set<Capability> capabilities) {
        this(id, capabilities, State.NOT_LOADED, 0, -1, -1, false);
    }
}
