package org.liberationdata.fornax.api;

import java.util.List;
import java.util.Objects;

/**
 * What was said, the language it was taken to be in, and each word with its start and end: the same in-process as from
 * a Fornax4j Server (its {@code verbose_json}'s {@code words}).
 *
 * @param text     what was said
 * @param language the language it was taken to be in, or null where the model doesn't say
 * @param words    each word in order, with its times, as Whisper gives them; empty from a model that gives text alone
 *                 (Qwen3-ASR), and where nothing was heard
 * @param timing   where the call's time went, in-process; null from a Fornax4j Server
 */
public record Transcription(String text, String language, List<Word> words, CallTiming timing) {

    public Transcription { words = List.copyOf(words); }

    /** With no timing: what a Fornax4j Server answers. */
    public Transcription(String text, String language, List<Word> words) { this(text, language, words, null); }

    /** Text alone, with no words timed: what a model that gives text alone (Qwen3-ASR) says. */
    public Transcription(String text, String language) { this(text, language, List.of()); }

    /** The same transcription, with where its call's time went. */
    public Transcription withTiming(CallTiming timing) { return new Transcription(text, language, words, timing); }

    /**
     * One word, in seconds from the start of the audio: Whisper's word, without the space before it, and with the
     * punctuation it attached to it ({@code Hello,}).
     *
     * @param probability how sure the model is of the word, from 0 to 1 (Whisper's mean over its tokens), or null where
     *                    the model doesn't say: from a model that gives text alone, and from a Fornax4j Server older
     *                    than it. A caller can ask again about a word it is unsure of, or mark it
     * @throws IllegalArgumentException for a time that is negative or not finite, an end before the start, or a
     *         probability outside 0 to 1
     */
    public record Word(String text, double start, double end, Double probability) {
        public Word {
            Objects.requireNonNull(text, "text");
            Times.span(start, end);
            if (probability != null && !(probability >= 0 && probability <= 1))   // false of NaN
                throw new IllegalArgumentException("probability must be from 0 to 1, not " + probability);
        }

        /** With no probability: what a model that doesn't say how sure it is gives. */
        public Word(String text, double start, double end) { this(text, start, end, null); }
    }
}
