package org.liberationdata.fornax.whisper;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.whisper.internal.Transcripts;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;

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

    /**
     * The catalogue's whisper.cpp sets, and any model named by reference or path: Qwen3-ASR's sets, through llama.cpp,
     * are fornax-llama's ({@code SpeechRecognitionProvider}).
     */
    WhisperProvider(Shared shared) {
        super(shared, EnumSet.of(Capability.TRANSCRIPTION), Set.of("whisper.cpp"));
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
    @Override public Transcript transcript(String model, Audio audio, String language, String prompt) {
        return transcribed(model, audio, options(language, prompt));
    }

    /**
     * The model's transcript of {@code audio}, for the route and fornax-api's {@link Transcriber} alike: holding what it
     * takes beside the model against the budget meanwhile ({@link #workingBytes}), an hour's about 1.2 GB.
     */
    private Transcript transcribed(String model, Audio audio, WhisperModel.Options options) {
        // its own memory held against the budget too (#460)
        return call(model, Capability.TRANSCRIPTION, (WhisperModel m) -> holding(model, Capability.TRANSCRIPTION,
                transcribing(audio), workingBytes(audio), () -> m.transcribe(audio, options)));
    }

    /**
     * What a hold on the budget while transcribing {@code audio} is called, after the model's key, for a refusal to name
     * ("transcribing 60 s of audio"): the server's and Studio's alike (#670).
     */
    public static String transcribing(Audio audio) {
        return String.format(java.util.Locale.ROOT, "transcribing %.0f s of audio", audio.seconds());
    }

    /**
     * About what transcribing {@code audio} takes beside the model (#460): its mono mix,
     * the 16 kHz copy, that copy's again for the engine, and whisper.cpp's spectrogram of it (up to 128 bands every
     * 10 ms). An hour of 48 kHz audio is about 1.2 GB. Here rather than on {@link WhisperModel}, whose class loads the
     * native library: this is arithmetic, worked out (and tested) without it.
     */
    public static long workingBytes(Audio audio) { return workingBytes(audio.left().length, audio.sampleRate()); }

    /** {@link #workingBytes(Audio)} for audio of {@code frames} at {@code sampleRate}. */
    static long workingBytes(long frames, int sampleRate) {
        long at16k = (long) Math.ceil(frames * (double) WhisperModel.SAMPLE_RATE / sampleRate);
        return Float.BYTES * (frames + 2 * at16k + 128 * (at16k / 160 + 1));
    }

    /** whisper's defaults with the route's language and prompt (null for none): apart, to be checked without a model. */
    static WhisperModel.Options options(String language, String prompt) {
        return WhisperModel.Options.DEFAULT.withLanguage(language).withInitialPrompt(prompt);
    }

    /** A Whisper model as a {@link Transcriber}. */
    final class Handle extends InProcessProvider.Handle implements Transcriber {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            need(Capability.TRANSCRIPTION);
            Requests.audio(samples, sampleRate);
            var options = WhisperModel.Options.DEFAULT.withLanguage(Requests.language(language));
            Audio audio = Audio.ofMono(samples, sampleRate);
            return Transcripts.transcription(transcribed(id(), audio, options));
        }
    }
}
