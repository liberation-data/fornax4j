package org.liberationdata.fornax.whisper;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.internal.Languages;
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
        var options = options(language, prompt);
        return call(model, Capability.TRANSCRIPTION, (WhisperModel m) -> m.transcribe(audio, options));
    }

    /** whisper's defaults with the route's language and prompt (null for none): apart, to be checked without a model. */
    static WhisperModel.Options options(String language, String prompt) {
        return WhisperModel.Options.DEFAULT.withLanguage(language).withInitialPrompt(prompt);
    }

    /**
     * A transcript as a {@link Transcription}: its text stripped, and its language as a server's client reads it, the
     * code put through the server's name for it and back, so the two say the same.
     */
    static Transcription transcription(Transcript t) {
        return new Transcription(t.text().strip(), Languages.code(Languages.name(t.language())));
    }

    /** A Whisper model as a {@link Transcriber}. */
    final class Handle extends InProcessProvider.Handle implements Transcriber {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            need(Capability.TRANSCRIPTION);
            Requests.audio(samples, sampleRate);
            var options = WhisperModel.Options.DEFAULT.withLanguage(Requests.language(language));
            Audio audio = Audio.ofMono(samples, sampleRate);
            return call(id(), Capability.TRANSCRIPTION, (WhisperModel m) -> transcription(m.transcribe(audio, options)));
        }
    }
}
