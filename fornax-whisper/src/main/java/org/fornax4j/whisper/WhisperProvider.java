package org.fornax4j.whisper;

import org.fornax4j.Audio;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.SpeechProbabilities;
import org.fornax4j.WindowDecoder;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.internal.AudioProgress;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.api.CallTiming;
import org.fornax4j.api.Capability;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ListenEvent;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.Model;
import org.fornax4j.api.Progress;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.TranscriptionStream;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.whisper.internal.Transcripts;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * fornax-api's transcription in-process, through whisper.cpp: with fornax-whisper on the classpath,
 * {@code Fornax.open()} runs a Whisper model (a catalogue alias such as {@code whisper-base.en}, a reference such as
 * {@code ggerganov/whisper.cpp:ggml-base.en.bin}, or a model file's path) as a {@link Transcriber}; the catalogue's
 * Qwen3-ASR sets run on fornax-llama's provider. Models load as
 * Fornax4j Server loads them, with DTW alignment for whisper.cpp's own files ({@link InProcessProvider} has the rest:
 * names, downloads, the pool, closing).
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 * Fornax4j Server makes it from its factory and runs its transcriptions through {@link Transcripts}, which is internal.
 */
public final class WhisperProvider extends InProcessProvider implements Transcripts {

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new WhisperProvider(shared);
        }
    }

    /** Makes a live transcription's voice detector from its file: {@link SileroVad}'s, or a test's stand-in. */
    private final Function<String, ? extends SpeechProbabilities> vads;

    /**
     * The catalogue's whisper.cpp sets, and any model named by reference or path: Qwen3-ASR's sets, through llama.cpp,
     * are fornax-llama's ({@code SpeechRecognitionProvider}).
     */
    WhisperProvider(Shared shared) { this(shared, SileroVad::new); }

    /** As {@link #WhisperProvider(Shared)}, with {@code vads} making a live transcription's voice detector from its file. */
    WhisperProvider(Shared shared, Function<String, ? extends SpeechProbabilities> vads) {
        super(shared, EnumSet.of(Capability.TRANSCRIPTION), Set.of("whisper.cpp"));
        this.vads = vads;
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    @Override protected AutoCloseable load(Found f) {
        Path model = f.file("model");
        return new WhisperModel(model.toString(), WhisperModel.Alignment.ofFile(model), true);
    }

    @Override protected void stop(AutoCloseable model) { ((WhisperModel) model).cancel(); }

    /**
     * The whole transcript, as the server's route needs it; the audio as it is (whisper mixes stereo down), and the
     * language and prompt as the route checked them: whisper refuses a language it doesn't know.
     */
    @Override public CompletableFuture<Transcript> transcriptAsync(String model, Audio audio, String language,
                                                                   String prompt, Consumer<Progress> progress) {
        Objects.requireNonNull(progress, "progress");
        return heardAsync(model, audio, options(language, prompt), progress, t -> t, (t, timing) -> t);
    }

    /**
     * The model's transcript of {@code audio} off the calling thread, as {@code as} gives it and {@code stamp} times it,
     * for the route's {@link #transcriptAsync} and fornax-api's {@link Handle#transcribeAsync} alike: whisper's percent
     * told as seconds of the audio heard ({@link AudioProgress}), and cancelling the future stops whisper
     * ({@link #callAsyncStopping}). Its working memory is held meanwhile, as {@link #transcribed}'s is.
     */
    private <R> CompletableFuture<R> heardAsync(String model, Audio audio, WhisperModel.Options options,
            Consumer<Progress> progress, Function<Transcript, R> as, BiFunction<? super R, CallTiming, ? extends R> stamp) {
        var told = new AudioProgress(audio.seconds(), progress);
        WhisperModel.Listener listener = new WhisperModel.Listener() {
            @Override public void progress(int percent) { told.heard(percent / 100.0); }
        };
        return callAsyncStopping(model, Capability.TRANSCRIPTION, told,
                (WhisperModel m, CompletableFuture<R> out) -> {
                    told.began();
                    Transcript t = heard(model, m, audio, options, listener);
                    told.heardAll(out);
                    return as.apply(t);
                }, stamp);
    }

    /**
     * The model's transcript of {@code audio} on the calling thread, for fornax-api's {@link Transcriber#transcribe}:
     * holding what it takes beside the model against the budget meanwhile ({@link Transcripts#workingBytes}), an hour's
     * about 1.2 GB.
     */
    private Transcript transcribed(String model, Audio audio, WhisperModel.Options options, LoadListener loads) {
        // its own memory held against the budget too (#460)
        return call(model, Capability.TRANSCRIPTION, loads, (WhisperModel m) -> heard(model, m, audio, options, null));
    }

    /** The model's transcript of {@code audio} on {@code m}, its working memory held meanwhile; {@code listener} may be null. */
    private Transcript heard(String model, WhisperModel m, Audio audio, WhisperModel.Options options,
                             WhisperModel.Listener listener) {
        return holding(model, Capability.TRANSCRIPTION, Transcripts.transcribing(audio), Transcripts.workingBytes(audio),
                () -> m.transcribe(audio, options, listener));
    }

    /** whisper's defaults with the route's language and prompt (null for none): apart, to be checked without a model. */
    static WhisperModel.Options options(String language, String prompt) {
        return WhisperModel.Options.DEFAULT.withLanguage(language).withInitialPrompt(prompt);
    }

    /** The catalogue's voice detector, which a live transcription runs on every frame ({@link Handle#listen}). */
    static final String VAD = "silero-vad";

    /**
     * What a live transcription at {@code sampleRate} holds of the budget beside the model: whisper's working memory
     * over the most audio the stream holds ({@link #listeningFrames}: its window and its backlog), as a transcription of
     * that much audio would hold ({@link Transcripts#workingBytes}), and its voice detector's ({@link SileroVad#BYTES}).
     */
    static long listeningBytes(int sampleRate) {
        return Transcripts.workingBytes(listeningFrames(sampleRate), sampleRate) + SileroVad.BYTES;
    }

    /**
     * How a live transcription reads each window: greedily (beam size 1), for its Partials and Finals alike, with the
     * stream's language (null to detect it) and its prompt, the earlier text then the vocabulary (null for none).
     * The stream doesn't tell a reading for a Partial from one for a Final (a Final is often the reading made ahead
     * as speech stopped, before the endpoint is known), and greedy keeps the reading that settles a turn as quick as
     * the Partials before it, which a beam of five would make several times slower, and from the same decoder, so
     * the Final doesn't change words the Partials agreed on.
     */
    static WhisperModel.Options windowOptions(String language, String prompt) {
        return options(language, prompt).withBeamSize(1);
    }

    /**
     * A window's reading, as a live transcription takes it: its words, each without the space before it and with its
     * probability, and its language, as {@link Transcripts#transcription} gives them for a whole transcription.
     */
    static WindowDecoder.Decoded decoded(Transcript t) {
        Transcription heard = Transcripts.transcription(t);
        return new WindowDecoder.Decoded(heard.words(), heard.language());
    }

    /** The model reading windows of a live transcription: one at a time, on the lease each decode takes. */
    static WindowDecoder decoder(WhisperModel m) {
        return (pcm16k, prompt, language) -> decoded(m.transcribe(pcm16k, windowOptions(language, prompt), null));
    }

    /** A Whisper model as a {@link Transcriber}. */
    final class Handle extends InProcessProvider.Handle implements Transcriber {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            need(Capability.TRANSCRIPTION);
            Requests.audio(samples, sampleRate);
            var options = WhisperModel.Options.DEFAULT.withLanguage(Requests.language(language));
            Audio audio = Audio.ofMono(samples, sampleRate);
            var timing = new LoadListener.Timing();
            Transcript t = transcribed(id(), audio, options, timing);
            return Transcripts.transcription(t).withTiming(timing.get());
        }

        /**
         * Checked as {@link #transcribe(float[], int, String)} is, before a future is made; then as the server's
         * transcripts run ({@link #heardAsync}): whisper's percent told as seconds of the audio heard, and cancelling the
         * future stops whisper.
         */
        @Override public CompletableFuture<Transcription> transcribeAsync(float[] samples, int sampleRate,
                                                                         String language, Consumer<Progress> progress) {
            need(Capability.TRANSCRIPTION);
            Objects.requireNonNull(progress, "progress");
            Requests.audio(samples, sampleRate);
            var options = WhisperModel.Options.DEFAULT.withLanguage(Requests.language(language));
            return heardAsync(id(), Audio.ofMono(samples, sampleRate), options, progress, Transcripts::transcription,
                    Transcription::withTiming);
        }

        /**
         * Live, as {@link InProcessProvider#listening} runs it, with Silero VAD ({@code silero-vad}, downloaded first
         * where downloads are allowed, as the model is) on every frame and the model read greedily
         * ({@link #windowOptions}). The language ("auto" detects it, as null does) is checked first, then the
         * detector's file found and the detector made, then the model loaded; each failure is thrown here, with
         * nothing left held.
         */
        @Override public TranscriptionStream listen(ListenOptions options, Consumer<ListenEvent> onEvent) {
            need(Capability.TRANSCRIPTION);
            Objects.requireNonNull(options, "options");
            Objects.requireNonNull(onEvent, "onEvent");
            options = options.withLanguage(WhisperParams.requested(options.language()));   // "auto" detects it, as in transcribe
            if (options.language() != null && !WhisperModel.knowsLanguage(options.language()))
                throw new IllegalArgumentException("unknown language: " + options.language());
            Path vad = runtime().companionForCall(VAD, ModelSet.Kind.VAD).get("model");
            return listening(id(), options, onEvent, listeningBytes(options.sampleRate()), vads.apply(vad.toString()),
                    WhisperProvider::decoder);
        }
    }
}
