package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.ToLongBiFunction;

/**
 * fornax-api's transcription in-process with the catalogue's Qwen3-ASR sets ({@code qwen3-asr-0.6b},
 * {@code qwen3-asr-1.7b}), through llama.cpp's audio input, as {@link SpeechRecognition} runs them for
 * {@code fornax transcribe} and Fornax Studio: the model loaded with its audio mmproj and {@link SpeechRecognition#CONTEXT},
 * each piece of the audio heard in a chat of its own, the transcripts joined. Text alone: Qwen3-ASR times no words and
 * detects the language itself, so a {@link Transcription} from it has no language, and a language asked for is refused
 * (as {@code fornax transcribe --language} is for it). Fornax4j Server transcribes with it through the same
 * {@link Transcriber}. Whisper's sets, and models named by reference or path, are fornax-whisper's.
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

    /** With its audio mmproj, at {@link SpeechRecognition#CONTEXT}, as {@code fornax transcribe} loads it. */
    @Override protected AutoCloseable load(Found f) {
        return new LlamaModel(f.file("gguf").toString(), f.file("mmproj").toString(), -1, SpeechRecognition.CONTEXT);
    }

    @Override protected void stop(AutoCloseable model) { ((LlamaModel) model).cancel(); }

    /** The KV cache it is loaded with, besides its files (the GGUF and the mmproj), which the pool counts. */
    @Override protected long extraBytes(Found f) { return kv.kvBytes(f, 1, new LocalRuntime.Context(SpeechRecognition.CONTEXT)); }

    /** A Qwen3-ASR set as a {@link Transcriber}. */
    final class Handle extends InProcessProvider.Handle implements Transcriber {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        /**
         * The text it hears, with no language (it doesn't say one). Audio under {@link SpeechRecognition#MIN_SECONDS}
         * is the empty transcript, as Whisper gives it.
         *
         * @throws IllegalArgumentException for a language: Qwen3-ASR detects it itself, and takes none
         */
        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            need(Capability.TRANSCRIPTION);
            Requests.audio(samples, sampleRate);
            if (Requests.language(language) != null)
                throw new IllegalArgumentException(id() + " detects the language itself and takes none: a language is "
                        + "for a Whisper model (" + LocalModels.transcriptionIds(false) + ")");
            Audio audio = Audio.ofMono(samples, sampleRate);
            return call(id(), Capability.TRANSCRIPTION, (LlamaModel m) -> new Transcription(
                    SpeechRecognition.transcribe(m, audio, pieces(id())).text(), null));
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
