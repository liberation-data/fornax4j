package org.fornax4j.api;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A model that makes a clip, with sound, from a prompt and, if given, a first or end frame
 * ({@link Capability#VIDEO}): a catalogue video set ({@code ltx-2.5-distilled}, recommended, or {@code ltx-2.5-dev}),
 * each run with its own recommended recipe (see {@link VideoRequest}). Thread-safe; one clip at a time per model, so
 * calls wait their turn.
 *
 * <p>A clip comes back as an mp4, made with <b>ffmpeg</b>, which must be installed: on the {@code PATH}, or where
 * Homebrew puts it. The sets are about 40 GB of weights, gated on the Hugging Face Hub (accept Lightricks' terms and set
 * {@code HF_TOKEN} to download them), and a clip takes minutes on a GPU. It runs in-process
 * ({@code org.fornax4j:fornax-sd}), or on a Fornax4j Server, as a job there ({@code POST /v1/videos}) that this client
 * polls about once a second and whose mp4 it fetches once made; there, ffmpeg is the server's to have, a request may be
 * refused for a full line with a {@link ServerBusyException}, and cancelling stops the server's work too.
 */
public interface VideoMaker extends Model {

    /** A clip of the prompt with sound, at the defaults ({@link VideoRequest#of}). */
    default Video video(String prompt) { return video(VideoRequest.of(prompt)); }

    /**
     * The clip asked for. It takes minutes: {@link #videoAsync} doesn't hold the calling thread, and says how far it has
     * got.
     *
     * @throws IllegalArgumentException before anything is loaded, for a blank prompt, one with a NUL in it or one of
     *         more than 4000 characters, a side that isn't a multiple of 16 from 128 to 1536, frames that aren't 8n + 1
     *         from 9 to 313, a width x height x frames past 1536 x 1536 x 49, fps outside 1 to 60, steps outside 1 to 100, a negative, NaN or infinite cfg scale, a negative
     *         seed, or a first or end frame that isn't a PNG, is past 50 MB or 16 megapixels, has a side under 64 or
     *         is more than 2.4 times as long as it is wide (or wide as it is long); and for a cfg scale other than 1
     *         for the distilled set, which is made for 1 alone
     * @throws IllegalStateException before anything is loaded, when ffmpeg, which makes the mp4, isn't installed (on a
     *         server, the server's refusal: an {@link IllegalArgumentException}, as its 400 is); a
     *         {@link ServerBusyException} from a server whose line or storage is full
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is. The next call loads the model again, unless the device was lost
     *         ({@link ModelFailedException#deviceLost()})
     */
    Video video(VideoRequest request);

    /**
     * {@link #video(VideoRequest)}, off the calling thread, telling {@code progress} how far it has got as the clip
     * goes: while it waits its turn for the model, as it loads the model (if it has to), as it samples, and as it encodes
     * the mp4. Take each as where the clip is now, not as one call per step: a step may be skipped or told twice (where
     * progress is read by polling, as from a server), and a phase may go untold. {@code progress} is called on a thread
     * of Fornax4j's, not the caller's, so it should return quickly; an exception it throws fails the clip. The future
     * fails as {@link #video} does, with the exception itself rather than a wrapper; a request refused up front is
     * thrown here, before a future is made.
     *
     * <p>Cancelling the future stops the clip between the engine's steps, and frees the model for the next call.
     */
    CompletableFuture<Video> videoAsync(VideoRequest request, Consumer<VideoProgress> progress);
}
