package org.fornax4j.api;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A model that writes down speech ({@link Capability#TRANSCRIPTION}). Thread-safe. Audio is mono samples from -1 to 1
 * at their own rate; the model resamples it.
 */
public interface Transcriber extends Model {

    /** What is said in the audio, its language detected. */
    default Transcription transcribe(float[] samples, int sampleRate) { return transcribe(samples, sampleRate, null); }

    /**
     * What is said in the audio; {@code language} (such as {@code en}) null to detect it. A model takes a language if
     * it lists {@link Capability#LANGUAGE}, in-process and from a server alike, so a caller can leave it out before the
     * call for one that doesn't.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for no samples, a sample that is NaN or
     *         infinite, or a rate below 8 kHz or above 384 kHz (resampling sizes the work by it); and for a language
     *         the model doesn't know, or any language for one that detects it itself and takes none, which doesn't list
     *         {@link Capability#LANGUAGE}
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't a transcription
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Transcription transcribe(float[] samples, int sampleRate, String language);

    /**
     * {@link #transcribe(float[], int, String)}, off the calling thread, telling {@code progress} how far it has got,
     * in seconds of the audio heard of its whole length ({@link Progress#total}): while it waits its turn for the model,
     * as it loads the model, and as the model hears the audio, with the time left at the call's own pace
     * ({@link Progress#remaining}). Take each as where the transcription is now: a share may go untold.
     * {@code progress} is called on a thread of Fornax4j's, so it should return quickly; an exception it throws fails
     * the call. The future fails as {@link #transcribe(float[], int, String)} does, with the exception itself; a
     * request refused up front is thrown here, before a future is made. Cancelling the future stops the
     * transcription, in-process and on a Fornax4j Server, which streams it to tell its progress.
     *
     * <p>This default runs {@link #transcribe(float[], int, String)} on a virtual thread, at the class asked for as it is
     * called ({@link Priority#where}) and counted by the meter set then ({@link UsageMeter#where}), and tells nothing,
     * refuses nothing up front (a refusal fails the future), nor stops when cancelled (the future is cancelled, the
     * transcription runs to its end): Fornax4j's own transcribers check first, tell their progress and stop.
     *
     * @throws NullPointerException for a null {@code progress}
     */
    default CompletableFuture<Transcription> transcribeAsync(float[] samples, int sampleRate,
            String language, Consumer<Progress> progress) {
        Objects.requireNonNull(progress, "progress");
        var out = new CompletableFuture<Transcription>();
        Priority asked = Priority.requested().orElse(null);   // as it is made: the thread below has none (Priority#where)
        UsageMeter meter = UsageMeter.current().orElse(null);   // and its meter, the same way
        Thread.ofVirtual().name("fornax-transcribe").start(() -> {
            try {
                out.complete(UsageMeter.where(meter, () -> asked == null ? transcribe(samples, sampleRate, language)
                        : Priority.where(asked, () -> transcribe(samples, sampleRate, language))));
            }
            catch (Throwable t) { out.completeExceptionally(t); }
        });
        return out;
    }

    /**
     * Transcribes live audio as it is fed: the stream returned takes it ({@link TranscriptionStream#feed}), and
     * {@code onEvent} is told what is heard ({@link ListenEvent}). For captions, dictation and voice agents, where
     * waiting for the whole audio is too late.
     *
     * <p><b>What it is told, and when.</b> A voice detector runs on every frame, so {@link ListenEvent.SpeechStarted}
     * and {@link ListenEvent.SpeechEnded} come as soon as it hears them, and silence is never given to the model. While
     * speech goes on, the model reads it again every 400 ms or so, and {@link ListenEvent.Partial}s say its best guess
     * ({@link ListenOptions#interim}). A {@link ListenEvent.Final} settles a piece: when the speaker has been silent for
     * {@link ListenOptions#endpointingMs} ({@code endOfSpeech}); when 30 s of speech fill the model's window, cut at the
     * end of a word; and at each {@link TranscriptionStream#finish()}, which settles what has been fed so far. Its words are timed in seconds from the start of the
     * stream, as every event is, counted in the audio fed rather than the clock.
     *
     * <p><b>The callback.</b> Events arrive in order, one at a time, on a thread of the stream's own, never the
     * feeding thread's. Take them quickly, or hand them on: Partials a slow callback hasn't taken are replaced by the
     * latest, while every Final is given; but a callback that doesn't return while a thousand events pile up behind it
     * (minutes of speech) fails the stream with a {@link ListenEvent.Failed}, saying the listener fell behind, given
     * once it does return, rather than hold them without bound. An exception it throws fails the stream with it, as a
     * {@link ListenEvent.Failed}.
     *
     * <p><b>Ending it.</b> {@link TranscriptionStream#finish()} settles what has been fed and completes once the
     * callback has taken its Final, and the stream goes on; {@link TranscriptionStream#close()} drops what is under
     * way, and frees the stream. To end one with everything written down, finish it, then close it. A
     * {@link ListenEvent.Failed} (the model failing, the transcription falling too far behind the audio, or the
     * callback too far behind the events) is the last event; the stream still wants closing. Closing the {@link Fornax} closes its streams.
     *
     * <p><b>Memory.</b> While it is open the stream holds what its window and its backlog of audio not yet read take
     * against the {@link Fornax}'s memory budget, as a call holds its own memory, and gives it back when it closes.
     *
     * <p>The model is loaded before this returns, so a model that can't be loaded, or doesn't fit, fails here rather
     * than in the stream.
     *
     * @throws UnsupportedCapabilityException for a model, or a way of running it, that doesn't transcribe live: every
     *         model's by default; in-process, every engine's but Whisper's (whisper.cpp), so not Qwen3-ASR or
     *         LFM3-Audio
     * @throws UnsupportedByServerException from a Fornax4j Server, which has no live transcription yet, with nothing
     *         sent
     * @throws IllegalArgumentException for a language the model doesn't know, before anything is loaded
     * @throws NoRoomException if the model, or the stream's memory, doesn't fit the budget
     * @throws ModelFailedException if the model failed to load
     * @throws IllegalStateException once the {@link Fornax} is closed
     */
    default TranscriptionStream listen(ListenOptions options, Consumer<ListenEvent> onEvent) {
        throw new UnsupportedCapabilityException(id() + " doesn't transcribe live audio; transcribe whole audio with "
                + "transcribe()", id(), Capability.TRANSCRIPTION, capabilities());
    }
}
