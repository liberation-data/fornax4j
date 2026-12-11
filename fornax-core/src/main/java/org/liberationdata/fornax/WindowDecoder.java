package org.liberationdata.fornax;

import org.liberationdata.fornax.api.Transcription;

import java.util.List;
import java.util.Objects;

/**
 * What a live transcription ({@link InProcessProvider#listening}) asks of an engine: the words in one window of 16 kHz
 * audio. The stream decides which audio, when, and what is settled; the engine only reads the window it is given, from
 * scratch each time, so any engine that transcribes a clip can listen.
 */
@FunctionalInterface
public interface WindowDecoder {

    /**
     * The words in {@code pcm16k}, timed in seconds from its first sample.
     *
     * @param pcm16k   mono samples at 16 kHz, at most the stream's window (30 s), possibly with silence at either end
     * @param prompt   text to come before the audio, to steer spelling and carry on from what was said (earlier text,
     *                 then the vocabulary), or null for none; an engine with no prompt ignores it
     * @param language the language to read it in ({@code en}), or null to detect it
     */
    Decoded decode(float[] pcm16k, String prompt, String language);

    /**
     * A window's words, each with its probability where the engine has one, and the language it was read in.
     *
     * @param language the language the engine took it to be in, or null where it doesn't say
     */
    record Decoded(List<Transcription.Word> words, String language) {
        public Decoded { words = List.copyOf(Objects.requireNonNull(words, "words")); }
    }
}
