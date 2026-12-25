package org.fornax4j.llama;

import org.fornax4j.Audio;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.internal.AudioProgress;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.api.Capability;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Model;
import org.fornax4j.api.Progress;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.ModelCatalog;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.ToLongBiFunction;

/**
 * fornax-api's transcription in-process with the catalogue's llama.cpp transcription sets (Qwen3-ASR's
 * {@code qwen3-asr-0.6b} and {@code qwen3-asr-1.7b}, LFM3-Audio's {@code lfm3-audio-asr}), through llama.cpp's audio
 * input, as {@link SpeechRecognition} runs them for {@code fornax transcribe} and Fornax Studio: the model loaded with
 * its audio mmproj and {@link SpeechRecognition#CONTEXT}, each piece of the audio heard in a chat of its own, asked as
 * its weights' {@link SpeechRecognition.Recogniser} asks, the transcripts joined. Text alone, with no word times, and a
 * {@link Transcription} from it has no language: Qwen3-ASR detects the language itself, so a language asked for is
 * refused (as {@code fornax transcribe --language} is for it); LFM3-Audio takes one into its prompt. Fornax4j Server
 * transcribes with it through the same {@link Transcriber}. Whisper's sets, and models named by reference or path, are
 * fornax-whisper's.
 *
 * <p>Its size in the pool's budget is its two files' and the KV cache of that context ({@link ChatSlots#kvBytes}, as a
 * chat model's is counted): the CLI's memory check counts the same.
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 */
public final class SpeechRecognitionProvider extends InProcessProvider {

    /** The catalogue engine whose transcription sets it runs. */
    static final String ENGINE = "llama.cpp";

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new SpeechRecognitionProvider(shared);
        }
    }

    /** One slot's KV cache at {@link SpeechRecognition#CONTEXT}, read once per file. */
    private final ChatSlots kv;

    SpeechRecognitionProvider(Shared shared) { this(shared, LlamaProvider::kvCacheBytes); }

    /** With the KV cache's size worked out by {@code kvCacheBytes} (GGUF, context tokens): the engine's, but in tests. */
    SpeechRecognitionProvider(Shared shared, ToLongBiFunction<String, Integer> kvCacheBytes) {
        super(shared, EnumSet.of(Capability.TRANSCRIPTION), Set.of(ENGINE), false);
        this.kv = new ChatSlots(1, kvCacheBytes);
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    /**
     * With its audio mmproj, at {@link SpeechRecognition#CONTEXT}, as {@code fornax transcribe} loads it; its worker,
     * where {@code fornax.isolation} asks for one, given the runtime's environment (#1273).
     */
    @Override protected AutoCloseable load(Found f) {
        return LlamaModel.load(f.file("gguf").toString(), f.file("mmproj").toString(), LlamaModel.Mode.CHAT, -1,
                SpeechRecognition.CONTEXT, 1, true, workerOptions());
    }

    @Override protected void stop(AutoCloseable model) { ((LlamaModel) model).cancel(); }

    /** The KV cache it is loaded with, besides its files (the GGUF and the mmproj), which the pool counts. */
    @Override protected long extraBytes(Found f) { return kv.kvBytes(f, 1, new LocalRuntime.Context(SpeechRecognition.CONTEXT)); }

    /** A Qwen3-ASR or LFM3-Audio set as a {@link Transcriber}, asked as its weights' recogniser asks. */
    final class Handle extends InProcessProvider.Handle implements Transcriber {
        private final SpeechRecognition.Recogniser recogniser;

        Handle(String id, Set<Capability> traits) {
            super(id, traits);
            this.recogniser = SpeechRecognition.Recogniser.of(ModelCatalog.byName(id).orElse(null));
        }

        /**
         * The text it hears, with no language (it doesn't say one). Audio under {@link SpeechRecognition#MIN_SECONDS}
         * is the empty transcript, as Whisper gives it.
         *
         * @param language the language spoken, or null: for a model whose prompt takes one (LFM3-Audio's)
         * @throws IllegalArgumentException for a language, to a model that detects it itself and takes none (Qwen3-ASR)
         */
        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            need(Capability.TRANSCRIPTION);
            String name = spoken(samples, sampleRate, language);
            Audio audio = Audio.ofMono(samples, sampleRate);
            var timing = new LoadListener.Timing();
            Transcription heard = call(id(), Capability.TRANSCRIPTION, timing, (LlamaModel m) -> new Transcription(
                    SpeechRecognition.transcribe(m, recogniser, audio, name, pieces(id())).text(), null));
            return heard.withTiming(timing.get());
        }

        /**
         * Checked as {@link #transcribe(float[], int, String)} is, before a future is made; each piece of the audio
         * heard told as the share of its seconds ({@link AudioProgress}). Cancelling the future stops the piece under
         * way, and no other is begun.
         */
        @Override public CompletableFuture<Transcription> transcribeAsync(float[] samples, int sampleRate,
                                                                         String language, Consumer<Progress> progress) {
            need(Capability.TRANSCRIPTION);
            Objects.requireNonNull(progress, "progress");
            String name = spoken(samples, sampleRate, language);
            Audio audio = Audio.ofMono(samples, sampleRate);
            var told = new AudioProgress((double) samples.length / sampleRate, progress);
            SpeechRecognition.Listener each = pieces(id());
            return callAsyncStopping(id(), Capability.TRANSCRIPTION, told,
                    (LlamaModel m, CompletableFuture<Transcription> out) -> {
                        told.began();
                        String text = SpeechRecognition.transcribe(m, recogniser, audio, name, (piece, pieces, r) -> {
                            // the stop ends only the piece under way, which returns what it had
                            if (out.isDone()) throw new CancellationException("cancelled");
                            each.piece(piece, pieces, r);
                            told.heard((double) piece / pieces);
                        }).text();
                        told.heardAll(out);
                        return new Transcription(text, null);
                    }, Transcription::withTiming);
        }

        /**
         * The language to ask in, checked: the audio and the language as {@link Requests} checks them, and a language
         * refused for a model that detects it itself, or that the model doesn't know, before the model is loaded.
         */
        private String spoken(float[] samples, int sampleRate, String language) {
            Requests.audio(samples, sampleRate);
            String spoken = Requests.language(language);
            if (spoken != null && !recogniser.takesLanguage())
                throw new IllegalArgumentException(id() + " detects the language itself and takes none: a language is "
                        + "for " + SpeechRecognition.languageIds());
            return recogniser.spoken(spoken);   // an unknown one is refused here, before the model is loaded
        }
    }

    /**
     * Told about each piece of {@code id}'s audio once it is heard: refuses the next once this is closed, as
     * {@code close()} stops only the piece under way (llama.cpp's chat, cancelled, returns what it had) and the rest of
     * an hour's audio would go on without it; and logs a piece whose transcript may be cut short.
     */
    SpeechRecognition.Listener pieces(String id) {
        return (piece, pieces, r) -> {
            checkOpen();   // closed between pieces: close() stopped only the one under way
            if (SpeechRecognition.cutShort(r))
                runtime().settings().log().accept(String.format(Locale.ROOT,
                        "%s: the transcript of piece %d of %d may be cut short (%d tokens)", id, piece, pieces,
                        r.generatedTokens()));
        };
    }
}
